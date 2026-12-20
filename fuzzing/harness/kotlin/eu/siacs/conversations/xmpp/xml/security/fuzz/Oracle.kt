package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.StrictXmlTokenReader
import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition
import eu.siacs.conversations.xmpp.xml.security.XmppXmlLimits
import eu.siacs.conversations.xmpp.xml.security.isLegalXmlText
import java.io.StringReader

/*
 * Oracle for the inbound XML layer.
 *
 * Outcome classes (see [ParseOutcome]):
 *   Accepted            the document was read to its end.
 *   Rejected(cond)      a typed protocol error: restricted-xml, not-well-formed,
 *                       unsupported-encoding or resource-constraint.
 *   InvariantViolation  thrown by this file when a security property fails.
 *   anything else       an unexpected exception from the code under test; never caught here.
 *
 * Invariants checked by [checkInput] for every document, all independent of how the input is
 * cut into reads:
 *
 *  I1 determinism       the same document and plan give the same outcome.
 *  I2 fail closed       after a rejection every further read rethrows it (see [drive]).
 *  I3 delivered tokens  tokens form a nested document within the counting limits, recounted
 *                       from the tokens alone, and contain only XML 1.0 characters.
 *  I4 encoding          bytes that are not UTF-8 are never accepted; valid UTF-8 is rejected as
 *                       unsupported-encoding only when the document opens with an XML
 *                       declaration that names an encoding (which then must be UTF-8).
 *  I5 equivalence       if one fragmentation accepts, every fragmentation accepts with
 *                       identical tokens; if one rejects, delivered tokens of all runs are
 *                       prefixes of one another and none accepts. Conditions may differ,
 *                       because read-ahead decides which defect is met first.
 *  I5b parser read-ahead  the same comparison between parser configurations that read the input in
 *                       different steps (Checker.checkAgainst).
 *  I6 reset             a reader reused after any outcome parses a fixed document exactly as
 *                       a fresh reader does.
 *  I7 canonical form    (exact profiles) accepted tokens re-serialized and parsed again give
 *                       the same tokens: Unicode, entities and namespaces are consistent.
 *  I8 stanza isolation  (exact profiles) every delivered stanza parses alone with identical
 *                       tokens, and reordering stanzas changes nothing about any of them.
 *
 * Byte ceilings (token, frame, stream-level token) are charged per parser read, so close to
 * the ceiling their outcome may move by one read-ahead chunk. Profiles that cannot reach them
 * are [Profile.exact]; for the others, accept versus resource-constraint disagreement is the
 * only difference tolerated in I5.
 */

private val GOOD_DOCUMENT =
    "<s xmlns='urn:a'><m a='1'>h&amp;Ж😀</m><n/></s>"

/** Counters recounted from tokens; every delivered stanza must be within these. */
private fun checkShape(label: String, events: List<XmlEvent>, limits: XmppXmlLimits) {
    var depth = 0
    val names = ArrayList<String>()

    var elements = 0
    var attributes = 0
    var tokens = 0
    var logical = 0L

    fun fail(message: String): Nothing =
        throw InvariantViolation("$label: $message")

    fun charLength(name: String) = if (name.contains(':')) name.length - 1 else name.length

    for (event in events) {
        if (depth <= 2 && event.kind == EventKind.START && depth + 1 <= 2) {
            // A stream or stanza starts: its budget starts from zero.
            elements = 0
            attributes = 0
            tokens = 0
            logical = 0
        }

        tokens++

        when (event.kind) {
            EventKind.START -> {
                depth++
                names.add(event.name)
                elements++
                if (depth - 1 > limits.maxDepth) fail("depth $depth exceeds ${limits.maxDepth}")

                val own = event.attributes.keys.count { it != "xmlns" }
                if (own > limits.maxAttributesPerElement) {
                    fail("$own attributes on one element exceed ${limits.maxAttributesPerElement}")
                }
                attributes += own

                logical += event.name.length
                for ((key, value) in event.attributes) {
                    if (key == "xmlns") continue
                    logical += charLength(key) + value.length
                }
            }

            EventKind.END -> {
                if (names.isEmpty()) fail("end tag without start")
                val open = names.removeAt(names.size - 1)
                if (open != event.name) fail("end </${event.name}> closes <$open>")
                // Counted before the depth drops: a stanza end is still charged to its stanza.
                depth--
            }

            EventKind.TEXT -> {
                if (depth < 2) fail("text outside a stanza at depth $depth")
                logical += event.name.length
                if (!isLegalXmlText(event.name)) fail("illegal XML character in text")
            }
        }

        for ((key, value) in event.attributes) {
            if (!isLegalXmlText(key) || !isLegalXmlText(value)) {
                fail("illegal XML character in attribute $key")
            }
        }
        if (!isLegalXmlText(event.name)) fail("illegal XML character in name")

        if (elements > limits.maxElements) fail("$elements elements exceed ${limits.maxElements}")
        if (attributes > limits.maxAttributes) {
            fail("$attributes attributes exceed ${limits.maxAttributes}")
        }
        if (tokens > limits.maxTokens) fail("$tokens tokens exceed ${limits.maxTokens}")
        if (logical > limits.maxLogicalChars) {
            fail("$logical decoded chars exceed ${limits.maxLogicalChars}")
        }
    }
}

/** A document that begins with an XML declaration mentioning an encoding. */
private fun declaresEncoding(text: String): Boolean =
    Regex("<\\?xml[ \\t\\r\\n][^>]*encoding").containsMatchIn(text.take(300)) &&
        text.startsWith("<?xml")

private fun isPrefix(shorter: List<XmlEvent>, longer: List<XmlEvent>): Boolean =
    shorter.size <= longer.size && shorter.indices.all { shorter[it] == longer[it] }

private fun describeDifference(a: List<XmlEvent>, b: List<XmlEvent>): String {
    val common = a.indices.firstOrNull { it >= b.size || a[it] != b[it] } ?: a.size
    return "first difference at token $common: ${a.getOrNull(common)} vs ${b.getOrNull(common)}"
}

private fun relaxed(limits: XmppXmlLimits) = XmppXmlLimits(
    maxDepth = maxOf(limits.maxDepth, 64),
    maxElements = 1 shl 20,
    maxAttributesPerElement = 4096,
    maxAttributes = 1 shl 20,
    maxTokens = 1 shl 22,
    maxMarkupChars = 512 * 1024
)

internal class Checker(private val env: Env) {
    private val limits get() = env.profile.limits
    val production get() = env.production

    private fun label(feed: Feed) = "${env.parserName}/${env.profile.name}/${feed.description}"

    /** Parse, with the per-outcome invariants I2 (inside [drive]) and I3. */
    fun parseChecked(feed: Feed): ParseOutcome {
        val outcome = parse(env, feed)
        checkShape(label(feed), outcome.events, limits)
        return outcome
    }

    /** I6: reuse one reader after [feed]. */
    private fun checkReset(feed: Feed, expected: List<XmlEvent>) {
        val reader = env.createReader()
        drive(reader, feed.open(), production)
        checkReset(reader, label(feed), expected)
    }

    private fun checkReset(reader: StrictXmlTokenReader, previousInput: String, expected: List<XmlEvent>) {
        val again = drive(reader, StringReader(GOOD_DOCUMENT), production)
        if (again !is ParseOutcome.Accepted || again.events != expected) {
            throw InvariantViolation(
                "reset document parsed differently after $previousInput: " +
                    "$again vs expected ${expected.size} events"
            )
        }
    }

    private fun freshResetEvents(): List<XmlEvent> {
        val feed = CharFeed(GOOD_DOCUMENT, ChunkPlan.WHOLE)
        val fresh = parse(env, feed)
        if (fresh !is ParseOutcome.Accepted) {
            throw InvariantViolation("${label(feed)}: fresh reader rejected the reset document: $fresh")
        }
        return fresh.events
    }

    /** Exact token and complete-stanza boundaries for a stream with one restricted construct. */
    fun checkMixedStream(
        xml: String,
        expectedTokens: List<XmlEvent>,
        expectedStanzas: List<List<XmlEvent>>,
        plans: List<ChunkPlan>
    ) {
        val data = xml.toByteArray(Charsets.UTF_8)
        val resetEvents = freshResetEvents()

        for (plan in (listOf(ChunkPlan.WHOLE) + plans).distinct()) {
            for (feed in listOf(ByteFeed(data, plan), CharFeed(xml, plan))) {
                val where = label(feed)
                val reader = env.createReader()
                // drive probes subsequent reads for the same fatal condition.
                val outcome = drive(reader, feed.open(), production)
                checkShape(where, outcome.events, limits)
                if (outcome !is ParseOutcome.Rejected ||
                    outcome.condition != XmlStreamErrorCondition.RESTRICTED_XML
                ) {
                    throw InvariantViolation("$where: expected restricted-xml, got $outcome")
                }
                if (outcome.events != expectedTokens) {
                    throw InvariantViolation("$where: " + describeDifference(expectedTokens, outcome.events))
                }
                if (deliveredStanzas(outcome.events).map { it.events } != expectedStanzas) {
                    throw InvariantViolation("$where: completed stanzas differ from the valid prefix")
                }
                checkReset(reader, where, resetEvents)
            }
        }
    }

    private fun compare(
        base: ParseOutcome,
        baseLabel: String,
        other: ParseOutcome,
        feed: Feed
    ) {
        val where = "${label(feed)} against $baseLabel"
        val tolerated = !env.profile.exact

        if (!isPrefix(base.events, other.events) && !isPrefix(other.events, base.events)) {
            throw InvariantViolation(
                "$where: delivered tokens diverge, " +
                    describeDifference(base.events, other.events)
            )
        }

        fun resource(o: ParseOutcome) =
            o is ParseOutcome.Rejected && o.condition == XmlStreamErrorCondition.RESOURCE_CONSTRAINT

        when {
            base is ParseOutcome.Accepted && other is ParseOutcome.Accepted ->
                if (base.events != other.events) {
                    throw InvariantViolation(
                        "$where: accepted with different tokens, " +
                            describeDifference(base.events, other.events)
                    )
                }

            base is ParseOutcome.Accepted && other is ParseOutcome.Rejected ->
                if (!(tolerated && resource(other))) {
                    throw InvariantViolation(
                        "$where: accepted by one fragmentation but $other by another"
                    )
                }

            base is ParseOutcome.Rejected && other is ParseOutcome.Accepted ->
                if (!(tolerated && resource(base))) {
                    throw InvariantViolation(
                        "$where: $base by one fragmentation but accepted by another"
                    )
                }

            else -> Unit
        }
    }

    /**
     * I5 across two parser configurations (for example different internal read buffers): the
     * parser's own read-ahead is one more fragmentation the harness does not control.
     */
    fun checkAgainst(data: ByteArray, other: Env) {
        val feed = ByteFeed(data, ChunkPlan.WHOLE)
        val base = parseChecked(feed)
        val variant = Checker(other).parseChecked(feed)
        compare(base, "${label(feed)} (reference)", variant, feed)
    }

    /** I7 and I8 on an accepted document. */
    private fun checkCanonical(label: String, accepted: ParseOutcome.Accepted) {
        val loose = relaxed(limits)
        val looseEnv = env.withProfile(Profile("relaxed", loose, true))

        fun reparse(what: String, xml: String, expected: List<XmlEvent>) {
            val result = parse(looseEnv, CharFeed(xml, ChunkPlan.WHOLE))
            if (result !is ParseOutcome.Accepted || result.events != expected) {
                throw InvariantViolation(
                    "$label: $what did not reproduce the tokens ($result); " +
                        (if (result is ParseOutcome.Accepted) {
                            describeDifference(expected, result.events)
                        } else {
                            "xml=" + xml.take(200)
                        })
                )
            }
        }

        if (isBalanced(accepted.events)) {
            reparse("canonical form", serialize(accepted.events), accepted.events)
        }

        val document = splitDocument(accepted.events) ?: return

        for ((index, stanza) in document.stanzas.withIndex()) {
            reparse(
                "stanza $index parsed alone",
                serializeDocument(document.rootStart, listOf(stanza), document.rootEnd),
                listOf(document.rootStart) + stanza.events + document.rootEnd
            )
        }

        if (document.stanzas.size > 1) {
            val reversed = document.stanzas.reversed()
            reparse(
                "stanzas in reverse order",
                serializeDocument(document.rootStart, reversed, document.rootEnd),
                listOf(document.rootStart) + reversed.flatMap { it.events } + document.rootEnd
            )
        }
    }

    /**
     * Runs every invariant for [data] under each of [plans], at byte and (if valid UTF-8) char level.
     * An [expected] token list requires acceptance. Returns the checked reference outcome.
     * Throws [InvariantViolation] on the first failure.
     */
    fun checkInput(
        data: ByteArray,
        plans: List<ChunkPlan> = ChunkPlan.STANDARD,
        expected: List<XmlEvent>? = null
    ): ParseOutcome {
        val decoded = strictDecode(data)

        val baseFeed = ByteFeed(data, ChunkPlan.WHOLE)
        val base = parseChecked(baseFeed)
        val baseLabel = label(baseFeed)

        if (expected != null) {
            if (base !is ParseOutcome.Accepted) {
                throw InvariantViolation("$baseLabel: expected acceptance, got $base")
            }
            if (base.events != expected) {
                throw InvariantViolation(
                    "$baseLabel: " + describeDifference(expected, base.events)
                )
            }
        }

        // I1
        val repeat = parse(env, baseFeed)
        if (repeat.toString() != base.toString() || repeat.events != base.events) {
            throw InvariantViolation("$baseLabel: not deterministic: $base then $repeat")
        }

        // I4
        if (decoded == null && base is ParseOutcome.Accepted) {
            throw InvariantViolation("$baseLabel: bytes that are not UTF-8 were accepted")
        }

        val feeds = ArrayList<Feed>()
        plans.forEach { feeds.add(ByteFeed(data, it)) }
        if (decoded != null) plans.forEach { feeds.add(CharFeed(decoded, it)) }

        for (feed in feeds) {
            val outcome = parseChecked(feed)

            if (decoded != null &&
                outcome is ParseOutcome.Rejected &&
                outcome.condition == XmlStreamErrorCondition.UNSUPPORTED_ENCODING &&
                !declaresEncoding(decoded)
            ) {
                throw InvariantViolation(
                    "${label(feed)}: valid UTF-8 rejected as unsupported-encoding"
                )
            }

            compare(base, baseLabel, outcome, feed)
        }

        // I6, against a fresh reader's parse of the fixed document
        val resetEvents = freshResetEvents()
        checkReset(baseFeed, resetEvents)
        checkReset(ByteFeed(data, ChunkPlan.fixed(1)), resetEvents)

        // I7, I8
        if (base is ParseOutcome.Accepted && env.profile.exact) {
            checkCanonical(baseLabel, base)
        }

        // I8 for stanzas delivered before a rejection: each must be valid on its own.
        if (base is ParseOutcome.Rejected && env.profile.exact) {
            val document = splitDocument(base.events)
            if (document != null) {
                for ((index, stanza) in document.stanzas.withIndex()) {
                    val xml = serializeDocument(document.rootStart, listOf(stanza), document.rootEnd)
                    val solo = parse(
                        env.withProfile(Profile("relaxed", relaxed(limits), true)),
                        CharFeed(xml, ChunkPlan.WHOLE)
                    )
                    if (solo !is ParseOutcome.Accepted) {
                        throw InvariantViolation(
                            "$baseLabel: stanza $index reached the application but is invalid alone: $solo"
                        )
                    }
                }
            }
        }
        return base
    }
}
