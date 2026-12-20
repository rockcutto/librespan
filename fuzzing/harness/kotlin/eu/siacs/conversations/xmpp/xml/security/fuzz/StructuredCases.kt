package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition
import java.io.StringReader

/*
 * Deterministic scenarios with a known right answer. They complement the oracle, which only
 * relates fragmentations to each other: here the expected outcome is fixed in advance, so a
 * defect that affects every fragmentation equally is also caught.
 */

internal class StructuredCase(val name: String, val run: () -> Unit)

private const val ROOT_START = "<s xmlns='urn:t'>"
private const val ROOT_END = "</s>"

private fun fail(message: String): Nothing = throw InvariantViolation(message)

private fun utf8(text: String) = text.toByteArray(Charsets.UTF_8)

private enum class Expect { ACCEPT, RESOURCE, NOT_WELL_FORMED, RESTRICTED, ENCODING, ANY_REJECTION }

private fun matches(expect: Expect, outcome: ParseOutcome): Boolean = when (expect) {
    Expect.ACCEPT -> outcome is ParseOutcome.Accepted
    Expect.RESOURCE -> outcome.isRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT)
    Expect.NOT_WELL_FORMED -> outcome.isRejected(XmlStreamErrorCondition.NOT_WELL_FORMED)
    Expect.RESTRICTED -> outcome.isRejected(XmlStreamErrorCondition.RESTRICTED_XML)
    Expect.ENCODING -> outcome.isRejected(XmlStreamErrorCondition.UNSUPPORTED_ENCODING)
    Expect.ANY_REJECTION -> outcome is ParseOutcome.Rejected
}

private fun ParseOutcome.isRejected(condition: XmlStreamErrorCondition) =
    this is ParseOutcome.Rejected && this.condition == condition

private class Scenario(val checker: Checker, val env: Env) {
    /** Every fragmentation, byte and char level, must give exactly [expect]. */
    fun expectEverywhere(label: String, xml: String, expect: Expect, charLevel: Boolean = true) =
        expectEverywhere(label, utf8(xml), expect, if (charLevel) xml else null)

    fun expectEverywhere(label: String, data: ByteArray, expect: Expect, text: String?) {
        val feeds = ArrayList<Feed>()
        (listOf(ChunkPlan.WHOLE) + ChunkPlan.STANDARD).forEach { feeds.add(ByteFeed(data, it)) }
        if (text != null) {
            (listOf(ChunkPlan.WHOLE) + ChunkPlan.STANDARD).forEach { feeds.add(CharFeed(text, it)) }
        }

        for (feed in feeds) {
            val outcome = checker.parseChecked(feed)
            if (!matches(expect, outcome)) {
                fail(
                    "${env.parserName}/${env.profile.name}/$label/${feed.description}: " +
                        "expected $expect but got $outcome"
                )
            }
        }
        checker.checkInput(data)
    }

    fun events(xml: String): List<XmlEvent> {
        val outcome = checker.parseChecked(ByteFeed(utf8(xml), ChunkPlan.WHOLE))
        if (outcome !is ParseOutcome.Accepted) fail("expected acceptance of ${xml.take(80)}: $outcome")
        return outcome.events
    }
}

private fun nested(levels: Int) = ROOT_START + "<a>".repeat(levels - 1) + "</a>".repeat(levels - 1) + ROOT_END

internal fun structuredCases(checker: Checker, profile: Profile, env: Env): List<StructuredCase> {
    val s = Scenario(checker, env)
    val l = profile.limits
    val cases = ArrayList<StructuredCase>()

    fun case(name: String, run: () -> Unit) = cases.add(StructuredCase(name, run))

    // --- Unicode and namespaces ---------------------------------------------------------

    case("unicode-integrity") {
        // Cyrillic, a supplementary character, NEL, LINE SEPARATOR, a combining mark, the
        // last BMP characters before the surrogate and private-use ranges, and U+FFFD.
        val text = "\u0416 \uD83D\uDE00 \uD83C\uDFF4 e\u0301 \u0085 \u2028 \uFEFF " +
            "\uD7FF \uE000 \uFFFD"
        val xml = "$ROOT_START<m k='$text'>$text&#xFFFD;&#xE000;</m>$ROOT_END"
        val events = s.events(xml)

        val start = events[1]
        if (start.attributes["k"] != text) fail("attribute lost characters: ${start.attributes["k"]}")
        val body = events[2]
        // Numeric references stay in the BMP: kxml2 2.3.0 truncates references above U+FFFF
        // to a single char, which the Android platform parser does not (see the Android test).
        if (body.name != text + "\uFFFD" + "\uE000") {
            fail("text lost characters")
        }
        s.expectEverywhere("unicode", xml, Expect.ACCEPT)
    }

    case("namespace-consistency") {
        val xml = "<s xmlns='urn:a' xmlns:p='urn:p' xmlns:q='urn:q'>" +
            "<m p:k='1' q:k='2' xml:lang='en'>" +
            "<n xmlns='urn:b'><o/><p xmlns=''><q xmlns='urn:c'/></p></n>" +
            "<r xmlns:p='urn:p2' p:k='3'/></m></s>"
        val events = s.events(xml)
        val namespaces = events.filter { it.kind == EventKind.START }
            .associate { it.name to it.attributes["xmlns"] }

        val expected = mapOf(
            "s" to "urn:a", "m" to "urn:a", "n" to "urn:b", "o" to "urn:b",
            "p" to "", "q" to "urn:c", "r" to "urn:a"
        )
        for ((name, ns) in expected) {
            if (namespaces[name] != ns) fail("element $name has namespace ${namespaces[name]}, want $ns")
        }
        s.expectEverywhere("namespaces", xml, Expect.ACCEPT)
    }

    // Namespace declaration validation also needs a check on the element's resolved name.
    val reservedElementCases = listOf(
        "root" to "<xmlns:blocked><tail/></xmlns:blocked>",
        "root-with-default" to "<xmlns:blocked xmlns='u'><tail/></xmlns:blocked>",
        "stanza" to "<s><xmlns:blocked/><tail/></s>",
        "nested" to "<s><m><xmlns:blocked/><tail/></m></s>",
        "after-valid-stanza" to "<s><m/><xmlns:blocked/><tail/></s>"
    )
    for ((name, xml) in reservedElementCases) {
        case("xmlns-element-rejected/$name") {
            val data = utf8(xml)
            for (plan in listOf(ChunkPlan.WHOLE) + ChunkPlan.STANDARD) {
                for (feed in listOf(ByteFeed(data, plan), CharFeed(xml, plan))) {
                    val outcome = checker.parseChecked(feed)
                    if (!matches(Expect.NOT_WELL_FORMED, outcome)) {
                        fail("${env.parserName}/$name/${feed.description}: expected not-well-formed, got $outcome")
                    }
                    if (outcome.events.any {
                            it.kind == EventKind.START && (it.name == "blocked" || it.name == "tail")
                        }) {
                        fail("${env.parserName}/$name/${feed.description}: published the invalid element or its tail")
                    }
                    if (name == "after-valid-stanza" && deliveredStanzas(outcome.events).size != 1) {
                        fail("${env.parserName}/${feed.description}: lost the preceding valid stanza")
                    }
                }
            }
            // Includes the fatal-error latch and fragmentation checks; no invariant is skipped.
            checker.checkInput(data)
        }
    }

    case("xml-like-prefixes-remain-valid") {
        // Only the exact reserved prefix is forbidden on elements, not every prefix starting xml.
        s.expectEverywhere(
            "xml-like-prefixes",
            "<s xmlns:xmlish='u' xmlns:XML='v'><xmlish:m XML:k='v'/></s>",
            Expect.ACCEPT
        )
        s.expectEverywhere(
            "mixed-case-prefix",
            "<s xmlns:Xmlns='u'><Xmlns:m/></s>",
            Expect.ACCEPT
        )
    }

    // The reserved XML namespace must keep its xml: prefix when tokens are serialized.
    // These shared cases run against both standalone kxml2 and the Android platform parser.
    val xmlNamespaceCases = listOf(
        "root" to "<xml:r><m/><xml:m/><m/></xml:r>",
        "inherited-default" to
            "<r xmlns='urn:a'><xml:m><a/><b xmlns=''/><c/></xml:m><d/></r>",
        "default-on-xml-root" to
            "<xml:r xmlns='urn:a'><m/><n xmlns=''/><o/></xml:r>",
        "nested-same-local-name" to
            "<r xmlns='urn:a'><xml:m><m><xml:m/></m></xml:m><m/></r>",
        "attributes" to
            "<r xmlns:p='urn:p'><xml:m xml:lang='en' xml:space='preserve' p:k='v'/></r>",
        "empty-default-scope" to
            "<r xmlns='urn:a'><xml:m><a xmlns=''><xml:b><c/></xml:b></a><d/></xml:m><e/></r>"
    )
    for ((name, xml) in xmlNamespaceCases) {
        case("xml-namespace-roundtrip/$name") {
            s.expectEverywhere("xml-namespace/$name", xml, Expect.ACCEPT)
        }
    }

    // --- Encoding --------------------------------------------------------------------------

    case("malformed-utf8-at-every-offset") {
        val prefix = utf8("$ROOT_START<m>")
        val suffix = utf8("</m>$ROOT_END")
        val bad = listOf(
            intArrayOf(0xC0, 0x80), intArrayOf(0xC1, 0xBF), intArrayOf(0xED, 0xA0, 0x80),
            intArrayOf(0xF8, 0x88, 0x80, 0x80, 0x80), intArrayOf(0xFF), intArrayOf(0x80),
            intArrayOf(0xE2, 0x82), intArrayOf(0xF4, 0x90, 0x80, 0x80),
            intArrayOf(0xF0, 0x80, 0x80, 0x80)
        )
        for (sequence in bad) {
            val data = prefix + ByteArray(sequence.size) { sequence[it].toByte() } + suffix
            s.expectEverywhere(
                "utf8-${sequence.joinToString("-") { "%02X".format(it) }}",
                data, Expect.ENCODING, null
            )
        }
    }

    case("multibyte-text-split-at-every-byte") {
        val data = utf8("$ROOT_START<m>Ж😀€</m>$ROOT_END")
        val plans = (1 until data.size).map { ChunkPlan.pattern(it, Int.MAX_VALUE) }
        checker.checkInput(data, plans)
    }

    // --- Constructs that straddle read boundaries ---------------------------------------

    val straddling = listOf(
        "cdata" to "$ROOT_START<m><![CDATA[a'\"<b x='>]]> tail</m>$ROOT_END",
        "quoted-gt" to "$ROOT_START<m a='x>y' b=\"p>q\"/>$ROOT_END",
        "entities" to "$ROOT_START<m>&amp;&lt;&#65;&#x42;&quot;</m>$ROOT_END",
        "comment" to "$ROOT_START<m><!-- c --></m>$ROOT_END",
        "pi" to "$ROOT_START<m><?p q?></m>$ROOT_END",
        "illegal-char" to "$ROOT_START<m>a\u0001b</m>$ROOT_END",
        "illegal-ref" to "$ROOT_START<m a='&#1;'/>$ROOT_END",
        "ns-ref" to "<s xmlns='a&#1;b'/>",
        "surrogates" to "$ROOT_START<m>😀😀</m>$ROOT_END",
        "xml-declaration" to "<?xml version='1.0'?>$ROOT_START<m/>$ROOT_END",
        "whitespace" to "$ROOT_START \n <m/> \t $ROOT_END",
        "duplicate-attribute" to "$ROOT_START<m a='1' a='2'/>$ROOT_END"
    )

    for ((name, xml) in straddling) {
        case("every-split-point/$name") {
            val data = utf8(xml)
            val plans = (1 until data.size).map { ChunkPlan.pattern(it, Int.MAX_VALUE) } +
                (1 until data.size).map { ChunkPlan.pattern(1, it, Int.MAX_VALUE) }
            checker.checkInput(data, plans)
        }
    }

    // --- Fatal errors stay fatal ---------------------------------------------------------

    val fatal = listOf(
        "comment" to ("$ROOT_START<m><!-- c --><b/></m>$ROOT_END" to Expect.RESTRICTED),
        "pi" to ("$ROOT_START<m><?p q?><b/></m>$ROOT_END" to Expect.RESTRICTED),
        "doctype" to ("<!DOCTYPE s>$ROOT_START$ROOT_END" to Expect.RESTRICTED),
        "entity" to ("$ROOT_START<m>&foo;<b/></m>$ROOT_END" to Expect.RESTRICTED),
        "mismatch" to ("$ROOT_START<m></n><b/></m>$ROOT_END" to Expect.NOT_WELL_FORMED),
        "duplicate" to ("$ROOT_START<m a='1' a='2'/><b/>$ROOT_END" to Expect.NOT_WELL_FORMED),
        "illegal-char" to ("$ROOT_START<m>\u0001</m><b/>$ROOT_END" to Expect.NOT_WELL_FORMED),
        "ns-char-ref" to ("<s xmlns='a&#1;b'><b/></s>" to Expect.NOT_WELL_FORMED),
        "text-in-stream" to ("$ROOT_START junk <b/>$ROOT_END" to Expect.NOT_WELL_FORMED)
    )

    for ((name, spec) in fatal) {
        case("fatal/$name") {
            // drive() additionally asserts that the reader never resumes after the rejection.
            s.expectEverywhere(name, spec.first, spec.second)
        }
    }

    // End of input. Between stanzas it is the peer closing the connection and ends the read
    // normally; anywhere inside a stanza the stanza is incomplete and must never be delivered.
    // --- XML declaration -------------------------------------------------------------------
    //
    // The parsers receive decoded chars and ignore the declared encoding and version, so the
    // layer checks the declaration itself. XML 1.1 and other encodings are refused: the layer
    // applies the XML 1.0 (fifth edition) name and character rules and decodes UTF-8 only.

    // The declaration shares the first token with the root start tag; tiny limits cannot hold both.
    val roomForDeclaration = l.maxMarkupChars >= 400

    if (roomForDeclaration) case("declaration-accepted") {
        val accepted = listOf(
            "<?xml version='1.0'?>",
            "<?xml version=\"1.0\"?>",
            "<?xml version='1.0' encoding='UTF-8'?>",
            "<?xml version='1.0' encoding='utf-8'?>",
            "<?xml version='1.0' encoding=\"UTF-8\" standalone='yes'?>",
            "<?xml  version = '1.0'\n encoding = 'UTF-8'\t standalone = 'no' ?>"
        )
        for (declaration in accepted) {
            s.expectEverywhere("decl:${declaration.take(50)}", declaration + ROOT_START + ROOT_END, Expect.ACCEPT)
        }
    }

    if (roomForDeclaration) case("declaration-version-and-encoding-rejected") {
        val wrongVersion = listOf(
            "<?xml version='1.1'?>", "<?xml version='2.0'?>", "<?xml version='abc'?>",
            "<?xml version='1.00'?>", "<?xml version=''?>", "<?xml version=\"1.1\" encoding='UTF-8'?>",
            "<?xml encoding='UTF-8'?>", "<?xml encoding='UTF-8' version='1.0'?>",
            "<?xml version='1.0' junk='1'?>", "<?xml version='1.0' standalone='maybe'?>",
            "<?xml version='1.0'" + " ".repeat(300) + "?>"
        )
        for (declaration in wrongVersion) {
            s.expectEverywhere("decl:${declaration.take(50)}", declaration + ROOT_START + ROOT_END, Expect.NOT_WELL_FORMED)
        }

        val wrongEncoding = listOf(
            "<?xml version='1.0' encoding='UTF-16'?>", "<?xml version='1.0' encoding='UTF-16LE'?>",
            "<?xml version='1.0' encoding='ISO-8859-1'?>", "<?xml version='1.0' encoding='US-ASCII'?>",
            "<?xml version='1.0' encoding='UTF-8x'?>", "<?xml version='1.0' encoding='UTF8'?>",
            "<?xml version='1.0' encoding=''?>"
        )
        for (declaration in wrongEncoding) {
            s.expectEverywhere("decl:${declaration.take(50)}", declaration + ROOT_START + ROOT_END, Expect.ENCODING)
        }
    }

    if (roomForDeclaration) case("declaration-only-at-the-start") {
        // After other content it is a processing instruction, which is restricted.
        s.expectEverywhere(
            "after-space", " <?xml version='1.0'?>$ROOT_START$ROOT_END", Expect.NOT_WELL_FORMED
        )
        s.expectEverywhere(
            "twice", "<?xml version='1.0'?><?xml version='1.0'?>$ROOT_START$ROOT_END", Expect.NOT_WELL_FORMED
        )
        // Parsers disagree on the condition ("xml" is a reserved target); it must be a rejection.
        s.expectEverywhere(
            "inside", "$ROOT_START<?xml version='1.0'?>$ROOT_END", Expect.ANY_REJECTION
        )
        // A declaration is only "<?xml" plus white space: other targets are plain PIs.
        s.expectEverywhere("xml-stylesheet", "<?xml-stylesheet x?>$ROOT_START$ROOT_END", Expect.RESTRICTED)
        s.expectEverywhere("bare", "<?xml?>$ROOT_START$ROOT_END", Expect.RESTRICTED)
    }

    if (roomForDeclaration) case("declaration-does-not-change-text-rules") {
        // XML 1.1 would normalize NEL and LINE SEPARATOR to a line feed and allow control
        // characters; neither may ever happen, so a 1.1 stream is refused rather than parsed.
        val text = "a\u0085b\u2028c"
        val events = s.events("$ROOT_START<m>$text</m>$ROOT_END")
        if (events[2].name != text) fail("NEL or LINE SEPARATOR was altered: ${events[2].name}")
        s.expectEverywhere(
            "xml11-control-ref", "<?xml version='1.1'?>$ROOT_START<m>&#1;</m>$ROOT_END", Expect.NOT_WELL_FORMED
        )
    }

    // --- Character references to surrogates and boundaries ---------------------------------

    case("surrogate-references") {
        val illegal = listOf(
            "&#xD800;", "&#xDBFF;", "&#xDC00;", "&#xDFFF;", "&#xd800;", "&#xdfff;",
            "&#55296;", "&#56319;", "&#56320;", "&#57343;",
            "&#xFFFE;", "&#xFFFF;", "&#0;", "&#x0;", "&#x00000;", "&#8;", "&#xB;", "&#x1F;"
        )
        for (reference in illegal) {
            s.expectEverywhere("text:$reference", "$ROOT_START<m>$reference</m>$ROOT_END", Expect.NOT_WELL_FORMED)
            s.expectEverywhere("attr:$reference", "$ROOT_START<m k='$reference'/>$ROOT_END", Expect.NOT_WELL_FORMED)
            s.expectEverywhere("ns:$reference", "<s xmlns='u$reference'/>", Expect.NOT_WELL_FORMED)
        }

        // Two surrogate references that form a pair: each is illegal on its own. In text they
        // arrive as separate tokens and are rejected; in attribute values the parser has already
        // merged them into one legal supplementary character, which is harmless.
        s.expectEverywhere(
            "text-pair", "$ROOT_START<m>&#xD83D;&#xDE00;</m>$ROOT_END", Expect.NOT_WELL_FORMED
        )

        // Just outside the surrogate range, and the legal control characters.
        val legal = listOf("&#xD7FF;", "&#xE000;", "&#xFFFD;", "&#9;", "&#10;", "&#13;", "&#x20;", "&#65;", "&#x41;")
        for (reference in legal) {
            s.expectEverywhere("text:$reference", "$ROOT_START<m>$reference</m>$ROOT_END", Expect.ACCEPT)
        }

        // Malformed references are rejected whatever their value.
        for (reference in listOf("&#X41;", "&#x;", "&#;", "&#xZZ;", "&#-1;", "&#x-1;", "&#65", "&#99999999999;")) {
            s.expectEverywhere("malformed:$reference", "$ROOT_START<m>$reference</m>$ROOT_END", Expect.NOT_WELL_FORMED)
        }
    }

    // --- Long names ------------------------------------------------------------------------
    //
    // There is no separate name-length limit: a name is bounded by the one-tag ceiling and, once
    // decoded, by the per-stanza logical budget.

    case("long-names") {
        val limit = l.maxMarkupChars

        // Far below the ceiling a long name is just a name.
        val nameLength = minOf(500, limit / 4)
        val name = "a".repeat(nameLength)
        val events = s.events("$ROOT_START<$name x$name='1'><$name/></$name>$ROOT_END".let {
            if (limit >= 4000) it else "$ROOT_START<$name/>$ROOT_END"
        })
        if (events[1].name != name) fail("long name altered")

        // "<NAME/>" is the name plus two chars after '<'.
        fun element(nameLength: Int) = "$ROOT_START<" + "n".repeat(nameLength) + "/>$ROOT_END"
        if (limit <= 70_000) {
            s.expectEverywhere("name=${limit - 3}", element(limit - 3), Expect.ACCEPT)
            s.expectEverywhere("name=${limit - 2}", element(limit - 2), Expect.ACCEPT)
            s.expectEverywhere("name=${limit - 1}", element(limit - 1), Expect.RESOURCE)
        }

        // Many long names stay under the one-tag ceiling but exhaust the decoded budget.
        val each = minOf(limit - 8, 4000)
        val count = l.maxLogicalChars / each + 2
        // Inside one stanza: children of the stream are separate stanzas with separate budgets.
        if (count + 3 <= l.maxElements && count.toLong() * (each + 5) <= 700_000) {
            val one = "<" + "n".repeat(each) + "/>"
            s.expectEverywhere("names-sum", "$ROOT_START<m>" + one.repeat(count) + "</m>$ROOT_END", Expect.RESOURCE)
            s.expectEverywhere("names-sum-under", "$ROOT_START<m>" + one.repeat(count - 3) + "</m>$ROOT_END", Expect.ACCEPT)
        }

        // The same for a long prefix and a long attribute name.
        if (limit >= 4000) {
            val prefix = "p".repeat(500)
            s.expectEverywhere(
                "long-prefix", "<s xmlns='u' xmlns:$prefix='v'><$prefix:m $prefix:k='1'/></s>", Expect.ACCEPT
            )
        }
    }

    case("truncation") {
        s.expectEverywhere("between-stanzas", "$ROOT_START<m/>", Expect.ACCEPT)
        s.expectEverywhere("closed-stream", "$ROOT_START<m/>$ROOT_END", Expect.ACCEPT)

        // Parsers differ on the exact signal (typed rejection or a silent end), so the
        // invariant is only that no stanza containing the cut is ever delivered.
        val truncated = listOf(
            "$ROOT_START<m>", "$ROOT_START<m>text", "$ROOT_START<m a='1", "$ROOT_START<m a",
            "$ROOT_START<m><b/>", "$ROOT_START<m>&am", "$ROOT_START<m><![CDATA[x", "$ROOT_START<m></m",
            "<s", "$ROOT_START<"
        )
        for (xml in truncated) {
            for (plan in listOf(ChunkPlan.WHOLE) + ChunkPlan.STANDARD) {
                val outcome = checker.parseChecked(ByteFeed(utf8(xml), plan))
                val acceptable = outcome is ParseOutcome.Accepted ||
                    outcome.isRejected(XmlStreamErrorCondition.NOT_WELL_FORMED)
                if (!acceptable || deliveredStanzas(outcome.events).isNotEmpty()) {
                    fail("${env.parserName}/$plan: truncated '${xml.takeLast(14)}' gave $outcome")
                }
            }
            checker.checkInput(utf8(xml))
        }
    }

    case("xml-names") {
        val violations = listOf(
            "$ROOT_START<a:b:c xmlns:a='x'/>$ROOT_END",
            "$ROOT_START<m xmlns:a='x' a:b:c='1'/>$ROOT_END",
            "$ROOT_START<m xmlns:a='x' a:='1'/>$ROOT_END",
            "<s xmlns='u' xmlns:xmlns='x'/>",
            "<s xmlns='u' xmlns:xml='bad'/>",
            "<s xmlns='u' xmlns:p='http://www.w3.org/XML/1998/namespace'/>",
            "<s xmlns='http://www.w3.org/XML/1998/namespace'/>",
            "<s xmlns='u' xmlns:p='http://www.w3.org/2000/xmlns/'/>",
            "$ROOT_START<m xmlns:a='x' a:3x='1'/>$ROOT_END",
            "$ROOT_START<a:3x xmlns:a='x'/>$ROOT_END",
            "$ROOT_START<m x\u00D7y='1'/>$ROOT_END",
            "$ROOT_START<m -a='1'/>$ROOT_END"
        )
        for (xml in violations) {
            s.expectEverywhere("xml-names:${xml.take(40)}", xml, Expect.NOT_WELL_FORMED)
        }

        // The reserved prefix bound to its own namespace is fine.
        s.expectEverywhere(
            "xml-prefix",
            "<s xmlns:xml='http://www.w3.org/XML/1998/namespace'/>",
            Expect.ACCEPT
        )
    }

    case("invalid-stanza-never-delivered") {
        val good = "<m a='1'>ok</m>"
        val xml = "$ROOT_START$good$good<m><b/><!-- x --><c>late</c></m>$good$ROOT_END"
        val outcome = checker.parseChecked(ByteFeed(utf8(xml), ChunkPlan.fixed(1)))
        if (!outcome.isRejected(XmlStreamErrorCondition.RESTRICTED_XML)) fail("not rejected: $outcome")

        val delivered = deliveredStanzas(outcome.events)
        if (delivered.size != 2) fail("expected exactly the 2 stanzas before the bad one, got ${delivered.size}")
        if (outcome.events.any { it.kind == EventKind.TEXT && it.name == "late" }) {
            fail("content after the violation reached the application")
        }
    }

    // --- Reset and reconnection -----------------------------------------------------------

    case("reader-reuse-after-every-outcome") {
        val documents = listOf(
            "$ROOT_START<m>ok</m>$ROOT_END",
            "$ROOT_START<m><!-- c --></m>$ROOT_END",
            "$ROOT_START<m>\uD83D",
            "<s xmlns='a&#1;b'/>",
            nested(l.maxDepth + 2),
            "$ROOT_START<m>${"&amp;".repeat(l.maxTokens + 2)}</m>$ROOT_END".takeIf {
                l.maxTokens < 2000
            } ?: "$ROOT_START<m>${"<a/>".repeat(l.maxElements.coerceAtMost(2000) + 1)}</m>$ROOT_END"
        )
        val fresh = checker.parseChecked(CharFeed("$ROOT_START<m>again &amp; Ж</m>$ROOT_END", ChunkPlan.WHOLE))

        for (xml in documents) {
            val reader = env.createReader()
            drive(reader, StringReader(xml), env.production)
            val again = drive(reader, StringReader("$ROOT_START<m>again &amp; Ж</m>$ROOT_END"), env.production)
            if (again.toString() != fresh.toString() || again.events != fresh.events) {
                fail("stale state after ${xml.take(40)}: $again vs $fresh")
            }
        }
    }

    // --- Counting limits: exact at limit-1, limit, limit+1 for every fragmentation ------------

    fun boundary(name: String, build: (Int) -> String, limit: Int, maxChars: Int = 600_000) {
        if (limit - 1 < 1 || build(limit + 1).length > maxChars) return
        case("boundary/$name") {
            s.expectEverywhere("$name=${limit - 1}", build(limit - 1), Expect.ACCEPT)
            s.expectEverywhere("$name=$limit", build(limit), Expect.ACCEPT)
            s.expectEverywhere("$name=${limit + 1}", build(limit + 1), Expect.RESOURCE)
        }
    }

    boundary("depth", { nested(it) }, l.maxDepth + 1)
    boundary("elements", { ROOT_START + "<m>" + "<a/>".repeat(it - 1) + "</m>" + ROOT_END }, l.maxElements)
    boundary(
        "attributes-per-element",
        { n -> "$ROOT_START<m " + (0 until n).joinToString(" ") { "k$it='v'" } + "/>$ROOT_END" },
        l.maxAttributesPerElement
    )
    boundary(
        "total-attributes",
        { total ->
            val xml = StringBuilder("$ROOT_START<m>")
            var left = total
            while (left > 0) {
                val n = minOf(left, l.maxAttributesPerElement)
                xml.append("<a ")
                for (i in 0 until n) xml.append("k$i='v' ")
                xml.append("/>")
                left -= n
            }
            xml.append("</m>$ROOT_END").toString()
        },
        l.maxAttributes
    )
    // <m> and </m> are two tokens, every entity one more.
    boundary(
        "tokens",
        { n -> "$ROOT_START<m>" + "&amp;".repeat(n - 2) + "</m>$ROOT_END" },
        l.maxTokens
    )

    // The one-tag ceiling is enforced by a scanner below the parser; it must agree with the
    // parser about where a tag starts and ends, whatever precedes it and however it is read.
    val markupLimit = l.maxMarkupChars
    if (markupLimit <= 70_000) {
        // "<m x='" .. "'/>" is 8 chars around the value.
        val variants = listOf(
            "plain" to ("" to "v"),
            "after-cdata-with-quotes" to ("<m><![CDATA[it's \"<b x='>>]]></m>" to "v"),
            "quoted-greater-than" to ("" to ">")
        )
        for ((name, spec) in variants) {
            val (before, filler) = spec
            fun doc(valueLength: Int) =
                "$ROOT_START$before<m x='" + filler.repeat(valueLength) + "'/>$ROOT_END"

            case("markup-ceiling/$name") {
                s.expectEverywhere("tag=${markupLimit - 1}", doc(markupLimit - 8 - 1), Expect.ACCEPT)
                s.expectEverywhere("tag=$markupLimit", doc(markupLimit - 8), Expect.ACCEPT)
                s.expectEverywhere("tag=${markupLimit + 1}", doc(markupLimit - 8 + 1), Expect.RESOURCE)
            }
        }
    }

    // CDATA content is text however much it looks like markup: a '<' followed by more than
    // the tag ceiling without a '>' is legitimate there, and a terminator with extra brackets
    // must still end the section so the next tag is limited again.
    if (markupLimit <= 70_000) {
        case("markup-ceiling/cdata-content-is-not-markup") {
            val lookalike = "<" + "a".repeat(markupLimit + 10)
            s.expectEverywhere(
                "cdata-lookalike",
                "$ROOT_START<m><![CDATA[>$lookalike]]></m>$ROOT_END",
                Expect.ACCEPT
            )
            s.expectEverywhere(
                "text-lookalike-is-a-tag",
                "$ROOT_START<m>$lookalike></m>$ROOT_END",
                Expect.RESOURCE
            )
            s.expectEverywhere(
                "extra-brackets-end-cdata",
                "$ROOT_START<m><![CDATA[a]]]>$lookalike></m>$ROOT_END",
                Expect.RESOURCE
            )
        }
    }

    // Parser buffering must not change how text is counted: a long text run is one logical
    // token whatever the buffer boundaries are.
    if (profile.exact) {
        for (run in listOf(1, 100, 4095, 4096, 8191, 8192, 8193, 20_000)) {
            val pairs = (l.maxTokens - 2) / 2
            if (pairs < 1 || pairs.toLong() * (run + 5) > 700_000) continue

            case("token-count-independent-of-buffering/$run") {
                fun doc(n: Int) =
                    "$ROOT_START<m>" + ("x".repeat(run) + "&amp;").repeat(n) + "</m>$ROOT_END"

                // Each pair is one entity token; the text between entities is coalesced.
                s.expectEverywhere("pairs=$pairs", doc(pairs), Expect.ACCEPT)
                s.expectEverywhere("pairs=${pairs + 2}", doc(pairs + 2), Expect.RESOURCE)
            }
        }
    }

    // --- Budget isolation between stanzas ------------------------------------------------

    case("budgets-are-per-stanza") {
        val atLimit = "<m>" + "<a/>".repeat(l.maxElements.coerceAtMost(500) - 1) + "</m>"
        val tooBig = "<m>" + "<a/>".repeat(l.maxElements.coerceAtMost(500)) + "</m>"

        if (l.maxElements <= 500) {
            val ok = ROOT_START + atLimit.repeat(5) + ROOT_END
            s.expectEverywhere("five-stanzas-at-the-element-limit", ok, Expect.ACCEPT)

            val bad = ROOT_START + atLimit + atLimit + tooBig + atLimit + ROOT_END
            for (plan in listOf(ChunkPlan.WHOLE) + ChunkPlan.STANDARD) {
                val outcome = checker.parseChecked(ByteFeed(utf8(bad), plan))
                if (!outcome.isRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT)) {
                    fail("$plan: stanza over the limit not rejected: $outcome")
                }
                val delivered = deliveredStanzas(outcome.events).size
                if (delivered != 2) fail("$plan: delivered $delivered stanzas before the violation, want 2")
            }
        }
    }

    // XMPP streams use the production limits, including the stream header and roster result.
    if (profile === Profile.NORMAL) {
        cases.addAll(validXmppCases(checker))
        cases.addAll(StanzaGrammar.compatibilityCases(checker))
        cases.addAll(StanzaGrammar.mixedStreamCases(checker))
    }

    return cases
}
