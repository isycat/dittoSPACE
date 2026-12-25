package space.ditto.server.core

import kotlinx.coroutines.test.runTest
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.RoadmapService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RoadmapOrderTest {
    private val service = RoadmapService()

    private suspend fun add(title: String, section: String = "Next") =
        service.create(project = "demo", slug = title, title = title, section = section, target = "", bodyMd = "", actorId = "sam")

    private suspend fun move(slug: String, before: String? = null, after: String? = null, section: String? = null) = service.update(
        project = "demo", slug = slug, baseSha = null, actorId = "sam", title = null, section = section, state = null,
        target = null, rank = null, bodyMd = null, note = null, rankBefore = before, rankAfter = after,
    )

    private suspend fun order() = service.list("demo").joinToString(" ") { it.slug }

    /** The sections as the roadmap page groups them. */
    private suspend fun grouped() = service.list("demo").groupBy { it.section }.entries.joinToString("; ") { (s, es) -> "$s: " + es.joinToString(" ") { it.slug } }

    @Test
    fun entriesGoWhereTheyAreDropped() = runTest {
        listOf("a", "b", "c", "d").forEach { add(it) }
        move("d", before = "b")
        assertEquals("a d b c", order())
        move("a", after = "c")
        assertEquals("d b c a", order())
        move("a", before = "d")
        assertEquals("a d b c", order())
        // Many moves into the same gap still find a place.
        repeat(8) {
            move("c", before = "d")
            assertEquals("a c d b", order())
            move("b", before = "c")
            assertEquals("a b c d", order())
            move("d", after = "a")
            move("c", after = "b")
            move("c", before = "d")
            move("b", after = "d")
            move("c", after = "d")
            assertEquals("a d c b", order())
        }
    }

    @Test
    fun sectionsStayInPlaceWhenTheirFirstEntryMoves() = runTest {
        add("a1", "A"); add("b1", "B"); add("a2", "A"); add("a3", "A")
        move("a1", after = "a2")
        assertEquals("A: a2 a1 a3; B: b1", grouped())
        move("a2", before = "b1", section = "B")
        assertEquals("A: a1 a3; B: a2 b1", grouped())
    }

    @Test
    fun aMissingNeighbourIsRefused() = runTest {
        add("a")
        assertFailsWith<BacklogException> { move("a", before = "gone") }
    }
}
