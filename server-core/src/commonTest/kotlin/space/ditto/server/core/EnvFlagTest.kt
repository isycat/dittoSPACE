package space.ditto.server.core

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnvFlagTest {
    @Test
    fun isOffUnlessTrueAndRefusesAnythingElse() {
        fun flag(value: String?) = envFlag("DS_TEST") { value }
        assertFalse(flag(null))
        assertFalse(flag(""))
        assertFalse(flag("false"))
        assertTrue(flag("true"))
        assertTrue(flag(" True "))
        assertFailsWith<IllegalStateException> { flag("yes") }
    }
}
