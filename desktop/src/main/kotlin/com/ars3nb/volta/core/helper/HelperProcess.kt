package com.ars3nb.volta.core.helper

import com.google.gson.JsonObject
import java.util.concurrent.TimeUnit

internal fun Process.sendLine(request: JsonObject) {
    outputStream.write((request.toString() + "\n").toByteArray())
    outputStream.flush()
}

/** EOF is the shutdown command. A cancelled probe need not wait for a graceful exit. */
internal fun Process.stopHelper(graceful: Boolean = true) {
    var interrupted = false
    try {
        if (graceful) {
            runCatching { outputStream.close() }
            if (waitFor(1500, TimeUnit.MILLISECONDS)) return
            destroy()
            if (waitFor(1000, TimeUnit.MILLISECONDS)) return
        }
    } catch (_: InterruptedException) {
        interrupted = true
    } finally {
        if (isAlive) {
            destroyForcibly()
            try {
                waitFor(1000, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
