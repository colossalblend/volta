package com.ars3nb.volta.desktop

import com.ars3nb.volta.desktop.platform.SystemProxy
import com.ars3nb.volta.desktop.platform.SystemProxy.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SystemProxyRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = folder.root.resolve("proxy-backup.json")
    private val original = Snapshot(1, "corp.example:8080", "<local>", "https://example.test/a.pac", 7)

    private class Windows(var current: Snapshot) : SystemProxy.Api {
        override var available = true
        var writes = 0
        var readError = false
        var onWrite: (Snapshot) -> Boolean = { current = it; true }

        override fun read(): Snapshot {
            check(!readError)
            return current
        }

        override fun write(snapshot: Snapshot): Boolean {
            writes++
            return onWrite(snapshot)
        }
    }

    private val win = Windows(original)
    private fun proxy() = SystemProxy(file, win)

    @Test fun clearingOrEditingAnySettingRevokesOwnershipEvenOnTheSamePort() {
        val edits = listOf<(Snapshot) -> Snapshot>(
            { it.copy(proxyServer = null) }, { it.copy(proxyServer = "") },
            { it.copy(proxyServer = "other.example:9000") }, { it.copy(proxyEnable = 0) },
            { it.copy(proxyOverride = "manual.example") }, { it.copy(flags = 11) },
            { it.copy(autoConfigUrl = "https://example.test/new.pac") }
        )
        for (edit in edits) {
            win.current = original
            val proxy = proxy()
            assertTrue(proxy.apply(10809, listOf("example.test")))
            val manual = edit(win.current)
            win.current = manual
            val count = win.writes
            assertFalse(proxy.isApplied())
            assertFalse(proxy.apply(20809))
            assertTrue(SystemProxy(file, win).recoverAfterCrash())
            assertEquals(count, win.writes)
            assertEquals(manual, win.current)
            assertFalse(file.exists())
        }
    }

    @Test fun recoveryKeepsExactAbsenceAndCustomBypassAcrossPortChanges() {
        win.current = Snapshot()
        assertTrue(proxy().apply(10809))
        assertTrue(proxy().apply(20809, listOf("example.test")))
        assertTrue(proxy().isApplied())
        assertTrue(proxy().recoverAfterCrash())
        assertEquals(Snapshot(), win.current)
        assertFalse(proxy().recoverAfterCrash())
        assertTrue(proxy().restore())
        assertEquals(3, win.writes)
    }

    @Test fun unreadableOrInvalidBackupCannotBeReplacedOrApplied() {
        win.current = Snapshot(1, "127.0.0.1:10809", SystemProxy.BYPASS, null, 3)
        for (text in listOf(
            "{", "{}", "null", """{"applied":"127.0.0.1:10809"}""",
            """{"previous":null,"applied":"127.0.0.1:10809"}""",
            """{"previous":{"proxyEnable":"1"},"applied":"127.0.0.1:10809"}""",
            """{"previous":{},"applied":"corp.example:8080"}""",
            """{"previous":{},"applied":"127.0.0.1:0"}"""
        )) {
            file.writeText(text)
            assertFalse(proxy().recoverAfterCrash())
            assertFalse(proxy().restore())
            assertFalse(proxy().apply(10809))
            assertEquals(text, file.readText())
        }
        assertEquals(0, win.writes)
    }

    @Test fun invalidPortsNeverReachWindowsOrCreateABackup() {
        for (port in listOf(-1, 0, 65536)) assertFalse(proxy().apply(port))
        assertFalse(file.exists())
        assertEquals(0, win.writes)
    }

    @Test fun anOldBackupRequiresTheOriginalDefaultVoltaSettings() {
        val legacy = """{"previous":{"proxyEnable":0,"flags":1},"applied":"127.0.0.1:10809"}"""
        file.writeText(legacy)
        win.current = Snapshot(1, "127.0.0.1:10809", "manual.example", null, 3)
        assertTrue(proxy().recoverAfterCrash())
        assertEquals(0, win.writes)
        file.writeText(legacy)
        win.current = Snapshot(1, "127.0.0.1:10809", SystemProxy.BYPASS, null, 3)
        assertTrue(proxy().recoverAfterCrash())
        assertEquals(Snapshot(proxyEnable = 0, flags = 1), win.current)
    }

    @Test fun failedOrUnverifiableRestoreCanBeRetriedWithoutLosingTheOriginal() {
        assertTrue(proxy().apply(10809))
        win.available = false
        assertFalse(proxy().restore())
        win.available = true
        win.readError = true
        assertFalse(proxy().recoverAfterCrash())
        win.readError = false
        win.onWrite = { true } // Accepted, but the settings did not change.
        assertFalse(proxy().restore())
        assertTrue(file.isFile)
        win.onWrite = { win.current = it; true }
        assertTrue(proxy().recoverAfterCrash())
        assertEquals(original, win.current)
        assertFalse(file.exists())
    }

    @Test fun successfulReturnWithIncompleteSettingsDoesNotClaimSuccess() {
        win.onWrite = { win.current = it.copy(flags = 11); true }
        assertFalse(proxy().apply(10809))
        assertFalse(proxy().isApplied())
        assertTrue(file.isFile)
        assertFalse(proxy().recoverAfterCrash())
        assertEquals(1, win.writes)
        assertEquals(11, win.current.flags)
    }

    @Test fun crashAfterSavingNewPortButBeforeWritingItCanRecoverTheOldPort() {
        assertTrue(proxy().apply(10809))
        win.onWrite = { win.readError = true; false }
        assertFalse(proxy().apply(20809))
        assertTrue(file.isFile)
        assertEquals("127.0.0.1:10809", win.current.proxyServer)
        win.readError = false
        win.onWrite = { win.current = it; true }
        assertTrue(proxy().recoverAfterCrash())
        assertEquals(original, win.current)
    }

    @Test fun oldPortStopsBeingOursAfterAVerifiedSwitch() {
        assertTrue(proxy().apply(10809))
        val old = win.current
        assertTrue(proxy().apply(20809))
        win.current = old
        assertTrue(proxy().restore())
        assertEquals(old, win.current)
        assertEquals(2, win.writes)
    }

    @Test fun exceptionAfterAWriteRollsBackOnlyTheExactAppliedSnapshot() {
        win.onWrite = {
            win.current = it
            if (it != original) error("write failed")
            true
        }
        assertFalse(proxy().apply(10809))
        assertEquals(original, win.current)
        assertFalse(file.exists())
    }

    @Test fun refusalBeforeWritingNeedsNoCompensatingWrite() {
        win.onWrite = { false }
        assertFalse(proxy().apply(10809))
        assertEquals(1, win.writes)
        assertFalse(file.exists())
    }

    @Test fun partialRestoreAndSubsequentRetryDoNotOverwriteManualEdits() {
        assertTrue(proxy().apply(10809))
        win.onWrite = { win.current = it.copy(proxyOverride = "manual"); false }
        assertFalse(proxy().restore())
        assertFalse(proxy().recoverAfterCrash())
        assertEquals(2, win.writes)
        assertTrue(file.isFile)
    }

    @Test fun unreadableSettingsNeverInvalidateTheBackup() {
        assertTrue(proxy().apply(10809))
        win.current = win.current.copy(proxyEnable = -1)
        assertFalse(proxy().restore())
        assertTrue(file.isFile)
        assertEquals(1, win.writes)
    }
}
