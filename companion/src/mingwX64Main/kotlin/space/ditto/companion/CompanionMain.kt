package space.ditto.companion

import io.ktor.client.engine.winhttp.WinHttp
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import platform.windows.AllowSetForegroundWindow
import platform.windows.CloseHandle
import platform.windows.CreateMutexW
import platform.windows.CreateWindowExW
import platform.windows.DefWindowProcW
import platform.windows.DestroyIcon
import platform.windows.DestroyWindow
import platform.windows.DispatchMessageW
import platform.windows.ERROR_ALREADY_EXISTS
import platform.windows.FindWindowW
import platform.windows.GetLastError
import platform.windows.GetMessageW
import platform.windows.GetModuleHandleW
import platform.windows.HICON
import platform.windows.HWND
import platform.windows.KillTimer
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.MSG
import platform.windows.NIF_ICON
import platform.windows.NIF_MESSAGE
import platform.windows.NIF_TIP
import platform.windows.NIM_ADD
import platform.windows.NIM_DELETE
import platform.windows.NIM_MODIFY
import platform.windows.NOTIFYICONDATAW
import platform.windows.PostMessageW
import platform.windows.PostQuitMessage
import platform.windows.RegisterClassExW
import platform.windows.SetTimer
import platform.windows.Shell_NotifyIconW
import platform.windows.TranslateMessage
import platform.windows.UINT
import platform.windows.WaitForSingleObject
import platform.windows.WM_APP
import platform.windows.WM_DESTROY
import platform.windows.WM_LBUTTONDBLCLK
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_RBUTTONUP
import platform.windows.WM_TIMER
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import space.ditto.companion.wake.AgyLocator
import space.ditto.companion.wake.AntigravitySender
import space.ditto.companion.wake.AntigravitySetup
import space.ditto.companion.wake.AntigravityState
import space.ditto.companion.wake.CodexCloudSender
import space.ditto.companion.wake.CodexHook
import space.ditto.companion.wake.CodexLocator
import space.ditto.companion.wake.CodexSender
import space.ditto.companion.wake.DeliveryListener
import space.ditto.companion.wake.WakeService
import space.ditto.companion.wake.WakeTarget
import space.ditto.companion.wake.WindowsProcesses
import space.ditto.companion.wake.WindowsTerminals
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.createHttpClient
import space.ditto.server.core.ensureDir
import space.ditto.server.core.fileExists
import space.ditto.server.core.getEnv
import space.ditto.server.core.local.createLocalVaultRuntime
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

private const val WM_TRAY_ICON = WM_APP + 101
private const val QUIET_END_TIMER: ULong = 1u
private const val WM_RESTART = WM_APP + 102

/** Sent by a second start of the exe, which then ends. */
private const val WM_STARTED_AGAIN = WM_APP + 103

/** The first local vault's server answered (lParam 1) or did not (0). wParam is the attempt. */
private const val WM_FIRST_SERVER = WM_APP + 104
private const val FIRST_SERVER_WAIT_MILLIS = 20_000L
private const val TRAY_UID = 1u
private const val RESTART_WAIT_MILLIS = 15_000u
private const val WAIT_OBJECT_0 = 0u
private const val WAIT_ABANDONED = 0x80u

@OptIn(ExperimentalForeignApi::class)
object CompanionApp : PreferencesCallbacks {
    private const val TRAY_CLASS = "DittoSpaceCompanionTrayHost"

    private var config: CompanionConfig = CompanionConfig()
    private val activityStore = space.ditto.server.core.local.LocalActivityStore(CompanionPaths.activityDir())
    private val localServer = LocalServerManager(activityStore)
    private val activityPlugin = ActivityPluginManager(activityStore)
    private var trayHwnd: HWND? = null
    private var restarting = false
    private var pendingUpdateError: String? = null

    /** The local vault that the first-run dialog waits for. It is saved once its server answers. */
    private var firstVault: ServerProfile? = null
    private var firstVaultAttempt = 0uL
    private val restartScope = CoroutineScope(Dispatchers.IO)
    private val wakeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wakes = WakeService(
        scope = wakeScope,
        http = createHttpClient(),
        streamHttp = HttpClient(WinHttp) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = DeliveryListener.SILENCE_MS
            }
        },
        senders = mapOf(
            "codex-app-server" to CodexSender(
                WindowsProcesses,
                CodexLocator(WindowsProcesses) { config.ai.codex.exe }::find,
                COMPANION_VERSION,
                CompanionLogger::log,
                wakeScope,
                CodexHook(CompanionPaths.codexWakesDir()),
            ),
            "codex-cloud" to CodexCloudSender(
                WindowsProcesses,
                WindowsTerminals,
                CodexLocator(WindowsProcesses) { config.ai.codex.exe }::find,
                { CompanionPaths.emptyDir().also(::ensureDir) },
                CompanionLogger::log,
            ),
            "antigravity-sidecar" to AntigravitySender(
                WindowsProcesses,
                CompanionPaths.homeDir(),
                { config.ai.antigravityAgentApi.takeIf { it.isNotBlank() } },
            ),
        ),
        version = COMPANION_VERSION,
        readRefreshToken = { WindowsPlatform.readSecret("refresh_token") },
        saveRefreshToken = { WindowsPlatform.writeSecret("refresh_token", it) },
        log = CompanionLogger::log,
    )
    private val antigravity = AntigravitySetup(
        WindowsTerminals,
        { AgyLocator.find() },
        { CompanionPaths.emptyDir().also(::ensureDir) },
        WindowsProcesses::runInWindow,
        CompanionLogger::log,
        wakeScope,
        PreferencesWindow::refresh,
    )
    private var ignoreNextButtonUp = false
    private var stateIcons: Map<TrayBadge, HICON?> = emptyMap()
    private var iconApp: HICON? = null

    fun run(args: Array<String>) {
        // Must run BEFORE any window/UI call so Windows renders at true native DPI (never blurry DWM scaling).
        WindowsPlatform.initUiRuntime()

        // Optional foreground local server mode for CLI/testing (`--serve-local <vaultDir> [--port 18470] [--no-mcp] [--ai] [--activitywatch]`)
        val serveIdx = args.indexOf("--serve-local")
        if (serveIdx >= 0) {
            val vaultDir = args.getOrNull(serveIdx + 1)?.takeIf { it.isNotBlank() } ?: CompanionPaths.defaultVaultDir()
            val portIdx = args.indexOf("--port")
            val port = portIdx.takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toIntOrNull() } ?: DEFAULT_LOCAL_PORT
            runForegroundLocalServer(
                ServerProfile(
                    id = "cli",
                    name = "",
                    kind = ServerKind.LOCAL,
                    vaultDir = vaultDir,
                    port = port.coerceIn(1024, 65535),
                    mcpEnabled = "--no-mcp" !in args,
                    aiEnabled = "--ai" in args,
                    activityWatchEnabled = "--activitywatch" in args,
                ),
            )
            return
        }

        val mutex = CreateMutexW(null, 1, "Local\\dittoSPACE-companion-single")
        if (GetLastError().toInt() == ERROR_ALREADY_EXISTS) {
            // Started by Restart: the old process still owns the mutex, so wait until it has closed.
            val tookOver = "--restarted" in args &&
                WaitForSingleObject(mutex, RESTART_WAIT_MILLIS) in setOf(WAIT_OBJECT_0, WAIT_ABANDONED)
            if (!tookOver) {
                // Already running. With no servers yet, the running one shows the first-run dialog again.
                FindWindowW(TRAY_CLASS, null)?.let {
                    AllowSetForegroundWindow(UInt.MAX_VALUE) // ASFW_ANY
                    PostMessageW(it, WM_STARTED_AGAIN.toUInt(), 0u, 0)
                }
                if (mutex != null) CloseHandle(mutex)
                return
            }
        }

        try {
            CompanionLogger.log("dittoSPACE companion $COMPANION_VERSION build $COMPANION_BUILD starting")
            config = CompanionConfigStore.load()
            // Sync Windows Run registry with config.launchOnStartup (default OFF).
            WindowsPlatform.setStartupEnabled(config.launchOnStartup)
            // Take pushes from ActivityWatch on 127.0.0.1 if a local vault has it on.
            activityPlugin.syncWith(config.takesActivity(), config.activityPluginPort)
            // Automatically start local server on startup if active server is LOCAL.
            localServer.syncWith(config.activeServer())
            wakes.syncWith(config, isPaired())
            syncCodexHook()

            iconApp = WindowsPlatform.createAppIcon(64, null, tile = true)
            stateIcons = TrayBadge.entries.filter { it.dotRgb != null }.associateWith { WindowsPlatform.createAppIcon(64, it.dotRgb, tile = true) }

            createTrayHost()
            addTrayIcon()
            watchQuietEnd()

            if ("--open-preferences" in args) {
                PreferencesWindow.show(this, PrefsPage.GENERAL, iconApp)
            } else {
                showFirstRun()
            }

            memScoped {
                val msg = alloc<MSG>()
                while (GetMessageW(msg.ptr, null, 0u, 0u) > 0) {
                    TranslateMessage(msg.ptr)
                    DispatchMessageW(msg.ptr)
                }
            }
        } finally {
            removeTrayIcon()
            wakes.stop()
            localServer.stop()
            activityPlugin.stop()
            PreferencesWindow.close()
            iconApp?.let { DestroyIcon(it) }
            stateIcons.values.forEach { icon -> icon?.let { DestroyIcon(it) } }
            if (mutex != null) CloseHandle(mutex)
        }
    }

    /** Asks for the first server whenever there is none, then opens it in the browser. */
    private fun showFirstRun() {
        if (config.servers.isNotEmpty()) return
        ServerEditorDialog.open(
            owner = null,
            initial = ServerProfile(
                id = "",
                name = "Local Vault",
                kind = ServerKind.LOCAL,
                vaultDir = CompanionPaths.defaultVaultDir(),
                port = DEFAULT_LOCAL_PORT,
            ),
            isNew = true,
            firstRun = true,
            onCancel = {
                firstVault = null
                localServer.syncWith(config.activeServer())
            },
        ) { saved ->
            val entry = saved.copy(id = CompanionConfigStore.slugifyServerId(saved.name, config.servers))
            if (entry.kind == ServerKind.REMOTE) addAndOpen(entry) else startFirstVault(entry)
        }
    }

    private fun startFirstVault(vault: ServerProfile) {
        firstVault = vault
        val attempt = ++firstVaultAttempt
        localServer.syncWith(vault)
        val url = localServer.activeUrl() ?: return firstVaultAnswered(false)
        val hwnd = trayHwnd
        restartScope.launch {
            val up = waitUntilUp(url, FIRST_SERVER_WAIT_MILLIS)
            PostMessageW(hwnd, WM_FIRST_SERVER.toUInt(), attempt, if (up) 1 else 0)
        }
    }

    private fun firstVaultAnswered(up: Boolean) {
        val vault = firstVault ?: return
        firstVault = null
        if (up) {
            ServerEditorDialog.finish()
            addAndOpen(vault)
        } else {
            CompanionLogger.log("first run: no answer from ${vault.browserUrl()}, ${localServer.lastError ?: "timed out"}")
            localServer.syncWith(config.activeServer())
            ServerEditorDialog.startFailed("No answer on port ${vault.port}. Try another port.")
        }
    }

    private fun addAndOpen(server: ServerProfile) {
        updateConfig { it.copy(servers = it.servers + server, activeServerId = server.id) }
        openServer(server)
    }

    /** Codex runs this app's hook while wakes are on. Only a change is written, because Codex reviews changed hooks again. */
    private fun syncCodexHook() {
        val path = CompanionPaths.codexHooksPath()
        if (!fileExists(path.substringBeforeLast('\\'))) return // no Codex on this PC
        try {
            val exe = WindowsPlatform.currentExecutablePath().takeIf { WakeTarget.of(config, isPaired()) != null }
            val next = CodexHook.configure(readFileBytes(path)?.decodeToString(), exe) ?: return
            if (!writeFileBytes(path, next.encodeToByteArray())) throw IllegalStateException("cannot write the file")
            CompanionLogger.log(if (exe == null) "codex hook: removed" else "codex hook: added; Codex asks you to review it once")
        } catch (e: Exception) {
            CompanionLogger.log("codex hook: $path was left as it is: ${e.message}")
        }
    }

    private fun runForegroundLocalServer(profile: ServerProfile) {
        val webDirOverride = getEnv("DS_WEB_DIR")?.takeIf { it.isNotBlank() }
        val runtime = createLocalVaultRuntime(
            vaultDir = profile.vaultDir,
            port = profile.port,
            version = COMPANION_VERSION,
            webDir = webDirOverride,
            embeddedWebReader = EmbeddedWebAssets::read,
        )
        embeddedServer(CIO, host = "127.0.0.1", port = profile.port) {
            configureCoreServer(runtime.config, localServerPlugins(profile, runtime, activityStore), runtime)
        }.start(wait = true)
    }

    private fun createTrayHost() = memScoped {
        val hInst = GetModuleHandleW(null)
        val wc = alloc<WNDCLASSEXW>()
        wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
        wc.lpfnWndProc = staticCFunction(::trayHostWndProc)
        wc.hInstance = hInst
        wc.lpszClassName = TRAY_CLASS.wcstr.ptr
        RegisterClassExW(wc.ptr)
        trayHwnd = CreateWindowExW(
            0u,
            TRAY_CLASS,
            "dittoSPACE",
            0u,
            0,
            0,
            0,
            0,
            null,
            null,
            hInst,
            null,
        )
    }

    private fun currentTrayIcon(): HICON? =
        stateIcons[TrayMenuBuilder.badge(config, localServer.lastError, space.ditto.server.core.currentEpochMillis())] ?: iconApp

    /** Quiet mode for a time ends by itself, so the icon has to change then. */
    private fun watchQuietEnd() {
        val hwnd = trayHwnd ?: return
        val left = config.ai.quiet.manualUntilEpochMs - space.ditto.server.core.currentEpochMillis()
        if (config.ai.quiet.manualOn && left > 0) SetTimer(hwnd, QUIET_END_TIMER, left.coerceAtMost(Int.MAX_VALUE.toLong()).toUInt() + 500u, null)
        else KillTimer(hwnd, QUIET_END_TIMER)
    }

    private fun currentTrayTooltip(): String {
        val active = config.activeServer()
        return when {
            restarting -> "dittoSPACE — Restarting…"
            active == null -> "dittoSPACE — No active server"
            active.kind == ServerKind.LOCAL -> "dittoSPACE — ${active.name} (${active.browserUrl()})"
            else -> "dittoSPACE — ${active.name}"
        }.take(120)
    }

    private fun addTrayIcon() = updateTrayIcon(NIM_ADD.toUInt())

    private fun refreshTrayIcon() {
        updateTrayIcon(NIM_MODIFY.toUInt())
        watchQuietEnd()
    }

    private fun updateTrayIcon(action: UInt) {
        memScoped {
            val h = trayHwnd ?: return
            val nid = alloc<NOTIFYICONDATAW>()
            nid.cbSize = sizeOf<NOTIFYICONDATAW>().toUInt()
            nid.hWnd = h
            nid.uID = TRAY_UID
            nid.uFlags = (NIF_MESSAGE or NIF_ICON or NIF_TIP).toUInt()
            nid.uCallbackMessage = WM_TRAY_ICON.toUInt()
            nid.hIcon = currentTrayIcon()
            val tip = currentTrayTooltip()
            for (i in tip.indices) {
                if (i >= 127) break
                nid.szTip[i] = tip[i].code.toUShort()
            }
            nid.szTip[minOf(tip.length, 127)] = 0u
            Shell_NotifyIconW(action, nid.ptr)
        }
    }

    private fun removeTrayIcon() {
        memScoped {
            val h = trayHwnd ?: return
            val nid = alloc<NOTIFYICONDATAW>()
            nid.cbSize = sizeOf<NOTIFYICONDATAW>().toUInt()
            nid.hWnd = h
            nid.uID = TRAY_UID
            Shell_NotifyIconW(NIM_DELETE.toUInt(), nid.ptr)
        }
    }

    internal fun handleTrayMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        if (msg.toInt() == WM_TIMER && wParam == QUIET_END_TIMER) {
            refreshTrayIcon()
            return 0
        }
        if (msg.toInt() == WM_TRAY_ICON) {
            when (lParam.toInt()) {
                WM_LBUTTONDBLCLK -> {
                    // Double-clicking the tray icon opens the default browser for the active server.
                    // The button-up that ends the double-click must not open the popup again.
                    ignoreNextButtonUp = true
                    TrayPopupWindow.hide()
                    openActiveServer()
                    return 0
                }
                WM_LBUTTONUP, WM_RBUTTONUP -> {
                    if (ignoreNextButtonUp && lParam.toInt() == WM_LBUTTONUP) {
                        ignoreNextButtonUp = false
                        return 0
                    }
                    // Pressing the tray icon takes focus from an open popup, which closes it: leave it closed.
                    if (TrayPopupWindow.wasJustDismissed()) return 0
                    if (TrayPopupWindow.isVisible()) {
                        TrayPopupWindow.hide()
                    } else {
                        val menu = TrayMenuBuilder.build(
                            config = config,
                            localServerRunning = localServer.isRunning(),
                            localServerError = localServer.lastError,
                            paired = WindowsPlatform.hasPairingCreds(),
                            nowEpochMs = space.ditto.server.core.currentEpochMillis(),
                            formatClock = WindowsPlatform::formatLocalClock,
                        )
                        TrayPopupWindow.show(menu, ::dispatchAction)
                    }
                    return 0
                }
            }
        }
        if (msg.toInt() == WM_STARTED_AGAIN) {
            showFirstRun()
            return 0
        }
        if (msg.toInt() == WM_FIRST_SERVER) {
            if (wParam == firstVaultAttempt) firstVaultAnswered(lParam != 0L)
            return 0
        }
        if (msg.toInt() == WM_RESTART) {
            val err = pendingUpdateError
            pendingUpdateError = null
            if (err != null) {
                restarting = false
                refreshTrayIcon()
                ConfirmDialog.ask(
                    owner = PreferencesWindow.visibleHwnd(),
                    title = "Update could not be installed",
                    text = "dittoSPACE could not check for or install an update:\n$err\n\nRestart with the current build anyway?",
                    action = "Restart anyway",
                    kind = ButtonKind.MAIN,
                ) {
                    finishRestartNow()
                }
                return 0
            }
            finishRestartNow()
            return 0
        }
        if (msg.toInt() == WM_DESTROY) {
            PostQuitMessage(0)
            return 0
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    private fun dispatchAction(action: TrayAction) {
        when (action) {
            TrayAction.OpenActiveServer -> openActiveServer()
            is TrayAction.SelectServer -> updateConfig { it.copy(activeServerId = action.serverId) }
            TrayAction.OpenPreferences -> PreferencesWindow.show(this, PrefsPage.GENERAL, iconApp)
            TrayAction.ToggleQuiet -> updateConfig {
                it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(manualOn = !it.ai.quiet.manualOn, manualUntilEpochMs = 0L)))
            }
            TrayAction.SetQuietOff -> updateConfig {
                it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(manualOn = false, manualUntilEpochMs = 0L)))
            }
            TrayAction.SetQuietOn -> updateConfig {
                it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(manualOn = true, manualUntilEpochMs = 0L)))
            }
            is TrayAction.QuietForHours -> updateConfig {
                val until = space.ditto.server.core.currentEpochMillis() + action.hours * 3_600_000L
                it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(manualOn = true, manualUntilEpochMs = until)))
            }
            TrayAction.ToggleAutoSteam -> updateConfig {
                it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(autoSteam = !it.ai.quiet.autoSteam)))
            }
            TrayAction.TogglePauseWakes -> updateConfig {
                it.copy(ai = it.ai.copy(paused = !it.ai.paused))
            }
            TrayAction.OpenAppsSettings -> PreferencesWindow.show(this, PrefsPage.AI, iconApp)
            TrayAction.OpenWebApps -> {
                val url = config.activeServer()?.browserUrl()
                if (!url.isNullOrBlank()) {
                    WindowsPlatform.openUrl("$url/#/settings")
                } else {
                    PreferencesWindow.show(this, PrefsPage.AI, iconApp)
                }
            }
            TrayAction.OpenLogs -> openLogsDir()
            TrayAction.Restart -> restart()
            TrayAction.Unpair -> unpair()
            TrayAction.Quit -> {
                trayHwnd?.let { DestroyWindow(it) }
            }
        }
    }

    private fun finishRestartNow() {
        localServer.stop()
        WindowsPlatform.restartSelf()
        trayHwnd?.let { DestroyWindow(it) }
    }

    /** Installs a newer build from GitHub Releases if available, then starts again. Tells the user if the update check fails. */
    private fun restart() {
        if (restarting) return
        restarting = true
        pendingUpdateError = null
        refreshTrayIcon()
        val hwnd = trayHwnd
        restartScope.launch {
            val outcome = SelfUpdate.checkAndInstall()
            CompanionLogger.log("update: ${outcome.logLine}")
            if (outcome is UpdateOutcome.Failed) {
                pendingUpdateError = outcome.reason
            }
            PostMessageW(hwnd, WM_RESTART.toUInt(), 0u, 0)
        }
    }

    // ---- PreferencesCallbacks ----

    override fun currentConfig(): CompanionConfig = config

    override fun updateConfig(transform: (CompanionConfig) -> CompanionConfig) {
        val prev = config
        val next = transform(prev)
        config = next
        CompanionConfigStore.save(next)
        if (prev.launchOnStartup != next.launchOnStartup) {
            WindowsPlatform.setStartupEnabled(next.launchOnStartup)
        }
        activityPlugin.syncWith(next.takesActivity(), next.activityPluginPort)
        localServer.syncWith(next.activeServer())
        wakes.syncWith(next, isPaired())
        syncCodexHook()
        refreshTrayIcon()
        PreferencesWindow.refresh()
    }

    override fun isLocalRunning(): Boolean = localServer.isRunning()

    override fun localError(): String? = localServer.lastError

    override fun isPaired(): Boolean = WindowsPlatform.hasPairingCreds()

    override fun openActiveServer() {
        val active = config.activeServer()
        if (active == null) {
            PreferencesWindow.show(this, PrefsPage.SERVERS, iconApp)
            return
        }
        openServer(active)
    }

    override fun openServer(server: ServerProfile) {
        if (server.kind == ServerKind.LOCAL) {
            localServer.syncWith(server)
        }
        val url = server.browserUrl()
        if (url.isNotBlank()) {
            WindowsPlatform.openUrl(url)
        }
    }

    override fun antigravityState(): AntigravityState {
        if (antigravity.state == AntigravityState.UNKNOWN) antigravity.refresh()
        return antigravity.state
    }

    override fun checkAntigravity() = antigravity.refresh()

    override fun setUpAntigravity() = antigravity.open()

    override fun openAntigravityDownload() = WindowsPlatform.openUrl("https://antigravity.google/product/antigravity-cli")

    override fun openLogsDir() {
        WindowsPlatform.openDirectory(CompanionPaths.logsDir())
    }

    override fun unpair() {
        ConfirmDialog.ask(
            owner = PreferencesWindow.visibleHwnd(),
            title = "Unpair dittoSPACE",
            text = "Remove saved pairing credentials from Windows Credential Manager?",
            action = "Unpair",
        ) {
            WindowsPlatform.clearPairingCreds()
            wakes.syncWith(config, isPaired())
            syncCodexHook()
            CompanionLogger.log("Cleared pairing credentials from Windows Credential Manager")
            PreferencesWindow.refresh()
        }
    }
}

private fun readStandardInput(): String = generateSequence(::readlnOrNull).joinToString("\n")

@OptIn(ExperimentalForeignApi::class)
private fun trayHostWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return CompanionApp.handleTrayMessage(hwnd, msg, wParam, lParam)
}

fun main(args: Array<String>) {
    // Codex runs this after every tool call, so it comes before anything the tray app needs.
    if (args.firstOrNull() == CodexHook.ARGUMENT) {
        CodexHook(CompanionPaths.codexWakesDir()).answer(readStandardInput())?.let(::println)
        return
    }
    CompanionApp.run(args)
}
