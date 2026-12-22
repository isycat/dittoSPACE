package space.ditto.companion

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.winui.ds_path_add_cubic
import platform.winui.ds_path_add_line
import platform.winui.ds_path_close_figure
import platform.winui.ds_path_create
import platform.winui.ds_path_destroy
import platform.winui.ds_path_fill
import platform.winui.ds_path_start_figure

/**
 * Exact Material Symbols vector icon paths (`viewBox="0 -960 960 960"`) rendered with
 * GDI+ subpixel anti-aliasing at any DPI.
 */
@OptIn(ExperimentalForeignApi::class)
object MaterialIcons {
    // Original companion Material Symbols paths (viewBox 0 -960 960 960)
    const val BEDTIME_FILLED =
        "M484-80q-84 0-157.5-32t-128-86.5Q144-253 112-326.5T80-484q0-128 72-232t193-146q22-8 41 5.5t18 36.5q-3 85 27 162t90 137q60 60 137 90t162 27q26-1 38.5 17.5T863-345q-44 120-147.5 192.5T484-80Z"

    const val PAUSE =
        "M600-200q-33 0-56.5-23.5T520-280v-400q0-33 23.5-56.5T600-760h80q33 0 56.5 23.5T760-680v400q0 33-23.5 56.5T680-200h-80Zm-320 0q-33 0-56.5-23.5T200-280v-400q0-33 23.5-56.5T280-760h80q33 0 56.5 23.5T440-680v400q0 33-23.5 56.5T360-200h-80Zm320-80h80v-400h-80v400Zm-320 0h80v-400h-80v400Z"

    const val PLAY =
        "M320-200v-560l440 280-440 280Zm80-280Zm0 134 210-134-210-134v268Z"

    const val COMPUTER =
        "M80-120q-17 0-28.5-11.5T40-160q0-17 11.5-28.5T80-200h800q17 0 28.5 11.5T920-160q0 17-11.5 28.5T880-120H80Zm80-120q-33 0-56.5-23.5T80-320v-440q0-33 23.5-56.5T160-840h640q33 0 56.5 23.5T880-760v440q0 33-23.5 56.5T800-240H160Zm0-80h640v-440H160v440Z"

    const val OPEN_IN_NEW =
        "M200-120q-33 0-56.5-23.5T120-200v-560q0-33 23.5-56.5T200-840h240q17 0 28.5 11.5T480-800q0 17-11.5 28.5T440-760H200v560h560v-240q0-17 11.5-28.5T800-480q17 0 28.5 11.5T840-440v240q0 33-23.5 56.5T760-120H200Zm560-584L416-360q-11 11-28 11t-28-11q-11-11-11-28t11-28l344-344H600q-17 0-28.5-11.5T560-800q0-17 11.5-28.5T600-840h200q17 0 28.5 11.5T840-800v200q0 17-11.5 28.5T800-560q-17 0-28.5-11.5T760-600v-104Z"

    const val TUNE =
        "M440-120v-240h80v80h320v80H520v80h-80Zm-320-80v-80h240v80H120Zm160-160v-80H120v-80h160v-80h80v240h-80Zm160-80v-80h400v80H440Zm160-160v-240h80v80h160v80H680v80h-80Zm-480-80v-80h400v80H120Z"

    const val DNS =
        "M200-160q-33 0-56.5-23.5T120-240v-160q0-33 23.5-56.5T200-480h560q33 0 56.5 23.5T840-400v160q0 33-23.5 56.5T760-160H200Zm0-80h560v-160H200v160Zm80-40q17 0 28.5-11.5T320-320q0-17-11.5-28.5T280-360q-17 0-28.5 11.5T240-320q0 17 11.5 28.5T280-280Zm-80-240q-33 0-56.5-23.5T120-600v-160q0-33 23.5-56.5T200-840h560q33 0 56.5 23.5T840-760v160q0 33-23.5 56.5T760-520H200Zm0-80h560v-160H200v160Zm80-40q17 0 28.5-11.5T320-680q0-17-11.5-28.5T280-720q-17 0-28.5 11.5T240-680q0 17 11.5 28.5T280-640Z"

    const val AUTO_AWESOME =
        "M760-640 698-778 560-840l138-62 62-138 62 138 138 62-138 62-62 138Zm0 560-62-138-138-62 138-62 62-138 62 138 138 62-138 62-62 138ZM360-180 250-420 10-530l240-110 110-240 110 240 240 110-240 110-110 240Zm0-192 52-114 114-52-114-52-52-114-52 114-114 52 114 52 52 114Z"

    const val SPARKLE =
        "M480-80q0-83-31.5-156T363-363q-54-54-127-85.5T80-480q83 0 156-31.5T363-597q54-54 85.5-127T480-880q0 83 31.5 156T597-597q54 54 127 85.5T880-480q-83 0-156 31.5T597-363q-54 54-85.5 127T480-80Z"

    const val SETTINGS =
        "M370-80l-16-128q-13-5-24.5-12T307-235l-119 50L78-375l103-78q-1-7-1-13.5v-27q0-6.5 1-13.5L78-585l110-190 119 50q11-8 23-15t24-12l16-128h220l16 128q13 5 24.5 12t22.5 15l119-50 110 190-103 78q1 7 1 13.5v27q0 6.5-2 13.5l103 78-110 190-118-50q-11 8-23 15t-24 12L590-80H370Zm112-260q58 0 99-41t41-99q0-58-41-99t-99-41q-59 0-99.5 41T342-480q0 58 40.5 99t99.5 41Zm0-80q-25 0-42.5-17.5T422-480q0-25 17.5-42.5T482-540q25 0 42.5 17.5T542-480q0 25-17.5 42.5T482-420Zm-42 260h80l14-106q31-8 57.5-23.5T639-327l99 41 39-68-86-65q5-14 7-29.5t2-31.5q0-16-2-31.5t-7-29.5l86-65-39-68-99 42q-22-23-48.5-38.5T534-694l-14-106h-80l-14 106q-31 8-57.5 23.5T321-633l-99-41-39 68 86 64q-5 15-7 30t-2 32q0 16 2 31t7 30l-86 65 39 68 99-42q22 23 48.5 38.5T426-266l14 106Z"

    fun draw(gfx: COpaquePointer, pathData: String, x: Float, y: Float, size: Float, argb: UInt) {
        val path = ds_path_create() ?: return
        try {
            val scale = size / 960f
            fun sx(vx: Float) = x + vx * scale
            fun sy(vy: Float) = y + (vy + 960f) * scale

            val len = pathData.length
            var idx = 0

            fun skipSep() {
                while (idx < len) {
                    val c = pathData[idx]
                    if (c == ' ' || c == ',' || c == '\t' || c == '\n' || c == '\r') idx++ else break
                }
            }

            fun hasNumber(): Boolean {
                skipSep()
                if (idx >= len) return false
                val c = pathData[idx]
                return c in '0'..'9' || c == '-' || c == '+' || c == '.'
            }

            fun readFloat(): Float {
                skipSep()
                val start = idx
                if (idx < len && (pathData[idx] == '-' || pathData[idx] == '+')) idx++
                while (idx < len && pathData[idx] in '0'..'9') idx++
                if (idx < len && pathData[idx] == '.') {
                    idx++
                    while (idx < len && pathData[idx] in '0'..'9') idx++
                }
                return pathData.substring(start, idx).toFloatOrNull() ?: 0f
            }

            var cx = 0f
            var cy = 0f
            var startX = 0f
            var startY = 0f
            var lastCtrlX = 0f
            var lastCtrlY = 0f
            var lastCmd = ' '
            var cmd = ' '

            fun addQuad(qx: Float, qy: Float, ex: Float, ey: Float) {
                val c1x = cx + (2f / 3f) * (qx - cx)
                val c1y = cy + (2f / 3f) * (qy - cy)
                val c2x = ex + (2f / 3f) * (qx - ex)
                val c2y = ey + (2f / 3f) * (qy - ey)
                ds_path_add_cubic(path, sx(cx), sy(cy), sx(c1x), sy(c1y), sx(c2x), sy(c2y), sx(ex), sy(ey))
                lastCtrlX = qx
                lastCtrlY = qy
                cx = ex
                cy = ey
            }

            while (idx < len) {
                skipSep()
                if (idx >= len) break
                val ch = pathData[idx]
                if (ch.isLetter()) {
                    cmd = ch
                    idx++
                } else if (cmd == ' ') {
                    break
                }

                when (cmd) {
                    'M', 'm' -> {
                        val rel = cmd == 'm'
                        val nx = readFloat() + if (rel) cx else 0f
                        val ny = readFloat() + if (rel) cy else 0f
                        ds_path_start_figure(path)
                        cx = nx
                        cy = ny
                        startX = nx
                        startY = ny
                        lastCmd = cmd
                        // Subsequent pairs after M/m are implicit L/l
                        cmd = if (rel) 'l' else 'L'
                    }
                    'L', 'l' -> {
                        val rel = cmd == 'l'
                        val nx = readFloat() + if (rel) cx else 0f
                        val ny = readFloat() + if (rel) cy else 0f
                        ds_path_add_line(path, sx(cx), sy(cy), sx(nx), sy(ny))
                        cx = nx
                        cy = ny
                        lastCmd = cmd
                    }
                    'H', 'h' -> {
                        val rel = cmd == 'h'
                        val nx = readFloat() + if (rel) cx else 0f
                        ds_path_add_line(path, sx(cx), sy(cy), sx(nx), sy(cy))
                        cx = nx
                        lastCmd = cmd
                    }
                    'V', 'v' -> {
                        val rel = cmd == 'v'
                        val ny = readFloat() + if (rel) cy else 0f
                        ds_path_add_line(path, sx(cx), sy(cy), sx(cx), sy(ny))
                        cy = ny
                        lastCmd = cmd
                    }
                    'Q', 'q' -> {
                        val rel = cmd == 'q'
                        val qx = readFloat() + if (rel) cx else 0f
                        val qy = readFloat() + if (rel) cy else 0f
                        val ex = readFloat() + if (rel) cx else 0f
                        val ey = readFloat() + if (rel) cy else 0f
                        addQuad(qx, qy, ex, ey)
                        lastCmd = cmd
                    }
                    'T', 't' -> {
                        val rel = cmd == 't'
                        val qx = if (lastCmd == 'Q' || lastCmd == 'q' || lastCmd == 'T' || lastCmd == 't') {
                            2f * cx - lastCtrlX
                        } else cx
                        val qy = if (lastCmd == 'Q' || lastCmd == 'q' || lastCmd == 'T' || lastCmd == 't') {
                            2f * cy - lastCtrlY
                        } else cy
                        val ex = readFloat() + if (rel) cx else 0f
                        val ey = readFloat() + if (rel) cy else 0f
                        addQuad(qx, qy, ex, ey)
                        lastCmd = cmd
                    }
                    'C', 'c' -> {
                        val rel = cmd == 'c'
                        val c1x = readFloat() + if (rel) cx else 0f
                        val c1y = readFloat() + if (rel) cy else 0f
                        val c2x = readFloat() + if (rel) cx else 0f
                        val c2y = readFloat() + if (rel) cy else 0f
                        val ex = readFloat() + if (rel) cx else 0f
                        val ey = readFloat() + if (rel) cy else 0f
                        ds_path_add_cubic(path, sx(cx), sy(cy), sx(c1x), sy(c1y), sx(c2x), sy(c2y), sx(ex), sy(ey))
                        lastCtrlX = c2x
                        lastCtrlY = c2y
                        cx = ex
                        cy = ey
                        lastCmd = cmd
                    }
                    'Z', 'z' -> {
                        ds_path_close_figure(path)
                        cx = startX
                        cy = startY
                        lastCmd = cmd
                        cmd = ' '
                    }
                    else -> {
                        if (!hasNumber()) break
                        readFloat()
                    }
                }
            }

            ds_path_fill(gfx, path, argb)
        } finally {
            ds_path_destroy(path)
        }
    }
}
