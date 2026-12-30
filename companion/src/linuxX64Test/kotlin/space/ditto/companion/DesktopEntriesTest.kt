package space.ditto.companion

import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.fileExists
import space.ditto.server.core.readFileBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DesktopEntriesTest {
    private val dir = "build/tmp/entries-${currentEpochMillis()}"
    private fun entries(program: String) = DesktopEntries(program, "$dir/icon.png", "$dir/data", "$dir/config")
    private fun lines(path: String) = readFileBytes(path)!!.decodeToString().lines()

    @Test
    fun startAtSignInIsAFileThatComesAndGoes() {
        val entries = entries("/opt/ditto/dittospace-companion")
        assertNull(entries.setStartup(false), "off, and never was on")
        assertNull(entries.setStartup(true))
        assertContains(lines(entries.startupPath), "Exec=\"/opt/ditto/dittospace-companion\" --background")
        assertNull(entries.setStartup(false))
        assertFalse(fileExists(entries.startupPath))
    }

    @Test
    fun theMenuEntryFollowsAProgramThatMoved() {
        entries("/old/dittospace-companion").showInMenu(byteArrayOf(1))
        val moved = entries("/new/dittospace-companion")
        moved.showInMenu(byteArrayOf(1))
        assertContains(lines(moved.menuPath), "TryExec=/new/dittospace-companion")
        assertEquals(4, lines(moved.menuPath).count { it.startsWith("Exec=\"/new/") })
    }

    /** The specification's own rules: a dollar sign in quotes is written with two backslashes, a percent sign twice. */
    @Test
    fun aPathWithSpecialCharactersIsEscaped() {
        val entries = entries("/home/me/My \$tools 100%/dittospace-companion")
        entries.setStartup(true)
        assertContains(lines(entries.startupPath), "Exec=\"/home/me/My \\\\\$tools 100%%/dittospace-companion\" --background")
    }
}
