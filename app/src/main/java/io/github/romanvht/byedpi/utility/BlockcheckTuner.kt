package io.github.romanvht.byedpi.utility

/**
 * Blockcheck2-подобная локальная доводка лучшей стратегии: вместо полного
 * перебора меняем по одному параметру (TTL, autottl, позицию split/disorder,
 * TLS-модификатор, fake-blob, SNI, число UDP-fake) и проверяем только
 * получившиеся варианты тем же полным критерием ответа.
 */
object BlockcheckTuner {
    private val TLS_BLOBS = listOf(
        "tls_google", "tls_google2", "tls_google3", "tls_max", "tls_4pda",
    )
    private val QUIC_BLOBS = listOf(
        "quic_yt_kyber", "quic_yt_kyber2", "quic_google2", "quic_google3",
    )

    fun generate(
        bestCommand: String,
        existingCommands: Collection<String>,
        maxCandidates: Int = 8,
    ): List<String> {
        val base = bestCommand.trim()
        if (base.isEmpty() || maxCandidates <= 0) return emptyList()
        val existing = existingCommands.map { it.trim() }.toSet() + base
        val buckets = mutableListOf<List<String>>()
        val seen = HashSet<String>()

        fun bucket(regex: Regex, variants: (MatchResult) -> List<String>) {
            val match = regex.find(base) ?: return
            val prefix = base.substring(0, match.range.first)
            val suffix = base.substring(match.range.last + 1)
            val produced = variants(match).map { it.trim() }.filter { candidate ->
                candidate.isNotEmpty() && candidate != base && candidate !in existing && seen.add(candidate)
            }
            if (produced.isNotEmpty()) buckets.add(produced)
        }

        // 1. TTL фейкового пакета.
        bucket(Regex("""(^|\s)-t(\d+)(?=\s|$)""")) { m ->
            val current = m.groupValues[2].toIntOrNull()
            listOf(4, 5, 6, 7, 8, 10).filter { it != current }.take(2)
                .map { m.groupValues[1] + "-t$it" }
        }

        // 2. Диапазон autottl.
        bucket(Regex("""(^|\s)--autottl\s+(\S+)""")) { m ->
            val current = m.groupValues[2]
            listOf("2:3-10", "2:3-12", "2:3-15", "2:3-8", "2:2-10")
                .filter { it != current }.take(2)
                .map { m.groupValues[1] + "--autottl " + it }
        }

        // 3. TTL для disorder/disoob.
        bucket(Regex("""(^|\s)--disorder-ttl\s+(\d+)""")) { m ->
            val current = m.groupValues[2]
            listOf("2", "3", "4").filter { it != current }.take(2)
                .map { m.groupValues[1] + "--disorder-ttl " + it }
        }

        // 4. Размер TLS padding-расширения.
        bucket(Regex("""(^|\s)--tls-pad\s+(\d+)""")) { m ->
            val current = m.groupValues[2]
            listOf("512", "1000", "1500", "256").filter { it != current }.take(2)
                .map { m.groupValues[1] + "--tls-pad " + it }
        }

        // 5. Позиция split/disorder у первого подходящего токена.
        bucket(Regex("""(^|\s)-([ds])((?:-?\d+)(?::\d+:\d+)?(?:\+[a-z]+)?)(?=\s|$)""")) { m ->
            val currentToken = "-" + m.groupValues[2] + m.groupValues[3]
            val variants = if (m.groupValues[2] == "d") {
                listOf("-d1", "-d2", "-d3", "-d0+sl", "-d1+s", "-d9+s")
            } else {
                listOf("-s1+s", "-s3+s", "-s0+sl", "-s1+sm", "-s-1+se", "-s6+s")
            }
            variants.filter { it != currentToken }.take(2)
                .map { m.groupValues[1] + it }
        }

        // 6. Fake-blob (TLS или QUIC).
        bucket(Regex("""\{blob:([a-z0-9_]+)\}""")) { m ->
            val current = m.groupValues[1]
            val variants = if (current.startsWith("quic_")) QUIC_BLOBS else TLS_BLOBS
            variants.filter { it != current }.take(2).map { "{blob:$it}" }
        }

        // 7. Подменный SNI в фейке.
        bucket(Regex("""(^|\s)-n\s+(\S+)""")) { m ->
            val current = m.groupValues[2]
            listOf("www.google.com", "www.microsoft.com", "www.cloudflare.com", "google.com")
                .filter { it != current }.take(2)
                .map { m.groupValues[1] + "-n " + it }
        }

        // 8. Число UDP/QUIC-фейков.
        bucket(Regex("""(^|\s)-a(\d+)(?=\s|$)""")) { m ->
            val current = m.groupValues[2]
            listOf("2", "4", "6", "8").filter { it != current }.take(2)
                .map { m.groupValues[1] + "-a" + it }
        }

        // 9. Модификатор fake TLS.
        bucket(Regex("""(^|\s)-Q([a-z,]+)(?=\s|$)""")) { m ->
            val current = m.groupValues[2]
            listOf("r", "r,d", "r,h").filter { it != current }.take(2)
                .map { m.groupValues[1] + "-Q" + it }
        }

        // Чередуем buckets, чтобы первые кандидаты меняли разные параметры.
        val result = mutableListOf<String>()
        var round = 0
        while (result.size < maxCandidates && buckets.any { round < it.size }) {
            for (list in buckets) {
                if (round < list.size) {
                    result.add(list[round])
                    if (result.size >= maxCandidates) break
                }
            }
            round++
        }
        return result
    }
}
