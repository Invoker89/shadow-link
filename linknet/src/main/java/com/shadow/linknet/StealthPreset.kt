package com.shadow.linknet

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * «Стелс-пресет» Link NET.
 *
 * Включает три вещи, которых не хватало на сетях с агрессивным ТСПУ:
 *  1. приоритет незаметных транспортов (VLESS Reality / TLS / MASQUE / Opera)
 *     перед обычным WireGuard/AWG;
 *  2. запрет автоматического падения в raw WireGuard на сотовой сети;
 *  3. ротацию SNI и параметров обфускации при каждом новом подключении.
 *
 * Состояние лежит в файле, а не в SharedPreferences: экран настроек и процесс
 * `:vpn` читают его независимо, и правка из UI должна быть видна службе сразу.
 */
object StealthPreset {

    private const val FILE_NAME = "stealth_preset.json"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ROTATION = "rotation"
    private val lock = Any()

    data class State(
        val enabled: Boolean = false,
        val rotation: Int = 0,
    )

    fun read(context: Context): State {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        val json = parseFile(file) ?: parseFile(File(file.path + ".bak")) ?: return State()
        return State(
            enabled = json.optBoolean(KEY_ENABLED, false),
            rotation = json.optInt(KEY_ROTATION, 0),
        )
    }

    fun isEnabled(context: Context): Boolean = read(context).enabled

    fun setEnabled(context: Context, enabled: Boolean) = synchronized(lock) {
        val state = read(context).copy(enabled = enabled)
        writeLocked(context, state)
    }

    fun rotationNonce(context: Context): Int = read(context).rotation

    /** Увеличивает номер ротации и возвращает новое значение. */
    fun bumpRotation(context: Context): Int = synchronized(lock) {
        val state = read(context)
        val next = ((state.rotation + 1) and 0x7fffffff).let { if (it == 0) 1 else it }
        writeLocked(context, state.copy(rotation = next))
        next
    }

    private fun parseFile(file: File): JSONObject? {
        if (!file.exists()) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun writeLocked(context: Context, state: State) {
        val file = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
        val payload = JSONObject()
            .put(KEY_ENABLED, state.enabled)
            .put(KEY_ROTATION, state.rotation)
            .toString()
            .toByteArray(Charsets.UTF_8)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write(payload)
            stream.flush()
            file.finishWrite(stream)
        } catch (_: Exception) {
            if (stream != null) runCatching { file.failWrite(stream) }
        }
    }

    /**
     * Ранг узла встроенного списка Link NET для стелс-режима.
     * `null` — узел не годится (открытый HTTP/SOCKS или обычный WireGuard).
     */
    fun rankNode(node: LinkNetList.Node): Int? {
        val type = node.type.trim().lowercase(Locale.US)
        val json = node.json
        val reality = json.optJSONObject("reality-opts") != null
        val tls = json.optBoolean("tls", false)
        return when (type) {
            "wireguard", "http", "socks5", "ssh" -> null
            "vless" -> when {
                reality -> 0
                tls -> 1
                else -> null
            }
            "trojan", "anytls" -> 2
            "vmess" -> if (tls) 2 else null
            "hysteria", "hysteria2", "tuic" -> 2
            "ss", "ssr" -> 3
            else -> 4
        }
    }

    /** Ранг VLESS-ссылки: Reality выше TLS, TLS выше обычного TCP. */
    fun rankVlessLink(link: String): Int {
        val config = VlessConfig.parse(link) ?: return Int.MAX_VALUE
        return when {
            config.isReality -> 0
            config.security.equals("tls", ignoreCase = true) -> 1
            else -> 5
        }
    }

    fun prioritizeNodes(nodes: List<LinkNetList.Node>): List<LinkNetList.Node> =
        nodes.withIndex()
            .mapNotNull { indexed ->
                val rank = rankNode(indexed.value) ?: return@mapNotNull null
                Triple(rank, indexed.index, indexed.value)
            }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }

    fun prioritizeVlessLinks(links: List<String>): List<String> =
        links.withIndex()
            .sortedWith(compareBy({ rankVlessLink(it.value) }, { it.index }))
            .map { it.value }
}
