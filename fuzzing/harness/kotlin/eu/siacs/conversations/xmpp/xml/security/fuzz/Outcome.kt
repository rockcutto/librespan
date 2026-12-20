package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xml.Tag
import eu.siacs.conversations.xmpp.xml.security.StrictXmlTokenReader
import eu.siacs.conversations.xmpp.xml.security.XmlProtocolException
import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition
import eu.siacs.conversations.xmpp.xml.security.XmppXmlLimits
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.TreeMap
import org.xmlpull.v1.XmlPullParser

/**
 * A security invariant did not hold. This is a defect in the code under test (or in the
 * harness), never an expected input rejection. It is an [AssertionError] on purpose: nothing in
 * the harness catches it, so a fuzzer reports it as a finding.
 */
internal class InvariantViolation(message: String) : AssertionError(message)

internal enum class EventKind { START, END, TEXT }

/** Parser-independent view of one token handed to the application layer. */
internal data class XmlEvent(
    val kind: EventKind,
    val name: String,
    val attributes: Map<String, String> = emptyMap()
) {
    override fun toString(): String = when (kind) {
        EventKind.START -> "<$name ${attributes}>"
        EventKind.END -> "</$name>"
        EventKind.TEXT -> "text(${name.length}:${name.take(40)})"
    }
}

internal fun Tag.toEvent(): XmlEvent = when {
    isNo() -> XmlEvent(EventKind.TEXT, name)
    isStart(name) -> XmlEvent(EventKind.START, name, TreeMap(attributes))
    isEnd(name) -> XmlEvent(EventKind.END, name)
    else -> throw InvariantViolation("tag of unknown type: $this")
}

/**
 * The three results of a parse. Anything else (an exception that is not a typed protocol
 * rejection) is not represented here; it propagates and is a finding.
 */
internal sealed class ParseOutcome {
    /** Tokens delivered to the application layer before the parse ended. */
    abstract val events: List<XmlEvent>

    class Accepted(override val events: List<XmlEvent>) : ParseOutcome() {
        override fun toString() = "Accepted(${events.size} events)"
    }

    class Rejected(
        override val events: List<XmlEvent>,
        val condition: XmlStreamErrorCondition
    ) : ParseOutcome() {
        override fun toString() = "Rejected(${condition.wireName} after ${events.size} events)"
    }
}

/**
 * Initial read buffer, in chars, of the Android platform parser (AOSP libcore `KXmlParser.buffer`).
 * The standalone parser is pinned to the same size; an Android test fails if the platform changes.
 */
internal const val PLATFORM_PARSER_BUFFER_CHARS = 8192

/** Tiny limits so that small fuzzer inputs reach every budget and ceiling. */
internal val tinyFuzzLimits = XmppXmlLimits(
    maxDepth = 4,
    maxElements = 16,
    maxAttributesPerElement = 4,
    maxAttributes = 24,
    maxTokens = 64,
    maxMarkupChars = 64,
    maxTokenInputChars = 128,
    maxLogicalChars = 256,
    maxFrameInputChars = 512
)

/** A feed is one way of presenting the same document to the reader. */
internal sealed class Feed(val description: String) {
    abstract fun open(): Reader
}

internal fun strictUtf8Reader(input: java.io.InputStream): Reader = InputStreamReader(
    input,
    // Same decoder configuration as XmlReader.newUtf8Reader.
    StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
)

internal class ByteFeed(private val data: ByteArray, private val plan: ChunkPlan) :
    Feed("bytes/$plan") {
    override fun open(): Reader = strictUtf8Reader(FragmentingInputStream(data, plan))
}

internal class CharFeed(private val text: String, private val plan: ChunkPlan) :
    Feed("chars/$plan") {
    override fun open(): Reader = FragmentingReader(text, plan)
}

/** Strict UTF-8 decode, or null when the bytes are not valid UTF-8. */
internal fun strictDecode(data: ByteArray): String? = try {
    StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(data))
        .toString()
} catch (_: CharacterCodingException) {
    null
}

/** Scope a call to production code without including the test oracle. */
internal interface ProductionCalls {
    fun <T> call(block: () -> T): T

    object Direct : ProductionCalls {
        override fun <T> call(block: () -> T): T = block()
    }
}

/** Which parser implementation and limits a run uses. */
internal class Env(
    val parserName: String,
    private val newParser: () -> XmlPullParser,
    val profile: Profile,
    val production: ProductionCalls = ProductionCalls.Direct
) {
    fun createReader() = production.call { StrictXmlTokenReader(newParser(), profile.limits) }

    fun withProfile(profile: Profile) = Env(parserName, newParser, profile, production)
}

/**
 * Limits plus the strength of the oracle that is valid for them.
 *
 * [exact] is true when the byte ceilings (token, frame, stream-level token) are unreachable for
 * the inputs a campaign generates. Those ceilings are charged per parser read, so within one
 * read-ahead chunk their outcome legitimately depends on fragmentation; every other check is
 * independent of fragmentation, so with [exact] any disagreement between fragmentations is a
 * defect.
 */
internal class Profile(
    val name: String,
    val limits: XmppXmlLimits,
    val exact: Boolean
) {
    companion object {
        val NORMAL = Profile("normal", XmppXmlLimits(), exact = true)

        /** Tiny counters, production byte ceilings: exact oracle with reachable counters. */
        val COUNTING = Profile(
            "counting",
            XmppXmlLimits(
                maxDepth = 4,
                maxElements = 16,
                maxAttributesPerElement = 4,
                maxAttributes = 24,
                maxTokens = 64
            ),
            exact = true
        )

        /** Everything tiny: byte ceilings reachable, so fragmentation may move them. */
        val TINY = Profile("tiny", tinyFuzzLimits, exact = false)

        val ALL = listOf(NORMAL, COUNTING, TINY)
    }
}

/**
 * Parses one document and returns the outcome. A protocol rejection is a result; every other
 * throwable propagates. After a rejection the reader is probed: fatal errors must stay fatal.
 */
internal fun drive(
    reader: StrictXmlTokenReader,
    source: Reader,
    production: ProductionCalls = ProductionCalls.Direct
): ParseOutcome {
    production.call { reader.setInput(source) }
    val readTag = reader::readTag

    val events = ArrayList<XmlEvent>()
    val condition: XmlStreamErrorCondition

    try {
        while (true) {
            val tag = production.call(readTag) ?: break
            events.add(tag.toEvent())
        }
        return ParseOutcome.Accepted(events)
    } catch (e: XmlProtocolException) {
        condition = e.condition
    }

    repeat(3) {
        try {
            val tag = production.call(readTag)
            throw InvariantViolation(
                "reader resumed after fatal ${condition.wireName}: returned " +
                    (tag?.toEvent() ?: "end of input")
            )
        } catch (again: XmlProtocolException) {
            if (again.condition != condition) {
                throw InvariantViolation(
                    "fatal ${condition.wireName} changed to ${again.condition.wireName} on retry"
                )
            }
        }
    }

    return ParseOutcome.Rejected(events, condition)
}

internal fun parse(env: Env, feed: Feed): ParseOutcome =
    drive(env.createReader(), feed.open(), env.production)
