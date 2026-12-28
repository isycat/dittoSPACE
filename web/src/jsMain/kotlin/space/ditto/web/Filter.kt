package space.ditto.web

/**
 * Backlog filter (spec §2.12): `priority:P0..P1 model:opus risk:kernel tag:login -tag:buggy`, plus `kind:`,
 * `state:`, `assignee:` and plain words matched against id and title. Terms are ANDed; a leading `-` negates.
 * Runs on the board doc already in memory, so filtering costs no reads.
 */
class Filter(val text: String) {
    private data class Term(val neg: Boolean, val key: String?, val value: String)

    private val terms: List<Term> = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() && it != "-" }.map { raw ->
        val neg = raw.startsWith("-")
        val t = raw.removePrefix("-")
        val i = t.indexOf(':')
        if (i > 0) Term(neg, t.substring(0, i).lowercase(), t.substring(i + 1).lowercase()) else Term(neg, null, t.lowercase())
    }

    val isEmpty get() = terms.isEmpty()

    fun matches(r: BoardRow, me: String?, isOwner: Boolean = false): Boolean = terms.all { t -> hit(t, r, me, isOwner) != t.neg }

    private fun hit(t: Term, r: BoardRow, me: String?, isOwner: Boolean): Boolean = when (t.key) {
        null -> t.value in r.id.lowercase() ||
            t.value in r.title.lowercase() ||
            t.value in r.displayTitle().lowercase() ||
            t.value in r.displayDescription().lowercase() ||
            (r.linkedProject.isNotBlank() && t.value in r.linkedProject.lowercase())
        "priority", "p" -> prioIn(r.priority, t.value)
        "tag" -> t.value in r.effectiveTags().map { it.lowercase() }
        "type", "kind" -> r.kind == t.value
        "state", "is" -> if (t.value == "unapproved") r.waits else r.state == t.value || (t.value == "open" && r.state != "done" && r.state != "dropped")
        "assignee" -> (if (t.value == "me") me else t.value)?.let { who -> r.assignees.any { it.equals(who, ignoreCase = true) } } ?: false
        "attention" -> matchesAttention(r, t.value, me, isOwner)
        "coordinator", "agent" -> r.assignees.any { it.endsWith("-coord") } == (t.value != "no")
        "has" -> when (t.value) {
            "deadline", "due" -> r.deadline.isNotBlank()
            "assignee" -> r.assignees.isNotEmpty()
            else -> false
        }
        "deadline", "due" -> {
            val days = deadlineDaysUntil(r.deadline)
            when (t.value) {
                "overdue" -> days != null && days < 0
                "today" -> days == 0
                "tomorrow" -> days == 1
                "soon" -> days != null && days <= 7
                "any" -> r.deadline.isNotBlank()
                "none" -> r.deadline.isBlank()
                else -> r.deadline.startsWith(t.value)
            }
        }
        else -> r.enumTags[t.key].orEmpty().any { it.lowercase() == t.value }
    }

    companion object {
        fun matchesAttention(r: BoardRow, target: String, me: String?, isOwner: Boolean): Boolean {
            val waiting = r.enumTags["waiting"].orEmpty().filterNot { it.equals("none", ignoreCase = true) }
            if (target.equals("me", ignoreCase = true)) {
                val byId = !me.isNullOrBlank() && (
                    r.assignees.any { it.equals(me, ignoreCase = true) } ||
                        waiting.any { it.equals(me, ignoreCase = true) }
                    )
                val byRole = (isOwner && waiting.any { it.equals("owner", ignoreCase = true) }) ||
                    waiting.any { it.equals("human", ignoreCase = true) }
                return byId || byRole
            }
            return r.assignees.any { it.equals(target, ignoreCase = true) } ||
                waiting.any { it.equals(target, ignoreCase = true) }
        }
    }

    /** `p1`, `P0..P2` */
    private fun prioIn(p: Int, v: String): Boolean {
        val parts = v.split("..").map { it.removePrefix("p").toIntOrNull() }
        return when (parts.size) {
            1 -> parts[0] == p
            2 -> (parts[0] ?: 0) <= p && p <= (parts[1] ?: 4)
            else -> false
        }
    }

    /** Toggle one exact term in the text (used by the filter chips). */
    fun toggle(term: String): String {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return (if (term in words) words - term else words + term).joinToString(" ")
    }

    fun has(term: String) = term in text.trim().split(Regex("\\s+"))
}
