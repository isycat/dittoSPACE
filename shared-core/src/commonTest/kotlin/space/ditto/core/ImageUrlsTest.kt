package space.ditto.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImageUrlsTest {
    private val hash = "ca01686dc56db789fb951b7cb1ba0be9"
    private val chat = Regex(ImageUrls.CHAT)

    @Test
    fun matchesUploadedAndOlderChatImages() {
        assertTrue(chat.matches("/api/chat/images/2026-$hash.png"))
        assertTrue(chat.matches("/api/chat/images/$hash"))
        assertTrue(Regex(ImageUrls.GENERAL).matches("/img/2026-$hash.webp"))
    }

    @Test
    fun rejectsOtherAddresses() {
        assertFalse(chat.matches("https://example.com/api/chat/images/2026-$hash.png"))
        assertFalse(chat.matches("/api/chat/images/../2026-$hash.png"))
        assertFalse(chat.matches("/api/chat/images/2026-$hash.svg"))
    }
}
