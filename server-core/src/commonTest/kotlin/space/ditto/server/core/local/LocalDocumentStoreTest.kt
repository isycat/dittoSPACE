package space.ditto.server.core.local

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.currentEpochMillis
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalDocumentStoreTest {
    private val dir = "build/tmp/documents-test-${currentEpochMillis()}-${Random.nextInt(1_000_000)}"
    private val store = LocalDocumentStore(dir)

    @Test
    fun keepsEveryKindOfValueAndFollowsTheUpdateMask() = runTest {
        val fields = buildJsonObject {
            put("text", "two\nlines: \"quoted\" --- # é")
            put("app:odd \"key\": x", 7)
            put("on", true)
            put("list", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))))
            put("map", buildJsonObject { put("k", "v") })
        }
        assertNull(store.getDocument("things/one"))
        store.patchDocument("things/one", fields)
        assertEquals(fields, LocalDocumentStore(dir).getDocument("things/one")!!.fields)

        store.patchDocument("things/one", buildJsonObject { put("on", false); put("text", "ignored") }, updateMask = listOf("on"))
        val merged = store.getDocument("things/one")!!.fields
        assertEquals(JsonPrimitive(false), merged["on"])
        assertEquals(fields["text"], merged["text"])

        store.patchDocument("things/two", buildJsonObject { put("n", 1) })
        assertEquals(listOf("one", "two"), store.listDocuments("things").map { it.id })
        assertEquals(emptyList(), store.listDocuments("nothing"))
        assertTrue(store.deleteDocument("things/one"))
        assertTrue(store.deleteDocument("things/two"))
        assertFalse(store.deleteDocument("things/two"))
        assertFailsWith<IllegalArgumentException> { store.getDocument("things/../../secret") }
    }
}
