package space.ditto.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * AI / robot coordinator add-on DTOs. Strictly isolated from :shared-core
 * so dittoSPACE core can run with zero AI module contamination.
 */

@Serializable
data class CoordinatorDto(
    val id: String,
    val project: String,
    val runtime: String,
    val route: String = "",
    val status: String = "idle",
    val enabled: Boolean = true,
    val subscriptions: List<String> = emptyList(),
    val note: String = "",
    @SerialName("pause_reason") val pauseReason: String = "",
)

@Serializable
data class AiStatusDto(
    val enabled: Boolean = true,
    val module: String = "server-ai",
    val coordinators: Int = 0,
)
