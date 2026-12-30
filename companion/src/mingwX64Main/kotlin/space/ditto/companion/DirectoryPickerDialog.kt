package space.ditto.companion

import kotlin.math.roundToInt
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.UIntVar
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
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.windows.CallWindowProcW
import platform.windows.CreateDirectoryW
import platform.windows.CreateSolidBrush
import platform.windows.CreateWindowExW
import platform.windows.CS_DBLCLKS
import platform.windows.DefWindowProcW
import platform.windows.DestroyWindow
import platform.windows.DT_END_ELLIPSIS
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_RIGHT
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.EN_CHANGE
import platform.windows.EN_KILLFOCUS
import platform.windows.EN_SETFOCUS
import platform.windows.EnableWindow
import platform.windows.ES_AUTOHSCROLL
import platform.windows.FILETIME
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_HIDDEN
import platform.windows.FILE_ATTRIBUTE_SYSTEM
import platform.windows.FileTimeToLocalFileTime
import platform.windows.FileTimeToSystemTime
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.GWLP_WNDPROC
import platform.windows.GetClientRect
import platform.windows.GetCursorPos
import platform.windows.GetDC
import platform.windows.DRIVE_REMOTE
import platform.windows.GetDriveTypeW
import platform.windows.GetFileAttributesW
import platform.windows.GetFocus
import platform.windows.GetFullPathNameW
import platform.windows.GetKeyState
import platform.windows.GetLogicalDrives
import platform.windows.GetModuleHandleW
import platform.windows.GetVolumeInformationW
import platform.windows.GetWindowTextW
import platform.windows.HBRUSH
import platform.windows.HDC__
import platform.windows.HWND
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.InvalidateRect
import platform.windows.KillTimer
import platform.windows.LoadCursorW
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.MoveWindow
import platform.windows.POINT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.ReleaseDC
import platform.windows.SYSTEMTIME
import platform.windows.SendMessageW
import platform.windows.SetBkColor
import platform.windows.SetCursor
import platform.windows.SetFocus
import platform.windows.SetForegroundWindow
import platform.windows.SetTextColor
import platform.windows.SetTimer
import platform.windows.SetWindowLongPtrW
import platform.windows.SetWindowTextW
import platform.windows.ShowWindow
import platform.windows.SW_HIDE
import platform.windows.SW_SHOW
import platform.windows.TME_LEAVE
import platform.windows.TrackMouseEvent
import platform.windows.TRACKMOUSEEVENT
import platform.windows.UINT
import platform.windows.VK_BACK
import platform.windows.VK_DOWN
import platform.windows.VK_END
import platform.windows.VK_ESCAPE
import platform.windows.VK_HOME
import platform.windows.VK_LEFT
import platform.windows.VK_RETURN
import platform.windows.VK_RIGHT
import platform.windows.VK_SHIFT
import platform.windows.VK_TAB
import platform.windows.VK_UP
import platform.windows.WCHARVar
import platform.windows.WIN32_FIND_DATAW
import platform.windows.WM_CHAR
import platform.windows.WM_CLOSE
import platform.windows.WM_COMMAND
import platform.windows.WM_CTLCOLOREDIT
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_KEYDOWN
import platform.windows.WM_LBUTTONDBLCLK
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSELEAVE
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_MOUSEWHEEL
import platform.windows.WM_PAINT
import platform.windows.WM_SETFONT
import platform.windows.WM_SYSKEYDOWN
import platform.windows.WM_TIMER
import platform.windows.WNDCLASSEXW
import platform.windows.WNDPROC
import platform.windows.WPARAM
import platform.windows.WS_CAPTION
import platform.windows.WS_CHILD
import platform.windows.WS_CLIPCHILDREN
import platform.windows.WS_SYSMENU
import platform.windows.WS_TABSTOP
import platform.windows.WS_VISIBLE
import platform.winui.ds_resolve_shortcut

internal enum class PickerSortCol { NAME, MODIFIED, SIZE }

internal data class DirEntry(
    val name: String,
    val fullPath: String,
    val isDir: Boolean,
    val isHidden: Boolean,
    val sizeBytes: Long,
    val modifiedKey: Long,
    val modifiedLabel: String,
    val shortcutTarget: String? = null,
    val targetMissing: Boolean = false,
)

internal sealed class ShortcutTarget {
    data class Directory(val path: String) : ShortcutTarget()
    data class File(val path: String) : ShortcutTarget()
    data class Missing(val path: String) : ShortcutTarget()
}

internal data class PlaceItem(
    val label: String,
    val path: String,
    val icon: String,
    val section: String,
)

internal object DirectoryPickerModel {
    fun normalizeDir(path: String): String {
        val trimmed = path.trim().replace('/', '\\')
        if (trimmed.isEmpty()) return ""
        if (trimmed.length == 2 && trimmed[1] == ':') return "$trimmed\\"
        if (trimmed.length == 3 && trimmed[1] == ':' && trimmed[2] == '\\') return trimmed
        return trimmed.trimEnd('\\')
    }

    fun parentOf(path: String): String? {
        val norm = normalizeDir(path)
        if (norm.isEmpty()) return null
        if (norm.length <= 3 && norm.getOrNull(1) == ':') return null
        val idx = norm.lastIndexOf('\\')
        if (idx <= 0) return null
        val p = norm.substring(0, idx)
        return if (p.length == 2 && p[1] == ':') "$p\\" else p
    }

    fun joinPath(dir: String, child: String): String {
        val base = normalizeDir(dir).trimEnd('\\')
        val clean = child.trim().trimStart('\\', '/')
        return if (base.isEmpty()) clean else "$base\\$clean"
    }

    fun isShortcutName(name: String): Boolean = name.length > 4 && name.endsWith(".lnk", ignoreCase = true)

    fun shortcutDisplayName(name: String): String =
        if (isShortcutName(name)) name.dropLast(4) else name

    fun filterAndSort(
        entries: List<DirEntry>,
        query: String,
        showHidden: Boolean,
        sortCol: PickerSortCol,
        sortAsc: Boolean,
    ): List<DirEntry> {
        val q = query.trim().lowercase()
        val filtered = entries.filter { e ->
            (showHidden || !e.isHidden) && (q.isEmpty() || q in e.name.lowercase())
        }
        val cmp = Comparator<DirEntry> { a, b ->
            // Directories always stay grouped before files (files are dimmed in directory picker mode).
            if (a.isDir != b.isDir) return@Comparator if (a.isDir) -1 else 1
            val primary = when (sortCol) {
                PickerSortCol.NAME -> a.name.lowercase().compareTo(b.name.lowercase())
                PickerSortCol.MODIFIED -> a.modifiedKey.compareTo(b.modifiedKey)
                PickerSortCol.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
            }
            val signed = if (sortAsc) primary else -primary
            if (signed != 0) signed else a.name.lowercase().compareTo(b.name.lowercase())
        }
        return filtered.sortedWith(cmp)
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${(bytes / 1024.0).roundToInt()} kB"
        bytes < 1024L * 1024L * 1024L -> {
            val mb = (bytes * 10.0 / (1024.0 * 1024.0)).roundToInt() / 10.0
            "$mb MB"
        }
        else -> {
            val gb = (bytes * 10.0 / (1024.0 * 1024.0 * 1024.0)).roundToInt() / 10.0
            "$gb GB"
        }
    }

    private val MONTHS = arrayOf("", "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    fun formatDate(year: Int, month: Int, day: Int): String {
        if (year <= 1601 || month !in 1..12 || day !in 1..31) return ""
        return "$day ${MONTHS[month]} $year"
    }
}

/**
 * Native directory chooser matching the shared FilePicker design:
 * - Three flush grounds: top toolbar + bottom footer (`surfaceHigh`), left Places sidebar (`surfaceContainer`),
 *   right directory TabularList (`surface`).
 * - Typeable path field, live search filter, New directory inline creation, hidden-files toggle, refresh.
 * - Directories listed as 28dp segmented rows (2dp gap, 12dp picked corners); files dimmed and non-selectable.
 */
@OptIn(ExperimentalForeignApi::class)
object DirectoryPickerDialog {
    private const val CLASS_NAME = "DittoSpaceDirPicker"
    private const val WIN_W_DP = 920
    private const val WIN_H_DP = 580
    private const val TOOLS_H_DP = 56
    private const val PLACES_W_DP = 196
    private const val FOOT_H_DP = 64
    private const val COL_HEAD_H_DP = 32
    private const val ROW_H_DP = 32
    private const val ROW_GAP_DP = 2
    private const val DATE_W_DP = 128
    private const val SIZE_W_DP = 76
    private const val FIELD_DP = DIALOG_FIELD_DP
    private const val TOOL_BTN_DP = DIALOG_FIELD_DP
    private const val TOOL_BTN_STEP_DP = 44
    private const val TOOL_ICON_SPAN_DP = 2 * TOOL_BTN_STEP_DP + TOOL_BTN_DP
    private const val ND_RIGHT_DP = 200
    private const val EDIT_INSET_DP = 8
    private const val EDIT_H_DP = 18

    private const val ID_PATH_EDIT = 101
    private const val ID_SEARCH_EDIT = 102
    private const val ID_NEWDIR_EDIT = 103
    private const val TIP_TIMER: ULong = 1u
    private const val TIP_DELAY_MS = 400u

    private var classRegistered = false
    private var dialogHwnd: HWND? = null
    private var ownerHwnd: HWND? = null
    private var editPath: HWND? = null
    private var editSearch: HWND? = null
    private var editNewDir: HWND? = null
    private var origEditProc: WNDPROC? = null
    private var editBrush: HBRUSH? = null
    private var currentDpi = 96

    private var currentDir = ""
    private var backStack = mutableListOf<String>()
    private var forwardStack = mutableListOf<String>()
    private var allEntries = emptyList<DirEntry>()
    private var visibleEntries = emptyList<DirEntry>()
    private var selectedPath: String? = null
    private var searchQuery = ""
    private var showHidden = false
    private var sortCol = PickerSortCol.NAME
    private var sortAsc = true
    private var scrollOffset = 0
    private var creatingDir = false
    private var errorText: String? = null
    private var places = emptyList<PlaceItem>()

    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null
    private var trackingMouse = false
    private var tipId: String? = null
    private var tipX = 0
    private var onPicked: ((String) -> Unit)? = null
    private var listBounds = intArrayOf(0, 0, 0, 0) // l, t, r, b in px

    private fun s(dp: Int, dpi: Int = currentDpi): Int = (dp * dpi / 96f).roundToInt()

    fun open(owner: HWND?, initialDir: String, onPick: (String) -> Unit): Unit = memScoped {
        dialogHwnd?.let {
            SetForegroundWindow(it)
            return
        }
        ownerHwnd = owner
        onPicked = onPick
        hoveredId = null
        trackingMouse = false
        tipId = null
        backStack.clear()
        forwardStack.clear()
        searchQuery = ""
        showHidden = false
        sortCol = PickerSortCol.NAME
        sortAsc = true
        scrollOffset = 0
        creatingDir = false
        errorText = null
        places = loadPlaces()

        val start = resolveStartingDir(initialDir)
        currentDir = start
        selectedPath = null

        val hInst = GetModuleHandleW(null)
        if (!classRegistered) {
            val wc = alloc<WNDCLASSEXW>()
            wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
            wc.style = CS_DBLCLKS.toUInt()
            wc.lpfnWndProc = staticCFunction(::dirPickerWndProc)
            wc.hInstance = hInst
            wc.lpszClassName = CLASS_NAME.wcstr.ptr
            wc.hCursor = LoadCursorW(null, IDC_ARROW)
            RegisterClassExW(wc.ptr)
            classRegistered = true
        }

        val pt = alloc<POINT>()
        GetCursorPos(pt.ptr)
        val dpi = if (owner != null) WindowsPlatform.getWindowDpi(owner) else WindowsPlatform.getPointDpi(pt.x, pt.y)
        currentDpi = dpi
        val wa = WindowsPlatform.getMonitorWorkArea(pt.x, pt.y)
        val availW = maxOf(640, wa.right - wa.left - 48)
        val availH = maxOf(420, wa.bottom - wa.top - 48)
        val clientW = minOf(s(WIN_W_DP, dpi), availW)
        val clientH = minOf(s(WIN_H_DP, dpi), availH)
        val (winW, winH) = WindowsPlatform.dialogSize(clientW, clientH, dpi)
        val x = wa.left + maxOf(24, (wa.right - wa.left - winW) / 2)
        val y = wa.top + maxOf(24, (wa.bottom - wa.top - winH) / 2)

        val made = CreateWindowExW(
            0u,
            CLASS_NAME,
            "Choose directory",
            (WS_CAPTION or WS_SYSMENU or WS_CLIPCHILDREN).toUInt(),
            x,
            y,
            winW,
            winH,
            owner,
            null,
            hInst,
            null,
        ) ?: return
        dialogHwnd = made
        WindowsPlatform.enableDarkTitleBar(made, GdiTheme.surfaceHigh)
        if (editBrush == null) editBrush = CreateSolidBrush(GdiTheme.field)

        val font = GdiTheme.fontBody(dpi)
        editPath = createEdit(made, ID_PATH_EDIT, start, font, visible = true)
        editSearch = createEdit(made, ID_SEARCH_EDIT, "", font, visible = true)
        editNewDir = createEdit(made, ID_NEWDIR_EDIT, "", font, visible = false)
        positionEdits(clientW, dpi)

        reloadEntries()

        if (owner != null) EnableWindow(owner, 0)
        ShowWindow(made, SW_SHOW)
        SetForegroundWindow(made)
        InvalidateRect(made, null, 0)
    }

    private fun createEdit(parent: HWND, id: Int, text: String, font: platform.windows.HFONT?, visible: Boolean): HWND? {
        val style = (WS_CHILD or WS_TABSTOP or ES_AUTOHSCROLL or (if (visible) WS_VISIBLE else 0)).toUInt()
        val h = CreateWindowExW(
            0u,
            "EDIT",
            text,
            style,
            0, 0, 100, 20,
            parent,
            kotlinx.cinterop.interpretCPointer(kotlinx.cinterop.nativeNullPtr + id.toLong()),
            GetModuleHandleW(null),
            null,
        )
        if (h != null && font != null) {
            SendMessageW(h, WM_SETFONT.toUInt(), font.rawValue.toLong().toULong(), 1L)
        }
        if (h != null) {
            val prev = SetWindowLongPtrW(h, GWLP_WNDPROC, staticCFunction(::dirPickerEditSubclassProc).rawValue.toLong())
            if (origEditProc == null && prev != 0L) {
                origEditProc = interpretCPointer<CFunction<(HWND?, UINT, WPARAM, LPARAM) -> LRESULT>>(nativeNullPtr + prev)
            }
        }
        return h
    }

    private fun positionEdits(clientW: Int, dpi: Int) {
        val toolTop = (s(TOOLS_H_DP, dpi) - s(FIELD_DP, dpi)) / 2
        val inset = s(EDIT_INSET_DP, dpi)
        val editH = s(EDIT_H_DP, dpi)
        val editY = toolTop + (s(FIELD_DP, dpi) - editH) / 2

        val navEnd = s(12 + TOOL_ICON_SPAN_DP, dpi)
        val rightIconsW = s(TOOL_ICON_SPAN_DP + 12 + 8, dpi)
        val searchW = s(200, dpi)
        val searchR = clientW - rightIconsW
        val searchL = searchR - searchW
        val pathL = navEnd + s(8, dpi)
        val pathR = searchL - s(8, dpi)

        editPath?.let { MoveWindow(it, pathL + s(32, dpi), editY, maxOf(40, pathR - pathL - s(32, dpi) - inset), editH, 1) }
        editSearch?.let { MoveWindow(it, searchL + s(32, dpi), editY, maxOf(40, searchW - s(32, dpi) - inset), editH, 1) }

        val placesW = s(PLACES_W_DP, dpi)
        val ndBarY = s(TOOLS_H_DP + 8, dpi)
        val ndL = placesW + s(16, dpi)
        val ndR = clientW - s(ND_RIGHT_DP, dpi)
        editNewDir?.let {
            MoveWindow(it, ndL + inset, ndBarY + (s(FIELD_DP, dpi) - editH) / 2, maxOf(60, ndR - ndL - inset * 2), editH, 1)
            ShowWindow(it, if (creatingDir) SW_SHOW else SW_HIDE)
        }
    }

    private fun readEdit(h: HWND?): String = memScoped {
        if (h == null) return ""
        val buf = allocArray<WCHARVar>(1024)
        GetWindowTextW(h, buf, 1024)
        buf.toKString()
    }

    private fun dirExists(path: String): Boolean {
        val norm = DirectoryPickerModel.normalizeDir(path)
        if (norm.isEmpty()) return false
        val attrs = GetFileAttributesW(norm)
        return attrs != INVALID_FILE_ATTRIBUTES && (attrs.toInt() and FILE_ATTRIBUTE_DIRECTORY) != 0
    }

    private fun fileExists(path: String): Boolean {
        val norm = DirectoryPickerModel.normalizeDir(path)
        if (norm.isEmpty()) return false
        val attrs = GetFileAttributesW(norm)
        return attrs != INVALID_FILE_ATTRIBUTES && (attrs.toInt() and FILE_ATTRIBUTE_DIRECTORY) == 0
    }

    private fun isAbsoluteWindowsPath(path: String): Boolean =
        (path.length >= 2 && path[1] == ':') || path.startsWith("\\\\")

    private fun canonicalizePath(path: String): String = memScoped {
        val buf = allocArray<WCHARVar>(1024)
        val n = GetFullPathNameW(path, 1024u, buf, null)
        val resolved = if (n > 0u && n < 1024u) buf.toKString() else path
        DirectoryPickerModel.normalizeDir(resolved)
    }

    private fun isNetworkPath(path: String): Boolean =
        path.startsWith("\\\\") || (path.length >= 2 && path[1] == ':' && GetDriveTypeW("${path[0]}:\\") == DRIVE_REMOTE.toUInt())

    /**
     * Where a shortcut leads. An unreachable network location can take many seconds to answer, so with [askNetwork]
     * false the kind that Windows saved in the shortcut is used for those instead.
     */
    internal fun resolveShortcut(lnkPath: String, askNetwork: Boolean = true): ShortcutTarget? {
        var cur = DirectoryPickerModel.normalizeDir(lnkPath)
        val seen = mutableSetOf<String>()
        repeat(4) {
            if (!seen.add(cur.lowercase())) return ShortcutTarget.Missing(cur)
            var savedAttrs = 0
            val rawTarget = memScoped {
                val buf = allocArray<WCHARVar>(1024)
                val saved = alloc<UIntVar>()
                val ok = ds_resolve_shortcut(cur.wcstr.ptr, buf, 1024, saved.ptr)
                savedAttrs = saved.value.toInt()
                if (ok != 0) buf.toKString().trim() else ""
            }
            if (rawTarget.isEmpty()) return null
            val candidate = if (isAbsoluteWindowsPath(rawTarget)) {
                DirectoryPickerModel.normalizeDir(rawTarget)
            } else {
                val base = DirectoryPickerModel.parentOf(cur)
                if (base != null) canonicalizePath(DirectoryPickerModel.joinPath(base, rawTarget))
                else DirectoryPickerModel.normalizeDir(rawTarget)
            }
            if (candidate.isEmpty()) return null
            val ledToFile = savedAttrs != 0 && (savedAttrs and FILE_ATTRIBUTE_DIRECTORY) == 0
            if (!askNetwork && isNetworkPath(candidate)) {
                return if (ledToFile) ShortcutTarget.File(candidate) else ShortcutTarget.Directory(candidate)
            }
            val attrs = GetFileAttributesW(candidate)
            if (attrs == INVALID_FILE_ATTRIBUTES) {
                return if (ledToFile) ShortcutTarget.File(candidate) else ShortcutTarget.Missing(candidate)
            }
            if ((attrs.toInt() and FILE_ATTRIBUTE_DIRECTORY) != 0) {
                return ShortcutTarget.Directory(candidate)
            }
            if (DirectoryPickerModel.isShortcutName(candidate)) {
                cur = candidate
            } else {
                return ShortcutTarget.File(candidate)
            }
        }
        return ShortcutTarget.Missing(cur)
    }

    private fun resolveStartingDir(initialDir: String): String {
        val norm = DirectoryPickerModel.normalizeDir(initialDir)
        if (dirExists(norm)) return norm
        if (DirectoryPickerModel.isShortcutName(norm) && fileExists(norm)) {
            val r = resolveShortcut(norm)
            if (r is ShortcutTarget.Directory) return r.path
        }
        var p = DirectoryPickerModel.parentOf(norm)
        while (p != null) {
            if (dirExists(p)) return p
            p = DirectoryPickerModel.parentOf(p)
        }
        val home = DirectoryPickerModel.normalizeDir(CompanionPaths.homeDir())
        if (dirExists(home)) return home
        return "C:\\"
    }

    private fun loadPlaces(): List<PlaceItem> {
        val out = mutableListOf<PlaceItem>()
        val home = DirectoryPickerModel.normalizeDir(CompanionPaths.homeDir())
        val standard = listOf(
            Triple("Home", home, MaterialIcons.HOME),
            Triple("Desktop", DirectoryPickerModel.joinPath(home, "Desktop"), MaterialIcons.COMPUTER),
            Triple("Documents", DirectoryPickerModel.joinPath(home, "Documents"), MaterialIcons.DESCRIPTION),
            Triple("Downloads", DirectoryPickerModel.joinPath(home, "Downloads"), MaterialIcons.DOWNLOAD),
        )
        for ((label, p, icon) in standard) {
            if (dirExists(p)) out += PlaceItem(label, p, icon, "Places")
        }
        val mask = GetLogicalDrives().toInt()
        for (i in 0 until 26) {
            if ((mask and (1 shl i)) == 0) continue
            val letter = ('A' + i)
            val root = "$letter:\\"
            val volName = memScoped {
                val buf = allocArray<WCHARVar>(256)
                val ok = GetVolumeInformationW(root, buf, 256u, null, null, null, null, 0u) != 0
                if (ok) buf.toKString().trim() else ""
            }
            val label = if (volName.isNotEmpty()) "$volName ($letter:)" else "Drive ($letter:)"
            out += PlaceItem(label, root, MaterialIcons.HARD_DRIVE, "Drives")
        }
        return out
    }

    private fun listDirectory(dir: String): List<DirEntry> = memScoped {
        val norm = DirectoryPickerModel.normalizeDir(dir)
        val pattern = if (norm.endsWith("\\")) "$norm*" else "$norm\\*"
        val data = alloc<WIN32_FIND_DATAW>()
        val handle = FindFirstFileW(pattern, data.ptr)
        if (handle == INVALID_HANDLE_VALUE) return emptyList()
        val out = mutableListOf<DirEntry>()
        try {
            do {
                val name = data.cFileName.toKString()
                if (name != "." && name != "..") {
                    val attrs = data.dwFileAttributes.toInt()
                    val isDir = (attrs and FILE_ATTRIBUTE_DIRECTORY) != 0
                    val isHidden = (attrs and (FILE_ATTRIBUTE_HIDDEN or FILE_ATTRIBUTE_SYSTEM)) != 0 || name.startsWith(".")
                    val size = (data.nFileSizeHigh.toLong() shl 32) or (data.nFileSizeLow.toLong() and 0xFFFFFFFFL)
                    val ftLow = data.ftLastWriteTime.dwLowDateTime.toLong() and 0xFFFFFFFFL
                    val ftHigh = data.ftLastWriteTime.dwHighDateTime.toLong()
                    val modKey = (ftHigh shl 32) or ftLow
                    val localFt = alloc<FILETIME>()
                    val st = alloc<SYSTEMTIME>()
                    val modLabel = if (FileTimeToLocalFileTime(data.ftLastWriteTime.ptr, localFt.ptr) != 0 &&
                        FileTimeToSystemTime(localFt.ptr, st.ptr) != 0
                    ) {
                        DirectoryPickerModel.formatDate(st.wYear.toInt(), st.wMonth.toInt(), st.wDay.toInt())
                    } else {
                        ""
                    }
                    val fullPath = DirectoryPickerModel.joinPath(norm, name)
                    if (!isDir && DirectoryPickerModel.isShortcutName(name)) {
                        when (val target = resolveShortcut(fullPath, askNetwork = false)) {
                            is ShortcutTarget.Directory -> {
                                out += DirEntry(
                                    name = DirectoryPickerModel.shortcutDisplayName(name),
                                    fullPath = fullPath,
                                    isDir = true,
                                    isHidden = isHidden,
                                    sizeBytes = 0L,
                                    modifiedKey = modKey,
                                    modifiedLabel = modLabel,
                                    shortcutTarget = target.path,
                                    targetMissing = false,
                                )
                            }
                            is ShortcutTarget.Missing -> {
                                out += DirEntry(
                                    name = DirectoryPickerModel.shortcutDisplayName(name),
                                    fullPath = fullPath,
                                    isDir = true,
                                    isHidden = isHidden,
                                    sizeBytes = 0L,
                                    modifiedKey = modKey,
                                    modifiedLabel = modLabel,
                                    shortcutTarget = target.path,
                                    targetMissing = true,
                                )
                            }
                            is ShortcutTarget.File, null -> {
                                // Shortcuts to files (and non-filesystem links) are omitted in directory picker mode.
                            }
                        }
                    } else {
                        out += DirEntry(
                            name = name,
                            fullPath = fullPath,
                            isDir = isDir,
                            isHidden = isHidden,
                            sizeBytes = size,
                            modifiedKey = modKey,
                            modifiedLabel = modLabel,
                        )
                    }
                }
            } while (FindNextFileW(handle, data.ptr) != 0)
        } finally {
            FindClose(handle)
        }
        out
    }

    private fun resolveDirectoryTarget(path: String): String? {
        val norm = DirectoryPickerModel.normalizeDir(path)
        if (dirExists(norm)) return norm
        if (DirectoryPickerModel.isShortcutName(norm) && fileExists(norm)) {
            return when (val r = resolveShortcut(norm)) {
                is ShortcutTarget.Directory -> r.path
                is ShortcutTarget.Missing -> {
                    errorText = "Shortcut target not found: ${r.path}"
                    null
                }
                is ShortcutTarget.File -> {
                    errorText = "Shortcut does not lead to a directory."
                    null
                }
                null -> {
                    errorText = "Shortcut target not found: $norm"
                    null
                }
            }
        }
        errorText = "Directory not found: $norm"
        return null
    }

    private fun openEntry(entry: DirEntry) {
        if (entry.shortcutTarget != null) {
            val resolved = resolveDirectoryTarget(entry.fullPath)
            if (resolved == null) {
                dialogHwnd?.let { InvalidateRect(it, null, 0) }
                return
            }
            navigateTo(resolved)
        } else {
            navigateTo(entry.fullPath)
        }
    }

    private fun navigateTo(target: String, pushBack: Boolean = true) {
        val norm = resolveDirectoryTarget(target)
        if (norm == null) {
            dialogHwnd?.let { InvalidateRect(it, null, 0) }
            return
        }
        if (pushBack && currentDir.isNotEmpty() && !currentDir.equals(norm, ignoreCase = true)) {
            backStack += currentDir
            forwardStack.clear()
        }
        currentDir = norm
        selectedPath = null
        scrollOffset = 0
        errorText = null
        creatingDir = false
        editNewDir?.let { ShowWindow(it, SW_HIDE) }
        editPath?.let { SetWindowTextW(it, norm) }
        reloadEntries()
        dialogHwnd?.let { InvalidateRect(it, null, 0) }
    }

    private fun reloadEntries() {
        allEntries = listDirectory(currentDir)
        applyFilterAndSort()
    }

    private fun applyFilterAndSort() {
        visibleEntries = DirectoryPickerModel.filterAndSort(allEntries, searchQuery, showHidden, sortCol, sortAsc)
        if (selectedPath != null && visibleEntries.none { it.isDir && it.fullPath.equals(selectedPath, ignoreCase = true) }) {
            selectedPath = null
        }
        clampScroll()
    }

    private fun clampScroll() {
        val viewH = maxOf(0, listBounds[3] - listBounds[1])
        val rowPitch = s(ROW_H_DP + ROW_GAP_DP)
        val totalH = visibleEntries.size * rowPitch
        val maxScroll = maxOf(0, totalH - viewH)
        scrollOffset = scrollOffset.coerceIn(0, maxScroll)
    }

    private fun createNewDirectory() {
        val name = readEdit(editNewDir).trim()
        if (name.isEmpty()) {
            errorText = "Enter a directory name."
            dialogHwnd?.let { InvalidateRect(it, null, 0) }
            return
        }
        if (name.any { it in "\\/:*?\"<>|" } || name == "." || name == "..") {
            errorText = "Directory name contains invalid characters."
            dialogHwnd?.let { InvalidateRect(it, null, 0) }
            return
        }
        val target = DirectoryPickerModel.joinPath(currentDir, name)
        if (dirExists(target)) {
            creatingDir = false
            editNewDir?.let { ShowWindow(it, SW_HIDE) }
            navigateTo(target)
            return
        }
        if (CreateDirectoryW(target, null) == 0) {
            errorText = "Could not create directory '$name'."
            dialogHwnd?.let { InvalidateRect(it, null, 0) }
            return
        }
        creatingDir = false
        editNewDir?.let {
            SetWindowTextW(it, "")
            ShowWindow(it, SW_HIDE)
        }
        navigateTo(target)
    }

    private fun close(picked: String?) {
        val cb = onPicked
        onPicked = null
        val h = dialogHwnd
        dialogHwnd = null
        editPath = null
        editSearch = null
        editNewDir = null
        ownerHwnd?.let {
            EnableWindow(it, 1)
            SetForegroundWindow(it)
        }
        ownerHwnd = null
        if (h != null) DestroyWindow(h)
        if (picked != null) cb?.invoke(picked)
    }

    private fun confirmSelection() {
        // If user typed a path directly into the path bar and pressed Choose directory, honor it.
        val typed = DirectoryPickerModel.normalizeDir(readEdit(editPath))
        if (!typed.equals(currentDir, ignoreCase = true)) {
            if (DirectoryPickerModel.isShortcutName(typed) && fileExists(typed)) {
                val resolved = resolveDirectoryTarget(typed)
                if (resolved != null) {
                    close(resolved)
                } else {
                    dialogHwnd?.let { InvalidateRect(it, null, 0) }
                }
                return
            }
            if (dirExists(typed)) {
                close(typed)
                return
            }
        }
        val sel = selectedPath
        if (sel != null) {
            val selEntry = visibleEntries.firstOrNull { it.fullPath.equals(sel, ignoreCase = true) }
            if (selEntry?.shortcutTarget != null || DirectoryPickerModel.isShortcutName(sel)) {
                val resolved = resolveDirectoryTarget(selEntry?.fullPath ?: sel)
                if (resolved != null) {
                    close(resolved)
                } else {
                    dialogHwnd?.let { InvalidateRect(it, null, 0) }
                }
                return
            }
            if (dirExists(sel)) {
                close(sel)
                return
            }
        }
        if (dirExists(currentDir)) {
            close(currentDir)
        } else {
            errorText = "Directory does not exist."
            dialogHwnd?.let { InvalidateRect(it, null, 0) }
        }
    }

    private fun goBack() {
        if (backStack.isNotEmpty()) {
            val prev = backStack.removeAt(backStack.lastIndex)
            forwardStack += currentDir
            navigateTo(prev, pushBack = false)
        }
        dialogHwnd?.let { SetFocus(it) }
    }

    private fun goForward() {
        if (forwardStack.isNotEmpty()) {
            val next = forwardStack.removeAt(forwardStack.lastIndex)
            backStack += currentDir
            navigateTo(next, pushBack = false)
        }
        dialogHwnd?.let { SetFocus(it) }
    }

    private fun cycleFocus(current: HWND?, reverse: Boolean) {
        val h = dialogHwnd ?: return
        val order = buildList<HWND> {
            editPath?.let(::add)
            editSearch?.let(::add)
            if (creatingDir) editNewDir?.let(::add)
            add(h)
        }
        if (order.isEmpty()) return
        val idx = order.indexOf(current)
        val next = when {
            idx < 0 -> if (reverse) order.last() else order.first()
            reverse -> order[(idx - 1 + order.size) % order.size]
            else -> order[(idx + 1) % order.size]
        }
        SetFocus(next)
        InvalidateRect(h, null, 0)
    }

    internal fun handleEditMessage(edit: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        val h = dialogHwnd
        when (msg.toInt()) {
            WM_SYSKEYDOWN -> {
                val vk = wParam.toInt()
                if (vk == VK_LEFT) { goBack(); return 0 }
                if (vk == VK_RIGHT) { goForward(); return 0 }
            }
            WM_KEYDOWN -> {
                when (wParam.toInt()) {
                    VK_RETURN -> {
                        when (edit) {
                            editPath -> {
                                val target = readEdit(editPath)
                                navigateTo(target)
                                if (errorText == null) h?.let { SetFocus(it) }
                            }
                            editNewDir -> createNewDirectory()
                            editSearch -> {
                                val firstDir = visibleEntries.firstOrNull { it.isDir }
                                if (firstDir != null) selectedPath = firstDir.fullPath
                                h?.let { SetFocus(it); InvalidateRect(it, null, 0) }
                            }
                        }
                        return 0
                    }
                    VK_ESCAPE -> {
                        when (edit) {
                            editPath -> {
                                val cur = readEdit(editPath)
                                if (!cur.equals(currentDir, ignoreCase = true) || errorText != null) {
                                    SetWindowTextW(edit, currentDir)
                                    errorText = null
                                    h?.let { InvalidateRect(it, null, 0) }
                                } else {
                                    h?.let { SetFocus(it); InvalidateRect(it, null, 0) }
                                }
                            }
                            editSearch -> {
                                if (searchQuery.isNotEmpty() || readEdit(editSearch).isNotEmpty()) {
                                    SetWindowTextW(edit, "")
                                    searchQuery = ""
                                    applyFilterAndSort()
                                    h?.let { InvalidateRect(it, null, 0) }
                                } else {
                                    h?.let { SetFocus(it); InvalidateRect(it, null, 0) }
                                }
                            }
                            editNewDir -> {
                                if (readEdit(editNewDir).isNotEmpty()) {
                                    SetWindowTextW(edit, "")
                                    errorText = null
                                    h?.let { InvalidateRect(it, null, 0) }
                                } else {
                                    creatingDir = false
                                    errorText = null
                                    ShowWindow(edit, SW_HIDE)
                                    h?.let { SetFocus(it); InvalidateRect(it, null, 0) }
                                }
                            }
                        }
                        return 0
                    }
                    VK_TAB -> {
                        val shift = (GetKeyState(VK_SHIFT).toInt() and 0x8000) != 0
                        cycleFocus(edit, reverse = shift)
                        return 0
                    }
                }
            }
            WM_CHAR -> {
                val ch = wParam.toInt()
                if (ch == 13 || ch == 10 || ch == 9 || ch == 27) return 0
            }
        }
        val orig = origEditProc
        val result = if (orig != null) CallWindowProcW(orig, edit, msg, wParam, lParam) else DefWindowProcW(edit, msg, wParam, lParam)
        if (msg.toInt() == WM_PAINT && edit == editSearch) drawSearchHint(edit)
        return result
    }

    /** The field is a window of its own, so its hint has to be drawn in it: whatever the dialog draws there is covered. */
    private fun drawSearchHint(edit: HWND): Unit = memScoped {
        if (GetFocus() == edit || readEdit(edit).isNotEmpty()) return
        val rc = alloc<RECT>()
        GetClientRect(edit, rc.ptr)
        val dc = GetDC(edit) ?: return
        val c = GfxCanvas(dc, currentDpi)
        c.drawText("Search this directory", rc.left, rc.top, rc.right, rc.bottom, GdiTheme.onSurfaceVariant, GdiTheme.fontBody(currentDpi))
        c.close()
        ReleaseDC(edit, dc)
    }

    internal fun isOpenForTest(): Boolean = dialogHwnd != null
    internal fun hwndForTest(): HWND? = dialogHwnd
    internal fun currentDirForTest(): String = currentDir
    internal fun selectedPathForTest(): String? = selectedPath
    internal fun errorTextForTest(): String? = errorText
    internal fun visibleEntriesForTest(): List<DirEntry> = visibleEntries
    internal fun visibleDirPathsForTest(): List<String> = visibleEntries.filter { it.isDir }.map { it.fullPath }
    internal fun clickHitForTest(id: String): Boolean {
        val hit = hits.firstOrNull { it.id == id } ?: return false
        hit.onClick?.invoke()
        dialogHwnd?.let { InvalidateRect(it, null, 0) }
        return hit.onClick != null
    }
    internal fun hitTipForTest(id: String): String? = hits.firstOrNull { it.id == id }?.tip
    internal fun navigateForTest(dir: String) = navigateTo(dir)
    internal fun selectForTest(path: String?) { selectedPath = path }
    internal fun editPathForTest(): HWND? = editPath
    internal fun editSearchForTest(): HWND? = editSearch
    internal fun hitsForTest(): List<RectHit> = hits
    internal fun refreshHitsForTest() { dialogHwnd?.let { paint(it) } }

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
        val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_CLOSE -> {
                close(null)
                return 0
            }
            WM_TIMER -> {
                if (wParam == TIP_TIMER) {
                    KillTimer(h, TIP_TIMER)
                    tipId = hoveredId
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_CTLCOLOREDIT -> {
                val hdc = kotlinx.cinterop.interpretCPointer<HDC__>(kotlinx.cinterop.nativeNullPtr + wParam.toLong())
                SetTextColor(hdc, GdiTheme.onSurface)
                SetBkColor(hdc, GdiTheme.field)
                return editBrush?.rawValue?.toLong() ?: 0L
            }
            WM_COMMAND -> {
                val id = wParam.toInt() and 0xFFFF
                val notify = (wParam.toInt() shr 16) and 0xFFFF
                if (notify == EN_SETFOCUS || notify == EN_KILLFOCUS) {
                    if (id == ID_SEARCH_EDIT) InvalidateRect(editSearch, null, 1)
                    InvalidateRect(h, null, 0)
                } else if (notify == EN_CHANGE && id == ID_SEARCH_EDIT) {
                    searchQuery = readEdit(editSearch)
                    scrollOffset = 0
                    applyFilterAndSort()
                    InvalidateRect(h, null, 0)
                } else if (notify == EN_CHANGE && id == ID_PATH_EDIT && errorText != null) {
                    errorText = null
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_SYSKEYDOWN -> {
                when (wParam.toInt()) {
                    VK_LEFT -> { goBack(); return 0 }
                    VK_RIGHT -> { goForward(); return 0 }
                }
            }
            WM_KEYDOWN -> {
                val vk = wParam.toInt()
                val focus = GetFocus()
                when (vk) {
                    VK_TAB -> {
                        val shift = (GetKeyState(VK_SHIFT).toInt() and 0x8000) != 0
                        cycleFocus(focus, reverse = shift)
                        return 0
                    }
                    VK_ESCAPE -> {
                        if (creatingDir) {
                            creatingDir = false
                            editNewDir?.let { ShowWindow(it, SW_HIDE) }
                            InvalidateRect(h, null, 0)
                        } else {
                            close(null)
                        }
                        return 0
                    }
                    VK_RETURN -> {
                        when (focus) {
                            editPath -> {
                                navigateTo(readEdit(editPath))
                                if (errorText == null) SetFocus(h)
                            }
                            editNewDir -> createNewDirectory()
                            else -> {
                                val sel = selectedPath
                                if (sel != null) {
                                    val entry = visibleEntries.firstOrNull { it.fullPath.equals(sel, ignoreCase = true) }
                                    if (entry != null) openEntry(entry) else navigateTo(sel)
                                    SetFocus(h)
                                } else {
                                    confirmSelection()
                                }
                            }
                        }
                        return 0
                    }
                    VK_BACK -> {
                        if (focus != editPath && focus != editSearch && focus != editNewDir) {
                            DirectoryPickerModel.parentOf(currentDir)?.let { navigateTo(it) }
                            SetFocus(h)
                            return 0
                        }
                    }
                    VK_UP, VK_DOWN, VK_HOME, VK_END -> {
                        if (focus != editPath && focus != editSearch && focus != editNewDir) {
                            val dirs = visibleEntries.filter { it.isDir }
                            if (dirs.isNotEmpty()) {
                                val idx = dirs.indexOfFirst { it.fullPath.equals(selectedPath, ignoreCase = true) }
                                val nextIdx = when (vk) {
                                    VK_HOME -> 0
                                    VK_END -> dirs.lastIndex
                                    VK_DOWN -> if (idx < 0) 0 else minOf(dirs.lastIndex, idx + 1)
                                    else -> if (idx < 0) dirs.lastIndex else maxOf(0, idx - 1)
                                }
                                selectedPath = dirs[nextIdx].fullPath
                                errorText = null
                                ensureRowVisible(nextIdx)
                                InvalidateRect(h, null, 0)
                            }
                            return 0
                        }
                    }
                }
            }
            WM_MOUSEWHEEL -> {
                val delta = ((wParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val step = s(ROW_H_DP + ROW_GAP_DP) * 3
                scrollOffset -= (delta / 120) * step
                clampScroll()
                InvalidateRect(h, null, 0)
                return 0
            }
            WM_MOUSEMOVE -> {
                if (!trackingMouse) {
                    memScoped {
                        val tme = alloc<TRACKMOUSEEVENT>()
                        tme.cbSize = sizeOf<TRACKMOUSEEVENT>().toUInt()
                        tme.dwFlags = TME_LEAVE.toUInt()
                        tme.hwndTrack = h
                        TrackMouseEvent(tme.ptr)
                    }
                    trackingMouse = true
                }
                val hit = hits.lastOrNull { it.contains(x, y) }
                if (hit?.id != hoveredId) {
                    hoveredId = hit?.id
                    tipId = null
                    if (hit?.tip != null) SetTimer(h, TIP_TIMER, TIP_DELAY_MS, null) else KillTimer(h, TIP_TIMER)
                    InvalidateRect(h, null, 0)
                }
                if (tipId == null) tipX = x
                SetCursor(LoadCursorW(null, if (hit?.onClick != null) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_MOUSELEAVE -> {
                trackingMouse = false
                KillTimer(h, TIP_TIMER)
                tipId = null
                if (hoveredId != null) {
                    hoveredId = null
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_LBUTTONUP -> {
                tipId = null
                val hit = hits.lastOrNull { it.contains(x, y) }
                if (hit?.onClick != null) {
                    hit.onClick.invoke()
                } else if (x in listBounds[0] until listBounds[2] && y in listBounds[1] until listBounds[3]) {
                    // Clicking empty space in the list clears row pick so Choose directory picks currentDir.
                    if (selectedPath != null) {
                        selectedPath = null
                    }
                    errorText = null
                    SetFocus(h)
                }
                InvalidateRect(h, null, 0)
                return 0
            }
            WM_LBUTTONDBLCLK -> {
                if (x in listBounds[0] until listBounds[2] && y in listBounds[1] until listBounds[3]) {
                    val rowPitch = s(ROW_H_DP + ROW_GAP_DP)
                    val idx = (y - listBounds[1] + scrollOffset) / rowPitch
                    val entry = visibleEntries.getOrNull(idx)
                    if (entry != null && entry.isDir) {
                        openEntry(entry)
                    }
                }
                return 0
            }
            WM_PAINT -> {
                paint(h)
                return 0
            }
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    private fun ensureRowVisible(index: Int) {
        val pitch = s(ROW_H_DP + ROW_GAP_DP)
        val top = index * pitch
        val bot = top + s(ROW_H_DP)
        val viewH = maxOf(1, listBounds[3] - listBounds[1])
        if (top < scrollOffset) scrollOffset = top
        else if (bot > scrollOffset + viewH) scrollOffset = bot - viewH
        clampScroll()
    }

    private fun paint(h: HWND) = paintBuffered(h, WindowsPlatform.getWindowDpi(h)) { c, w, height ->
        currentDpi = c.dpi
        positionEdits(w, c.dpi)
        val out = mutableListOf<RectHit>()
        draw(c, w, height, out)
        hits = out
    }

    private fun draw(c: GfxCanvas, w: Int, h: Int, out: MutableList<RectHit>) {
        val dpi = c.dpi
        val toolsH = c.s(TOOLS_H_DP)
        val placesW = c.s(PLACES_W_DP)
        val footH = c.s(FOOT_H_DP)
        val bodyB = h - footH
        val linePx = maxOf(1, c.s(1))

        // Three flush grounds edge-to-edge: toolbar/footer (surfaceHigh), places (surfaceContainer), files (surface).
        c.fillBox(0, 0, w, toolsH, GdiTheme.surfaceHigh)
        c.fillBox(0, bodyB, w, h, GdiTheme.surfaceHigh)
        c.fillBox(0, toolsH, placesW, bodyB, GdiTheme.surfaceContainer)
        c.fillBox(placesW, toolsH, w, bodyB, GdiTheme.surface)

        // 1px flush lines where the three grounds meet.
        c.fillBox(0, toolsH - linePx, w, toolsH, GdiTheme.outlineVariant)
        c.fillBox(0, bodyB, w, bodyB + linePx, GdiTheme.outlineVariant)
        c.fillBox(placesW - linePx, toolsH, placesW, bodyB, GdiTheme.outlineVariant)

        // ---- Toolbar ----
        val toolTop = (toolsH - c.s(FIELD_DP)) / 2
        val toolBtnSz = c.s(TOOL_BTN_DP)
        val toolBtnY = (toolsH - toolBtnSz) / 2
        val toolIconOff = (toolBtnSz - c.sf(20f)) / 2f
        fun toolIcon(
            x: Int,
            id: String,
            icon: String,
            enabled: Boolean,
            tip: String,
            disabledTip: String? = null,
            active: Boolean = false,
            onClick: () -> Unit,
        ) {
            val bg = when {
                active -> GdiTheme.selected
                enabled && hoveredId == id -> GdiTheme.surfaceHighest
                else -> null
            }
            if (bg != null) c.drawRoundRect(x, toolBtnY, x + toolBtnSz, toolBtnY + toolBtnSz, c.sf(10f), bg)
            val tint = if (!enabled) GdiTheme.outline else if (active) GdiTheme.onSelected else if (hoveredId == id) GdiTheme.onSurface else GdiTheme.onSurfaceVariant
            c.drawIcon(icon, x + toolIconOff, toolBtnY + toolIconOff, c.sf(20f), tint)
            out += RectHit(
                x, toolBtnY, x + toolBtnSz, toolBtnY + toolBtnSz, id,
                tip = if (enabled) tip else (disabledTip ?: tip),
                onClick = if (enabled) onClick else null,
            )
        }

        val canBack = backStack.isNotEmpty()
        val canFwd = forwardStack.isNotEmpty()
        val canUp = DirectoryPickerModel.parentOf(currentDir) != null
        toolIcon(c.s(12), "fp:back", MaterialIcons.ARROW_BACK, canBack, "Back", "No previous directory") {
            goBack()
        }
        toolIcon(c.s(12 + TOOL_BTN_STEP_DP), "fp:fwd", MaterialIcons.ARROW_FORWARD, canFwd, "Forward", "No next directory") {
            goForward()
        }
        toolIcon(c.s(12 + 2 * TOOL_BTN_STEP_DP), "fp:up", MaterialIcons.ARROW_UPWARD, canUp, "Up (Backspace)", "Already at drive root") {
            DirectoryPickerModel.parentOf(currentDir)?.let { navigateTo(it) }
            dialogHwnd?.let { SetFocus(it) }
        }

        val navEnd = c.s(12 + TOOL_ICON_SPAN_DP)
        val rightIconsW = c.s(TOOL_ICON_SPAN_DP + 12 + 8)
        val searchW = c.s(200)
        val searchR = w - rightIconsW
        val searchL = searchR - searchW
        val pathL = navEnd + c.s(8)
        val pathR = searchL - c.s(8)
        val focus = GetFocus()
        val fieldIconY = toolTop + (c.s(FIELD_DP) - c.sf(16f)) / 2f

        c.drawField(pathL, toolTop, pathR, toolTop + c.s(FIELD_DP), GdiTheme.field, focused = focus == editPath, error = errorText != null && !creatingDir)
        c.drawIcon(MaterialIcons.FOLDER, pathL + c.sf(10f), fieldIconY, c.sf(16f), GdiTheme.onSurfaceVariant)

        c.drawField(searchL, toolTop, searchR, toolTop + c.s(FIELD_DP), GdiTheme.field, focused = focus == editSearch)
        c.drawIcon(MaterialIcons.SEARCH, searchL + c.sf(10f), fieldIconY, c.sf(16f), GdiTheme.onSurfaceVariant)

        val rightX = searchR + c.s(8)
        toolIcon(rightX, "fp:newdir", MaterialIcons.CREATE_NEW_FOLDER, true, "New directory", active = creatingDir) {
            creatingDir = !creatingDir
            errorText = null
            editNewDir?.let {
                ShowWindow(it, if (creatingDir) SW_SHOW else SW_HIDE)
                if (creatingDir) {
                    SetWindowTextW(it, "")
                    SetFocus(it)
                } else {
                    dialogHwnd?.let { d -> SetFocus(d) }
                }
            }
        }
        toolIcon(
            rightX + c.s(TOOL_BTN_STEP_DP),
            "fp:hidden",
            MaterialIcons.VISIBILITY,
            true,
            if (showHidden) "Hide hidden files" else "Show hidden files",
            active = showHidden,
        ) {
            showHidden = !showHidden
            applyFilterAndSort()
            dialogHwnd?.let { SetFocus(it) }
        }
        toolIcon(rightX + c.s(2 * TOOL_BTN_STEP_DP), "fp:refresh", MaterialIcons.REFRESH, true, "Refresh") {
            reloadEntries()
            dialogHwnd?.let { SetFocus(it) }
        }

        // ---- Left Places Sidebar ----
        var py = toolsH + c.s(12)
        var lastSection = ""
        val placeRowH = c.s(32)
        for (pl in places) {
            if (pl.section != lastSection) {
                if (lastSection.isNotEmpty()) py += c.s(10)
                c.drawText(pl.section, c.s(16), py, placesW - c.s(12), py + c.s(18), GdiTheme.onSurfaceVariant, GdiTheme.fontMicro(dpi))
                py += c.s(22)
                lastSection = pl.section
            }
            if (py + placeRowH > bodyB - c.s(8)) break
            val isCur = currentDir.equals(pl.path, ignoreCase = true)
            val pid = "fp:place:${pl.path}"
            if (isCur || hoveredId == pid) {
                c.drawRoundRect(c.s(10), py, placesW - c.s(10), py + placeRowH, c.sf(10f), if (isCur) GdiTheme.selected else GdiTheme.hover)
            }
            c.drawIcon(pl.icon, c.sf(18f), py + (placeRowH - c.sf(16f)) / 2f, c.sf(16f), if (isCur) GdiTheme.onSelected else GdiTheme.onSurfaceVariant)
            c.drawText(pl.label, c.s(40), py, placesW - c.s(14), py + placeRowH, if (isCur) GdiTheme.onSelected else GdiTheme.onSurface, GdiTheme.fontBody(dpi), DT_LEFT or DT_SINGLELINE or DT_VCENTER or DT_END_ELLIPSIS or DT_NOPREFIX)
            val cutLabel = c.tipIfCut(pl.label, GdiTheme.fontBody(dpi), placesW - c.s(14) - c.s(40))
            out += RectHit(c.s(10), py, placesW - c.s(10), py + placeRowH, pid, tip = cutLabel) { navigateTo(pl.path) }
            py += placeRowH + c.s(2)
        }

        // ---- Right TabularList ----
        val listPad = c.s(16)
        val colL = placesW + listPad
        val colR = w - listPad
        var contentTop = toolsH + c.s(8)

        if (creatingDir) {
            val ndR = w - c.s(ND_RIGHT_DP)
            c.drawField(colL, contentTop, ndR, contentTop + c.s(FIELD_DP), GdiTheme.field, focused = focus == editNewDir)
            val createL = ndR + c.s(8)
            val createW = c.buttonWidth("Create")
            c.drawButton(createL, contentTop, createL + createW, contentTop + c.s(FIELD_DP), "Create", hoveredId == "fp:nd_ok", ButtonKind.MAIN)
            out += RectHit(createL, contentTop, createL + createW, contentTop + c.s(FIELD_DP), "fp:nd_ok") { createNewDirectory() }
            val cancelL = createL + createW + c.s(8)
            val cancelW = c.buttonWidth("Cancel")
            c.drawButton(cancelL, contentTop, cancelL + cancelW, contentTop + c.s(FIELD_DP), "Cancel", hoveredId == "fp:nd_cancel", ButtonKind.PLAIN)
            out += RectHit(cancelL, contentTop, cancelL + cancelW, contentTop + c.s(FIELD_DP), "fp:nd_cancel") {
                creatingDir = false
                editNewDir?.let { ShowWindow(it, SW_HIDE) }
            }
            contentTop += c.s(FIELD_DP + 8)
        }

        // Column headers (Name, Modified, Size)
        val sizeL = colR - c.s(SIZE_W_DP)
        val dateL = sizeL - c.s(DATE_W_DP)
        val headH = c.s(COL_HEAD_H_DP)
        fun colHead(l: Int, r: Int, col: PickerSortCol, label: String, alignRight: Boolean = false) {
            val arrow = if (sortCol == col) (if (sortAsc) " ↑" else " ↓") else ""
            val flags = (if (alignRight) DT_RIGHT else DT_LEFT) or DT_SINGLELINE or DT_VCENTER or DT_NOPREFIX
            val cid = "fp:sort:${col.name}"
            val color = if (sortCol == col || hoveredId == cid) GdiTheme.onSurface else GdiTheme.onSurfaceVariant
            c.drawText("$label$arrow", l + c.s(10), contentTop, r - c.s(10), contentTop + headH, color, GdiTheme.fontChip(dpi), flags)
            out += RectHit(l, contentTop, r, contentTop + headH, cid) {
                if (sortCol == col) sortAsc = !sortAsc else { sortCol = col; sortAsc = true }
                applyFilterAndSort()
            }
        }
        colHead(colL, dateL, PickerSortCol.NAME, "Name")
        colHead(dateL, sizeL, PickerSortCol.MODIFIED, "Modified")
        colHead(sizeL, colR, PickerSortCol.SIZE, "Size", alignRight = true)

        val rowsTop = contentTop + headH + c.s(2)
        val rowsBot = bodyB - c.s(8)
        listBounds[0] = colL
        listBounds[1] = rowsTop
        listBounds[2] = colR
        listBounds[3] = rowsBot
        clampScroll()

        if (visibleEntries.isEmpty()) {
            val msg = if (searchQuery.isNotBlank()) "No matching directories or files." else "Empty directory."
            c.drawText(msg, colL + c.s(12), rowsTop + c.s(12), colR - c.s(12), rowsTop + c.s(40), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi))
        } else {
            val rowH = c.s(ROW_H_DP)
            val pitch = c.s(ROW_H_DP + ROW_GAP_DP)
            val startIdx = maxOf(0, scrollOffset / pitch)
            for (i in startIdx until visibleEntries.size) {
                val ry = rowsTop + i * pitch - scrollOffset
                if (ry >= rowsBot) break
                if (ry + rowH <= rowsTop) continue
                val e = visibleEntries[i]
                val isPicked = e.isDir && selectedPath != null && e.fullPath.equals(selectedPath, ignoreCase = true)
                val rid = "fp:row:$i"
                val isHov = e.isDir && hoveredId == rid
                val bg = when {
                    isPicked -> GdiTheme.selected
                    isHov -> GdiTheme.hover
                    else -> GdiTheme.surfaceContainer
                }
                // A picked row has large corners, and so have the two ends of the list.
                val roundTop = isPicked || i == 0
                val roundBottom = isPicked || i == visibleEntries.lastIndex
                c.drawRoundRect(colL, ry, colR, ry + rowH, if (roundTop || roundBottom) c.sf(12f) else c.sf(6f), bg)
                if (roundTop != roundBottom) {
                    val mid = ry + rowH / 2
                    c.drawRoundRect(colL, if (roundTop) mid else ry, colR, if (roundTop) ry + rowH else mid, c.sf(6f), bg)
                }
                val iconTint = when {
                    isPicked -> GdiTheme.onSelected
                    e.isDir -> GdiTheme.primary
                    else -> GdiTheme.outline
                }
                val nameTint = when {
                    isPicked -> GdiTheme.onSelected
                    e.isDir -> GdiTheme.onSurface
                    else -> GdiTheme.outline
                }
                val metaTint = when {
                    isPicked -> GdiTheme.onSelected
                    e.isDir -> GdiTheme.onSurfaceVariant
                    else -> GdiTheme.outline
                }
                val icon = if (e.isDir) MaterialIcons.FOLDER else MaterialIcons.DESCRIPTION
                c.drawIcon(icon, colL + c.sf(10f), ry + (rowH - c.sf(16f)) / 2f, c.sf(16f), iconTint)
                c.drawText(
                    e.name,
                    colL + c.s(34), ry, dateL - c.s(8), ry + rowH,
                    nameTint, GdiTheme.fontBody(dpi),
                    DT_LEFT or DT_SINGLELINE or DT_VCENTER or DT_END_ELLIPSIS or DT_NOPREFIX,
                )
                if (e.modifiedLabel.isNotEmpty()) {
                    c.drawText(
                        e.modifiedLabel,
                        dateL + c.s(10), ry, sizeL - c.s(8), ry + rowH,
                        metaTint, GdiTheme.fontBody(dpi),
                        DT_LEFT or DT_SINGLELINE or DT_VCENTER or DT_END_ELLIPSIS or DT_NOPREFIX,
                    )
                }
                if (!e.isDir) {
                    c.drawText(
                        DirectoryPickerModel.formatSize(e.sizeBytes),
                        sizeL + c.s(6), ry, colR - c.s(10), ry + rowH,
                        metaTint, GdiTheme.fontBody(dpi),
                        DT_RIGHT or DT_SINGLELINE or DT_VCENTER or DT_NOPREFIX,
                    )
                }
                val cutName = c.tipIfCut(e.name, GdiTheme.fontBody(dpi), dateL - c.s(8) - colL - c.s(34))
                if (!e.isDir) {
                    if (cutName != null) out += RectHit(colL, ry, colR, ry + rowH, rid, tip = cutName)
                } else {
                    out += RectHit(colL, ry, colR, ry + rowH, rid, tip = cutName) {
                        selectedPath = e.fullPath
                        errorText = null
                        dialogHwnd?.let { SetFocus(it) }
                    }
                }
            }
        }

        // ---- Footer ----
        val btnH = c.s(DIALOG_BUTTON_DP)
        val btnY = bodyB + (footH - btnH) / 2
        val chooseLabel = "Choose directory"
        val chooseW = c.buttonWidth(chooseLabel)
        val chooseL = w - c.s(20) - chooseW
        val cancelW = c.buttonWidth("Cancel")
        val cancelL = chooseL - c.s(8) - cancelW
        c.drawButton(cancelL, btnY, cancelL + cancelW, btnY + btnH, "Cancel", hoveredId == "fp:cancel", ButtonKind.PLAIN)
        out += RectHit(cancelL, btnY, cancelL + cancelW, btnY + btnH, "fp:cancel") { close(null) }
        c.drawButton(chooseL, btnY, chooseL + chooseW, btnY + btnH, chooseLabel, hoveredId == "fp:choose", ButtonKind.MAIN)
        out += RectHit(chooseL, btnY, chooseL + chooseW, btnY + btnH, "fp:choose") { confirmSelection() }

        val selectedEntry = selectedPath?.let { sp -> visibleEntries.firstOrNull { it.fullPath.equals(sp, ignoreCase = true) } }
        val status = errorText ?: (selectedEntry?.shortcutTarget ?: selectedPath ?: currentDir)
        val statusTint = if (errorText != null) GdiTheme.error else GdiTheme.onSurfaceVariant
        c.drawText(
            status,
            c.s(20), btnY, cancelL - c.s(16), btnY + btnH,
            statusTint, GdiTheme.fontSmall(dpi),
            DT_LEFT or DT_SINGLELINE or DT_VCENTER or DT_END_ELLIPSIS or DT_NOPREFIX,
        )

        c.tipIfCut(status, GdiTheme.fontSmall(dpi), cancelL - c.s(16) - c.s(20))?.let {
            out += RectHit(c.s(20), btnY, cancelL - c.s(16), btnY + btnH, "fp:status", tip = it)
        }

        out.firstOrNull { it.id == tipId }?.let { hit ->
            hit.tip?.let { c.drawTooltip(it, maxOf(hit.left, tipX), hit.bottom + c.s(4), w - c.s(8), h - c.s(8)) }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun dirPickerWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return DirectoryPickerDialog.handleMessage(hwnd, msg, wParam, lParam)
}

@OptIn(ExperimentalForeignApi::class)
private fun dirPickerEditSubclassProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return DirectoryPickerDialog.handleEditMessage(hwnd, msg, wParam, lParam)
}
