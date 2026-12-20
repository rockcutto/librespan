package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition

/**
 * Public, self-contained form of the property behind Jazzer finding 33eac80e9bad1124: the parser's
 * own read-ahead decides which defect of a malformed document is met first, and nothing else.
 *
 * The document is valid up to a comment inside the second stanza and holds bytes that are not
 * UTF-8 further on, more than 128 chars away. A parser that reads 128 chars at a time meets the
 * comment first (`restricted-xml` after several tokens); one that reads 8192 at a time makes the
 * decoder hit the bad bytes in its first read (`unsupported-encoding` after none). Both are fatal
 * rejections and [Checker.checkAgainst] must accept the pair.
 */
internal object ReadAheadCase {

    fun document(): ByteArray {
        val head = "<s xmlns='urn:t'><m/><m><!-- c --></m>" + "<p/>".repeat(120)
        return head.toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xC2.toByte(), 0xC2.toByte()) +
            "</s>".toByteArray(Charsets.UTF_8)
    }

    /** [reference] reads in large steps, [small] in small ones. */
    fun check(reference: Env, small: Env) {
        val data = document()
        val feed = ByteFeed(data, ChunkPlan.WHOLE)

        val large = Checker(reference).parseChecked(feed)
        val tiny = Checker(small).parseChecked(feed)

        val largeOk = large is ParseOutcome.Rejected &&
            large.condition == XmlStreamErrorCondition.UNSUPPORTED_ENCODING &&
            large.events.isEmpty()
        val tinyOk = tiny is ParseOutcome.Rejected &&
            tiny.condition == XmlStreamErrorCondition.RESTRICTED_XML &&
            tiny.events.isNotEmpty()

        if (!largeOk || !tinyOk) {
            throw InvariantViolation(
                "${reference.parserName} / ${small.parserName}: the read-ahead document no " +
                    "longer separates the two rejections ($large and $tiny)"
            )
        }

        Checker(reference).checkAgainst(data, small)
    }
}
