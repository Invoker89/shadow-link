package com.shadow.linknet

import java.util.Locale

/**
 * Разбор подписки в формате Clash/Mihomo YAML (секция `proxies:`) в [VlessConfig].
 *
 * Поддерживается минимальный, но достаточный для реальных подписок набор YAML:
 * вложенные отображения, списки скаляров, значения в кавычках, комментарии
 * (` #`), flow-записи `[...]` и `{...}`, а также якоря `&name` / `*name` и
 * слияние `<<` на уровне блока секции `proxies:`.
 *
 * Чистая логика без Android: используется потоковым разбором подписки
 * ([VlessSubscription.parseStreaming]) и покрыта юнит-тестами.
 */
object ClashSubscription {

    private val YAML_KEY = Regex("^[A-Za-z0-9_.-]+\\s*:(\\s.*)?$")
    private val ANCHOR_DEF = Regex("^([A-Za-z0-9_.-]+):\\s*&([A-Za-z0-9_-]+)\\s*$")
    private val ANCHOR_NAME = Regex("^[A-Za-z0-9_-]+$")

    private data class Line(val indent: Int, val text: String)

    /**
     * Похожа ли первая содержательная строка документа на Clash/Mihomo YAML.
     * Ссылки (`vless://`), JSON (`{`), списки (`-`) и base64 (без `:`) сюда не
     * попадают.
     */
    fun looksLikeYamlStart(line: String): Boolean {
        val text = line.trim()
        if (text.isEmpty()) return false
        if (text.startsWith("#") || text.startsWith("//")) return false
        if (text.startsWith("-") || text.startsWith("{") || text.startsWith("[") || text.contains("://")) return false
        if (text == "---" || text.startsWith("%YAML")) return false
        return YAML_KEY.matches(text)
    }

    /** Тип прокси из поля `type` (в нижнем регистре), пустая строка — если поля нет. */
    fun proxyType(proxy: Map<String, Any?>): String =
        text(field(proxy, "type")).lowercase(Locale.US)

    /**
     * Разбирает блок одного элемента списка `proxies:` (строки, начиная с `- ...`)
     * в карту полей прокси. Возвращает null, если блок не похож на YAML-элемент.
     */
    fun parseProxyBlock(
        lines: List<String>,
        anchors: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?>? {
        val normalized = normalizeListBlock(lines) ?: return null
        return runCatching { BlockParser(normalized, anchors).parseDocument() }.getOrNull()
    }

    /** Разбирает произвольный YAML-документ Clash и возвращает все VLESS-прокси. */
    fun parse(raw: String): List<VlessConfig> {
        val lines = raw.replace("\r", "").split('\n')
        val proxiesIndex = lines.indexOfFirst { it.trim().equals("proxies:", ignoreCase = true) }
        if (proxiesIndex < 0) return emptyList()
        val anchors = collectAnchors(lines.subList(0, proxiesIndex))
        val blocks = ArrayList<List<String>>()
        var current: ArrayList<String>? = null
        var blockIndent = -1
        for (index in proxiesIndex + 1 until lines.size) {
            val rawLine = lines[index]
            val trimmed = rawLine.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                current?.add(rawLine)
                continue
            }
            val indent = rawLine.length - trimmed.length
            val isItem = trimmed == "-" || trimmed.startsWith("- ")
            if (!isItem && indent == 0) break
            if (isItem && (current == null || indent <= blockIndent)) {
                current = ArrayList()
                blocks.add(current)
                blockIndent = indent
            }
            current?.add(rawLine)
        }
        return blocks.mapNotNull { block ->
            val proxy = parseProxyBlock(block, anchors) ?: return@mapNotNull null
            if (proxyType(proxy) != "vless") return@mapNotNull null
            toVlessConfig(proxy)
        }
    }

    /**
     * Собирает определения якорей `key: &name` верхнего уровня и вложенные под
     * ними строки (обычно это общие поля профилей перед секцией `proxies:`).
     */
    fun collectAnchors(beforeProxies: List<String>): Map<String, Any?> {
        val result = HashMap<String, Any?>()
        val source = beforeProxies.map { it.replace("\t", "  ") }
        var index = 0
        while (index < source.size) {
            val raw = source[index]
            val stripped = raw.trimStart()
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                index++
                continue
            }
            val indent = raw.length - stripped.length
            val match = ANCHOR_DEF.matchEntire(stripped)
            if (indent == 0 && match != null) {
                val name = match.groupValues[2]
                val block = ArrayList<String>()
                index++
                while (index < source.size) {
                    val next = source[index]
                    val nextStripped = next.trimStart()
                    if (nextStripped.isNotEmpty() && !nextStripped.startsWith("#")) {
                        val nextIndent = next.length - nextStripped.length
                        if (nextIndent <= indent) break
                    }
                    block.add(next)
                    index++
                }
                parseMappingBlock(block)?.let { result[name] = it }
                continue
            }
            index++
        }
        return result
    }

    /**
     * Преобразует разобранный прокси Clash в [VlessConfig]. Для не-VLESS или
     * неполных записей (нет uuid/server/port) возвращает null.
     */
    fun toVlessConfig(proxy: Map<String, Any?>): VlessConfig? {
        if (proxyType(proxy) != "vless") return null
        val server = text(field(proxy, "server")).trim().removePrefix("[").removeSuffix("]")
        val port = text(field(proxy, "port")).trim().toIntOrNull() ?: return null
        val uuid = text(field(proxy, "uuid")).trim()
        if (server.isBlank() || port !in 1..65535 || uuid.isBlank()) return null

        val network = VlessConfig.normalizeNetwork(
            text(field(proxy, "network")).ifBlank { "tcp" }
        )
        val realityOpts = field(proxy, "reality-opts") as? Map<*, *>
        val publicKey = text(field(realityOpts, "public-key")).trim()
        val shortId = text(field(realityOpts, "short-id")).trim()
        val spiderX = text(field(realityOpts, "spider-x")).trim()
        val securityField = text(field(proxy, "security")).trim().lowercase(Locale.US)
        val tlsEnabled = text(field(proxy, "tls")).equals("true", ignoreCase = true)
        val security = when {
            publicKey.isNotBlank() || securityField == "reality" -> "reality"
            tlsEnabled || securityField == "tls" -> "tls"
            else -> "none"
        }
        val sni = text(field(proxy, "servername")).ifBlank { text(field(proxy, "sni")) }.trim()
        val fingerprint = text(field(proxy, "client-fingerprint")).ifBlank {
            text(field(proxy, "fingerprint"))
        }.trim()
        val alpn = stringList(field(proxy, "alpn"))
        val allowInsecure = text(field(proxy, "skip-cert-verify")).equals("true", ignoreCase = true)

        var path = ""
        var hostHeader = ""
        var serviceName = ""
        var headerType = ""
        var mode = ""

        val wsOpts = field(proxy, "ws-opts") as? Map<*, *>
        if (wsOpts != null) {
            path = text(field(wsOpts, "path"))
            hostHeader = headerValue(field(wsOpts, "headers"), "Host").ifBlank {
                text(field(wsOpts, "host"))
            }
        }
        val grpcOpts = field(proxy, "grpc-opts") as? Map<*, *>
        if (grpcOpts != null) {
            serviceName = text(field(grpcOpts, "grpc-service-name"))
        }
        val httpOpts = field(proxy, "http-opts") as? Map<*, *>
        if (httpOpts != null) {
            path = path.ifBlank {
                stringList(field(httpOpts, "path")).firstOrNull().orEmpty()
            }
            hostHeader = hostHeader.ifBlank {
                headerValue(field(httpOpts, "headers"), "Host").ifBlank {
                    stringList(field(httpOpts, "host")).firstOrNull().orEmpty()
                }
            }
        }
        val h2Opts = field(proxy, "h2-opts") as? Map<*, *>
        if (h2Opts != null) {
            path = path.ifBlank { text(field(h2Opts, "path")) }
            hostHeader = hostHeader.ifBlank {
                stringList(field(h2Opts, "host")).firstOrNull().orEmpty()
            }
        }
        val xhttpOpts = field(proxy, "xhttp-opts") as? Map<*, *>
        if (xhttpOpts != null) {
            path = path.ifBlank { text(field(xhttpOpts, "path")) }
            hostHeader = hostHeader.ifBlank {
                headerValue(field(xhttpOpts, "headers"), "Host").ifBlank {
                    text(field(xhttpOpts, "host"))
                }
            }
        }
        if (network == "grpc") {
            // У Clash режим gRPC (gun/multi) лежит в mode; у VLESS-ссылки это тоже mode.
            mode = text(field(proxy, "mode"))
        }
        if (network == "http" || network == "tcp") {
            headerType = text(field(proxy, "header-type")).ifBlank {
                text(field(proxy, "headerType"))
            }
        }

        val extra = LinkedHashMap<String, String>()
        val packetEncoding = text(field(proxy, "packet-encoding"))
        if (packetEncoding.isNotBlank()) extra["packetEncoding"] = packetEncoding

        return VlessConfig(
            uuid = uuid,
            host = server,
            port = port,
            remark = text(field(proxy, "name")).trim(),
            security = security,
            sni = sni,
            alpn = alpn,
            fingerprint = fingerprint,
            allowInsecure = allowInsecure,
            realityPublicKey = publicKey,
            realityShortId = shortId,
            realitySpiderX = spiderX,
            network = network,
            path = path.trim(),
            hostHeader = hostHeader.trim(),
            serviceName = serviceName.trim(),
            mode = mode.trim(),
            headerType = headerType.trim(),
            flow = text(field(proxy, "flow")).trim(),
            encryption = text(field(proxy, "encryption")).trim().ifBlank { "none" },
            extraParams = extra,
        )
    }

    // ---- разбор YAML ---------------------------------------------------------

    private fun normalizeListBlock(lines: List<String>): MutableList<Line>? {
        val cleaned = lines.map { it.replace("\t", "  ") }
        val firstIndex = cleaned.indexOfFirst { it.trim().isNotEmpty() && !it.trim().startsWith("#") }
        if (firstIndex < 0) return null
        val firstRaw = cleaned[firstIndex]
        val firstStripped = firstRaw.trimStart()
        if (!(firstStripped == "-" || firstStripped.startsWith("- "))) return null
        val firstIndent = firstRaw.length - firstStripped.length
        val afterDash = firstStripped.removePrefix("-")
        val content = afterDash.trimStart()
        if (content.isEmpty()) return null
        val itemIndent = firstIndent + 1 + (afterDash.length - content.length)
        val out = ArrayList<Line>()
        out += Line(0, content)
        for (index in firstIndex + 1 until cleaned.size) {
            val raw = cleaned[index]
            val stripped = raw.trimStart()
            if (stripped.isEmpty() || stripped.startsWith("#")) continue
            val indent = raw.length - stripped.length
            if (indent <= firstIndent) break
            val relative = (indent - itemIndent).coerceAtLeast(0)
            out += Line(relative, stripped)
        }
        return out
    }

    private fun parseMappingBlock(lines: List<String>): Map<String, Any?>? {
        val cleaned = lines.map { it.replace("\t", "  ") }
            .filter { it.trim().isNotEmpty() && !it.trim().startsWith("#") }
        if (cleaned.isEmpty()) return null
        val baseIndent = cleaned.minOf { it.length - it.trimStart().length }
        val normalized = cleaned.map { raw ->
            val stripped = raw.trimStart()
            Line((raw.length - stripped.length - baseIndent).coerceAtLeast(0), stripped)
        }.toMutableList()
        return runCatching { BlockParser(normalized).parseDocument() }.getOrNull()
    }

    private class BlockParser(
        private val lines: MutableList<Line>,
        private val anchors: Map<String, Any?> = emptyMap(),
    ) {
        private var pos = 0

        fun parseDocument(): Map<String, Any?>? {
            if (lines.isEmpty()) return null
            val map = parseMap(lines.first().indent)
            return map.takeIf { it.isNotEmpty() }
        }

        private fun parseMap(indent: Int): LinkedHashMap<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            while (pos < lines.size) {
                val line = lines[pos]
                if (line.indent != indent) break
                if (line.text == "-" || line.text.startsWith("- ")) break
                val pair = splitKeyValue(line.text)
                if (pair == null) {
                    pos++
                    continue
                }
                pos++
                val (key, rawValue) = pair
                val value = if (rawValue.isNotEmpty()) {
                    parseInlineValue(rawValue)
                } else {
                    parseChild(indent)
                }
                if (key == "<<") {
                    val merged = value as? Map<*, *>
                    if (merged != null) {
                        for ((k, v) in merged) {
                            val keyName = k?.toString() ?: continue
                            if (keyName !in map) map[keyName] = v
                        }
                    }
                } else {
                    map[key] = value
                }
            }
            return map
        }

        private fun parseChild(parentIndent: Int): Any? {
            val next = lines.getOrNull(pos) ?: return null
            if (next.indent <= parentIndent) return null
            return parseNode(next.indent)
        }

        private fun parseNode(indent: Int): Any? {
            val next = lines.getOrNull(pos) ?: return null
            return if (next.text == "-" || next.text.startsWith("- ")) {
                parseList(indent)
            } else {
                parseMap(indent)
            }
        }

        private fun parseList(indent: Int): List<Any?> {
            val out = ArrayList<Any?>()
            while (pos < lines.size) {
                val line = lines[pos]
                if (line.indent != indent) break
                if (!(line.text == "-" || line.text.startsWith("- "))) break
                val after = line.text.removePrefix("-")
                val content = after.trimStart()
                if (content.isEmpty()) {
                    pos++
                    out.add(parseChild(indent))
                    continue
                }
                val extraSpaces = after.length - content.length
                val itemIndent = indent + 1 + extraSpaces
                val pair = splitKeyValue(content)
                val looksLikeMap = pair != null && !content.startsWith("\"") &&
                    !content.startsWith("'") && !content.startsWith("[") && !content.startsWith("{")
                if (looksLikeMap) {
                    lines[pos] = Line(itemIndent, content)
                    out.add(parseMap(itemIndent))
                } else {
                    pos++
                    out.add(parseInlineValue(content))
                }
            }
            return out
        }

        private fun parseInlineValue(raw: String): Any? {
            val text = stripComment(raw).trim()
            if (text.isEmpty()) return null
            if (text.startsWith("*")) {
                val name = text.substring(1).trim()
                if (ANCHOR_NAME.matches(name)) {
                    return anchors[name]
                }
            }
            if (text.startsWith("[") && text.endsWith("]")) {
                val inner = text.substring(1, text.length - 1).trim()
                if (inner.isEmpty()) return emptyList<Any?>()
                return splitFlowItems(inner).map { parseInlineValue(it) }
            }
            if (text.startsWith("{") && text.endsWith("}")) {
                val inner = text.substring(1, text.length - 1).trim()
                val map = LinkedHashMap<String, Any?>()
                if (inner.isNotEmpty()) {
                    for (item in splitFlowItems(inner)) {
                        val pair = splitKeyValue(item) ?: continue
                        map[pair.first] = parseInlineValue(pair.second)
                    }
                }
                return map
            }
            return unquoteScalar(text)
        }
    }

    private fun splitKeyValue(text: String): Pair<String, String>? {
        var inSingle = false
        var inDouble = false
        var depthSquare = 0
        var depthCurly = 0
        for (index in text.indices) {
            val ch = text[index]
            if (ch == '\'' && !inDouble) inSingle = !inSingle
            else if (ch == '"' && !inSingle) inDouble = !inDouble
            else if (!inSingle && !inDouble) {
                when (ch) {
                    '[' -> depthSquare++
                    ']' -> if (depthSquare > 0) depthSquare--
                    '{' -> depthCurly++
                    '}' -> if (depthCurly > 0) depthCurly--
                    ':' -> {
                        if (depthSquare == 0 && depthCurly == 0) {
                            val next = text.getOrNull(index + 1)
                            if (next == null || next.isWhitespace()) {
                                val key = unquoteScalar(text.substring(0, index).trim())
                                val value = text.substring(index + 1).trim()
                                if (key.isEmpty()) return null
                                return key to value
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun stripComment(raw: String): String {
        var inSingle = false
        var inDouble = false
        for (index in raw.indices) {
            val ch = raw[index]
            if (ch == '\'' && !inDouble) inSingle = !inSingle
            else if (ch == '"' && !inSingle) inDouble = !inDouble
            else if (ch == '#' && !inSingle && !inDouble) {
                if (index == 0 || raw[index - 1].isWhitespace()) return raw.substring(0, index)
            }
        }
        return raw
    }

    private fun splitFlowItems(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var inSingle = false
        var inDouble = false
        var depth = 0
        for (index in text.indices) {
            val ch = text[index]
            if (ch == '\'' && !inDouble) inSingle = !inSingle
            else if (ch == '"' && !inSingle) inDouble = !inDouble
            else if (!inSingle && !inDouble) {
                when (ch) {
                    '[', '{' -> depth++
                    ']', '}' -> if (depth > 0) depth--
                    ',' -> if (depth == 0) {
                        out += text.substring(start, index)
                        start = index + 1
                    }
                }
            }
        }
        out += text.substring(start)
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun unquoteScalar(text: String): String {
        if (text.length >= 2 && text.first() == '"' && text.last() == '"') {
            val body = text.substring(1, text.length - 1)
            val out = StringBuilder(body.length)
            var index = 0
            while (index < body.length) {
                val ch = body[index]
                if (ch == '\\' && index + 1 < body.length) {
                    index++
                    when (val esc = body[index]) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'r' -> out.append('\r')
                        else -> out.append(esc)
                    }
                } else {
                    out.append(ch)
                }
                index++
            }
            return out.toString()
        }
        if (text.length >= 2 && text.first() == '\'' && text.last() == '\'') {
            return text.substring(1, text.length - 1).replace("''", "'")
        }
        return text
    }

    // ---- доступ к полям ------------------------------------------------------

    private fun field(map: Map<*, *>?, key: String): Any? {
        if (map == null) return null
        val entry = map.entries.firstOrNull { it.key?.toString().equals(key, ignoreCase = true) }
        return entry?.value
    }

    private fun text(value: Any?): String = when (value) {
        null, is Map<*, *>, is List<*> -> ""
        else -> value.toString().trim()
    }

    private fun stringList(value: Any?): List<String> = when (value) {
        null -> emptyList()
        is List<*> -> value.mapNotNull { item ->
            when (item) {
                null, is Map<*, *>, is List<*> -> null
                else -> item.toString().trim().takeIf { it.isNotEmpty() }
            }
        }
        is Map<*, *> -> emptyList()
        else -> value.toString().split(',').map { it.trim() }.filter { it.isNotBlank() }
    }

    private fun headerValue(headers: Any?, name: String): String {
        val map = headers as? Map<*, *> ?: return ""
        return text(field(map, name))
    }
}
