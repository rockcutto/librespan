package eu.siacs.conversations.xmpp.xml.security.fuzz

/**
 * Canonical XML for a token list. Parsing the result must give the same tokens again, which ties
 * decoded text, attribute values and resolved namespaces to a form that no parser input
 * fragmentation can influence.
 *
 * Tokens carry local element names, the resolved namespace of each element as an `xmlns`
 * attribute and attribute names in `prefix:local` form. The serializer re-declares a namespace
 * only where it changes and binds every attribute prefix to a placeholder URI; the placeholder
 * is not part of the token list, so the round trip is exact. Elements in the reserved XML
 * namespace use the implicit xml: prefix, which does not change the default namespace.
 */
internal fun serialize(events: List<XmlEvent>): String {
    val out = StringBuilder()
    val namespaces = ArrayList<String?>()
    val elementPrefixes = ArrayList<String>()

    for (event in events) {
        when (event.kind) {
            EventKind.START -> {
                val parent = namespaces.lastOrNull()
                val own = event.attributes["xmlns"]
                val xmlElement = own == "http://www.w3.org/XML/1998/namespace"
                val elementPrefix = if (xmlElement) "xml:" else ""

                out.append('<').append(elementPrefix).append(event.name)

                if (!xmlElement && own != null && own != parent) {
                    out.append(" xmlns=\"").append(escapeAttribute(own)).append('"')
                }

                val prefixes = LinkedHashSet<String>()

                for ((key, value) in event.attributes) {
                    if (key == "xmlns") continue

                    val colon = key.indexOf(':')
                    if (colon > 0) {
                        val prefix = key.substring(0, colon)
                        if (prefix != "xml") prefixes.add(prefix)
                    }

                    out.append(' ').append(key).append("=\"")
                        .append(escapeAttribute(value)).append('"')
                }

                for (prefix in prefixes) {
                    out.append(" xmlns:").append(prefix)
                        .append("=\"urn:roundtrip:").append(prefix).append('"')
                }

                out.append('>')
                // The resolved element namespace is not necessarily a default declaration.
                namespaces.add(if (xmlElement) parent else own ?: parent)
                elementPrefixes.add(elementPrefix)
            }

            EventKind.END -> {
                val elementPrefix = elementPrefixes.removeAt(elementPrefixes.size - 1)
                out.append("</").append(elementPrefix).append(event.name).append('>')
                if (namespaces.isNotEmpty()) namespaces.removeAt(namespaces.size - 1)
            }

            EventKind.TEXT -> out.append(escapeText(event.name))
        }
    }

    return out.toString()
}

private fun escapeText(text: String): String {
    val out = StringBuilder(text.length + 8)
    for (c in text) {
        when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '\r' -> out.append("&#13;")
            else -> out.append(c)
        }
    }
    return out.toString()
}

private fun escapeAttribute(text: String): String {
    val out = StringBuilder(text.length + 8)
    for (c in text) {
        when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '"' -> out.append("&quot;")
            '\t' -> out.append("&#9;")
            '\n' -> out.append("&#10;")
            '\r' -> out.append("&#13;")
            else -> out.append(c)
        }
    }
    return out.toString()
}

/** A depth-2 subtree: the unit the application layer receives. */
internal class Stanza(val events: List<XmlEvent>)

/** Splits a complete document into its root start, depth-2 stanzas and root end. */
internal class Document(
    val rootStart: XmlEvent,
    val stanzas: List<Stanza>,
    val rootEnd: XmlEvent
)

/** Stanzas fully delivered in [events]; a trailing incomplete one is not delivered. */
internal fun deliveredStanzas(events: List<XmlEvent>): List<Stanza> {
    val stanzas = ArrayList<Stanza>()
    var depth = 0
    var from = -1

    for ((index, event) in events.withIndex()) {
        when (event.kind) {
            EventKind.START -> {
                depth++
                if (depth == 2) from = index
            }

            EventKind.END -> {
                if (depth == 2 && from >= 0) {
                    stanzas.add(Stanza(events.subList(from, index + 1)))
                    from = -1
                }
                depth--
            }

            EventKind.TEXT -> Unit
        }
    }

    return stanzas
}

/**
 * Root start, completed stanzas and a root end (synthesized when the input ended between
 * stanzas without closing the stream, which the layer reports as a normal end of input).
 * Null when the tokens are not a single-rooted document.
 */
internal fun splitDocument(events: List<XmlEvent>): Document? {
    val first = events.firstOrNull() ?: return null
    if (first.kind != EventKind.START) return null

    var depth = 0
    for ((index, event) in events.withIndex()) {
        when (event.kind) {
            EventKind.START -> depth++
            EventKind.END -> depth--
            EventKind.TEXT -> Unit
        }
        if (depth == 0 && index != events.size - 1) return null
    }

    return Document(first, deliveredStanzas(events), XmlEvent(EventKind.END, first.name))
}

/** True when [events] close every element they open. */
internal fun isBalanced(events: List<XmlEvent>): Boolean {
    var depth = 0
    for (event in events) {
        when (event.kind) {
            EventKind.START -> depth++
            EventKind.END -> depth--
            EventKind.TEXT -> Unit
        }
    }
    return depth == 0
}

internal fun serializeDocument(
    root: XmlEvent,
    stanzas: List<Stanza>,
    rootEnd: XmlEvent
): String {
    val events = ArrayList<XmlEvent>()
    events.add(root)
    stanzas.forEach { events.addAll(it.events) }
    events.add(rootEnd)
    return serialize(events)
}
