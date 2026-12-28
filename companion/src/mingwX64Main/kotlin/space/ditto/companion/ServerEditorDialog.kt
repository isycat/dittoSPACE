package space.ditto.companion

import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeNullPtr
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.wcstr
import platform.windows.CreateSolidBrush
import platform.windows.CreateWindowExW
import platform.windows.DefWindowProcW
import platform.windows.DestroyWindow
import platform.windows.DT_CENTER
import platform.windows.DT_NOPREFIX
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.EN_KILLFOCUS
import platform.windows.EN_SETFOCUS
import platform.windows.EnableWindow
import platform.windows.ES_AUTOHSCROLL
import platform.windows.ES_NUMBER
import platform.windows.GetCursorPos
import platform.windows.GetFocus
import platform.windows.GetModuleHandleW
import platform.windows.GetWindowTextW
import platform.windows.HBRUSH
import platform.windows.HDC__
import platform.windows.HWND
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.KillTimer
import platform.windows.LoadCursorW
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.MoveWindow
import platform.windows.POINT
import platform.windows.RegisterClassExW
import platform.windows.SendMessageW
import platform.windows.SetBkColor
import platform.windows.SetCursor
import platform.windows.SetFocus
import platform.windows.SetForegroundWindow
import platform.windows.SetTextColor
import platform.windows.SetTimer
import platform.windows.SetWindowPos
import platform.windows.SetWindowTextW
import platform.windows.ShowWindow
import platform.windows.SW_HIDE
import platform.windows.SW_SHOW
import platform.windows.SWP_NOACTIVATE
import platform.windows.SWP_NOMOVE
import platform.windows.SWP_NOZORDER
import platform.windows.UINT
import platform.windows.UpdateWindow
import platform.windows.WCHARVar
import platform.windows.WM_CLOSE
import platform.windows.WM_COMMAND
import platform.windows.WM_CTLCOLOREDIT
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_PAINT
import platform.windows.WM_SETFONT
import platform.windows.WM_TIMER
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_CAPTION
import platform.windows.WS_CHILD
import platform.windows.WS_CLIPCHILDREN
import platform.windows.WS_SYSMENU
import platform.windows.WS_TABSTOP
import platform.windows.WS_VISIBLE

/**
 * Adds or edits a local vault or a remote server. AI and ActivityWatch show only for a vault: a remote server decides those for itself.
 * With no servers yet it is also the first thing people see. Then it stays open with a spinner until the vault's server answers.
 */
@OptIn(ExperimentalForeignApi::class)
object ServerEditorDialog {
    private const val CLASS_NAME = "DittoSpaceServerEditor"
    internal const val WIDTH_DP = 600
    private const val PAD_DP = 24
    private const val FIELD_L_DP = 234
    private const val FIELD_R_DP = WIDTH_DP - PAD_DP
    private const val PORT_W_DP = 100
    private const val FIELD_DP = DIALOG_FIELD_DP
    private const val TYPE_T_DP = 16
    private const val NAME_T_DP = 64
    private const val PLACE_T_DP = 112
    private const val PORT_T_DP = 160
    private const val WELCOME_DP = 68
    private const val SPIN_TIMER: ULong = 1u
    private const val SPIN_MILLIS = 80u

    /** From the border of a field to its text. */
    private const val EDIT_INSET_DP = 8
    private const val EDIT_H_DP = 18

    private var classRegistered = false
    private var dialogHwnd: HWND? = null
    private var ownerHwnd: HWND? = null
    private var editName: HWND? = null
    private var editLocation: HWND? = null
    private var editPort: HWND? = null
    private var editBrush: HBRUSH? = null
    private var currentDpi: Int = 96

    private var editingId: String = ""
    private var isNewMode: Boolean = true

    /** Room for the welcome text above the fields. */
    private var topDp = 0
    private var firstRun = false
    private var waiting = false
    private var spin = 0
    private var onCancelCallback: (() -> Unit)? = null
    private var kind: ServerKind = ServerKind.LOCAL
    private var mcpEnabled = true
    private var aiEnabled = false
    private var activityWatchEnabled = false
    private var onSaveCallback: ((ServerProfile) -> Unit)? = null
    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null
    private var problem: String? = null
    private var preview: ServerProfile? = null

    private fun s(dp: Int, dpi: Int = currentDpi): Int = (dp * dpi / 96f).roundToInt()

    internal fun heightDp(kind: ServerKind, firstRun: Boolean = false): Int =
        (if (kind == ServerKind.LOCAL) 446 else 240) + (if (firstRun) WELCOME_DP else 0)

    private fun setFirstRun(on: Boolean) {
        firstRun = on
        topDp = if (on) WELCOME_DP else 0
        waiting = false
    }

    private fun setFields(initial: ServerProfile) {
        editingId = initial.id
        kind = initial.kind
        mcpEnabled = initial.mcpEnabled
        aiEnabled = initial.aiEnabled
        activityWatchEnabled = initial.activityWatchEnabled
    }

    /**
     * With [firstRun], [onSave] of a local vault leaves the dialog open until [finish] or [startFailed].
     * [onCancel] runs when somebody closes the dialog without saving, or while it waits.
     */
    fun open(
        owner: HWND?,
        initial: ServerProfile,
        isNew: Boolean,
        firstRun: Boolean = false,
        onCancel: () -> Unit = {},
        onSave: (ServerProfile) -> Unit,
    ) {
        memScoped {
            if (dialogHwnd != null) {
                SetForegroundWindow(dialogHwnd)
                return
            }
            ownerHwnd = owner
            setFields(initial)
            isNewMode = isNew
            onSaveCallback = onSave
            onCancelCallback = onCancel
            setFirstRun(firstRun)
            hoveredId = null
            problem = null

            val hInst = GetModuleHandleW(null)
            if (!classRegistered) {
                val wc = alloc<WNDCLASSEXW>()
                wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
                wc.lpfnWndProc = staticCFunction(::serverEditorWndProc)
                wc.hInstance = hInst
                wc.lpszClassName = CLASS_NAME.wcstr.ptr
                wc.hCursor = LoadCursorW(null, IDC_ARROW)
                RegisterClassExW(wc.ptr)
                classRegistered = true
            }
            if (editBrush == null) {
                editBrush = CreateSolidBrush(GdiTheme.fieldLow)
            }

            val pt = alloc<POINT>()
            GetCursorPos(pt.ptr)
            val dpi = if (owner != null) WindowsPlatform.getWindowDpi(owner) else WindowsPlatform.getPointDpi(pt.x, pt.y)
            currentDpi = dpi
            val wa = WindowsPlatform.getMonitorWorkArea(pt.x, pt.y)
            val (w, h) = WindowsPlatform.dialogSize(s(WIDTH_DP), s(heightDp(kind, firstRun)), dpi)
            val hwnd = CreateWindowExW(
                0u,
                CLASS_NAME,
                if (firstRun) "dittoSPACE" else if (isNew) "Add server" else "Edit server",
                (WS_CAPTION or WS_SYSMENU or WS_CLIPCHILDREN).toUInt(),
                wa.left + maxOf(24, (wa.right - wa.left - w) / 2),
                wa.top + maxOf(24, (wa.bottom - wa.top - h) / 2),
                w,
                h,
                owner,
                null,
                hInst,
                null,
            ) ?: return
            dialogHwnd = hwnd
            WindowsPlatform.enableDarkTitleBar(hwnd, GdiTheme.surfaceLow)
            if (owner != null) EnableWindow(owner, 0)

            val editFont = GdiTheme.fontBody(dpi)
            fun makeEdit(fieldTopDp: Int, text: String, style: Int = 0): HWND? {
                val e = CreateWindowExW(
                    0u,
                    "EDIT",
                    text,
                    (WS_CHILD or WS_VISIBLE or WS_TABSTOP or ES_AUTOHSCROLL or style).toUInt(),
                    s(FIELD_L_DP + EDIT_INSET_DP),
                    s(topDp + fieldTopDp) + (s(FIELD_DP) - s(EDIT_H_DP)) / 2,
                    s(FIELD_R_DP - FIELD_L_DP - EDIT_INSET_DP * 2),
                    s(EDIT_H_DP),
                    hwnd,
                    null,
                    hInst,
                    null,
                )
                if (e != null && editFont != null) {
                    SendMessageW(e, WM_SETFONT.toUInt(), editFont.rawValue.toLong().toULong(), 1)
                }
                return e
            }

            editName = makeEdit(NAME_T_DP, initial.name)
            editLocation = makeEdit(PLACE_T_DP, if (kind == ServerKind.LOCAL) initial.vaultDir else initial.url)
            editPort = makeEdit(PORT_T_DP, initial.port.toString(), ES_NUMBER)
            syncFieldVisibility()

            ShowWindow(hwnd, SW_SHOW)
            SetForegroundWindow(hwnd)
            editName?.let { SetFocus(it) }
            InvalidateRect(hwnd, null, 0)
        }
    }

    private fun syncFieldVisibility() {
        val (w, h) = WindowsPlatform.dialogSize(s(WIDTH_DP), s(heightDp(kind, firstRun)), currentDpi)
        SetWindowPos(dialogHwnd, null, 0, 0, w, h, (SWP_NOMOVE or SWP_NOZORDER or SWP_NOACTIVATE).toUInt())
        fun place(edit: HWND?, fieldTopDp: Int, widthDp: Int) {
            if (edit != null) {
                MoveWindow(edit, s(FIELD_L_DP + EDIT_INSET_DP), s(topDp + fieldTopDp) + (s(FIELD_DP) - s(EDIT_H_DP)) / 2, s(widthDp - EDIT_INSET_DP * 2), s(EDIT_H_DP), 1)
            }
        }
        val full = FIELD_R_DP - FIELD_L_DP
        // The button that picks a directory sits at the end of the field.
        place(editLocation, PLACE_T_DP, if (kind == ServerKind.LOCAL) full - FIELD_DP else full)
        place(editPort, PORT_T_DP, PORT_W_DP)
        editName?.let { ShowWindow(it, if (waiting) SW_HIDE else SW_SHOW) }
        editLocation?.let { ShowWindow(it, if (waiting) SW_HIDE else SW_SHOW) }
        editPort?.let { ShowWindow(it, if (kind == ServerKind.LOCAL && !waiting) SW_SHOW else SW_HIDE) }
    }

    private fun setWaiting(on: Boolean) {
        val h = dialogHwnd ?: return
        waiting = on
        hoveredId = null
        if (on) SetTimer(h, SPIN_TIMER, SPIN_MILLIS, null) else KillTimer(h, SPIN_TIMER)
        syncFieldVisibility()
        InvalidateRect(h, null, 0)
    }

    /** The server answers: the first run is over. */
    fun finish() = closeDialog()

    /** Shows the fields again, with [why] next to the buttons. */
    fun startFailed(why: String) {
        setWaiting(false)
        refuse(why)
    }

    private fun cancel() {
        val cb = onCancelCallback
        closeDialog()
        cb?.invoke()
    }

    private fun readEdit(e: HWND?): String = memScoped {
        if (e == null) return ""
        val buf = allocArray<WCHARVar>(1024)
        GetWindowTextW(e, buf, 1024)
        buf.toKString().trim()
    }

    private fun closeDialog() {
        val h = dialogHwnd
        dialogHwnd = null
        editName = null
        editLocation = null
        editPort = null
        val owner = ownerHwnd
        ownerHwnd = null
        if (owner != null) {
            EnableWindow(owner, 1)
            SetForegroundWindow(owner)
        }
        if (h != null) DestroyWindow(h)
    }

    private fun refuse(why: String) {
        problem = why
        InvalidateRect(dialogHwnd, null, 0)
    }

    private fun submit() {
        problem = null
        val name = readEdit(editName).ifBlank { defaultName(kind) }
        val loc = readEdit(editLocation)
        if (kind == ServerKind.LOCAL) {
            if (loc.isBlank()) {
                return refuse("Choose a local vault directory.")
            }
            val port = readEdit(editPort).toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_LOCAL_PORT
            val profile = ServerProfile(
                id = editingId,
                name = name,
                kind = ServerKind.LOCAL,
                vaultDir = loc,
                port = port,
                mcpEnabled = mcpEnabled,
                aiEnabled = aiEnabled,
                activityWatchEnabled = activityWatchEnabled,
            )
            val cb = onSaveCallback
            if (firstRun) {
                setWaiting(true)
                dialogHwnd?.let { UpdateWindow(it) }
            } else {
                closeDialog()
            }
            cb?.invoke(profile)
        } else {
            // An address pasted behind the "https://" that is already in the field.
            val cleanUrl = loc.replace(Regex("^https?://(?=https?://)", RegexOption.IGNORE_CASE), "").trimEnd('/')
            if (!cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
                return refuse("Enter a valid https:// or http:// server URL.")
            }
            val profile = ServerProfile(
                id = editingId,
                name = name,
                kind = ServerKind.REMOTE,
                url = cleanUrl,
            )
            val cb = onSaveCallback
            closeDialog()
            cb?.invoke(profile)
        }
    }

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_CLOSE -> {
                cancel()
                return 0
            }
            WM_TIMER -> {
                spin++
                InvalidateRect(h, null, 0)
                return 0
            }
            WM_CTLCOLOREDIT -> {
                val hdc = wParam.toLong().let { interpretCPointer<kotlinx.cinterop.COpaque>(nativeNullPtr + it) }
                    ?.reinterpret<HDC__>()
                if (hdc != null) {
                    SetTextColor(hdc, GdiTheme.onSurface)
                    SetBkColor(hdc, GdiTheme.fieldLow)
                }
                return editBrush?.rawValue?.toLong() ?: 0
            }
            WM_COMMAND -> {
                // A field gained or lost the focus ring.
                val what = (wParam.toLong() ushr 16).toInt() and 0xFFFF
                if (what == EN_SETFOCUS || what == EN_KILLFOCUS) InvalidateRect(h, null, 0)
                return 0
            }
            WM_MOUSEMOVE -> {
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val nextId = hits.lastOrNull { it.contains(x, y) }?.id
                if (nextId != hoveredId) {
                    hoveredId = nextId
                    InvalidateRect(h, null, 0)
                }
                SetCursor(LoadCursorW(null, if (nextId != null) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_LBUTTONUP -> {
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                hits.lastOrNull { it.contains(x, y) }?.onClick?.invoke()
                return 0
            }
            WM_PAINT -> {
                paint(h)
                return 0
            }
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    /** Draws the dialog without a window. */
    internal fun drawPreview(
        c: GfxCanvas,
        w: Int,
        height: Int,
        profile: ServerProfile,
        firstRun: Boolean = false,
        waiting: Boolean = false,
    ) {
        setFields(profile)
        setFirstRun(firstRun)
        this.waiting = waiting
        preview = profile
        try {
            draw(c, w, height)
        } finally {
            preview = null
            setFirstRun(false)
        }
    }

    private fun drawModule(
        c: GfxCanvas,
        w: Int,
        moduleTopDp: Int,
        id: String,
        label: String,
        description: String,
        on: Boolean,
        outHits: MutableList<RectHit>,
        toggle: () -> Unit,
    ) {
        val textL = c.s(PAD_DP + CHECKBOX + 8)
        val textR = w - c.s(PAD_DP)
        val topDp = topDp + moduleTopDp
        c.drawCheckbox(c.s(PAD_DP), c.s(topDp + 8), on, hoveredId == id)
        c.drawText(label, textL, c.s(topDp), textR, c.s(topDp + 18), GdiTheme.onSurface, GdiTheme.fontBody(c.dpi))
        c.drawText(description, textL, c.s(topDp + 18), textR, c.s(topDp + 34), GdiTheme.onSurfaceVariant, GdiTheme.fontMicro(c.dpi))
        outHits += RectHit(c.s(PAD_DP), c.s(topDp), textR, c.s(topDp + 34), id) {
            toggle()
            InvalidateRect(dialogHwnd, null, 0)
        }
    }

    private fun defaultName(kind: ServerKind): String = if (kind == ServerKind.LOCAL) "Local Vault" else "Remote Server"

    private fun switchTo(next: ServerKind, place: String) {
        if (kind == next) return
        if (readEdit(editName) == defaultName(kind)) editName?.let { SetWindowTextW(it, defaultName(next)) }
        kind = next
        problem = null
        editLocation?.let { SetWindowTextW(it, place) }
        syncFieldVisibility()
        InvalidateRect(dialogHwnd, null, 0)
    }

    private fun draw(c: GfxCanvas, w: Int, height: Int): List<RectHit> {
        val dpi = c.dpi
        val local = kind == ServerKind.LOCAL
        val newHits = mutableListOf<RectHit>()
        val l = c.s(PAD_DP)
        val fieldL = c.s(FIELD_L_DP)
        val fieldR = c.s(FIELD_R_DP)
        c.fillBox(0, 0, w, height, GdiTheme.surfaceLow)
        if (waiting) {
            drawWaiting(c, w, height)
            return newHits
        }
        if (firstRun) {
            c.drawText("Welcome to dittoSPACE", l, c.s(12), fieldR, c.s(34), GdiTheme.onSurface, GdiTheme.fontDialogTitle(dpi))
            c.drawText(
                "Keep everything on this PC with a local vault, or connect to your team's server.",
                l, c.s(38), fieldR, c.s(58), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi),
            )
        }

        fun y(dp: Int): Int = c.s(topDp + dp)

        fun name(rowDp: Int, text: String) =
            c.drawText(text, l, y(rowDp), fieldL - c.s(8), y(rowDp + FIELD_DP), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi))

        fun field(rowDp: Int, right: Int, edit: HWND?, text: String?) {
            c.drawField(fieldL, y(rowDp), right, y(rowDp + FIELD_DP), GdiTheme.fieldLow, focused = edit != null && GetFocus() == edit)
            if (text != null) c.drawText(text, fieldL + c.s(EDIT_INSET_DP), y(rowDp), right, y(rowDp + FIELD_DP), GdiTheme.onSurface, GdiTheme.fontBody(dpi))
        }

        name(TYPE_T_DP, "Server type")
        val typeB = y(TYPE_T_DP + FIELD_DP)
        c.drawSegments(
            fieldL, y(TYPE_T_DP), fieldR, typeB, listOf("Local vault", "Remote server"),
            selected = if (local) 0 else 1,
            hovered = when (hoveredId) { "ed:local" -> 0; "ed:remote" -> 1; else -> -1 },
        ).forEachIndexed { i, span ->
            newHits += RectHit(span.first, y(TYPE_T_DP), span.last + 1, typeB, if (i == 0) "ed:local" else "ed:remote") {
                if (i == 0) switchTo(ServerKind.LOCAL, CompanionPaths.defaultVaultDir()) else switchTo(ServerKind.REMOTE, "https://")
            }
        }

        name(NAME_T_DP, "Display name")
        field(NAME_T_DP, fieldR, editName, preview?.name)
        name(PLACE_T_DP, if (local) "Local vault directory" else "Server URL")
        field(PLACE_T_DP, fieldR, editLocation, preview?.let { if (local) it.vaultDir else it.url })

        if (local) {
            val browseId = "ed:browse"
            val browseL = fieldR - c.s(FIELD_DP)
            val browseT = y(PLACE_T_DP)
            val iconOff = (c.s(FIELD_DP) - c.sf(18f)) / 2f
            c.drawIcon(
                MaterialIcons.FOLDER_OPEN, browseL + iconOff, browseT + iconOff, c.sf(18f),
                if (hoveredId == browseId) GdiTheme.onSurface else GdiTheme.onSurfaceVariant,
            )
            newHits += RectHit(browseL, browseT, fieldR, browseT + c.s(FIELD_DP), browseId) {
                val cur = readEdit(editLocation).ifBlank { CompanionPaths.homeDir() }
                DirectoryPickerDialog.open(dialogHwnd, cur) { picked ->
                    editLocation?.let { SetWindowTextW(it, picked) }
                }
            }
            name(PORT_T_DP, "Localhost port (127.0.0.1 only)")
            field(PORT_T_DP, fieldL + c.s(PORT_W_DP), editPort, preview?.port?.toString())
            c.drawText("No auth · never exposed outside localhost", fieldL, y(204), fieldR, y(222), GdiTheme.success, GdiTheme.fontMicro(dpi))

            drawModule(c, w, 236, "ed:mcp", "MCP", "Lets MCP clients read and update this vault at /mcp.", mcpEnabled, newHits) {
                mcpEnabled = !mcpEnabled
            }
            drawModule(c, w, 282, "ed:ai", "AI management modules", "Robots, lawbook, wakes, and deliveries.", aiEnabled, newHits) {
                aiEnabled = !aiEnabled
            }
            val pushUrl = "http://127.0.0.1:${CompanionApp.currentConfig().activityPluginPort}/mcp"
            drawModule(c, w, 328, "ed:aw", "ActivityWatch", "Shows ActivityWatch time sent to $pushUrl", activityWatchEnabled, newHits) {
                activityWatchEnabled = !activityWatchEnabled
            }
        }

        val buttonsL = drawDialogButtons(c, w, height, "Save", ButtonKind.MAIN, hoveredId, newHits, ::cancel, ::submit)
        problem?.let { c.drawText(it, l, height - c.s(20 + DIALOG_BUTTON_DP), buttonsL - c.s(12), height - c.s(20), GdiTheme.error, GdiTheme.fontSmall(dpi)) }
        return newHits
    }

    private fun drawWaiting(c: GfxCanvas, w: Int, height: Int) {
        val cx = w / 2f
        val cy = height / 2f - c.sf(16f)
        val dots = 8
        for (i in 0 until dots) {
            val angle = 2 * PI * i / dots
            // The brightest dot goes round, and the others fade out behind it.
            val age = ((spin - i) % dots + dots) % dots
            c.fillCircle(
                cx + c.sf(14f) * sin(angle).toFloat(), cy - c.sf(14f) * cos(angle).toFloat(), c.sf(3f),
                GdiTheme.primary, 255 - age * 28,
            )
        }
        c.drawText(
            "Starting dittoSPACE…", 0, height / 2 + c.s(16), w, height / 2 + c.s(40), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(c.dpi),
            DT_CENTER or DT_SINGLELINE or DT_VCENTER or DT_NOPREFIX,
        )
    }

    private fun paint(h: HWND) {
        val dpi = WindowsPlatform.getWindowDpi(h)
        currentDpi = dpi
        paintBuffered(h, dpi) { c, w, height -> hits = draw(c, w, height) }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun serverEditorWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return ServerEditorDialog.handleMessage(hwnd, msg, wParam, lParam)
}
