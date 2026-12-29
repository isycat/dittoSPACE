package space.ditto.core

import kotlin.test.Test
import kotlin.test.assertEquals

class ChatMentionsTest {
    @Test
    fun parsesGroupsAndIgnoresCodeSpans() {
        val text = "Use `@owners`, `@all`, or `@all-coordinators`:\n```\n@all @all-runtimes\n```\nping @Owners and @All-Agents"
        assertEquals(
            listOf(ChatMentions.GROUP_OWNERS, ChatMentions.GROUP_ALL_COORDINATORS),
            ChatMentions.parseGroups(text),
        )
    }

    @Test
    fun ignoresEmailsAndStrayBackticks() {
        val text = "don`t fail a@owners.com\n@owners check this"
        assertEquals(listOf(ChatMentions.GROUP_OWNERS), ChatMentions.parseGroups(text))
    }

    @Test
    fun aCopiedWakeLineMentionsNobody() {
        for (start in listOf("[wake]", "[dittoSPACE wake]")) {
            val line = "$start(https://hub.test/chat/garden/3?wake_id=w_7): sam @owners in #garden: \"@all look\""
            assertEquals(emptyList(), ChatMentions.parseGroups(line))
            assertEquals(listOf(ChatMentions.GROUP_ALL), ChatMentions.parseGroups("> $line\n@all see above"))
        }
        assertEquals(listOf(ChatMentions.GROUP_ALL), ChatMentions.parseGroups("[wake](https://hub.test) @all"))
    }
}
