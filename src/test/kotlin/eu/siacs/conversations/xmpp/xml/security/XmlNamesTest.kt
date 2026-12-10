package eu.siacs.conversations.xmpp.xml.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlNamesTest {

    @Test
    fun acceptsNcNames() {
        for (name in listOf(
            "a", "message", "_x", "A1", "x-y.z", "x_1", "été", "Ж", "a·b",
            "á", "𝒜", "a😀"
        )) {
            assertTrue(name, XmlNames.isNcName(name))
        }
    }

    @Test
    fun rejectsEverythingElse() {
        for (name in listOf(
            "", "a:b", ":", "a:", ":a", "3x", "-a", ".a", "a b", "a<b", "a&b", "a'b", "a\"b",
            "x×y", "·a", "a\u0000", "a\u0001", "￾", "￿", "a\uD83D", "\uDE00",
            "́a"
        )) {
            assertFalse(name, XmlNames.isNcName(name))
        }
    }

    @Test
    fun namesAreCheckedBySupplementaryCodePointNotByChar() {
        // U+10000 and U+EFFFF are name characters; U+F0000 is not.
        assertTrue(XmlNames.isNcName(String(Character.toChars(0x10000))))
        assertTrue(XmlNames.isNcName("a" + String(Character.toChars(0xEFFFF))))
        assertFalse(XmlNames.isNcName(String(Character.toChars(0xF0000))))
    }
}
