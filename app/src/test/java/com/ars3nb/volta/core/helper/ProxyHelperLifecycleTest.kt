package com.ars3nb.volta.core.helper

import android.content.Context
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ProxyHelperLifecycleTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val originalDir = context.applicationInfo.nativeLibraryDir
    private val dir = Files.createTempDirectory("volta-helpers").toFile()
    private val pid = File(dir, "started")

    @Before
    fun setUp() {
        assumeTrue("Ubuntu host fixture", File("/bin/sh").canExecute())
        context.applicationInfo.nativeLibraryDir = dir.absolutePath
        ProxyHelper.init(context)
    }

    @After
    fun tearDown() {
        ProxyHelper.stop()
        OpenFluxRunner.stop()
        context.applicationInfo.nativeLibraryDir = originalDir
        ProxyHelper.init(context)
        dir.deleteRecursively()
    }

    // One child, no network, no grandchildren holding the pipes.
    private fun helper(name: String, response: String) {
        val binary = File(dir, "lib$name.so")
        binary.writeText("""
            |#!/bin/sh
            |IFS= read -r line || exit 1
            |echo ${'$'}${'$'} > '${pid.absolutePath}'
            |$response
            |while IFS= read -r line; do :; done
        """.trimMargin() + "\n")
        assertTrue(binary.setExecutable(true))
    }

    private suspend fun child(): ProcessHandle = withTimeout(5_000) {
        while (!pid.exists() || pid.length() == 0L) delay(10)
        ProcessHandle.of(pid.readText().trim().toLong()).get()
    }

    @Test
    fun cancelledOpenFluxStartReapsItsProcess() = runBlocking {
        helper("openflux", "echo '{\"event\":\"started\"}'")
        val start = async { OpenFluxRunner.start(context, "fixture") }
        val child = child()
        start.cancel()
        withTimeout(5_000) { start.join() }
        assertTrue(start.isCancelled)
        assertFalse(child.isAlive)
        assertTrue(OpenFluxRunner.status.value is OpenFluxRunner.Status.Idle)
    }

    @Test
    fun cancelledProbeReapsItsProcessBeforeReturning() = runBlocking {
        // The helper has already received EOF on stdin during a one-shot probe.
        helper("voltaproxy", "exec sleep 20")
        val spec = ProxyHelper.Spec(ProxyHelper.Spec.AWG, "fixture")
        val probe = async { ProxyHelper.probe(spec, "https://fixture.invalid/generate_204", 15_000) }
        val child = child()
        try {
            probe.cancel()
            withTimeout(5_000) { probe.join() }
            assertTrue(probe.isCancelled)
            assertFalse(child.isAlive)
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    @Test
    fun replacingPendingOpenFluxStartLeavesOnlyTheReplacement() = runBlocking {
        helper("openflux", """case "${'$'}line" in *second*) echo '{"event":"connected"}' ;; esac""")
        val first = async { OpenFluxRunner.start(context, "first") }
        val old = child()
        withTimeout(5_000) { OpenFluxRunner.start(context, "second").getOrThrow() }
        withTimeout(5_000) { first.join() }
        assertTrue(first.isCancelled)
        assertFalse(old.isAlive)
        assertTrue(OpenFluxRunner.connectedOn("second"))
        val current = child()
        OpenFluxRunner.stop()
        assertFalse(current.isAlive)
    }

    @Test
    fun stopDoesNotWaitForVoltaproxyStartupTimeout() = runBlocking {
        helper("voltaproxy", ":")
        val spec = ProxyHelper.Spec(ProxyHelper.Spec.AWG, "fixture")
        val starting = async(Dispatchers.IO) { ProxyHelper.start(context, spec) }
        val child = child()
        val stop = async(Dispatchers.IO) { ProxyHelper.stop() }
        withTimeout(5_000) {
            stop.await()
            starting.join()
        }
        assertTrue(starting.isCancelled || starting.await().exceptionOrNull() is CancellationException)
        assertFalse(child.isAlive)
        assertFalse(ProxyHelper.isRunning())
    }
}
