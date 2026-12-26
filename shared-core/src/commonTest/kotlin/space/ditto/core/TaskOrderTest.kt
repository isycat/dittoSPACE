package space.ditto.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TaskOrderTest {
    private fun check(above: String?, below: String?): String {
        val rank = TaskOrder.between(above, below)
        assertTrue(above == null || above < rank, "$rank is not after $above")
        assertTrue(below == null || rank < below, "$rank is not before $below")
        return rank
    }

    @Test
    fun rankedTasksComeFirstAndTheOthersFollowById() {
        val tasks = listOf("CAD-2" to null, "CAD-1" to "", "CAD-9" to "b", "CAD-8" to "a")
        assertEquals(listOf("CAD-8", "CAD-9", "CAD-1", "CAD-2"), tasks.sortedBy { (id, rank) -> TaskOrder.key(id, rank) }.map { it.first })
    }

    @Test
    fun aRankFitsBetweenAnyTwo() {
        listOf(
            null to null, null to "a", null to "1", null to "10", null to "-V", null to "~CAD-1", "z" to null, "zi" to "zl", "y" to "z",
            "a" to "aV", "a" to "a1", "~CAD-14" to "~CAD-140", "~CAD-14" to "~CAD-14-V", "~CAD-139" to "~CAD-140", "800" to "~CAD-1", "g00" to "gm5",
        ).forEach { (above, below) -> check(above, below) }
    }

    @Test
    fun manyMovesStayInOrderAndShort() {
        val random = Random(1)
        repeat(20) {
            val keys = (1..30).map { TaskOrder.key("CAD-$it", null) }.sorted().toMutableList()
            repeat(400) {
                keys.removeAt(random.nextInt(keys.size))
                val at = random.nextInt(keys.size + 1)
                keys.add(at, check(keys.getOrNull(at - 1), keys.getOrNull(at)))
            }
            assertTrue(keys.all { it.length < 40 }, keys.maxBy { it.length })
        }
        var top: String? = null
        repeat(60) { top = check(null, top) }
        assertTrue(top!!.length < 40, top)
        var end = TaskOrder.key("CAD-1", null)
        repeat(60) { end = check(end, null) }
        assertTrue(end.length < 40, end)
    }
}
