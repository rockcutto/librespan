package eu.siacs.conversations.xmpp.xml.security

import android.util.Xml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStreamReader

/**
 * Replays the committed fuzzing seeds once through the production parser. This is not a fuzzing
 * run; it keeps the seeds meaningful, because the fuzz harness itself uses the standalone kxml2
 * parser rather than the Android platform parser.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class FuzzCorpusReplayTest {

    private val expected = mapOf(
        "restricted_comment" to XmlStreamErrorCondition.RESTRICTED_XML,
        "restricted_pi" to XmlStreamErrorCondition.RESTRICTED_XML,
        "restricted_doctype" to XmlStreamErrorCondition.RESTRICTED_XML,
        "restricted_entity" to XmlStreamErrorCondition.RESTRICTED_XML,
        "restricted_char_reference" to XmlStreamErrorCondition.NOT_WELL_FORMED,
        "restricted_duplicate_attribute" to XmlStreamErrorCondition.NOT_WELL_FORMED,
        // Jazzer finding 001 (49526e5a91bb6c03), byte-exact reproducer.
        "regression_finding_001_namespace_char_reference" to
            XmlStreamErrorCondition.NOT_WELL_FORMED,
        "restricted_xml11_declaration" to XmlStreamErrorCondition.NOT_WELL_FORMED,
        "restricted_encoding_declaration" to XmlStreamErrorCondition.UNSUPPORTED_ENCODING,
        "restricted_surrogate_reference" to XmlStreamErrorCondition.NOT_WELL_FORMED,
        "deep_nesting" to XmlStreamErrorCondition.RESOURCE_CONSTRAINT
    )

    @Test
    fun everySeedHasTheDocumentedOutcome() {
        val seeds = File("fuzzing/corpus/xml").listFiles()
        assertTrue("corpus directory missing", seeds != null && seeds.size >= 20)

        for (seed in seeds!!.sortedBy { it.name }) {
            val reader = StrictXmlTokenReader(Xml.newPullParser())
            reader.setInput(InputStreamReader(seed.inputStream(), Charsets.UTF_8))

            var outcome: XmlStreamErrorCondition? = null
            try {
                while (reader.readTag() != null) Unit
            } catch (e: XmlProtocolException) {
                outcome = e.condition
            }

            assertEquals(seed.name, expected[seed.name], outcome)
        }
    }
}
