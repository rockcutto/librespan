package eu.siacs.conversations.xmpp.xml.security.fuzz

import android.util.Xml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Runs the fragmentation oracle of the fuzzing module (fuzzing/harness, shared source) against
 * the Android platform parser, which production uses and the standalone kxml2 harness does not.
 *
 * Verified here and not by the kxml2 harness: platform parser behaviour for every invariant in
 * Oracle.kt, numeric references above U+FFFF, and parser-specific EOF handling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChunkedInvariantsTest {

    private fun env(profile: Profile) =
        Env("android", { Xml.newPullParser() }, profile)

    private fun corpus(directory: String): List<File> {
        val files = File("fuzzing/corpus/$directory").listFiles()
        assertTrue("corpus $directory missing", files != null && files.isNotEmpty())
        return files!!.sortedBy { it.name }
    }

    /** Collects every failure so one defect does not hide the others. */
    private fun assertNoFailures(failures: List<String>) {
        assertEquals(failures.joinToString("\n"), 0, failures.size)
    }

    @Test
    fun corpusSatisfiesEveryInvariantUnderEveryProfileAndFragmentation() {
        val failures = ArrayList<String>()

        for (profile in Profile.ALL) {
            val checker = Checker(env(profile))

            for (file in corpus("xml")) {
                try {
                    checker.checkInput(file.readBytes())
                } catch (e: InvariantViolation) {
                    failures.add("${profile.name}/${file.name}: ${e.message}")
                }
            }

            for (file in corpus("chunked")) {
                val input = ChunkedInput.decode(file.readBytes())
                try {
                    checker.checkInput(input.xml, ChunkPlan.STANDARD + input.plan)
                } catch (e: InvariantViolation) {
                    failures.add("${profile.name}/chunked/${file.name}: ${e.message}")
                }
            }
        }

        assertNoFailures(failures)
    }

    @Test
    fun structuredCasesHoldOnTheAndroidParser() {
        val failures = ArrayList<String>()

        for (profile in Profile.ALL) {
            val environment = env(profile)
            val checker = Checker(environment)

            for (case in structuredCases(checker, profile, environment)) {
                try {
                    case.run()
                } catch (e: InvariantViolation) {
                    failures.add("${profile.name}/${case.name}: ${e.message}")
                }
            }
        }

        assertNoFailures(failures)
    }

    @Test
    fun deterministicMutationRunFindsNoViolation() {
        val seeds = corpus("xml").map { it.readBytes() }

        for (profile in Profile.ALL) {
            val failure = MutationSmoke.run(Checker(env(profile)), seeds, 400, 20261211L)

            assertNull(
                "${profile.name}: iteration ${failure?.iteration}, reproducer " +
                    failure?.reproducer?.joinToString("") { "%02x".format(it) } +
                    ": ${failure?.error}",
                failure
            )
        }
    }

    @Test
    fun supplementaryCharacterReferencesSurviveEveryFragmentation() {
        // kxml2 2.3.0 truncates these, so only the platform parser can verify them.
        val xml = "<s xmlns='u'><m k='&#x1F600;'>&#x1F600;&#x10FFFF;&#x10000;</m></s>"
        val expected = "😀􏿿𐀀"
        val checker = Checker(env(Profile.NORMAL))

        val outcome = checker.parseChecked(ByteFeed(xml.toByteArray(), ChunkPlan.WHOLE))
        assertTrue(outcome.toString(), outcome is ParseOutcome.Accepted)
        assertEquals(expected, outcome.events[2].name)
        assertEquals("😀", outcome.events[1].attributes["k"])

        checker.checkInput(xml.toByteArray())
    }

    @Test
    fun truncationInsideAStanzaNeverDeliversIt() {
        val checker = Checker(env(Profile.NORMAL))

        for (xml in listOf("<s xmlns='u'><m>text", "<s xmlns='u'><m a='1", "<s xmlns='u'><m><b/>")) {
            for (plan in listOf(ChunkPlan.WHOLE) + ChunkPlan.STANDARD) {
                val outcome = checker.parseChecked(ByteFeed(xml.toByteArray(), plan))
                assertTrue("$plan: $outcome", deliveredStanzas(outcome.events).isEmpty())
            }
        }
    }
}
