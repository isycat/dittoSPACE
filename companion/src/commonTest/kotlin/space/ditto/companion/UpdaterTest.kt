package space.ditto.companion

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Signed by `tools/release-sign` with a key that was made for these tests and thrown away. */
internal object DummyRelease {
    const val KEY =
        "c041109760c5c5502c91d6d8b7b62da3d1c80773716fba2676c712d3a8c436d4" +
            "ca7b8c105cfc5763afb041e25780b63b268faff93eada103c6023c19c7b71ee9"
    val exe = "made-up exe".encodeToByteArray()
    val files = mapOf(
        "/latest.json" to (
            """{"version":"abc1234","build":200,"files":{"windows-amd64":{"name":"200/dittospace-companion.exe",""" +
                """"sha256":"e3b4b5a837b4137326397a60e41ff4db5feca917cac69e5f2b1c308db0d8d23f","size":11,""" +
                """"signature":"VcxtII33utVwEUrswJz30tWrKrcg68isSKj13QtN6N2ANaiIoFngmUPmb3boNL3tgAMkYJF2x8XQzbH4rwtASw=="}}}"""
            ).encodeToByteArray(),
        "/dittospace-companion.exe" to exe,
    )
}

class UpdaterTest {
    private val served = DummyRelease.files.toMutableMap()
    private val requested = mutableListOf<String>()

    private fun updater(build: Long, key: String = DummyRelease.KEY) = Updater(build, key, "windows-amd64") { path, _ ->
        requested += path
        served.getValue(path)
    }

    @Test
    fun installsOnlyANewerBuild() = runTest {
        val update = updater(199).findUpdate()!!
        assertEquals(200L, update.build)
        assertContentEquals(DummyRelease.exe, update.file)
        requested.clear()
        assertNull(updater(200).findUpdate())
        assertNull(updater(201).findUpdate())
        assertEquals(0, requested.count { it.endsWith(".exe") })
    }

    @Test
    fun aChangedOrUnsignedManifestIsRefusedBeforeAnythingIsDownloaded() = runTest {
        val path = "/latest.json"
        val manifest = served.getValue(path).decodeToString()
        val changes = listOf(
            "\"build\":200" to "\"build\":900",
            "abc1234" to "abc1235",
            "\"sha256\":\"e3" to "\"sha256\":\"e4",
            "\"size\":11" to "\"size\":12",
            "\"signature\":\"Vc" to "\"signature\":\"Vd",
            "\"signature\"" to "\"other\"",
        )
        for ((from, to) in changes) {
            assertTrue(from in manifest, from)
            served[path] = manifest.replace(from, to).encodeToByteArray()
            assertFailsWith<UpdateException>(to) { updater(199).findUpdate() }
        }
        assertEquals(0, requested.count { it.endsWith(".exe") })
    }

    @Test
    fun aReleaseSignedWithAnotherKeyIsRefused() = runTest {
        // The P-256 generator point: a valid key, but not the one that signed the release.
        val other = "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
        assertFailsWith<UpdateException> { updater(199, other).findUpdate() }
        assertEquals(0, requested.count { it.endsWith(".exe") })
    }

    @Test
    fun aChangedFileIsRefused() = runTest {
        served["/dittospace-companion.exe"] = "other bytes".encodeToByteArray()
        assertFailsWith<UpdateException> { updater(199).findUpdate() }
    }

    @Test
    fun withoutAKeyOrABuildNumberNothingIsRequested() = runTest {
        assertNull(updater(199, key = "").findUpdate())
        assertNull(updater(0).findUpdate())
        assertEquals(emptyList(), requested)
    }

    @Test
    fun aSystemThatTheReleaseLeavesOutGetsNothing() = runTest {
        assertNull(Updater(199, DummyRelease.KEY, "linux-amd64") { path, _ -> served.getValue(path) }.findUpdate())
    }
}
