package com.ars3nb.volta.core.routing

import com.ars3nb.volta.data.model.PerAppMode

object PerAppPolicy {
    /** Callbacks return false for missing packages. Never establish the builder on false. */
    fun apply(
        mode: PerAppMode,
        packages: Set<String>,
        ownPackage: String,
        allow: (String) -> Boolean,
        disallow: (String) -> Boolean
    ): Boolean {
        val chosen = packages.filter { it.isNotBlank() && it != ownPackage }
        if (mode == PerAppMode.INCLUDE) return chosen.count(allow) > 0
        if (!disallow(ownPackage)) return false
        if (mode == PerAppMode.EXCLUDE) chosen.forEach { disallow(it) }
        return true
    }
}
