package io.github.romanvht.byedpi.data

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

data class TestHistoryEntry(
    val timeMs: Long,
    val network: String,
    val sites: Int,
    val command: String,
    val success: Int,
    val total: Int,
    /** Место в рейтинге последнего запуска «Подбора» (1 — лучшая). 0 — старый формат. */
    val rank: Int = 0,
    /** Сводная оценка стратегии для истории/диагностики. */
    val score: Int = 0,
    val videoOk: Boolean? = null,
    val videoKbps: Long = 0L,
    val speedKbps: Long = 0L,
    val quicOk: Boolean? = null,
    val quicVersionNegotiation: Boolean = false,
    val youtubeSuccess: Int = 0,
)

object TestHistoryStore {
    private const val FILE_NAME = "proxy_test_history.json"
    // Храним не только победителя, но и запасные стратегии нескольких запусков:
    // автопилоту нужны альтернативы при отказе текущей.
    private const val MAX_ENTRIES = 240
    private val lock = Any()
    private val gson = Gson()

    fun load(context: Context): List<TestHistoryEntry> = synchronized(lock) {
        try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return emptyList()
            val type = object : TypeToken<List<TestHistoryEntry>>() {}.type
            gson.fromJson<List<TestHistoryEntry>>(file.readText(), type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, entry: TestHistoryEntry) = addAll(context, listOf(entry))

    /**
     * Добавляет записи одного запуска «Подбора» в порядке лучший → худший.
     * Старые записи остаются следом, поэтому после неудачной стратегии
     * автопилот может взять следующую из того же или прошлого запуска.
     */
    fun addAll(context: Context, entries: List<TestHistoryEntry>) = synchronized(lock) {
        if (entries.isEmpty()) return
        try {
            val current = load(context)
            val merged = ArrayList<TestHistoryEntry>(entries.size + current.size)
            entries.forEach { entry ->
                if (entry.command.isBlank()) return@forEach
                if (merged.none { it.timeMs == entry.timeMs && it.command == entry.command }) {
                    merged.add(entry)
                }
            }
            if (merged.isEmpty()) return
            merged.addAll(current)
            val trimmed = merged.take(MAX_ENTRIES)
            val file = AtomicFile(File(context.filesDir, FILE_NAME))
            val out = file.startWrite()
            try {
                out.write(gson.toJson(trimmed).toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        } catch (_: Exception) {
        }
    }
}
