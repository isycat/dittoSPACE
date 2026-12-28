package space.ditto.server.core

import kotlinx.coroutines.test.runTest
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ItemOrderTest {
    private val store = InMemoryBacklogStore()
    private val service = BacklogService(store)

    private suspend fun add(id: String, state: String = "ready", priority: String = "p2", rank: String = "") =
        store.saveItem(ItemRecord(id = id, project = "demo", title = id, state = state, priority = priority, rank = rank))

    private suspend fun move(id: String, before: String? = null, after: String? = null, state: String? = null, priority: String? = null) =
        service.updateItem("demo", id, "sam", state = state, priority = priority, actorRole = "contributor", rankBefore = before, rankAfter = after)

    private suspend fun lane(state: String = "ready") = store.listItems("demo").filter { it.state == state }
        .sortedWith(compareBy({ it.priority }, { it.orderKey }, { it.id })).joinToString(" ") { it.id }

    @Test
    fun itemsGoWhereTheyAreDroppedAndOthersAreNotChanged() = runTest {
        listOf("D-1", "D-2", "D-3", "D-4").forEach { add(it) }
        move("D-4", before = "D-2")
        assertEquals("D-1 D-4 D-2 D-3", lane())
        move("D-1", after = "D-3")
        assertEquals("D-4 D-2 D-3 D-1", lane())
        assertEquals(listOf("D-2", "D-3"), store.listItems("demo").filter { it.rank.isEmpty() }.map { it.id }.sorted())
    }

    @Test
    fun aMoveToAnotherStateAndPriorityLandsBetweenItsNewNeighbours() = runTest {
        add("D-1", "inbox", "p3"); add("D-2", priority = "p1"); add("D-3"); add("D-4"); add("D-5", "blocked")
        move("D-1", before = "D-4", state = "ready", priority = "P2")
        assertEquals("D-2 D-3 D-1 D-4", lane())
    }

    @Test
    fun itemsWithTheSameRankCanBeSeparated() = runTest {
        add("D-1", rank = "i"); add("D-2", rank = "i"); add("D-3", rank = "i"); add("D-4", rank = "j"); add("D-5")
        move("D-5", after = "D-1")
        assertEquals("D-1 D-5 D-2 D-3 D-4", lane())
    }

    @Test
    fun aMissingNeighbourIsRefused() = runTest {
        add("D-1")
        assertFailsWith<BacklogException> { move("D-1", before = "gone") }
    }
}
