package com.ars3nb.volta.desktop

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupLogPrivacyTest {
    @Test
    fun crashReportExcludesLegacyArgumentsInstallerCommandsAndDeepLinks() {
        val paths = AppPaths(Files.createTempDirectory("volta-report").toFile()).apply { ensure() }
        try {
            StartupLog.init(paths)
            val prefix = "2026-01-02 03:04:05 [123] "
            paths.appLog.writeText(
                "${prefix}start 1.1 (build 1), args [--example synthetic-argument\r\nsynthetic-continuation], app -\n" +
                    "${prefix}update: installer test.exe started --log synthetic-installer\n" +
                    "${prefix}open VoLtA://import/https://example.invalid/synthetic-link\n" +
                    "${prefix}graphics: renderer SOFTWARE\n"
            )
            StartupLog.line("update: installer test.exe started --log synthetic-new")
            assertFalse(paths.appLog.readText().contains("synthetic-new"))

            val report = CrashReport.report(IllegalStateException("volta://import/synthetic-error"), "startup")
            assertTrue(report.contains("graphics: renderer SOFTWARE"))
            assertFalse(report.contains("synthetic-"))
            assertFalse(report.contains("volta://", ignoreCase = true))
        } finally {
            paths.dataDir.deleteRecursively()
        }
    }
}
