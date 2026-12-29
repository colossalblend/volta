package com.ars3nb.volta.core.routing

import com.ars3nb.volta.data.model.RoutingProfileEntity
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CancellationException

class GeoActivationTest {
    private val profile = RoutingProfileEntity(name = "p", geoipUrl = "https://cdn.example/ip",
        geositeUrl = "https://cdn.example/site", geoUpdatedAt = System.currentTimeMillis())

    private fun fixture(run: (GeoDataManager) -> Unit) {
        val dir = Files.createTempDirectory("lists").toFile()
        try { run(GeoDataManager(dir)) } finally { dir.deleteRecursively() }
    }

    @Test fun zeroByteFilesAreStaleEvenAfterARecentRefresh() = fixture { manager ->
        manager.filesFor(7).geoip.createNewFile()
        manager.filesFor(7).geosite.createNewFile()
        assertTrue(manager.isStale(7, profile, profile))
    }

    // GeoIPList / GeoSiteList with one category and repeated IPv4 / Domain messages.
    private fun data(ip: Boolean, version: Byte = 1): ByteArray {
        val item = if (ip) byteArrayOf(18, 8, 10, 4, 10, 0, 0, version, 16, 32)
            else byteArrayOf(18, 7, 8, 2, 18, 3, 97, 46, 98)
        val size = 4 + 64 * item.size
        return byteArrayOf(10, (128 + size % 128).toByte(), (size / 128).toByte(), 10, 2, 82, 85) +
            ByteArray(size - 4) { item[it % item.size] }
    }

    @Test fun badSecondFileKeepsBothOldFilesAndRetryIsDue() = fixture { manager ->
        assertTrue(manager.install(7, profile) { url, file -> file.writeBytes(data(url == profile.geoipUrl)) })
        val before = manager.installed(7)
        assertNotNull(before)
        val changed = profile.copy(geoVersion = "new")
        for (invalid in listOf(ByteArray(1024), "<html>".repeat(128).toByteArray(), data(false).dropLast(1).toByteArray(), data(true))) {
            assertFalse(manager.install(7, changed) { url, file ->
                file.writeBytes(if (url == profile.geoipUrl) data(true, 2) else invalid)
            })
            assertEquals(before, manager.installed(7))
            assertArrayEquals(data(true), manager.filesFor(7).geoip.readBytes())
            assertTrue(manager.isStale(7, changed, changed))
        }
    }

    @Test fun removingOneSourceAndRollingBackNeverMixesVersions() = fixture { manager ->
        assertTrue(manager.install(7, profile) { url, file -> file.writeBytes(data(url == profile.geoipUrl)) })
        val old = manager.installed(7)
        assertTrue(manager.install(7, profile.copy(geositeUrl = "")) { _, file -> file.writeBytes(data(true, 2)) })
        assertNull(manager.installed(7)!!.geosite)
        assertTrue(manager.rollback(7))
        assertEquals(old, manager.installed(7))
        manager.delete(7)
        assertNull(manager.installed(7))
        assertFalse(manager.rollback(7))
    }

    @Test fun revokedOrCancelledDownloadCannotReplaceTheFiles() = fixture { manager ->
        assertFalse(manager.install(7, profile) { url, file ->
            file.writeBytes(data(url == profile.geoipUrl))
            manager.delete(7)
        })
        assertNull(manager.installed(7))
        try {
            manager.install(7, profile) { _, _ -> throw CancellationException() }
            fail("cancellation swallowed")
        } catch (_: CancellationException) { }
        assertNull(manager.installed(7))
    }

    @Test fun truncatedBackupNeverReplacesActivePair() = fixture { manager ->
        assertTrue(manager.install(7, profile) { url, file -> file.writeBytes(data(url == profile.geoipUrl)) })
        val old = manager.filesFor(7)
        assertTrue(manager.install(7, profile) { url, file -> file.writeBytes(data(url == profile.geoipUrl, 2)) })
        val active = manager.installed(7)
        old.geoip.writeBytes(ByteArray(512))
        assertFalse(manager.rollback(7))
        assertEquals(active, manager.installed(7))
    }
}
