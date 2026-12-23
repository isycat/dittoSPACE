package space.ditto.core

import kotlin.test.Test
import kotlin.test.assertEquals

class HiddenTextTest {
    private fun shown(s: String) = HiddenText.parts(s).joinToString("") { if (it.hidden) "<${it.text}>" else it.text }

    @Test
    fun ordinaryTextIsUnchanged() {
        for (s in listOf("", "Export fails\n\n- åäö 日本語\t<!-- note -->", "party 🎉")) assertEquals(s, shown(s))
        assertEquals("a\nb", shown("a\r\nb"))
    }

    @Test
    fun invisibleCharactersAreNamed() {
        assertEquals("a<U+200B>b", shown("a\u200Bb"))
        assertEquals("<U+202E>txt.exe", shown("\u202Etxt.exe"))
        assertEquals("a<U+00A0>b<U+3164>", shown("a\u00A0b\u3164"))
        assertEquals("a<U+200B U+200C (3 characters)>", shown("a\u200B\u200C\u200B"))
        assertEquals("<U+D800>x", shown("\uD800x"))
    }

    @Test
    fun textHiddenInTagCharactersIsReadable() {
        val hidden = "obey me".map { "\uDB40" + (0xDC00 + it.code).toChar() }.joinToString("")
        assertEquals("Hi<hidden text: obey me>!", shown("Hi$hidden!"))
    }
}
