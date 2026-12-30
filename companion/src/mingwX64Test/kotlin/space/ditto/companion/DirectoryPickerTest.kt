package space.ditto.companion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DirectoryPickerTest {
    @Test
    fun normalizesPathsAndParentsCleanly() {
        assertEquals("C:\\", DirectoryPickerModel.normalizeDir("C:"))
        assertEquals("C:\\", DirectoryPickerModel.normalizeDir("C:\\"))
        assertEquals("C:\\Users\\demo", DirectoryPickerModel.normalizeDir("C:/Users/demo/"))
        assertEquals("C:\\Users", DirectoryPickerModel.parentOf("C:\\Users\\demo"))
        assertEquals("C:\\", DirectoryPickerModel.parentOf("C:\\Users"))
        assertNull(DirectoryPickerModel.parentOf("C:\\"))
        assertEquals("D:\\vault\\sub", DirectoryPickerModel.joinPath("D:\\vault\\", "sub"))
    }

    @Test
    fun filtersHiddenEntriesAndKeepsDirectoriesBeforeFiles() {
        val entries = listOf(
            DirEntry("notes.md", "C:\\x\\notes.md", isDir = false, isHidden = false, sizeBytes = 42, modifiedKey = 300, modifiedLabel = "1 Dec 2026"),
            DirEntry(".git", "C:\\x\\.git", isDir = true, isHidden = true, sizeBytes = 0, modifiedKey = 500, modifiedLabel = "2 Dec 2026"),
            DirEntry("beta", "C:\\x\\beta", isDir = true, isHidden = false, sizeBytes = 0, modifiedKey = 100, modifiedLabel = "1 Dec 2026"),
            DirEntry("alpha", "C:\\x\\alpha", isDir = true, isHidden = false, sizeBytes = 0, modifiedKey = 400, modifiedLabel = "3 Dec 2026"),
        )
        val shown = DirectoryPickerModel.filterAndSort(entries, query = "", showHidden = false, sortCol = PickerSortCol.NAME, sortAsc = true)
        assertEquals(listOf("alpha", "beta", "notes.md"), shown.map { it.name })

        val withHiddenDesc = DirectoryPickerModel.filterAndSort(entries, query = "", showHidden = true, sortCol = PickerSortCol.NAME, sortAsc = false)
        assertEquals(listOf("beta", "alpha", ".git", "notes.md"), withHiddenDesc.map { it.name })

        val searched = DirectoryPickerModel.filterAndSort(entries, query = "al", showHidden = false, sortCol = PickerSortCol.NAME, sortAsc = true)
        assertEquals(listOf("alpha"), searched.map { it.name })
    }

    @Test
    fun formatsSizesAndDates() {
        assertEquals("512 B", DirectoryPickerModel.formatSize(512))
        assertEquals("2 kB", DirectoryPickerModel.formatSize(2048))
        assertEquals("1.5 MB", DirectoryPickerModel.formatSize((1.5 * 1024 * 1024).toLong()))
        assertEquals("28 Dec 2026", DirectoryPickerModel.formatDate(2026, 12, 28))
    }

    @Test
    fun stripsLnkSuffixFromShortcutDisplayNames() {
        assertEquals("Projects", DirectoryPickerModel.shortcutDisplayName("Projects.lnk"))
        assertEquals("Docs", DirectoryPickerModel.shortcutDisplayName("Docs.LNK"))
        assertEquals(".lnk", DirectoryPickerModel.shortcutDisplayName(".lnk"))
        assertEquals("normal", DirectoryPickerModel.shortcutDisplayName("normal"))
    }
}
