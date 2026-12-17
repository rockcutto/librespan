package eu.siacs.conversations.xmpp.xml.security

/**
 * Resource ceilings for one inbound XMPP stream.
 *
 * All sizes are UTF-16 code units (`Char`) after UTF-8 decoding, not wire bytes. A BMP character
 * needs at most 3 wire bytes and a supplementary one 4 bytes for 2 chars, so the wire size of a
 * frame never exceeds `3 * maxFrameInputChars`.
 *
 * Input ceilings ([maxMarkupChars], [maxTokenInputChars], [maxFrameInputChars]) are enforced on
 * the character stream below the parser, before it can buffer a token. They are approximate by
 * one parser read-ahead chunk (8192 chars). Counting ceilings are enforced per parser event and
 * are reset at every stanza boundary. Exceeding any ceiling ends the stream with
 * `resource-constraint`; input is never truncated.
 *
 * The values must keep this order, otherwise the smaller ceiling is unreachable:
 * `maxMarkupChars <= maxTokenInputChars <= maxLogicalChars <= maxFrameInputChars`.
 */
internal data class XmppXmlLimits(
    /** Nesting levels below the stream element. Legitimate XMPP stays under about 12. */
    val maxDepth: Int = 32,
    /** Elements per stanza; a roster or disco result of ~15k entries fits. */
    val maxElements: Int = 32768,
    /** Attributes plus namespace declarations on one element. */
    val maxAttributesPerElement: Int = 128,
    /** Attributes plus namespace declarations per stanza (a 10k contact roster is ~50k). */
    val maxAttributes: Int = 65536,
    /** Parser events per stanza; reachable via entity-dense text and bounded by elements. */
    val maxTokens: Int = 262_144,
    /** Decoded names, values and text kept per stanza; holds one maximal token plus markup. */
    val maxLogicalChars: Int = 1_572_864,
    /** One start or end tag. Parsing a tag is super-linear in its attribute count. */
    val maxMarkupChars: Int = 64 * 1024,
    /** One text, CDATA, entity or stream-level token (a 1M char base64 payload ~ 768 kB). */
    val maxTokenInputChars: Int = 1_048_576,
    /** Raw input of one stanza, including markup. */
    val maxFrameInputChars: Int = 2_097_152
) {
    init {
        require(
            maxDepth > 0 && maxElements > 0 && maxAttributesPerElement > 0 &&
                maxAttributes >= maxAttributesPerElement && maxTokens > 0 &&
                maxMarkupChars > 0
        ) { "XML limits must be positive and consistent" }
        require(
            maxMarkupChars <= maxTokenInputChars &&
                maxTokenInputChars <= maxLogicalChars &&
                maxLogicalChars <= maxFrameInputChars
        ) { "XML size limits must satisfy markup <= token <= logical <= frame" }
    }
}
