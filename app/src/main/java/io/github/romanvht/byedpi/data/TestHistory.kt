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
)

object TestHistoryStore {
    private const val FILE_NAME = "proxy_test_history.json"
    private const val MAX_ENTRIES = 30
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

    fun add(context: Context, entry: TestHistoryEntry) = synchronized(lock) {
        try {
            val current = load(context).toMutableList()
            current.add(0, entry)
            val trimmed = current.take(MAX_ENTRIES)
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
