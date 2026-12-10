package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.XmppXmlLimits
import java.io.File
import kotlin.system.exitProcess

/**
 * Deterministic one-pass replay of every corpus and reproducer file through the same drivers the
 * fuzzers use. It is not a fuzzing run: it only confirms that saved inputs no longer fail.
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

        for (file in files) {
            val data = file.readBytes()

            for ((name, limits) in listOf(
                "normal" to XmppXmlLimits(),
                "tiny" to tinyFuzzLimits
            )) {
                try {
                    driveStrictReader(data, limits)
                } catch (t: Throwable) {
                    findings++
                    println("FINDING ${file.path} [$name]: $t")
                }
            }
        }

        println("replayed ${files.size} files, findings=$findings")
        if (findings != 0) exitProcess(1)
    }
}
