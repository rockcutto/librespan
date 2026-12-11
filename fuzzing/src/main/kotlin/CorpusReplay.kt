package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.XmppXmlLimits
import java.io.File
import kotlin.system.exitProcess

/** One saved input: [data] is the file exactly as a fuzzer wrote it, [chunked] its layout. */
internal class ReplayInput(val name: String, val data: ByteArray, val chunked: Boolean)

/** Internal read buffer sizes of the standalone parser; the default is 8192. */
private val BUFFER_SIZES = listOf(FixedBufferKXmlParser.DEFAULT_SIZE, 128, 16)

private fun kxml2(profile: Profile, bufferSize: Int) =
    Env("kxml2/buf$bufferSize", { FixedBufferKXmlParser(bufferSize) }, profile)

/**
 * Replays [inputs] through the fuzz drivers, the chunked oracle for every [Profile] and parser
 * buffer size, and (with [structured]) the structured cases. Returns the number of findings.
 */
internal fun replayInputs(inputs: List<ReplayInput>, structured: Boolean, mutations: Int): Int {
    var findings = 0

    fun record(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            findings++
            println("FINDING $what: $t")
        }
    }

    for (input in inputs) {
        val data = input.data

        if (!input.chunked) {
            for ((name, limits) in listOf(
                "normal" to XmppXmlLimits(),
                "tiny" to tinyFuzzLimits
            )) {
                record("${input.name} [$name]") { driveStrictReader(data, limits) }
            }
        }

        // The Jazzer entry points themselves, with the file as fuzzer input.
        record("${input.name} [target normal-chunked]") {
            InboundXmlChunkedFuzzTarget.fuzzerTestOneInput(data)
        }
        record("${input.name} [target counting-chunked]") {
            InboundXmlChunkedCountingFuzzTarget.fuzzerTestOneInput(data)
        }
        record("${input.name} [target tiny-chunked]") {
            InboundXmlChunkedTinyFuzzTarget.fuzzerTestOneInput(data)
        }

        val decoded = if (input.chunked) {
            ChunkedInput.decode(data)
        } else {
            ChunkedInput(ChunkPlan.WHOLE, data)
        }
        val plans = ChunkPlan.STANDARD + decoded.plan

        for (profile in Profile.ALL) {
            for (size in BUFFER_SIZES) {
                record("${input.name} [chunked ${profile.name}, parser buffer $size]") {
                    Checker(kxml2(profile, size)).checkInput(decoded.xml, plans)
                }
            }

            // The parser's own read-ahead must not change the outcome class either.
            val reference = Checker(kxml2(profile, FixedBufferKXmlParser.DEFAULT_SIZE))
            for (size in BUFFER_SIZES.drop(1)) {
                record("${input.name} [parser buffer 8192 vs $size, ${profile.name}]") {
                    reference.checkAgainst(decoded.xml, kxml2(profile, size))
                }
            }
        }
    }

    if (structured) {
        for (profile in Profile.ALL) {
            for (size in BUFFER_SIZES) {
                val env = kxml2(profile, size)
                val checker = Checker(env)
                for (case in structuredCases(checker, profile, env)) {
                    record("structured ${profile.name}/buf$size/${case.name}") { case.run() }
                }
            }
        }

        for (size in BUFFER_SIZES.drop(1)) {
            record("read-ahead case, parser buffer 8192 vs $size") {
                ReadAheadCase.check(
                    kxml2(Profile.NORMAL, FixedBufferKXmlParser.DEFAULT_SIZE),
                    kxml2(Profile.NORMAL, size)
                )
            }
        }
    }

    // Deterministic mutation run that validates the oracle (not a fuzzing campaign).
    val seeds = inputs.filter { !it.chunked }.map { it.data }

    if (mutations > 0 && seeds.isNotEmpty()) {
        for (profile in Profile.ALL) {
            val checker = Checker(kxml2(profile, FixedBufferKXmlParser.DEFAULT_SIZE))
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

    return findings
}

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
 *
 * With `-Dreplay.publicCorpus=<fuzzing/corpus>` the directory must match PUBLIC_FIXTURES.sha256
 * exactly (see [PublicFixtures]) and exactly those fixtures are replayed; this is what CI and
 * `./gradlew -p fuzzing replayCorpus` use.
 */
object CorpusReplay {

    @JvmStatic
    fun main(args: Array<String>) {
        val publicCorpus = System.getProperty("replay.publicCorpus")

        val files = if (publicCorpus != null) {
            try {
                PublicFixtures.verify(File(publicCorpus))
            } catch (e: InvariantViolation) {
                println("FINDING ${e.message}")
                println("replayed 0 files, findings=1")
                exitProcess(1)
            }
        } else {
            args.flatMap { path ->
                val file = File(path)
                if (file.isDirectory) {
                    file.walkTopDown().filter { it.isFile }.toList()
                } else {
                    listOf(file)
                }
            }.sortedBy { it.path }
        }

        if (files.isEmpty()) {
            System.err.println("no input files")
            exitProcess(2)
        }

        val inputs = files.map { ReplayInput(it.path, it.readBytes(), it.parentFile?.name == "chunked") }
        val mutations = (System.getProperty("replay.mutations") ?: "300").toInt()
        val findings = replayInputs(inputs, structured = true, mutations = mutations)

        println("replayed ${files.size} files, findings=$findings")
        if (findings != 0) exitProcess(1)
    }
}

/**
 * Replays the private regression corpus kept outside the repository (see [PrivateCorpus]).
 * Usage: `PrivateReplay <corpus-dir>` with `-Dreplay.repoRoot=<repository root>`. A missing,
 * empty or in-repository corpus is an error (exit 2), never a quiet success.
 */
object PrivateReplay {

    @JvmStatic
    fun main(args: Array<String>) {
        val repoRoot = File(System.getProperty("replay.repoRoot") ?: error("replay.repoRoot not set"))

        val loaded = try {
            PrivateCorpus.load(args.firstOrNull(), repoRoot)
        } catch (e: IllegalStateException) {
            System.err.println("private replay not possible: ${e.message}")
            exitProcess(2)
        }

        val inputs = loaded.map { ReplayInput(it.name, it.raw, it.chunked) }
        val findings = replayInputs(inputs, structured = false, mutations = 0)

        println("private replay: ${inputs.size} inputs, findings=$findings")
        if (findings != 0) exitProcess(1)
    }
}
