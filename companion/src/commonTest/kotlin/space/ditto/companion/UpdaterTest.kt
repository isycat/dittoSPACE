package space.ditto.companion

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The key was made for these tests and thrown away. The signature comes from the same .NET call as release.ps1. */
internal object DummyRelease {
    const val KEY =
        "8b474444893dc939b0cc35d8c65dae759738103dc2811b3e66c63778e7695703" +
            "16e5f8d3cd74cccccf80dfcc4a83ff9a389579a7cb9971398c1a9b9da3c8b95e"
    val exe = "made-up exe".encodeToByteArray()
    val files = mapOf(
        "/companion/update/latest.json" to (
            """{"version":"abc1234","build":200,"files":{"windows-amd64":{"name":"200/dittospace-companion.exe",""" +
                """"sha256":"e3b4b5a837b4137326397a60e41ff4db5feca917cac69e5f2b1c308db0d8d23f","size":11}}}"""
            ).encodeToByteArray(),
        "/companion/update/latest.json.sig" to
            "af0bABl2YTwgQE3qJVfB0J+bRpureWc7e7C1+A12/EB6Kmgj0GS0vQ3OV1YEmhp5fMuWcPkfEDGldt+dxhJqVQ==".encodeToByteArray(),
        "/companion/update/files/200/windows-amd64" to exe,
    )
}

class UpdaterTest {
    private val served = DummyRelease.files.toMutableMap()
    private val requested = mutableListOf<String>()

    private fun updater(build: Long, key: String = DummyRelease.KEY) = Updater(build, key) { path, _ ->
        requested += path
        served.getValue(path)
    }

    @Test
    fun installsOnlyANewerBuild() = runTest {
        val update = updater(199).findUpdate()!!
        assertEquals(200L, update.build)
        assertContentEquals(DummyRelease.exe, update.exe)
        requested.clear()
        assertNull(updater(200).findUpdate())
        assertNull(updater(201).findUpdate())
        assertEquals(0, requested.count { "/files/" in it })
    }

    @Test
    fun aChangedManifestIsRefusedBeforeAnythingIsDownloaded() = runTest {
        val manifest = served.getValue("/companion/update/latest.json").decodeToString()
        served["/companion/update/latest.json"] = manifest.replace("\"build\":200", "\"build\":900").encodeToByteArray()
        assertFailsWith<UpdateException> { updater(199).findUpdate() }
        assertEquals(0, requested.count { "/files/" in it })
    }

    @Test
    fun aChangedFileIsRefused() = runTest {
        served["/companion/update/files/200/windows-amd64"] = "other bytes".encodeToByteArray()
        assertFailsWith<UpdateException> { updater(199).findUpdate() }
    }

    @Test
    fun withoutAKeyOrABuildNumberNothingIsRequested() = runTest {
        assertNull(updater(199, key = "").findUpdate())
        assertNull(updater(0).findUpdate())
        assertEquals(emptyList(), requested)
    }
}
