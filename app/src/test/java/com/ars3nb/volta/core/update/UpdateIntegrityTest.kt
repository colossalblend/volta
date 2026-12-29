package com.ars3nb.volta.core.update

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateIntegrityTest {
    private val apk = UpdateApk("arm64-v8a", "volta-arm64-v8a.apk", 3, "ab".repeat(32))
    private val valid = apk.copy(sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    @Test
    fun rejectsInvalidAssetsBeforeChoosingTheBestCompatibleApk() {
        val fallback = apk.copy(abi = "universal", name = "volta-universal.apk")
        val phone = listOf("arm64-v8a")
        for (invalid in listOf(
            apk.copy(name = "../old.apk"), apk.copy(name = "dir\\other.apk"),
            apk.copy(name = "release.apk?other.apk"), apk.copy(name = "release.zip"),
            apk.copy(sha256 = "g".repeat(64)), apk.copy(size = 0)
        )) {
            assertEquals(fallback, AppUpdater.pickApk(listOf(invalid, fallback), phone, debug = false))
        }
        assertNull(AppUpdater.pickApk(listOf(apk), listOf("x86_64"), debug = false))
    }

    @Test
    fun invalidVersionOrTagCannotRedirectAnUpdate() {
        fun read(code: String, tag: String) = AppUpdater.parseManifest(
            """{"versionCode":$code,"tag":"$tag","apks":[]}"""
        )
        assertNull(read("4294967396", "v1"))
        assertNull(read("3.9", "v1"))
        assertNull(read("110", "v1/../other"))
        assertNull(read("110", "v1%2Fother"))
    }

    @Test
    fun channelSelectionUsesOnlyCompatibleAssetsFromTheExpectedRelease() {
        val stable = AppUpdater.Manifest(120, "", "", listOf(apk), "v1.2")
        val beta = stable.copy(versionCode = 121, tag = AppUpdater.BETA_TAG)
        fun choose(test: AppUpdater.Manifest?) = AppUpdater.selectUpdate(
            "owner/repo", stable, test, listOf("arm64-v8a"), debug = false
        )
        assertEquals(120, choose(null)?.versionCode)
        assertEquals(120, choose(beta.copy(apks = listOf(apk.copy(abi = "x86_64"))))?.versionCode)
        assertEquals(120, choose(beta.copy(tag = "v2"))?.versionCode)
        assertEquals(120, choose(beta.copy(versionCode = 119))?.versionCode)
        assertEquals(121, choose(beta)?.versionCode)
        assertEquals(AppUpdater.betaUrl("owner/repo", apk.name), choose(beta.copy(tag = ""))?.url)
    }

    @Test
    fun archiveMustBeSignedByTheInstalledPublisherOrItsVerifiedSuccessor() {
        val current = setOf("a")
        assertTrue(AppUpdater.acceptsSigners(current, current, emptySet()))
        assertTrue(AppUpdater.acceptsSigners(current, setOf("b"), setOf("a", "b")))
        assertFalse(AppUpdater.acceptsSigners(current, setOf("b"), setOf("b")))
        assertFalse(AppUpdater.acceptsSigners(setOf("a", "b"), current, current))
        assertFalse(AppUpdater.acceptsSigners(emptySet<String>(), emptySet(), emptySet()))
    }

    @Test
    fun onlyACompleteCheckedArchiveReplacesThePreviousDownload() = inCache { dir, target ->
        fun save(asset: UpdateApk, input: InputStream, allowed: Boolean = true) {
            AppUpdater.saveApk(target, asset, input, -1, { file ->
                assertEquals("old", target.readText())
                assertEquals("abc", file.readText())
                allowed
            }) {}
        }
        for (invalid in listOf(valid.copy(size = 2), valid.copy(size = 4), apk)) {
            assertThrows(IOException::class.java) { save(invalid, "abc".byteInputStream()) }
            assertEquals("old", target.readText())
            assertEquals(listOf(target), dir.listFiles()!!.toList())
        }
        assertThrows(IOException::class.java) { save(valid, "abc".byteInputStream(), allowed = false) }
        assertThrows(IOException::class.java) {
            save(valid, object : InputStream() {
                override fun read(): Int = throw IOException("interrupted")
            })
        }
        assertThrows(CancellationException::class.java) {
            AppUpdater.saveApk(target, valid, "abc".byteInputStream(), 3, { true }) { throw CancellationException() }
        }
        assertEquals(listOf(target), dir.listFiles()!!.toList())
        save(valid, "abc".byteInputStream())
        assertEquals("abc", target.readText())
        assertEquals(listOf(target), dir.listFiles()!!.toList())
    }

    @Test
    fun failedCommitLeavesTheOriginalDirectoryAndNoPartialDownload() = inCache { dir, target ->
        target.delete()
        target.mkdir()
        val original = File(target, "previous").apply { writeText("old") }
        assertThrows(IOException::class.java) {
            AppUpdater.saveApk(target, valid, "abc".byteInputStream(), 3, { true }) {}
        }
        assertEquals("old", original.readText())
        assertEquals(listOf(target), dir.listFiles()!!.toList())
    }

    private fun inCache(block: (File, File) -> Unit) {
        val dir = Files.createTempDirectory("volta-apk").toFile()
        try {
            block(dir, File(dir, apk.name).apply { writeText("old") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
