package space.ditto.server.core

import io.ktor.client.HttpClient
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

expect fun getEnv(name: String): String?

expect fun createHttpClient(): HttpClient

expect fun readFileBytes(path: String): ByteArray?

expect fun fileExists(path: String): Boolean

@OptIn(ExperimentalTime::class)
fun currentEpochMillis(): Long = Clock.System.now().toEpochMilliseconds()
