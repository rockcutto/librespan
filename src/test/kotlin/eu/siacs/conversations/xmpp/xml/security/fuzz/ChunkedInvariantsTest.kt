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
 *
 * Tests that need reflection on the platform parser's buffer (the "varied" ones) fail when the
 * field is missing. Everything else runs the parser exactly as production creates it, so a
 * broken reflection hook can never leave the Android parser unchecked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChunkedInvariantsTest {

    private fun env(profile: Profile) =
        Env("android", { Xml.newPullParser() }, profile)

    /**
     * The platform parser reads through a char buffer that starts at 8192 (AOSP libcore
     * `KXmlParser.buffer`). Shrinking it changes how far the parser reads ahead, the dimension that
     * made kxml2 2.3.0 non-deterministic. This reaches a private platform field by reflection, and
     * a missing field is a failure, never a skip: if it cannot be found, the claim that
     * `FixedBufferKXmlParser` mirrors production is no longer backed by a test.
     */
    private fun androidBufferField(): java.lang.reflect.Field {
        val field = try {
            Class.forName("com.android.org.kxml2.io.KXmlParser").getDeclaredField("buffer")
                .apply { isAccessible = true }
        } catch (e: ReflectiveOperationException) {
            throw AssertionError(
                "KXmlParser.buffer not found - the Android parser changed its internal layout. " +
                    "FixedBufferKXmlParser (8192) on the JVM may no longer reflect production " +
                    "read-ahead. Re-check libcore KXmlParser and update fuzzing/INVARIANTS.md.",
                e
            )
        }

        assertEquals("KXmlParser.buffer changed type", CharArray::class.java, field.type)
        val initial = (field.get(Xml.newPullParser()) as CharArray).size
        assertEquals(
            "KXmlParser default buffer is no longer ${PLATFORM_PARSER_BUFFER_CHARS}; " +
                "PLATFORM_PARSER_BUFFER_CHARS and INVARIANTS.md must follow",
            PLATFORM_PARSER_BUFFER_CHARS,
            initial
        )
        return field
    }

    private fun androidEnv(profile: Profile, bufferSize: Int? = null): Env {
        val field = if (bufferSize != null) androidBufferField() else null

        return Env("android/buf${bufferSize ?: "default"}", {
            Xml.newPullParser().also { parser ->
                if (field != null) field.set(parser, CharArray(bufferSize!!))
            }
        }, profile)
    }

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
    fun invariantsHoldWithDefaultAndroidBuffer() {
        // No reflection: the parser exactly as production creates it.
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

    @Test
    fun invariantsHoldWithVariedAndroidBufferSizes() {
        val failures = ArrayList<String>()
        val inputs = corpus("xml").map { it.name to it.readBytes() } +
            corpus("chunked").map { it.name to ChunkedInput.decode(it.readBytes()).xml }

        for (profile in Profile.ALL) {
            val reference = Checker(androidEnv(profile))

            for (size in listOf(16, 128, 1024)) {
                val small = androidEnv(profile, size)

                for ((name, data) in inputs) {
                    try {
                        reference.checkAgainst(data, small)
                        Checker(small).checkInput(data, ChunkPlan.FUZZ)
                    } catch (e: InvariantViolation) {
                        failures.add("${profile.name}/buf$size/$name: ${e.message}")
                    }
                }
            }
        }

        assertNoFailures(failures)
    }

    @Test
    fun jazzerFinding002ReproducerHoldsForEveryAndroidParserBuffer() {
        // Heap-dependent kxml2 buffer: rejected as restricted-xml after 4 events with 128 chars,
        // as unsupported-encoding after 0 events with 8192. Both are fatal rejections.
        val input = ChunkedInput.decode(
            File("fuzzing/corpus/chunked/regression_finding_002_parser_buffer_size").readBytes()
        )

        for (profile in listOf(Profile.NORMAL, Profile.COUNTING)) {
            val reference = Checker(androidEnv(profile))
            for (size in listOf(16, 128, 8192)) {
                reference.checkAgainst(input.xml, androidEnv(profile, size))
            }
        }
    }
}
