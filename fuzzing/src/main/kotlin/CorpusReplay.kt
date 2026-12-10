package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.XmppXmlLimits
import java.io.File
import kotlin.system.exitProcess
import org.kxml2.io.KXmlParser

/**
 * Deterministic one-pass replay of saved inputs and structured cases. This is not a fuzzing run:
 * it only confirms that known inputs no longer fail.
 *
 * For every file it runs
 *  - the original drivers (normal and tiny limits), and
 *  - the chunked oracle of Oracle.kt for each [Profile] over the whole [ChunkPlan.STANDARD]
 *    fragmentation matrix, at byte and char level. Files under a directory named `chunked` use
 *    the fuzzer layout `[plan length][plan bytes][xml]` and add their own plan.
 *
 * Then it runs the structured cases of StructuredCases.kt.
 *
 * Usage: `CorpusReplay <file-or-directory>...`; exits non-zero if any input is a finding.
 */
object CorpusReplay {

    @JvmStatic
    fun main(args: Array<String>) {
        val files = args.flatMap { path ->
            val file = File(path)
            if (file.isDirectory) {
                file.walkTopDown().filter { it.isFile }.toList()
            } else {
                listOf(file)
            }
        }.sortedBy { it.path }

        if (files.isEmpty()) {
            System.err.println("no input files")
            exitProcess(2)
        }

        var findings = 0

        fun record(what: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                findings++
                println("FINDING $what: $t")
            }
        }

        for (file in files) {
            val data = file.readBytes()
            val chunked = file.parentFile?.name == "chunked"

            if (!chunked) {
                for ((name, limits) in listOf(
                    "normal" to XmppXmlLimits(),
                    "tiny" to tinyFuzzLimits
                )) {
                    record("${file.path} [$name]") { driveStrictReader(data, limits) }
                }
            }

            // The Jazzer entry points themselves, with the file as fuzzer input.
            record("${file.path} [target normal-chunked]") {
                InboundXmlChunkedFuzzTarget.fuzzerTestOneInput(data)
            }
            record("${file.path} [target counting-chunked]") {
                InboundXmlChunkedCountingFuzzTarget.fuzzerTestOneInput(data)
            }
            record("${file.path} [target tiny-chunked]") {
                InboundXmlChunkedTinyFuzzTarget.fuzzerTestOneInput(data)
            }

            val input = if (chunked) {
                ChunkedInput.decode(data)
            } else {
                ChunkedInput(ChunkPlan.WHOLE, data)
            }
            val plans = ChunkPlan.STANDARD + input.plan

            for (profile in Profile.ALL) {
                record("${file.path} [chunked ${profile.name}]") {
                    Checker(Env("kxml2", { KXmlParser() }, profile)).checkInput(input.xml, plans)
                }
            }
        }

        for (profile in Profile.ALL) {
            val env = Env("kxml2", { KXmlParser() }, profile)
            val checker = Checker(env)
            for (case in structuredCases(checker, profile, env)) {
                record("structured ${profile.name}/${case.name}") { case.run() }
            }
        }

        // Deterministic mutation run that validates the oracle (not a fuzzing campaign).
        val mutations = (System.getProperty("replay.mutations") ?: "300").toInt()
        val seeds = files.filter { it.parentFile?.name != "chunked" }.map { it.readBytes() }

        if (mutations > 0 && seeds.isNotEmpty()) {
            for (profile in Profile.ALL) {
                val checker = Checker(Env("kxml2", { KXmlParser() }, profile))
                val failure = MutationSmoke.run(checker, seeds, mutations, 20261211L)

                if (failure != null) {
                    findings++
                    println(
                        "FINDING mutation ${profile.name} iteration ${failure.iteration}: " +
                            "${failure.error}\n  reproducer(hex)=" +
                            failure.reproducer.joinToString("") { "%02x".format(it) }
                    )
                }
            }
        }

        println("replayed ${files.size} files, findings=$findings")
        if (findings != 0) exitProcess(1)
    }
}
