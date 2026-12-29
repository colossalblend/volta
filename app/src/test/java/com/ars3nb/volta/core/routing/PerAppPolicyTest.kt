package com.ars3nb.volta.core.routing

import com.ars3nb.volta.data.model.PerAppMode
import org.junit.Assert.*
import org.junit.Test

class PerAppPolicyTest {
    private val allowed = mutableSetOf<String>()
    private val denied = mutableSetOf<String>()
    private fun apply(mode: PerAppMode, vararg names: String) = PerAppPolicy.apply(mode, names.toSet(), "self",
        allow = { it != "gone" && allowed.add(it) }, disallow = { it != "gone" && denied.add(it) })

    @Test fun emptyOrRestoredIncludeNeverExpandsToAllApps() {
        assertFalse(apply(PerAppMode.INCLUDE))
        assertFalse(apply(PerAppMode.INCLUDE, "self", " ", "gone"))
        assertTrue(denied.isEmpty())
        assertTrue(apply(PerAppMode.INCLUDE, "self", "gone", "bank"))
        assertEquals(setOf("bank"), allowed)
        assertTrue(denied.isEmpty())
    }

    @Test fun excludeKeepsCoreOutsideAndNeverMixesAndroidLists() {
        assertTrue(apply(PerAppMode.EXCLUDE, "self", "bank", "gone"))
        assertEquals(setOf("self", "bank"), denied)
        assertTrue(allowed.isEmpty())
        assertFalse(PerAppPolicy.apply(PerAppMode.OFF, emptySet(), "self", { true }, { false }))
    }
}
