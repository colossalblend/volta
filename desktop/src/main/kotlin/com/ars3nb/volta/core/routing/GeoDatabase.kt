package com.ars3nb.volta.core.routing

import java.io.File
import java.io.InputStream
import java.util.concurrent.CancellationException

/** Read the Xray GeoIPList / GeoSiteList envelope and records without loading a .dat into RAM. */
internal object GeoDatabase {
    private const val MAX_BYTES = 64L * 1024 * 1024

    fun copy(input: InputStream, length: Long, target: File) {
        require(length == -1L || length in 512..MAX_BYTES)
        var total = 0L
        target.outputStream().buffered().use { out ->
            val buffer = ByteArray(16384)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw CancellationException()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_BYTES)
                out.write(buffer, 0, count)
            }
        }
        require(length == -1L || length == total)
    }

    fun validate(file: File, ip: Boolean, required: Set<String>) {
        val size = file.length()
        require(size in 512..MAX_BYTES)
        val missing = required.toMutableSet()
        file.inputStream().buffered().use { input ->
            val reader = Reader(input)
            while (reader.pos < size) {
                if (Thread.currentThread().isInterrupted) throw CancellationException()
                require(reader.number() == 10)
                val end = reader.end(size.toInt())
                var code = ""
                var records = 0
                while (reader.pos < end) {
                    when (val tag = reader.number()) {
                        10 -> code = reader.text(end, 256).lowercase()
                        18 -> {
                            reader.record(reader.end(end), ip)
                            records++
                        }
                        else -> reader.skipField(tag, end)
                    }
                }
                require(reader.pos == end && code.isNotBlank())
                if (records > 0) missing.remove(code)
            }
            require(reader.pos == size.toInt() && reader.records > 0 && missing.isEmpty())
        }
    }

    private class Reader(private val input: InputStream) {
        var pos = 0
        var records = 0

        private fun byte(): Int {
            val value = input.read()
            require(value >= 0)
            pos++
            return value
        }

        fun number(): Int {
            var value = 0
            for (shift in 0..28 step 7) {
                val b = byte()
                require(shift < 28 || b < 8)
                value = value or ((b and 127) shl shift)
                if (b < 128) return value
            }
            throw IllegalArgumentException()
        }

        fun end(limit: Int): Int {
            val length = number()
            require(length <= limit - pos)
            return pos + length
        }

        fun text(limit: Int, max: Int): String {
            val length = end(limit) - pos
            require(length in 1..max)
            return ByteArray(length) { byte().toByte() }.toString(Charsets.UTF_8)
                .also { require('\u0000' !in it && '\uFFFD' !in it) }
        }

        fun skipField(tag: Int, limit: Int) {
            require(tag >= 8)
            when (tag and 7) {
                0 -> number()
                2 -> {
                    val stop = end(limit)
                    while (pos < stop) byte()
                }
                else -> throw IllegalArgumentException()
            }
        }

        fun record(stop: Int, ip: Boolean) {
            if (++records % 4096 == 0 && Thread.currentThread().isInterrupted) throw CancellationException()
            var width = 0
            var prefix = 0
            while (pos < stop) {
                when (val tag = number()) {
                    10 -> {
                        require(ip)
                        width = end(stop) - pos
                        require(width == 4 || width == 16)
                        repeat(width) { byte() }
                    }
                    16 -> { require(ip); prefix = number() }
                    8 -> require(!ip && number() in 0..3)
                    18 -> { require(!ip); width = text(stop, 8192).length }
                    else -> skipField(tag, stop)
                }
            }
            require(pos == stop && width > 0 && prefix <= width * 8)
        }
    }
}
