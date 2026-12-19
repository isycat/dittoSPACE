package space.ditto.ai

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class AiModelsTest {
    @Test
    fun roundTripsCoordinatorDto() {
        val c = CoordinatorDto(
            id = "dittospace-antigravity",
            project = "dittospace",
            runtime = "antigravity",
            subscriptions = listOf("host"),
        )
        val encoded = Json.encodeToString(c)
        assertEquals(c, Json.decodeFromString<CoordinatorDto>(encoded))
    }
}
