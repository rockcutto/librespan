package eu.siacs.conversations.xmpp.xml.security.fuzz

import java.io.File
import java.security.MessageDigest

/**
 * The public fixture set is explicit: `fuzzing/corpus/PUBLIC_FIXTURES.sha256` (in `sha256sum`
 * format) lists every file of `corpus/xml` and `corpus/chunked` with its hash. Public tests and
 * `CorpusReplay` verify that the directory matches it exactly, so a clean checkout, a CI runner
 * and a developer machine replay the same inputs, and nothing private can drift into the set
 * unnoticed (an extra file) or out of it (a missing or edited one).
 */
internal object PublicFixtures {
    const val MANIFEST = "PUBLIC_FIXTURES.sha256"
    private val DIRECTORIES = listOf("xml", "chunked")

    class Fixture(val path: String, val sha256: String)

    fun manifest(corpus: File): List<Fixture> {
        val file = File(corpus, MANIFEST)
        if (!file.isFile) {
            throw InvariantViolation("public fixture manifest missing: ${file.path}")
        }

        return file.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
            val match = Regex("([0-9a-f]{64}) [ *](.+)").matchEntire(line)
                ?: throw InvariantViolation("malformed manifest line: $line")
            Fixture(match.groupValues[2], match.groupValues[1])
        }
    }

    /** Returns the fixtures in manifest order, or throws listing every difference. */
    fun verify(corpus: File): List<File> {
        val expected = manifest(corpus)
        if (expected.isEmpty()) throw InvariantViolation("public fixture manifest is empty")

        val listed = expected.map { it.path }
        val problems = ArrayList<String>()

        if (listed.size != listed.toSet().size) problems.add("manifest lists a path twice")

        val actual = ArrayList<String>()
        for (directory in DIRECTORIES) {
            File(corpus, directory).walkTopDown().filter { it.isFile }
                .forEach { actual.add(it.relativeTo(corpus).invariantSeparatorsPath) }
        }

        // Anything else in the corpus root (a stray directory, a Jazzer artifact) is unexpected.
        corpus.listFiles().orEmpty()
            .filter { it.name != MANIFEST && it.name !in DIRECTORIES }
            .forEach { problems.add("unexpected entry in the public corpus: ${it.name}") }

        (listed - actual.toSet()).forEach { problems.add("missing from the checkout: $it") }
        (actual - listed.toSet()).forEach {
            problems.add("not in the public manifest (private material belongs outside the repository): $it")
        }

        for (fixture in expected) {
            val file = File(corpus, fixture.path)
            if (file.isFile && sha256(file) != fixture.sha256) {
                problems.add("content differs from the manifest: ${fixture.path}")
            }
        }

        if (problems.isNotEmpty()) {
            throw InvariantViolation(
                "public fixtures do not match ${MANIFEST}:\n  " + problems.joinToString("\n  ")
            )
        }

        return expected.map { File(corpus, it.path) }
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
}
