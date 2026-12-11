package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xml.Tag
import eu.siacs.conversations.xmpp.InboundStanzaRoute

private const val SENDER = "alice@example.invalid/laptop"
private const val RECIPIENT = "bob@example.invalid/phone"
private const val CLIENT = "jabber:client"
private const val SM = "urn:xmpp:sm:3"
private const val HINTS = "urn:xmpp:hints"
private const val FORWARD = "urn:xmpp:forward:0"
private const val CARBONS = "urn:xmpp:carbons:2"
private const val VERSION = "jabber:iq:version"
private const val LEGACY_TIME = "jabber:iq:time"
private const val PING = "urn:xmpp:ping"
private const val MUC_USER = "http://jabber.org/protocol/muc#user"
private const val DELAY = "urn:xmpp:delay"
private const val STANZA_IDS = "urn:xmpp:sid:0"
private const val STANZA_ERRORS = "urn:ietf:params:xml:ns:xmpp-stanzas"
private const val LEGACY_OMEMO = "eu.siacs.conversations.axolotl"
private const val ROOM = "test-room@conference.example.invalid"

/** Each draw selects a bounded production or value. Input bytes never become XML markup. */
internal object StanzaGrammar {
    private const val MAX_APPLICATION_STANZAS = 6
    private const val MAX_MIXED_STANZAS_PER_SIDE = 4

    internal class Stream(
        private val wire: String,
        private val stanzas: List<List<XmlEvent>>,
        private val routes: List<InboundStanzaRoute>,
        private val declaration: Boolean
    ) {
        fun check(checker: Checker, plans: List<ChunkPlan> = ChunkPlan.STANDARD) {
            val parsed = checkXmppStream(
                checker, wire, *stanzas.toTypedArray(), declaration = declaration, plans = plans
            )
            for ((index, stanza) in parsed.withIndex()) {
                val start = stanza.events.first()
                val tag = Tag.start(start.name)
                start.attributes.forEach { (name, value) -> tag.setAttribute(name, value) }
                val actual = checker.production.call { InboundStanzaRoute.route(tag) }
                if (actual != routes[index]) {
                    throw InvariantViolation("stanza $index routed to $actual, expected ${routes[index]}")
                }
            }
        }
    }

    fun generate(pick: (Int) -> Int): Stream {
        val rules = List(1 + pick(MAX_APPLICATION_STANZAS)) { Rule.entries[pick(Rule.entries.size)] }
        return stream(rules, managed = pick(2) != 0, pick = pick)
    }

    fun compatibilityCases(checker: Checker): List<StructuredCase> = Rule.entries.flatMap { rule ->
        (0..1).map { variant ->
            StructuredCase("valid-xmpp/${rule.name.lowercase()}-$variant") {
                stream(listOf(rule), managed = true) { variant }.check(checker)
            }
        }
    }

    fun checkMixed(checker: Checker, plans: List<ChunkPlan>, pick: (Int) -> Int) {
        val prefixSize = pick(MAX_MIXED_STANZAS_PER_SIDE + 1)
        val suffixSize = 1 + pick(MAX_MIXED_STANZAS_PER_SIDE)
        val prefix = List(prefixSize) { Rule.entries[pick(Rule.entries.size)] }
        val suffix = List(suffixSize) { Rule.entries[pick(Rule.entries.size)] }
        val forbidden = Forbidden.entries[pick(Forbidden.entries.size)]
        val injection = Injection.entries[pick(Injection.entries.size)]
        checkMixedStream(checker, prefix, suffix, forbidden, injection, plans, pick)
    }

    fun mixedStreamCases(checker: Checker): List<StructuredCase> = Forbidden.entries.flatMap { forbidden ->
        Injection.entries.map { injection ->
            StructuredCase("mixed-xmpp/${forbidden.name.lowercase()}/${injection.name.lowercase()}") {
                val prefix = listOf(Rule.MESSAGE, Rule.MUC_PRESENCE, Rule.PING, Rule.CARBON)
                val suffix = if (injection == Injection.AFTER_BODY) {
                    listOf(Rule.PING)
                } else {
                    listOf(Rule.PING, Rule.MESSAGE, Rule.PRESENCE, Rule.OMEMO)
                }
                // Keep one framing per construct. Comments use single quotes and omit both
                // separators and the declaration. PIs use double quotes, CRLF + tab and a declaration.
                // The generative target draws these choices independently of the construct.
                checkMixedStream(checker, prefix, suffix, forbidden, injection, ChunkPlan.STANDARD) { bound ->
                    if (forbidden == Forbidden.COMMENT) 0 else minOf(5, bound - 1)
                }
            }
        }
    }

    private enum class Forbidden(val wire: String) {
        COMMENT("<!-- fixture -->"),
        PROCESSING_INSTRUCTION("<?fixture data?>")
    }

    private enum class Injection(val beforeMarkup: String) {
        BEFORE_BODY("<body>"),
        AFTER_BODY_TEXT("</body>"),
        AFTER_BODY("</message>")
    }

    private fun checkMixedStream(
        checker: Checker,
        prefixRules: List<Rule>,
        suffixRules: List<Rule>,
        forbidden: Forbidden,
        injection: Injection,
        plans: List<ChunkPlan>,
        pick: (Int) -> Int
    ) {
        val quote = if (pick(2) == 0) '\'' else '"'
        val separator = listOf("", "\n", "\r\n\t")[pick(3)]
        val declaration = pick(2) != 0
        val prefix = prefixRules.mapIndexed { index, rule -> stanza(rule, "before-$index", pick) }
        val suffix = suffixRules.mapIndexed { index, rule -> stanza(rule, "after-$index", pick) }
        // Force text on both sides of an entity and include a supplementary character.
        val mixedBody = Node("body", text = "Before & 😀 ${bodyText(pick)}")
        val invalid = message("blocked", SENDER, RECIPIENT, listOf(mixedBody))
        val invalidWire = invalid.wire(CLIENT, quote).replaceFirst(
            injection.beforeMarkup, forbidden.wire + injection.beforeMarkup
        )
        val stanzas = prefix.map { it.wire(CLIENT, quote) } + invalidWire +
            suffix.map { it.wire(CLIENT, quote) }
        val xml = xmppStreamWire(
            stanzas.joinToString(separator, prefix = separator, postfix = separator),
            declaration, quote
        )

        val invalidTokens = invalid.events()
        val partial = when (injection) {
            Injection.BEFORE_BODY -> invalidTokens.take(1) // <message>
            // readText calls nextChecked before publishing any buffered text. The forbidden
            // token throws before </body>, so no part of the body text reaches the caller.
            Injection.AFTER_BODY_TEXT -> invalidTokens.take(2) // <message><body>
            // </body> ends the text run. The reader returns one coalesced TEXT, then </body>.
            Injection.AFTER_BODY -> invalidTokens.dropLast(1) // Everything before </message>
        }
        val complete = prefix.map { it.events() }
        val expected = listOf(XMPP_STREAM_START) + complete.flatten() + partial
        checker.checkMixedStream(xml, expected, complete, plans)
    }

    private enum class Rule(val route: InboundStanzaRoute) {
        MESSAGE(InboundStanzaRoute.MESSAGE),
        CARBON(InboundStanzaRoute.MESSAGE),
        MUC_MESSAGE(InboundStanzaRoute.MESSAGE),
        MUC_PRESENCE(InboundStanzaRoute.PRESENCE),
        PRESENCE(InboundStanzaRoute.PRESENCE),
        SUBSCRIPTION(InboundStanzaRoute.PRESENCE),
        PING(InboundStanzaRoute.IQ),
        VERSION(InboundStanzaRoute.IQ),
        LEGACY_TIME(InboundStanzaRoute.IQ),
        IQ_ERROR(InboundStanzaRoute.IQ),
        OMEMO(InboundStanzaRoute.MESSAGE),
        FORWARDED_IQ(InboundStanzaRoute.MESSAGE)
    }

    private fun stream(rules: List<Rule>, managed: Boolean, pick: (Int) -> Int): Stream {
        val resumable = managed && pick(2) != 0
        val elements = buildList {
            if (managed) {
                val attributes = if (resumable) mapOf("resume" to "true", "id" to "session-1") else emptyMap()
                add(Node("enabled", SM, attributes = attributes))
            }
            rules.forEachIndexed { index, rule -> add(stanza(rule, "stanza-$index", pick)) }
            if (managed) {
                add(Node("r", SM))
                add(Node("a", SM, attributes = mapOf("h" to pick(16).toString())))
            }
        }
        val routes = buildList {
            if (managed) add(InboundStanzaRoute.SM_ENABLED)
            addAll(rules.map { it.route })
            if (managed) {
                add(InboundStanzaRoute.SM_REQUEST)
                add(InboundStanzaRoute.SM_ACK)
            }
        }
        val quote = if (pick(2) == 0) '\'' else '"'
        val separator = listOf("", "\n", "\r\n\t")[pick(3)]
        val wire = elements.joinToString(separator) { it.wire(CLIENT, quote) }
        return Stream(wire, elements.map { it.events() }, routes, declaration = pick(2) != 0)
    }

    private fun stanza(rule: Rule, id: String, pick: (Int) -> Int): Node = when (rule) {
        Rule.MESSAGE -> {
            val hints = listOf("no-store", "no-permanent-store", "store")
            val children = buildList {
                add(body(pick))
                add(Node("origin-id", STANZA_IDS, attributes = mapOf("id" to "origin-$id")))
                add(Node(hints[pick(hints.size)], HINTS))
                if (pick(2) != 0) add(Node("no-copy", HINTS))
            }
            message(id, SENDER, RECIPIENT, children)
        }
        Rule.CARBON -> {
            val sent = pick(2) != 0
            val desktop = "bob@example.invalid/desktop"
            val original = if (sent) {
                message("$id-copy", desktop, SENDER, listOf(body(pick)))
            } else {
                message("$id-copy", SENDER, desktop, listOf(body(pick)))
            }
            val forwarded = Node("forwarded", FORWARD, children = listOf(original))
            val carbon = Node(if (sent) "sent" else "received", CARBONS, children = listOf(forwarded))
            message(id, "bob@example.invalid", RECIPIENT, listOf(carbon))
        }
        Rule.MUC_MESSAGE -> Node(
            "message",
            attributes = mapOf("from" to "$ROOM/tester", "to" to RECIPIENT, "type" to "groupchat", "id" to id),
            children = listOf(
                body(pick),
                delay(from = ROOM),
                Node("stanza-id", STANZA_IDS, attributes = mapOf("by" to ROOM, "id" to "room-$id"))
            )
        )
        Rule.MUC_PRESENCE -> {
            val item = Node("item", MUC_USER, attributes = mapOf("affiliation" to "member", "role" to "participant"))
            Node(
                "presence",
                attributes = mapOf("from" to "$ROOM/tester", "to" to RECIPIENT, "id" to id),
                children = listOf(Node("x", MUC_USER, children = listOf(item)))
            )
        }
        Rule.PRESENCE -> Node(
            "presence",
            attributes = mapOf("from" to SENDER, "id" to id),
            children = listOf(Node("status", text = bodyText(pick)))
        )
        Rule.SUBSCRIPTION -> Node(
            "presence",
            attributes = mapOf(
                "from" to "alice@example.invalid",
                "to" to "bob@example.invalid",
                "id" to id,
                "type" to if (pick(2) == 0) "subscribe" else "unsubscribe"
            )
        )
        Rule.PING -> iq(id, "get", Node("ping", PING))
        Rule.VERSION -> {
            val result = pick(2) != 0
            val children = if (result) {
                listOf(
                    Node("name", VERSION, text = "Fixture server"),
                    Node("version", VERSION, text = "1.${pick(10)}")
                )
            } else emptyList()
            iq(id, if (result) "result" else "get", Node("query", VERSION, children = children))
        }
        Rule.LEGACY_TIME -> {
            val result = pick(2) != 0
            val children = if (result) listOf(Node("utc", LEGACY_TIME, text = "20261211T15:00:00")) else emptyList()
            iq(id, if (result) "result" else "get", Node("query", LEGACY_TIME, children = children))
        }
        Rule.IQ_ERROR -> iq(
            id, "error", Node("query", VERSION),
            Node(
                "error",
                attributes = mapOf("type" to "cancel"),
                children = listOf(Node("item-not-found", STANZA_ERRORS))
            )
        )
        Rule.OMEMO -> {
            // Opaque fixture bytes cover XML shape and base64 text without exercising decryption.
            val key = Node("key", LEGACY_OMEMO, attributes = mapOf("rid" to "23"), text = "AQIDBA==")
            val iv = Node("iv", LEGACY_OMEMO, text = "AAECAwQFBgcICQoL")
            val header = Node("header", LEGACY_OMEMO, attributes = mapOf("sid" to "17"), children = listOf(key, iv))
            val payload = Node("payload", LEGACY_OMEMO, text = "BQYHCA==")
            val encrypted = Node("encrypted", LEGACY_OMEMO, children = listOf(header, payload))
            message(id, SENDER, RECIPIENT, listOf(encrypted, Node("store", HINTS)))
        }
        Rule.FORWARDED_IQ -> {
            val original = iq("$id-forwarded", "get", Node("ping", PING))
            val forwarded = Node("forwarded", FORWARD, children = listOf(delay(), original))
            message(id, SENDER, RECIPIENT, listOf(body(pick), forwarded))
        }
    }

    private fun delay(from: String? = null): Node {
        val stamp = mapOf("stamp" to "2026-12-11T15:00:00Z")
        val attributes = if (from == null) stamp else stamp + ("from" to from)
        return Node("delay", DELAY, attributes = attributes)
    }

    private fun message(id: String, from: String, to: String, children: List<Node>) = Node(
        "message",
        attributes = mapOf("from" to from, "to" to to, "type" to "chat", "id" to id),
        children = children
    )

    private fun iq(id: String, type: String, vararg children: Node) = Node(
        "iq",
        attributes = mapOf("from" to "example.invalid", "id" to id, "type" to type),
        children = children.toList()
    )

    private fun body(pick: (Int) -> Int) = Node("body", text = bodyText(pick))

    private fun bodyText(pick: (Int) -> Int): String = buildString {
        val segments = listOf("Hello ", "Ж ", "こんにちは ", "مرحبًا ", "e\u0301 ", "😀 ", "<&> \"' ", "\n ")
        repeat(1 + pick(12)) { append(segments[pick(segments.size)]) }
    }

    private class Node(
        private val name: String,
        private val namespace: String = CLIENT,
        private val attributes: Map<String, String> = emptyMap(),
        private val children: List<Node> = emptyList(),
        private val text: String? = null
    ) {
        fun events(): List<XmlEvent> = buildList {
            add(XmlEvent(EventKind.START, name, attributes + ("xmlns" to namespace)))
            text?.let { add(XmlEvent(EventKind.TEXT, it)) }
            children.forEach { addAll(it.events()) }
            add(XmlEvent(EventKind.END, name))
        }

        fun wire(parentNamespace: String, quote: Char): String = buildString {
            append('<').append(name)
            if (namespace != parentNamespace) append(" xmlns=").append(quote).append(namespace).append(quote)
            for ((key, value) in attributes) {
                append(' ').append(key).append('=').append(quote).append(escape(value)).append(quote)
            }
            if (children.isEmpty() && text == null) {
                append("/>")
            } else {
                append('>')
                text?.let { append(escape(it)) }
                children.forEach { append(it.wire(namespace, quote)) }
                append("</").append(name).append('>')
            }
        }
    }

    private fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
}
