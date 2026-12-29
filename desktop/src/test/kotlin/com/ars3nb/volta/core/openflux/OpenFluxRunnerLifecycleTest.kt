package com.ars3nb.volta.core.openflux

import com.google.gson.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenFluxRunnerLifecycleTest {
    @After
    fun reset() = OpenFluxRunner.reset()

    @Test
    fun stopClearsAPendingCheckEvenAfterTheProcessIsGone() {
        OpenFluxRunner.onEvent(JsonObject().apply { addProperty("event", "captcha") })
        assertTrue(OpenFluxRunner.status.value is OpenFluxRunner.Status.Captcha)
        OpenFluxRunner.stop()
        OpenFluxRunner.stop()
        assertEquals(OpenFluxRunner.Status.Idle, OpenFluxRunner.status.value)
    }
}
