package eu.siacs.conversations.xmpp.xml.security

import java.io.IOException

enum class XmlStreamErrorCondition(val wireName: String) {
    RESTRICTED_XML("restricted-xml"),
    NOT_WELL_FORMED("not-well-formed"),
    UNSUPPORTED_ENCODING("unsupported-encoding"),
    RESOURCE_CONSTRAINT("resource-constraint")
}

/** Fixed diagnostic labels only. Never attach a token, parser message or payload. */
enum class XmlRule {
    COMMENT, PROCESSING_INSTRUCTION, DOCUMENT_DECLARATION, ENTITY,
    DEPTH, ELEMENTS, ATTRIBUTES_PER_ELEMENT, ATTRIBUTES_TOTAL, TOKENS,
    LOGICAL_CHARS, MARKUP_CHARS, TOKEN_INPUT, FRAME_INPUT
}

class XmlProtocolException @JvmOverloads constructor(
    val condition: XmlStreamErrorCondition,
    val rule: XmlRule? = null
) : IOException("XMPP XML rejected: ${condition.wireName}")
