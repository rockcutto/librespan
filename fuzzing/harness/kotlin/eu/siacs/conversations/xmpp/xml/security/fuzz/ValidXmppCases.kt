package eu.siacs.conversations.xmpp.xml.security.fuzz

private const val STREAM_NS = "http://etherx.jabber.org/streams"
private const val CLIENT_NS = "jabber:client"
private const val BIND_NS = "urn:ietf:params:xml:ns:xmpp-bind"
private const val XHTML_IM_NS = "http://jabber.org/protocol/xhtml-im"
private const val XHTML_NS = "http://www.w3.org/1999/xhtml"
private const val PING_NS = "urn:xmpp:ping"
private const val ROSTER_NS = "jabber:iq:roster"
private const val XML_DECLARATION = "<?xml version='1.0' encoding='UTF-8'?>"

private const val STREAM_HEADER = "<stream:stream xmlns='$CLIENT_NS' xmlns:stream='$STREAM_NS' " +
    "from='example.invalid' id='stream-1' version='1.0' xml:lang='en'>"

private fun start(name: String, namespace: String, vararg attributes: Pair<String, String>) =
    XmlEvent(EventKind.START, name, mapOf("xmlns" to namespace, *attributes))

private fun end(name: String) = XmlEvent(EventKind.END, name)

private fun text(value: String) = XmlEvent(EventKind.TEXT, value)

internal val XMPP_STREAM_START = start(
    "stream", STREAM_NS,
    "from" to "example.invalid", "id" to "stream-1", "version" to "1.0", "xml:lang" to "en"
)

internal fun xmppStreamWire(stanzas: String, declaration: Boolean, quote: Char = '\''): String {
    val prefix = if (declaration) XML_DECLARATION.replace('\'', quote) else ""
    return "$prefix${STREAM_HEADER.replace('\'', quote)}$stanzas</stream:stream>"
}

internal fun checkXmppStream(
    checker: Checker,
    stanzas: String,
    vararg expectedStanzas: List<XmlEvent>,
    declaration: Boolean = true,
    plans: List<ChunkPlan> = ChunkPlan.STANDARD
): List<Stanza> {
    val data = xmppStreamWire(stanzas, declaration).toByteArray(Charsets.UTF_8)
    val expected = listOf(XMPP_STREAM_START) + expectedStanzas.flatMap { it } + end("stream")
    val delivered = deliveredStanzas(checker.checkInput(data, plans, expected).events)
    if (delivered.map { it.events } != expectedStanzas.toList()) {
        throw InvariantViolation("stanza boundaries differ from the expected stream")
    }

    return delivered
}

internal fun validXmppCases(checker: Checker): List<StructuredCase> = listOf(
    StructuredCase("valid-xmpp/no-declaration") {
        checkXmppStream(
            checker, "<presence/>", listOf(start("presence", CLIENT_NS), end("presence")),
            declaration = false
        )
    },
    StructuredCase("valid-xmpp/stream-features") {
        checkXmppStream(
            checker,
            "<stream:features><bind xmlns='$BIND_NS'/></stream:features>",
            listOf(start("features", STREAM_NS), start("bind", BIND_NS), end("bind"), end("features"))
        )
    },
    StructuredCase("valid-xmpp/stanza-sequence") {
        val message = "<message from='alice@example.invalid' type='chat' id='msg-1'>" +
            "<body>Open &lt;tag&gt; &amp; continue 😀.</body>" +
            "<body xml:lang='ja'>こんにちは</body><body xml:lang='ar'>مرحبًا</body>" +
            "<h:html xmlns:h='$XHTML_IM_NS'><body xmlns='$XHTML_NS'>" +
            "<p>Open <em>&lt;tag&gt;</em> &#38; continue<br/>😀.</p></body></h:html></message>"
        val presence = "<presence from='bob@example.invalid'><show>away</show>" +
            "<status xml:lang='es'>Volveré pronto</status></presence>"
        val iq = "<iq id='ping-1' type='get' from='example.invalid'><ping xmlns='$PING_NS'/></iq>"
        checkXmppStream(
            checker,
            "$message\n$presence\t$iq",
            listOf(
                start("message", CLIENT_NS, "from" to "alice@example.invalid", "type" to "chat", "id" to "msg-1"),
                start("body", CLIENT_NS), text("Open <tag> & continue 😀."), end("body"),
                start("body", CLIENT_NS, "xml:lang" to "ja"), text("こんにちは"), end("body"),
                start("body", CLIENT_NS, "xml:lang" to "ar"), text("مرحبًا"), end("body"),
                start("html", XHTML_IM_NS),
                start("body", XHTML_NS),
                start("p", XHTML_NS), text("Open "),
                start("em", XHTML_NS), text("<tag>"), end("em"),
                text(" & continue"), start("br", XHTML_NS), end("br"), text("😀."),
                end("p"), end("body"), end("html"), end("message")
            ),
            listOf(
                start("presence", CLIENT_NS, "from" to "bob@example.invalid"),
                start("show", CLIENT_NS), text("away"), end("show"),
                start("status", CLIENT_NS, "xml:lang" to "es"), text("Volveré pronto"), end("status"),
                end("presence")
            ),
            listOf(
                start("iq", CLIENT_NS, "id" to "ping-1", "type" to "get", "from" to "example.invalid"),
                start("ping", PING_NS), end("ping"), end("iq")
            )
        )
    },
    StructuredCase("valid-xmpp/roster-result") {
        // A realistic result that spans multiple parser buffers while staying within the limits.
        val contacts = 1..256
        val roster = buildString {
            append("<iq id='roster-1' type='result'><query xmlns='$ROSTER_NS'>")
            for (index in contacts) {
                append("<item jid='contact$index@example.invalid' subscription='both' ")
                append("name='L&apos;équipe &amp; QA $index'><group>Tests</group></item>")
            }
            append("</query></iq>")
        }
        val expected = buildList {
            add(start("iq", CLIENT_NS, "id" to "roster-1", "type" to "result"))
            add(start("query", ROSTER_NS))
            for (index in contacts) {
                add(
                    start(
                        "item", ROSTER_NS, "jid" to "contact$index@example.invalid",
                        "subscription" to "both", "name" to "L'équipe & QA $index"
                    )
                )
                add(start("group", ROSTER_NS))
                add(text("Tests"))
                add(end("group"))
                add(end("item"))
            }
            add(end("query"))
            add(end("iq"))
        }
        checkXmppStream(checker, roster, expected)
    }
)
