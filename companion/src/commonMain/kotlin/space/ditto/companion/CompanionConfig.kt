package space.ditto.companion

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import space.ditto.server.core.CoreJson
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.getEnv
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

const val COMPANION_VERSION = "0.2.0-native"
const val DEFAULT_LOCAL_PORT = 18470

enum class ServerKind {
    REMOTE,
    LOCAL,
}

@Serializable
data class ServerProfile(
    val id: String,
    val name: String,
    val kind: ServerKind = ServerKind.REMOTE,
    /** Remote server base URL (e.g. https://tracker.example.com). Only used when kind == REMOTE. */
    val url: String = "",
    /** Local data vault directory path. Only used when kind == LOCAL. */
    @SerialName("vault_dir") val vaultDir: String = "",
    /** Loopback port for local vault server (always binds strictly to 127.0.0.1). */
    val port: Int = DEFAULT_LOCAL_PORT,
    /** Local vaults only: exposes the `/mcp` endpoint (with OAuth) so MCP clients can connect. ON for a new server. */
    @SerialName("mcp_enabled") val mcpEnabled: Boolean = true,
    /** Local vaults only: runs the AI management modules (robots, lawbook, wakes, deliveries). Default OFF. */
    @SerialName("ai_enabled") val aiEnabled: Boolean = false,
    /** Local vaults only: takes time from ActivityWatch and shows it on this server's pages. */
    @SerialName("activitywatch_enabled") val activityWatchEnabled: Boolean = false,
) {
    fun browserUrl(): String = when (kind) {
        ServerKind.LOCAL -> "http://127.0.0.1:${port.coerceIn(1024, 65535)}"
        ServerKind.REMOTE -> url.trim().trimEnd('/')
    }

    fun subtitle(): String = when (kind) {
        ServerKind.LOCAL -> "Local · 127.0.0.1:${port.coerceIn(1024, 65535)}"
        ServerKind.REMOTE -> url.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
    }
}

@Serializable
data class QuietConfig(
    @SerialName("auto_steam") val autoSteam: Boolean = true,
    @SerialName("no_game_watch") val noGameWatch: Boolean = false,
    val games: List<String> = emptyList(),
    @SerialName("cooldown_minutes") val cooldownMinutes: Int = 10,
    @SerialName("afk_after_minutes") val afkAfterMinutes: Int = 30,
    val manualOn: Boolean = false,
    @SerialName("manual_until_epoch_ms") val manualUntilEpochMs: Long = 0L,
) {
    /** Turned on by hand and, if for a time, not over yet. */
    fun isManuallyOn(nowEpochMs: Long): Boolean = manualOn && (manualUntilEpochMs == 0L || manualUntilEpochMs > nowEpochMs)
}

@Serializable
data class FirebasePublicConfig(
    @SerialName("project_id") val projectId: String = "",
    val database: String = "",
    @SerialName("api_key") val apiKey: String = "",
)

@Serializable
data class CodexConfig(
    val exe: String = "",
    val cwd: String = "",
    @SerialName("approval_policy") val approvalPolicy: String = "",
    @SerialName("config_path") val configPath: String = "",
)

@Serializable
data class RuntimeConfig(
    val id: String = "",
    val name: String = "",
    val exe: String = "",
    val args: List<String> = emptyList(),
    val dir: String = "",
    val match: String = "",
    @SerialName("keep_running") val keepRunning: Boolean = false,
    val heavy: Boolean = false,
)

/**
 * All AI integration settings live in this nested block so toggling [CompanionConfig.aiEnabled]
 * off and back on NEVER loses any device, Firebase, quiet-mode, CLI, or runtime configuration.
 */
@Serializable
data class AiIntegrationConfig(
    val device: String = "",
    val firebase: FirebasePublicConfig = FirebasePublicConfig(),
    val quiet: QuietConfig = QuietConfig(),
    val codex: CodexConfig = CodexConfig(),
    @SerialName("antigravity_agentapi") val antigravityAgentApi: String = "",
    /** Wakes robots whose conversations run in Google's cloud, through Google's own program. Default OFF. */
    @SerialName("antigravity_cloud") val antigravityCloud: Boolean = false,
    @SerialName("claude_dirs") val claudeDirs: Map<String, String> = emptyMap(),
    val cli: Map<String, String> = emptyMap(),
    val runtimes: List<RuntimeConfig> = emptyList(),
    val paused: Boolean = false,
)

@Serializable
data class CompanionConfig(
    val version: Int = 2,
    /** Selected server ID, or empty string `""` when NO active server is selected. */
    @SerialName("active_server") val activeServerId: String = "",
    val servers: List<ServerProfile> = emptyList(),
    /** Wakes robot apps on this PC and shows their tray items. [ai] keeps its settings when this is false. */
    @SerialName("ai_enabled") val aiEnabled: Boolean = false,
    /** Launches dittoSPACE companion (and active server if local) on Windows sign-in. Default OFF. */
    @SerialName("launch_on_startup") val launchOnStartup: Boolean = false,
    /** Shows the inline server switcher in the tray popup menu. Default OFF. */
    @SerialName("show_servers_in_tray") val showServersInTray: Boolean = false,
    @SerialName("activity_plugin_port") val activityPluginPort: Int = space.ditto.server.core.local.DEFAULT_ACTIVITY_PLUGIN_PORT,
    val ai: AiIntegrationConfig = AiIntegrationConfig(),
) {
    /** The server that Restart asks for a newer build: the active one if it is remote, else the first remote one. */
    fun updateServer(): String? {
        val remotes = servers.filter { it.kind == ServerKind.REMOTE && it.browserUrl().startsWith("https://") }
        return (remotes.firstOrNull { it.id == activeServerId } ?: remotes.firstOrNull())?.browserUrl()
    }

    /** The endpoint ActivityWatch pushes to runs while any local vault has ActivityWatch on. */
    fun takesActivity(): Boolean = servers.any { it.kind == ServerKind.LOCAL && it.activityWatchEnabled }

    fun activeServer(): ServerProfile? =
        if (activeServerId.isBlank()) null
        else servers.firstOrNull { it.id == activeServerId }
}

/**
 * Resolves all companion storage paths strictly inside `~/.dittospace/` (`%USERPROFILE%\.dittospace` on Windows).
 */
@OptIn(ExperimentalNativeApi::class)
object CompanionPaths {
    private val SEP = if (Platform.osFamily == OsFamily.WINDOWS) '\\' else '/'

    fun homeDir(): String {
        val raw = getEnv("USERPROFILE")?.takeIf { it.isNotBlank() }
            ?: getEnv("HOME")?.takeIf { it.isNotBlank() }
            ?: "."
        return raw.trimEnd('/', '\\')
    }

    fun rootDir(): String = "${homeDir()}$SEP.dittospace"
    fun configJsonPath(): String = "${rootDir()}${SEP}companion.json"
    fun legacyYamlPath(): String = "${rootDir()}${SEP}companion.yaml"
    fun logsDir(): String = "${rootDir()}${SEP}logs"
    fun logFilePath(): String = "${logsDir()}${SEP}companion.log"
    fun defaultVaultDir(): String = "${rootDir()}${SEP}local-vault"
    fun activityDir(): String = "${rootDir()}${SEP}activity"
    /** Stays empty: programs that look for a project where they start find none here. */
    fun emptyDir(): String = "${rootDir()}${SEP}empty"
    fun codexWakesDir(): String = "${rootDir()}${SEP}codex-wakes"
    fun codexHooksPath(): String = (getEnv("CODEX_HOME")?.takeIf { it.isNotBlank() } ?: "${homeDir()}$SEP.codex") + "${SEP}hooks.json"
}

object CompanionConfigStore {
    fun load(
        jsonPath: String = CompanionPaths.configJsonPath(),
        legacyYamlPath: String = CompanionPaths.legacyYamlPath(),
    ): CompanionConfig {
        val jsonBytes = readFileBytes(jsonPath)
        if (jsonBytes != null) {
            val parsed = runCatching {
                val text = jsonBytes.decodeToString()
                keepMcpAsItWas(CoreJson.decodeFromString<CompanionConfig>(text), CoreJson.parseToJsonElement(text).jsonObject)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        val legacyBytes = readFileBytes(legacyYamlPath)
        if (legacyBytes != null) {
            val migrated = migrateLegacyYaml(legacyBytes.decodeToString())
            save(migrated, jsonPath)
            return migrated
        }
        return CompanionConfig()
    }

    /** MCP was part of the AI switch before it had one of its own, so a server saved without `mcp_enabled` keeps what it had. */
    private fun keepMcpAsItWas(config: CompanionConfig, saved: JsonObject): CompanionConfig {
        val servers = saved["servers"]?.jsonArray ?: return config
        return config.copy(
            servers = config.servers.mapIndexed { i, server ->
                if ("mcp_enabled" in servers[i].jsonObject) server else server.copy(mcpEnabled = server.aiEnabled)
            },
        )
    }

    fun save(
        config: CompanionConfig,
        jsonPath: String = CompanionPaths.configJsonPath(),
    ): Boolean {
        val pretty = CoreJson.encodeToString(CompanionConfig.serializer(), config)
        return writeFileBytes(jsonPath, (pretty + "\n").encodeToByteArray())
    }

    /**
     * Non-destructively migrates a legacy `companion.yaml` (single `backend:` + AI fields)
     * into the multi-server [CompanionConfig] preserving every existing setting.
     */
    fun migrateLegacyYaml(yaml: String): CompanionConfig {
        var backend = ""
        var device = ""
        var fbProject = ""
        var fbDb = ""
        var fbKey = ""
        var autoSteam = true
        var noGameWatch = false
        var cooldownMin = 10
        var afkMin = 30
        var codexExe = ""
        var codexCwd = ""
        var codexApproval = ""
        var codexConfig = ""
        var agAgentApi = ""
        val games = mutableListOf<String>()
        val claudeDirs = linkedMapOf<String, String>()
        val cli = linkedMapOf<String, String>()

        var section = ""
        var subSection = ""

        fun unquote(s: String): String {
            val t = s.trim()
            if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"')) || (t.startsWith('\'') && t.endsWith('\'')))) {
                return t.substring(1, t.length - 1)
            }
            return t
        }

        fun parseDurationMinutes(raw: String, fallback: Int): Int {
            val s = raw.trim().lowercase()
            Regex("(\\d+)h").find(s)?.groupValues?.get(1)?.toIntOrNull()?.let { h ->
                val m = Regex("(\\d+)m").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                return h * 60 + m
            }
            Regex("(\\d+)m").find(s)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            return s.toIntOrNull() ?: fallback
        }

        for (rawLine in yaml.lineSequence()) {
            val cleaned = rawLine.substringBefore('#')
            val trimmed = cleaned.trim()
            if (trimmed.isEmpty()) continue
            val indent = rawLine.takeWhile { it == ' ' }.length

            if (indent == 0) {
                subSection = ""
                val colon = trimmed.indexOf(':')
                if (colon <= 0) continue
                val key = trimmed.substring(0, colon).trim()
                val value = unquote(trimmed.substring(colon + 1))
                section = key
                when (key) {
                    "backend" -> backend = value
                    "device" -> device = value
                }
            } else {
                if (section == "quiet" && subSection == "games" && trimmed.startsWith("- ")) {
                    val g = unquote(trimmed.removePrefix("- "))
                    if (g.isNotEmpty()) games += g
                    continue
                }
                val colon = trimmed.indexOf(": ").takeIf { it > 0 }
                    ?: if (trimmed.endsWith(':')) trimmed.length - 1 else -1
                if (colon <= 0) continue
                val key = unquote(trimmed.substring(0, colon))
                val value = if (colon + 1 < trimmed.length) unquote(trimmed.substring(colon + 1)) else ""
                when (section) {
                    "firebase" -> when (key) {
                        "project_id" -> fbProject = value
                        "database" -> fbDb = value
                        "api_key" -> fbKey = value
                    }
                    "quiet" -> when (key) {
                        "auto_steam" -> autoSteam = value.equals("true", ignoreCase = true)
                        "no_game_watch" -> noGameWatch = value.equals("true", ignoreCase = true)
                        "cooldown" -> cooldownMin = parseDurationMinutes(value, 10)
                        "afk_after" -> afkMin = parseDurationMinutes(value, 30)
                        "games" -> subSection = "games"
                    }
                    "codex" -> when (key) {
                        "exe" -> codexExe = value
                        "cwd" -> codexCwd = value
                        "approval_policy" -> codexApproval = value
                        "config_path" -> codexConfig = value
                    }
                    "antigravity" -> when (key) {
                        "agentapi" -> agAgentApi = value
                    }
                    "claude_dirs" -> if (key.isNotEmpty() && value.isNotEmpty()) claudeDirs[key] = value
                    "cli" -> if (key.isNotEmpty() && value.isNotEmpty()) cli[key] = value
                }
            }
        }

        val servers = mutableListOf<ServerProfile>()
        var activeId = ""
        if (backend.isNotBlank()) {
            val host = backend.removePrefix("https://").removePrefix("http://").substringBefore('/').ifBlank { "remote" }
            val id = "remote-" + host.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "default" }
            servers += ServerProfile(
                id = id,
                name = host,
                kind = ServerKind.REMOTE,
                url = backend.trimEnd('/'),
            )
            activeId = id
        }

        val hasAi = device.isNotBlank() || fbProject.isNotBlank() || codexExe.isNotBlank() || claudeDirs.isNotEmpty()
        return CompanionConfig(
            version = 2,
            activeServerId = activeId,
            servers = servers,
            aiEnabled = hasAi,
            launchOnStartup = false,
            ai = AiIntegrationConfig(
                device = device,
                firebase = FirebasePublicConfig(projectId = fbProject, database = fbDb, apiKey = fbKey),
                quiet = QuietConfig(
                    autoSteam = autoSteam,
                    noGameWatch = noGameWatch,
                    games = games,
                    cooldownMinutes = cooldownMin,
                    afkAfterMinutes = afkMin,
                ),
                codex = CodexConfig(
                    exe = codexExe,
                    cwd = codexCwd,
                    approvalPolicy = codexApproval,
                    configPath = codexConfig,
                ),
                antigravityAgentApi = agAgentApi,
                claudeDirs = claudeDirs,
                cli = cli,
            ),
        )
    }

    fun slugifyServerId(name: String, existing: List<ServerProfile>): String {
        val base = name.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifEmpty { "server" }
        if (existing.none { it.id == base }) return base
        var n = 2
        while (existing.any { it.id == "$base-$n" }) n++
        return "$base-$n"
    }
}

object CompanionLogger {
    private val lines = mutableListOf<String>()

    fun log(msg: String) {
        val ts = space.ditto.server.core.formatEpochMillisIso(space.ditto.server.core.currentEpochMillis())
        val line = "[$ts] $msg"
        lines += line
        if (lines.size > 400) lines.removeAt(0)
        ensureDir(CompanionPaths.logsDir())
        val existing = readFileBytes(CompanionPaths.logFilePath())?.decodeToString().orEmpty()
        val combined = if (existing.length > 256 * 1024) {
            existing.takeLast(128 * 1024) + "\n" + line + "\n"
        } else {
            existing + line + "\n"
        }
        writeFileBytes(CompanionPaths.logFilePath(), combined.encodeToByteArray())
    }

    fun clearIfNeeded() {
        deleteFile("${CompanionPaths.logsDir()}/.probe")
    }
}
