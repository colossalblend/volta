package com.ars3nb.volta.core.vpn

import java.io.File
import java.security.MessageDigest
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class XrayCorePinTest {
    private val pins = Properties().apply { File("libs/xray.properties").inputStream().use { load(it) } }
    private val aar = File("libs/libv2ray.aar")

    @Test
    fun desktopAndAndroidPinTheSameCore() {
        assertEquals(pins.getProperty("XRAY_TAG"), File("../desktop/xray.version").readText().trim())
        assertTrue(pins.getProperty("XRAY_GO_VERSION").endsWith("-" + pins.getProperty("XRAY_COMMIT").take(12)))
    }

    @Test
    fun aarMatchesTheSelectedReleaseOrCommittedBaseline() {
        val selected = System.getenv("VOLTA_XRAY_TAG")
        assumeTrue("Optional core omitted", selected != null || aar.exists())
        val digest = MessageDigest.getInstance("SHA-256")
        aar.forEachBlock { bytes, count -> digest.update(bytes, 0, count) }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        val releases = mapOf(
            pins.getProperty("XRAY_TAG") to pins.getProperty("ANDROID_AAR_SHA256"),
            pins.getProperty("BASE_XRAY_TAG") to pins.getProperty("BASE_ANDROID_AAR_SHA256")
        )
        if (selected == null) assertTrue("Unknown libv2ray.aar: $actual", actual in releases.values)
        else assertEquals("libv2ray.aar for Xray $selected", releases.getValue(selected), actual)
    }

    @Test
    fun aarExposesTheCallsUsedByXrayCoreWithoutLoadingJni() {
        assumeTrue("Optional core omitted", System.getenv("VOLTA_XRAY_TAG") != null || aar.exists())
        fun binding(name: String) = Class.forName("libv2ray.$name", false, javaClass.classLoader)
        val lib = binding("Libv2ray")
        val controller = binding("CoreController")
        val callback = binding("CoreCallbackHandler")
        val string = String::class.java
        assertEquals(string, lib.getMethod("checkVersionX").returnType)
        assertEquals(Void.TYPE, lib.getMethod("initCoreEnv", string, string).returnType)
        assertEquals(Long::class.javaPrimitiveType, lib.getMethod("measureOutboundDelay", string, string).returnType)
        assertEquals(string, lib.getMethod("fetchTlsCertSha256", string).returnType)
        assertEquals(string, lib.getMethod("fetchQuicCertSha256", string).returnType)
        assertEquals(controller, lib.getMethod("newCoreController", callback).returnType)
        assertEquals(Boolean::class.javaPrimitiveType, controller.getMethod("getIsRunning").returnType)
        assertEquals(string, controller.getMethod("queryAllOutboundTrafficStats").returnType)
        assertEquals(Void.TYPE, controller.getMethod("startLoop", string, Int::class.javaPrimitiveType).returnType)
        assertEquals(Void.TYPE, controller.getMethod("stopLoop").returnType)
        assertEquals(Long::class.javaPrimitiveType, callback.getMethod("startup").returnType)
        assertEquals(Long::class.javaPrimitiveType, callback.getMethod("shutdown").returnType)
        assertEquals(Long::class.javaPrimitiveType, callback.getMethod("onEmitStatus", Long::class.javaPrimitiveType, string).returnType)
    }
}
