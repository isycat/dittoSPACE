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
}
