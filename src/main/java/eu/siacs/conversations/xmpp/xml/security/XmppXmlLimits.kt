package eu.siacs.conversations.xmpp.xml.security

internal data class XmppXmlLimits(
    val maxDepth: Int = 64,
    val maxElements: Int = 32768,
    val maxAttributesPerElement: Int = 256,
    val maxAttributes: Int = 65536,
    val maxTokens: Int = 1_000_000,
    val maxLogicalChars: Int = 16 * 1024 * 1024,
    val maxTokenInputChars: Int = 12 * 1024 * 1024,
    val maxFrameInputChars: Int = 24 * 1024 * 1024
)
