package io.github.romanvht.byedpi.data

data class StrategyResult(
    val command: String,
    var successCount: Int = 0,
    var totalRequests: Int = 0,
    var currentProgress: Int = 0,
    var speedKbps: Long = 0,
    /** Итог QUIC-пробы (null — ещё не проверялось; false + VN — откат на TCP через Version Negotiation). */
    var quicOk: Boolean? = null,
    var quicVersionNegotiation: Boolean = false,
    var quicTimeMs: Long = 0L,
    /** Реальная Range-загрузка видео с googlevideo: null — не проверялось. */
    var videoOk: Boolean? = null,
    var videoKbps: Long = 0L,
    var videoBytes: Long = 0L,
    /** Запасной замер крупного потока (Google sample MP4), когда видео-URL недоступен. */
    var streamOk: Boolean? = null,
    var streamKbps: Long = 0L,
    var isCompleted: Boolean = false,
    val siteResults: MutableList<SiteResult> = mutableListOf(),
    var isExpanded: Boolean = false
) {
    val successPercentage: Int
        get() = if (totalRequests > 0) (successCount * 100) / totalRequests else 0

    /** Weighted average response time (ms) over successful requests. 0 = no data. */
    val avgTimeMs: Long
        get() {
            var sum = 0L
            var count = 0
            for (result in siteResults) {
                if (result.successCount > 0 && result.avgTimeMs > 0) {
                    sum += result.avgTimeMs * result.successCount
                    count += result.successCount
                }
            }
            return if (count > 0) sum / count else 0L
        }

    /** Среднее время до первого байта ответа (TTFB), мс. 0 = нет данных. */
    val avgTtfbMs: Long
        get() {
            var sum = 0L
            var count = 0
            for (result in siteResults) {
                if (result.successCount > 0 && result.ttfbMs > 0) {
                    sum += result.ttfbMs * result.successCount
                    count += result.successCount
                }
            }
            return if (count > 0) sum / count else 0L
        }
}

data class SiteResult(
    val site: String,
    val successCount: Int,
    val totalCount: Int,
    val avgTimeMs: Long = 0,
    /** Сайт недоступен напрямую (IP-блок): исключён из подсчёта стратегий. */
    val directBlocked: Boolean = false,
    /** Среднее время до первого байта ответа (TTFB), мс. 0 = нет данных. */
    val ttfbMs: Long = 0
)
