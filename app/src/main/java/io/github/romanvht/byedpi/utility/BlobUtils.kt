package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
import io.github.romanvht.byedpi.BuildConfig
import java.io.File

object BlobUtils {
    private const val TAG = "BlobUtils"
    private const val BLOBS_ASSET_DIR = "blobs"
    private const val BLOBS_FILES_DIR = "blobs"
    private const val LISTS_FILES_DIR = "lists"
    private const val VERSION_MARKER = ".version"

    private val syncLock = Any()

    val aliases: Map<String, String> = mapOf(
        "active_discord" to "ACTIVE_DISCORD_UDP.bin",
        "active_game" to "ACTIVE_GAME_UDP.bin",
        "quic_4pda" to "quic_initial_4pda_to.bin",
        "quic_5ka" to "quic_initial_5ka_ru.bin",
        "quic_lemana" to "quic_initial_lemana_pro.bin",
        "quic_rutube" to "quic_initial_rutube_ru.bin",
        "quic_steam_chat" to "quic_initial_steam_chat_com.bin",
        "quic_steamcomm" to "quic_initial_steamcommunity_com.bin",
        "quic_steamstatic" to "quic_initial_steamstatic_com.bin",
        "quic_tencent" to "quic_initial_tencent_com.bin",
        "quic_google" to "quic_initial_www_google_com.bin",
        "quic_google2" to "quic_initial_www_google_com_2.bin",
        "quic_google3" to "quic_initial_www_google_com_3.bin",
        "quic_yt_kyber" to "quic_initial_yt_kyber_1.bin",
        "quic_yt_kyber2" to "quic_initial_yt_kyber_2.bin",
        "stun" to "stun.bin",
        "stun2" to "stun2.bin",
        "tls_4pda" to "tls_clienthello_4pda_to.bin",
        "tls_5ka" to "tls_clienthello_5ka_ru.bin",
        "tls_awswaf" to "tls_clienthello_awswaf_com.bin",
        "tls_max" to "tls_clienthello_max_ru.bin",
        "tls_onetrust" to "tls_clienthello_max_ru.bin",
        "tls_sochi_park" to "tls_clienthello_sochi_park.bin",
        "tls_steam_chat" to "tls_clienthello_steam_chat_com.bin",
        "tls_steamstatic" to "tls_clienthello_steamstatic_com.bin",
        "tls_teamspeak" to "tls_clienthello_teamspeak_com.bin",
        "tls_google" to "tls_clienthello_www_google_com.bin",
        "tls_google2" to "tls_clienthello_www_google_com_2.bin",
        "tls_google3" to "tls_clienthello_www_google_com_3.bin",
        "tls_sferum" to "tls_clienthello_www_sferum_ru.bin",
    )

    fun resolveBlobFileName(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) {
            return null
        }
        val key = trimmed.lowercase()
        aliases[key]?.let { return it }
        aliases[key.removeSuffix(".bin")]?.let { return it }
        return if (trimmed.endsWith(".bin", ignoreCase = true)) trimmed else "$trimmed.bin"
    }

    fun syncBlobs(context: Context) {
        synchronized(syncLock) {
            val outDir = File(context.filesDir, BLOBS_FILES_DIR)
            val marker = File(outDir, VERSION_MARKER)
            val expectedVersion = BuildConfig.VERSION_CODE.toString()

            if (outDir.isDirectory && marker.isFile && marker.readText().trim() == expectedVersion) {
                val existing = outDir.list()?.count { it.endsWith(".bin") } ?: 0
                if (existing > 0) return
            }

            if (!outDir.exists() && !outDir.mkdirs()) {
                Log.e(TAG, "Failed to create blobs directory: ${outDir.absolutePath}")
                return
            }

            val assetFiles = try {
                context.assets.list(BLOBS_ASSET_DIR)?.filter { it.endsWith(".bin") }.orEmpty()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to list blob assets", e)
                return
            }

            for (fileName in assetFiles) {
                try {
                    context.assets.open("$BLOBS_ASSET_DIR/$fileName").use { input ->
                        File(outDir, fileName).outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to extract blob $fileName", e)
                }
            }

            try {
                marker.writeText(expectedVersion)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write blob version marker", e)
            }
        }
    }

    fun resolveBlobPath(context: Context, rawName: String): String? {
        syncBlobs(context)
        val fileName = resolveBlobFileName(rawName) ?: return null
        val outDir = File(context.filesDir, BLOBS_FILES_DIR)
        val exact = File(outDir, fileName)
        if (exact.isFile) return quoteIfNeeded(exact.absolutePath)

        val matched = outDir.listFiles()?.firstOrNull { it.name.equals(fileName, ignoreCase = true) }
        return matched?.let { quoteIfNeeded(it.absolutePath) }
    }

    fun resolveListFilePath(context: Context, rawListName: String): String? {
        val listName = rawListName.trim()
        if (listName.isEmpty() || listName.contains('/') || listName.contains('\\') || listName.contains("..")) {
            return null
        }

        var domainList = DomainListUtils.getLists(context).find {
            it.name.equals(listName, ignoreCase = true) || it.id.equals(listName, ignoreCase = true)
        }
        if (domainList == null) {
            DomainListUtils.syncLists(context)
            domainList = DomainListUtils.getLists(context).find {
                it.name.equals(listName, ignoreCase = true) || it.id.equals(listName, ignoreCase = true)
            }
        }

        val domains = domainList?.domains?.takeIf { it.isNotEmpty() } ?: readBuiltInAssetDomains(context, listName)
        if (domains.isEmpty()) return null

        val outDir = File(context.filesDir, LISTS_FILES_DIR)
        if (!outDir.exists() && !outDir.mkdirs()) {
            Log.e(TAG, "Failed to create lists directory")
            return null
        }

        val safeName = (domainList?.id ?: listName.lowercase()).replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val file = File(outDir, "$safeName.txt")
        return try {
            file.writeText(domains.joinToString("\n"))
            quoteIfNeeded(file.absolutePath)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write host list file for $listName", e)
            null
        }
    }

    private fun readBuiltInAssetDomains(context: Context, listName: String): List<String> {
        val assetName = "proxytest_${listName.lowercase()}.sites"
        return try {
            context.assets.open(assetName).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun quoteIfNeeded(path: String): String =
        if (path.any { it.isWhitespace() }) "\"$path\"" else path
}
