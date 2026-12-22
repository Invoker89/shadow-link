package io.github.romanvht.byedpi.utility

import android.content.Context
import java.io.File

/**
 * Журнал трафика DPI-движка (пишется нативно в filesDir/dpi-traffic.log).
 * При превышении ~1 МБ движок ротирует файл в dpi-traffic.1.log.
 */
object DpiTrafficLog {
    const val FILE_NAME = "dpi-traffic.log"
    const val PREV_FILE_NAME = "dpi-traffic.1.log"
    const val MAX_DISPLAY_LINES = 500

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun previousFile(context: Context): File = File(context.filesDir, PREV_FILE_NAME)

    fun readTail(context: Context, maxLines: Int = MAX_DISPLAY_LINES): String {
        val text = readCurrent(context)
        if (text.isBlank()) {
            return ""
        }
        val lines = text.trimEnd().lines()
        return if (lines.size > maxLines) {
            lines.takeLast(maxLines).joinToString("\n")
        } else {
            text.trimEnd()
        }
    }

    /** Полный текущий лог; если он пуст — предыдущая сессия из ротации. */
    fun readAll(context: Context): String {
        val current = readCurrent(context)
        if (current.isNotBlank()) {
            return current
        }
        return try {
            val prev = previousFile(context)
            if (prev.exists()) prev.readText() else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun readCurrent(context: Context): String {
        return try {
            val f = file(context)
            if (f.exists()) f.readText() else ""
        } catch (_: Exception) {
            ""
        }
    }

    fun clear(context: Context) {
        try {
            val f = file(context)
            if (f.exists()) {
                f.writeText("")
            }
        } catch (_: Exception) {
        }
        try {
            previousFile(context).delete()
        } catch (_: Exception) {
        }
    }
}
