package eu.siacs.conversations.xmpp.xml.security

import java.io.IOException

enum class XmlStreamErrorCondition(val wireName: String) {
    RESTRICTED_XML("restricted-xml"),
    NOT_WELL_FORMED("not-well-formed"),
    UNSUPPORTED_ENCODING("unsupported-encoding"),
    RESOURCE_CONSTRAINT("resource-constraint")
}

class XmlProtocolException(
    val condition: XmlStreamErrorCondition
) : IOException("XMPP XML rejected: ${condition.wireName}")
