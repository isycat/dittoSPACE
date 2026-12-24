package space.ditto.javacheck

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val tray = Tray()
    val results = runChecks(tray)
    val report = report(results)
    print(report)

    if ("--check" in args) {
        // The notification goes away with the tray icon, so it stays long enough to be seen.
        Thread.sleep(5_000)
        tray.remove()
        exitProcess(if (results.all { it.passed }) 0 else 1)
    }
    SwingUtilities.invokeLater { showWindow(report, tray) }
}

private fun showWindow(report: String, tray: Tray) {
    UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
    val frame = JFrame("dittoSPACE Java test")
    val close = {
        tray.remove()
        exitProcess(0)
    }

    val text = JTextArea(report).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.SANS_SERIF, Font.PLAIN, 14)
        border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
    }
    val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
        add(JButton("Copy results").apply {
            addActionListener { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(report), null) }
        })
        add(JButton("Close").apply { addActionListener { close() } })
    }

    frame.iconImage = iconImage(64)
    frame.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
    frame.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent) = close()
    })
    frame.contentPane.add(JScrollPane(text), BorderLayout.CENTER)
    frame.contentPane.add(buttons, BorderLayout.SOUTH)
    frame.size = Dimension(620, 380)
    frame.setLocationRelativeTo(null)
    frame.isVisible = true
}

/** The `[ ]` logo. */
fun iconImage(size: Int): BufferedImage {
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g: Graphics2D = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.color = Color(0x4F378B)
    g.fillRoundRect(0, 0, size, size, size / 3, size / 3)
    g.color = Color.WHITE
    val stroke = size / 10
    val top = size / 4
    val height = size / 2
    val arm = size / 6
    val left = size / 5
    val right = size - left
    g.fillRect(left, top, stroke, height)
    g.fillRect(left, top, arm, stroke)
    g.fillRect(left, top + height - stroke, arm, stroke)
    g.fillRect(right - stroke, top, stroke, height)
    g.fillRect(right - arm, top, arm, stroke)
    g.fillRect(right - arm, top + height - stroke, arm, stroke)
    g.dispose()
    return image
}
