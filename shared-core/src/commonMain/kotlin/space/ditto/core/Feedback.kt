package space.ditto.core

/**
 * What a piece of feedback is about. Applications send [id] and items keep [tag], so neither may change.
 * [itemKind] is the kind of the item it becomes.
 */
enum class FeedbackType(val id: String, val label: String, val itemKind: String, val tag: String?) {
    BUG("bug", "Bug", "bug", "bug-report"),
    FEATURE("feature", "Feature request", "feature", "feature-request"),
    /** No longer offered, only read: applications already installed still send it and older items have its tag. */
    QUESTION("question", "Question", "task", "question"),
    GENERAL("general", "General", "task", null),
    ;

    companion object {
        /** What a person can choose from. */
        val CHOICES = listOf(BUG, FEATURE, GENERAL)

        /** Null for a missing or unknown value. */
        fun of(id: String?): FeedbackType? = entries.firstOrNull { it.id == id }
    }
}

/** How the person feels about it: one of [FACES], or any other emoji, which is its own [id] and has no [label]. */
data class FeedbackVibe(val id: String, val emoji: String, val label: String = "") {
    companion object {
        /** Not a step on the scale from very unhappy to very happy. */
        val CONFUSED = FeedbackVibe("confused", "🤔", "Confused")

        val FACES = listOf(
            FeedbackVibe("very_unhappy", "😞", "Very unhappy"),
            FeedbackVibe("unhappy", "🙁", "Unhappy"),
            FeedbackVibe("neutral", "😐", "Neutral"),
            FeedbackVibe("happy", "🙂", "Happy"),
            FeedbackVibe("very_happy", "😄", "Very happy"),
            CONFUSED,
        )

        /** The face with this id or emoji, or the one emoji [value] is. Null for anything else. */
        fun of(value: String?): FeedbackVibe? = when {
            value == null -> null
            else -> FACES.firstOrNull { it.id == value || it.emoji == value }
                ?: if (SingleEmoji.matches(value)) FeedbackVibe(value, value) else null
        }
    }
}
