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
    // Material Symbols Rounded, viewBox 0 -960 960 960.
    const val ADD =
        "M440-440H240q-17 0-28.5-11.5T200-480q0-17 11.5-28.5T240-520h200v-200q0-17 11.5-28.5T480-760q17 0 28.5 11.5T520-720v200h200q17 0 28.5 11.5T760-480q0 17-11.5 28.5T720-440H520v200q0 17-11.5 28.5T480-200q-17 0-28.5-11.5T440-240v-200Z"

    const val CLOUD =
        "M260-160q-91 0-155.5-63T40-377q0-78 47-139t123-78q25-92 100-149t170-57q117 0 198.5 81.5T760-520q69 8 114.5 59.5T920-340q0 75-52.5 127.5T740-160H260Zm0-80h480q42 0 71-29t29-71q0-42-29-71t-71-29h-60v-80q0-83-58.5-141.5T480-720q-83 0-141.5 58.5T280-520h-20q-58 0-99 41t-41 99q0 58 41 99t99 41Zm220-240Z"

    const val DELETE =
        "M261-120q-24.75 0-42.37-17.63Q201-155.25 201-180v-570h-11q-12.75 0-21.37-8.68-8.63-8.67-8.63-21.5 0-12.82 8.63-21.32 8.62-8.5 21.37-8.5h158q0-13 8.63-21.5 8.62-8.5 21.37-8.5h204q12.75 0 21.38 8.62Q612-822.75 612-810h158q12.75 0 21.38 8.68 8.62 8.67 8.62 21.5 0 12.82-8.62 21.32-8.63 8.5-21.38 8.5h-11v570q0 24.75-17.62 42.37Q723.75-120 699-120H261Zm438-630H261v570h438v-570ZM418.5-274.63q8.5-8.62 8.5-21.37v-339q0-12.75-8.68-21.38-8.67-8.62-21.5-8.62-12.82 0-21.32 8.62-8.5 8.63-8.5 21.38v339q0 12.75 8.68 21.37 8.67 8.63 21.5 8.63 12.82 0 21.32-8.63Zm166 0q8.5-8.62 8.5-21.37v-339q0-12.75-8.68-21.38-8.67-8.62-21.5-8.62-12.82 0-21.32 8.62-8.5 8.63-8.5 21.38v339q0 12.75 8.68 21.37 8.67 8.63 21.5 8.63 12.82 0 21.32-8.63ZM261-750v570-570Z"

    const val DO_NOT_DISTURB =
        "M320-440h320q17 0 28.5-11.5T680-480q0-17-11.5-28.5T640-520H320q-17 0-28.5 11.5T280-480q0 17 11.5 28.5T320-440ZM480-80q-83 0-156-31.5T197-197q-54-54-85.5-127T80-480q0-83 31.5-156T197-763q54-54 127-85.5T480-880q83 0 156 31.5T763-763q54 54 85.5 127T880-480q0 83-31.5 156T763-197q-54 54-127 85.5T480-80Zm0-80q134 0 227-93t93-227q0-134-93-227t-227-93q-134 0-227 93t-93 227q0 134 93 227t227 93Zm0-320Z"

    const val PAUSE =
        "M600-200q-33 0-56.5-23.5T520-280v-400q0-33 23.5-56.5T600-760h80q33 0 56.5 23.5T760-680v400q0 33-23.5 56.5T680-200h-80Zm-320 0q-33 0-56.5-23.5T200-280v-400q0-33 23.5-56.5T280-760h80q33 0 56.5 23.5T440-680v400q0 33-23.5 56.5T360-200h-80Zm320-80h80v-400h-80v400Zm-320 0h80v-400h-80v400Zm0-400v400-400Zm320 0v400-400Z"

    const val PLAY =
        "M320-273v-414q0-17 12-28.5t28-11.5q5 0 10.5 1.5T381-721l326 207q9 6 13.5 15t4.5 19q0 10-4.5 19T707-446L381-239q-5 3-10.5 4.5T360-233q-16 0-28-11.5T320-273Zm80-207Zm0 134 210-134-210-134v268Z"

    const val TUNE =
        "M451.5-131.5Q440-143 440-160v-160q0-17 11.5-28.5T480-360q17 0 28.5 11.5T520-320v40h280q17 0 28.5 11.5T840-240q0 17-11.5 28.5T800-200H520v40q0 17-11.5 28.5T480-120q-17 0-28.5-11.5ZM160-200q-17 0-28.5-11.5T120-240q0-17 11.5-28.5T160-280h160q17 0 28.5 11.5T360-240q0 17-11.5 28.5T320-200H160Zm131.5-171.5Q280-383 280-400v-40H160q-17 0-28.5-11.5T120-480q0-17 11.5-28.5T160-520h120v-40q0-17 11.5-28.5T320-600q17 0 28.5 11.5T360-560v160q0 17-11.5 28.5T320-360q-17 0-28.5-11.5ZM480-440q-17 0-28.5-11.5T440-480q0-17 11.5-28.5T480-520h320q17 0 28.5 11.5T840-480q0 17-11.5 28.5T800-440H480Zm131.5-171.5Q600-623 600-640v-160q0-17 11.5-28.5T640-840q17 0 28.5 11.5T680-800v40h120q17 0 28.5 11.5T840-720q0 17-11.5 28.5T800-680H680v40q0 17-11.5 28.5T640-600q-17 0-28.5-11.5ZM160-680q-17 0-28.5-11.5T120-720q0-17 11.5-28.5T160-760h320q17 0 28.5 11.5T520-720q0 17-11.5 28.5T480-680H160Z"

    const val SMART_TOY =
        "M160-360q-50 0-85-35t-35-85q0-50 35-85t85-35v-80q0-33 23.5-56.5T240-760h120q0-50 35-85t85-35q50 0 85 35t35 85h120q33 0 56.5 23.5T800-680v80q50 0 85 35t35 85q0 50-35 85t-85 35v160q0 33-23.5 56.5T720-120H240q-33 0-56.5-23.5T160-200v-160Zm242.5-97.5Q420-475 420-500t-17.5-42.5Q385-560 360-560t-42.5 17.5Q300-525 300-500t17.5 42.5Q335-440 360-440t42.5-17.5Zm240 0Q660-475 660-500t-17.5-42.5Q625-560 600-560t-42.5 17.5Q540-525 540-500t17.5 42.5Q575-440 600-440t42.5-17.5ZM360-280h240q17 0 28.5-11.5T640-320q0-17-11.5-28.5T600-360H360q-17 0-28.5 11.5T320-320q0 17 11.5 28.5T360-280Zm-120 80h480v-480H240v480Zm240-240Z"

    const val OPEN_IN_NEW =
        "M200-120q-33 0-56.5-23.5T120-200v-560q0-33 23.5-56.5T200-840h240q17 0 28.5 11.5T480-800q0 17-11.5 28.5T440-760H200v560h560v-240q0-17 11.5-28.5T800-480q17 0 28.5 11.5T840-440v240q0 33-23.5 56.5T760-120H200Zm560-584L416-360q-11 11-28 11t-28-11q-11-11-11-28t11-28l344-344H600q-17 0-28.5-11.5T560-800q0-17 11.5-28.5T600-840h200q17 0 28.5 11.5T840-800v200q0 17-11.5 28.5T800-560q-17 0-28.5-11.5T760-600v-104Z"

    const val DNS =
        "M286.88-717q-20.88 0-35.38 14.62-14.5 14.62-14.5 35.5 0 20.88 14.62 35.38 14.62 14.5 35.5 14.5 20.88 0 35.38-14.62 14.5-14.62 14.5-35.5 0-20.88-14.62-35.38-14.62-14.5-35.5-14.5Zm0 414q-20.88 0-35.38 14.62-14.5 14.62-14.5 35.5 0 20.88 14.62 35.38 14.62 14.5 35.5 14.5 20.88 0 35.38-14.62 14.5-14.62 14.5-35.5 0-20.88-14.62-35.38-14.62-14.5-35.5-14.5ZM154-839h651q16 0 25.5 9.5t9.5 25.81V-535q0 17.42-9.5 29.21T805-494H154q-15 0-24.5-11.79T120-535v-268.69q0-16.31 9.5-25.81T154-839Zm26 60v225h600v-225H180Zm-26 353h647q15 0 27 12.5t12 28.53V-121q0 20-12 30.5T801-80H159q-16 0-27.5-10.5T120-121v-263.97q0-16.03 9.5-28.53T154-426Zm26 60v226h600v-226H180Zm0-413v225-225Zm0 413v226-226Z"

    const val HARD_DRIVE =
        "M140-260h680v-280H140v280Zm575.5-104.62q14.5-14.62 14.5-35.5 0-20.88-14.62-35.38-14.62-14.5-35.5-14.5-20.88 0-35.38 14.62-14.5 14.62-14.5 35.5 0 20.88 14.62 35.38 14.62 14.5 35.5 14.5 20.88 0 35.38-14.62ZM880-600h-85L695-700H265L165-600H80l142-142q8-8 19.28-13 11.28-5 23.72-5h430q12.44 0 23.72 5T738-742l142 142ZM140-200q-24.75 0-42.37-17.63Q80-235.25 80-260v-340h800v340q0 24.75-17.62 42.37Q844.75-200 820-200H140Z"

    const val FOLDER_OPEN =
        "M140-160q-23 0-41.5-18.5T80-220v-520q0-23 18.5-41.5T140-800h256q12.44 0 23.72 5t19.37 13.09L481-740h369q12.75 0 21.38 8.68 8.62 8.67 8.62 21.5 0 12.82-8.62 21.32-8.63 8.5-21.38 8.5H455l-60-60H140v520l90-355q5-20 21.83-32.5Q268.65-620 289-620h574q29 0 47.5 23t10.5 52l-88 339q-6 24-22 35t-41 11H140Zm63-60h572l84-340H287l-84 340Zm-63-353v-167 167Zm63 353 84-340-84 340Z"

    const val ARROW_RIGHT =
        "M415.32-301q-6.32 0-10.82-4.13-4.5-4.12-4.5-10.87v-328q0-6.75 4.64-10.88 4.63-4.12 10.81-4.12 1.55 0 10.55 5l158 158q3 3 5 7.06t2 8.94q0 4.87-2 8.94-2 4.06-5 7.06L426-306q-2 2-4.76 3.5-2.77 1.5-5.92 1.5Z"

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
