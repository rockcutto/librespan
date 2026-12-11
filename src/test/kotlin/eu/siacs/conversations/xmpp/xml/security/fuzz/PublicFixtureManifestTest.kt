package eu.siacs.conversations.xmpp.xml.security.fuzz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * The public tests replay only what the repository contains. These tests fail, never skip, when
 * the fixture set on disk differs from `fuzzing/corpus/PUBLIC_FIXTURES.sha256`: a clean checkout
 * and a developer machine (which may hold private reproducers) must replay the same inputs.
 */
class PublicFixtureManifestTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private val corpus = File("fuzzing/corpus")

    @Test
    fun theFixturesOnDiskAreExactlyTheListedPublicOnes() {
        val fixtures = PublicFixtures.verify(corpus)

        assertTrue("manifest lists no fixtures", fixtures.isNotEmpty())
        assertTrue(fixtures.any { it.parentFile.name == "xml" })
        assertTrue(fixtures.any { it.parentFile.name == "chunked" })
    }

    @Test
    fun noFixtureLooksLikeAFuzzerArtifact() {
        // Raw Jazzer output is private until it has been reviewed and given a descriptive name.
        val artifact = Regex("(crash|timeout|oom|leak|slow-unit)-[0-9a-f]{40}|Crash_.*\\.java|.*\\.log")

        for (fixture in PublicFixtures.manifest(corpus)) {
            val name = fixture.path.substringAfterLast('/')
            assertFalse("raw fuzzer artifact in the public set: ${fixture.path}", artifact.matches(name))
        }
    }

    private fun sandbox(): File {
        val root = temporary.newFolder("corpus")
        File(corpus, "xml").copyRecursively(File(root, "xml"))
        File(corpus, "chunked").copyRecursively(File(root, "chunked"))
        File(corpus, PublicFixtures.MANIFEST).copyTo(File(root, PublicFixtures.MANIFEST))
        return root
    }

    private fun assertRejected(root: File, expectedFragment: String) {
        try {
            PublicFixtures.verify(root)
            fail("expected the manifest check to fail with: $expectedFragment")
        } catch (e: InvariantViolation) {
            assertTrue(e.message, e.message!!.contains(expectedFragment))
        }
    }

    @Test
    fun anExtraLocalFileIsReportedAsNotPublic() {
        val root = sandbox()
        File(root, "chunked/regression_private_example").writeBytes(byteArrayOf(0, 1, 2))

        assertRejected(root, "not in the public manifest")
    }

    @Test
    fun aMissingFixtureIsReported() {
        val root = sandbox()
        val victim = File(root, "xml").listFiles()!!.minByOrNull { it.name }!!
        assertTrue(victim.delete())

        assertRejected(root, "missing from the checkout: xml/${victim.name}")
    }

    @Test
    fun aModifiedFixtureIsReported() {
        val root = sandbox()
        val victim = File(root, "xml").listFiles()!!.minByOrNull { it.name }!!
        victim.appendBytes(byteArrayOf(' '.code.toByte()))

        assertRejected(root, "content differs from the manifest: xml/${victim.name}")
    }

    @Test
    fun aStrayEntryInTheCorpusRootIsReported() {
        val root = sandbox()
        File(root, "findings").mkdir()

        assertRejected(root, "unexpected entry in the public corpus: findings")
    }

    @Test
    fun aMissingOrEmptyManifestIsAnError() {
        val root = sandbox()
        File(root, PublicFixtures.MANIFEST).writeText("# nothing\n")
        assertRejected(root, "manifest is empty")

        assertTrue(File(root, PublicFixtures.MANIFEST).delete())
        assertRejected(root, "manifest missing")
    }

    @Test
    fun theManifestHashesMatchWhatSha256sumWouldPrint() {
        val first = PublicFixtures.manifest(corpus).first()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(File(corpus, first.path).readBytes())
            .joinToString("") { "%02x".format(it) }

        assertEquals(first.sha256, digest)
    }
}
