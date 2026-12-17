package eu.siacs.conversations.xmpp.xml.security

/**
 * Name rules of XML 1.0 (fifth edition) and Namespaces in XML 1.0. The platform parsers only
 * check the first character of a qualified name and accept almost anything afterwards, so
 * `a:b:c`, `a:3x` and names with arbitrary non-ASCII punctuation reach the application unless
 * they are checked here.
 */
internal object XmlNames {

    private fun isNameStartCodePoint(c: Int): Boolean =
        c == '_'.code ||
            c in 'A'.code..'Z'.code ||
            c in 'a'.code..'z'.code ||
            c in 0xC0..0xD6 ||
            c in 0xD8..0xF6 ||
            c in 0xF8..0x2FF ||
            c in 0x370..0x37D ||
            c in 0x37F..0x1FFF ||
            c in 0x200C..0x200D ||
            c in 0x2070..0x218F ||
            c in 0x2C00..0x2FEF ||
            c in 0x3001..0xD7FF ||
            c in 0xF900..0xFDCF ||
            c in 0xFDF0..0xFFFD ||
            c in 0x10000..0xEFFFF

    private fun isNameCodePoint(c: Int): Boolean =
        isNameStartCodePoint(c) ||
            c == '-'.code ||
            c == '.'.code ||
            c in '0'.code..'9'.code ||
            c == 0xB7 ||
            c in 0x300..0x36F ||
            c in 0x203F..0x2040

    /** An NCName: a Name without a colon. The empty string is not one. */
    fun isNcName(name: CharSequence): Boolean {
        if (name.isEmpty()) return false

        var index = 0
        while (index < name.length) {
            val c = Character.codePointAt(name, index)
            val valid = if (index == 0) isNameStartCodePoint(c) else isNameCodePoint(c)
            if (!valid) return false
            index += Character.charCount(c)
        }

        return true
    }
}
