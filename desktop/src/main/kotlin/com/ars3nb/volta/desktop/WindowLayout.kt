package com.ars3nb.volta.desktop

import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.io.File
import java.io.IOException

/** Local to this desktop. Do not copy monitor coordinates into portable backups. */
internal object WindowLayout {
    fun workAreas(): List<Rectangle> {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val toolkit = Toolkit.getDefaultToolkit()
        return (listOf(env.defaultScreenDevice) + env.screenDevices).distinct().map { device ->
            val config = device.defaultConfiguration
            val bounds = config.bounds
            val inset = toolkit.getScreenInsets(config)
            Rectangle(bounds.x + inset.left, bounds.y + inset.top,
                bounds.width - inset.left - inset.right, bounds.height - inset.top - inset.bottom)
        }.filter { it.width > 0 && it.height > 0 }
    }

    fun restore(text: String?, screens: List<Rectangle>): Rectangle {
        val fields = text?.trim()?.split(' ')
        val saved = fields?.takeIf { it.size == 4 }?.mapNotNull { it.toIntOrNull() }
            ?.takeIf { it.size == 4 && it[2] in 1..65535 && it[3] in 1..65535 }
            ?.let { Rectangle(it[0], it[1], it[2], it[3]) }
        val overlap = saved?.let { bounds ->
            screens.filter { it.intersects(bounds) }.maxByOrNull {
                val part = it.intersection(bounds)
                part.width.toLong() * part.height
            }
        }
        val area = overlap ?: screens.firstOrNull() ?: Rectangle(0, 0, 1000, 720)
        val width = (saved?.width ?: 1000).coerceAtLeast(800).coerceAtMost(area.width)
        val height = (saved?.height ?: 720).coerceAtLeast(600).coerceAtMost(area.height)
        if (saved == null || overlap == null) {
            return Rectangle(area.x + (area.width - width) / 2, area.y + (area.height - height) / 2, width, height)
        }
        return Rectangle(saved.x.coerceIn(area.x, area.x + area.width - width),
            saved.y.coerceIn(area.y, area.y + area.height - height), width, height)
    }

    fun encode(bounds: Rectangle) = "${bounds.x} ${bounds.y} ${bounds.width} ${bounds.height}"

    fun read(file: File): String? = try {
        if (file.isFile && file.length() in 1L..64L) file.readText() else null
    } catch (_: IOException) {
        null
    }

    fun save(file: File, bounds: Rectangle) {
        try {
            file.writeText(encode(bounds))
        } catch (_: IOException) {
            StartupLog.line("window: could not save bounds")
        }
    }
}
