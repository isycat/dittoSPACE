package space.ditto.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeedbackTest {
    @Test
    fun oneEmojiOfAnyFormIsAccepted() {
        for (s in listOf("🚀", "❤️", "❤", "✅", "👍🏽", "👩‍💻", "👩🏽‍💻", "👨‍👩‍👧‍👦", "🏳️‍🌈", "❤️‍🔥", "🇸🇪", "1️⃣", "#️⃣", "🫠")) {
            assertTrue(SingleEmoji.matches(s), s)
        }
    }

    @Test
    fun anythingElseIsRefused() {
        val hidden = "🏴" + "\uDB40\uDC67\uDB40\uDC62\uDB40\uDC7F" // tag characters
        val refused = listOf(
            "", " ", "a", "1", "🚀🚀", "🚀 ", " 🚀", "🚀a", "🚀\n", "\u200D", "\uFE0F", "🚀\u200D", "\u200D🚀", "🚀\uFE0F\uFE0F",
            "🇸", "🇸🇪🇸🇪", "🏽", "\uD83D", "\uDE80\uD83D", "🚀\u202E", "a\u20E3", "\u20E3", "<b>", hidden,
            List(5) { "🚀" }.joinToString("\u200D"), "🚀\u200D".repeat(500) + "🚀",
        )
        for (s in refused) assertFalse(SingleEmoji.matches(s), s)
    }

    @Test
    fun aVibeIsAFaceOrOneEmoji() {
        for (face in FeedbackVibe.FACES) {
            assertEquals(face, FeedbackVibe.of(face.id))
            assertEquals(face, FeedbackVibe.of(face.emoji))
        }
        assertEquals(FeedbackVibe("🚀", "🚀"), FeedbackVibe.of("🚀"))
        for (s in listOf(null, "", "furious", "Happy", "🚀🚀")) assertNull(FeedbackVibe.of(s), s)
    }
}
