package com.ars3nb.volta.desktop.update

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class UpdateIntegrityTest {
    private val sha = "ab".repeat(32)
    private fun manifest(
        name: String = "volta-windows-x64-setup.exe",
        tag: String = "v1.1.1",
        code: String = "123",
        checksum: String = sha,
        extra: String = ""
    ) = AppUpdater.parseManifest(
        """{"versionCode":$code,"tag":"$tag","installer":{"name":"$name","size":3,"sha256":"$checksum"$extra}}"""
    )

    @Test
    fun invalidNamesArchitecturesAndDigestsNeverProduceAnInstaller() {
        for (name in listOf("../old.exe", "dir\\\\old.exe", "C:other.exe", "aux.exe", "volta-windows-arm64-setup.exe")) {
            assertNull(name, manifest(name)?.installer)
        }
        assertNull(manifest(checksum = "g".repeat(64))?.installer)
        assertNull(manifest(tag = "v1/../other"))
        assertNull(manifest(code = "4294967396"))
        assertNull(manifest(code = "3.4"))
    }

    @Test
    fun onlyDocumentedUpdateArgumentsOrAnInteractiveInstallerAreAccepted() {
        assertEquals(emptyList<String>(), manifest(tag = "")!!.installer!!.silentArgs)
        assertEquals(
            listOf("--silent", "--update", "--launch"),
            manifest(extra = ""","silent":["--silent","--update","--launch"]""")!!.installer!!.silentArgs
        )
        assertNull(manifest(extra = ""","silent":["--silent","--remove-data"]""")?.installer)
        assertNull(manifest(extra = ""","silent":["--silent",false,"--update","--launch"]""")?.installer)
    }

    @Test
    fun interruptionsAndFailedCommitLeaveNoPartAndPreserveTheOriginal() {
        val dir = Files.createTempDirectory("volta-setup").toFile()
        val target = File(dir, "setup.exe").apply { writeText("old") }
        val asset = UpdateAsset(target.name, 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        try {
            assertThrows(IOException::class.java) {
                AppUpdater.saveInstaller(target, asset, "abc".byteInputStream(), 4) {}
            }
            assertThrows(IOException::class.java) {
                AppUpdater.saveInstaller(target, asset, object : InputStream() {
                    override fun read(): Int = throw IOException("interrupted")
                }, 3) {}
            }
            assertThrows(CancellationException::class.java) {
                AppUpdater.saveInstaller(target, asset, "abc".byteInputStream(), 3) { throw CancellationException() }
            }
            assertEquals("old", target.readText())
            target.delete()
            target.mkdir()
            val original = File(target, "previous").apply { writeText("old") }
            assertThrows(IOException::class.java) {
                AppUpdater.saveInstaller(target, asset, "abc".byteInputStream(), 3) {}
            }
            assertEquals("old", original.readText())
            assertEquals(listOf(target), dir.listFiles()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }
}
