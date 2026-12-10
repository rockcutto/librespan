package eu.siacs.conversations.xml

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class XmlParserPerformanceTest {

    private val count = 1000
    private val warmup = 3
    private val samples = 21

    private fun parse(data: ByteArray): Long {
        val start = System.nanoTime()

        XmlReader.forXmppStream().use { reader ->
            reader.setInputStream(data.inputStream())

            check(reader.readTag().isStart(
                "stream",
                "http://etherx.jabber.org/streams"
            ))

            repeat(count) {
                val tag = requireNotNull(reader.readTag())
                reader.readElement(tag)
            }

            check(reader.readTag().isEnd("stream"))
        }

        return System.nanoTime() - start
    }

    @Test
    fun baseline() {
        val fixtures = linkedMapOf(
            "TEXT" to
                """<message type="chat"><body>Hello world</body></message>""",

            "OMEMO" to
                """<message><encrypted xmlns="eu.siacs.conversations.axolotl"><header sid="123"><key rid="456">QUJDRA==</key><iv>QUJDRA==</iv></header><payload>${"QUJD".repeat(256)}</payload></encrypted></message>""",

            "MAM" to
                """<message><result xmlns="urn:xmpp:mam:2" id="1"><forwarded xmlns="urn:xmpp:forward:0"><delay xmlns="urn:xmpp:delay" stamp="2026-12-08T12:00:00Z"/><message xmlns="jabber:client"><body>Archive message</body></message></forwarded></result></message>""",

            "MUC" to
                """<message type="groupchat" from="room@example.org/user"><body>Group message</body><stanza-id xmlns="urn:xmpp:sid:0" id="123" by="room@example.org"/></message>""",

            "PRESENCE" to
                """<presence from="room@example.org/user"><x xmlns="http://jabber.org/protocol/muc#user"><item affiliation="member" role="participant"/></x></presence>"""
        )

        Log.i("XmlPerf", "Device=${Build.MODEL} SDK=${Build.VERSION.SDK_INT}")

        for ((name, stanza) in fixtures) {
            val data = (
                """<stream:stream xmlns="jabber:client" xmlns:stream="http://etherx.jabber.org/streams">""" +
                stanza.repeat(count) +
                "</stream:stream>"
            ).toByteArray(Charsets.UTF_8)

            repeat(warmup) { parse(data) }

            val times = List(samples) { parse(data) }.sorted()

            val median = times[samples / 2]
            val p95 = times[(samples * 95 + 99) / 100 - 1]
            val rate = count * 1_000_000_000.0 / median

            Log.i(
                "XmlPerf",
                "$name count=$count bytes=${data.size} " +
                "median_ms=${median / 1_000_000.0} " +
                "p95_ms=${p95 / 1_000_000.0} " +
                "stanzas_sec=$rate"
            )
        }
    }
}
