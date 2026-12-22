package io.github.romanvht.byedpi.utility

import android.net.TrafficStats
import android.os.SystemClock
import java.util.Locale

/**
 * Простой измеритель текущей скорости сети по счётчикам устройства.
 * sample() возвращает пару (входящая, исходящая) в байтах/сек.
 */
object SpeedMeter {
    private var lastRx = -1L
    private var lastTx = -1L
    private var lastAt = 0L

    @Synchronized
    fun sample(): Pair<Long, Long> {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        val now = SystemClock.elapsedRealtime()
        if (rx < 0 || tx < 0) return 0L to 0L
        val prevRx = lastRx
        val prevTx = lastTx
        val prevAt = lastAt
        lastRx = rx
        lastTx = tx
        lastAt = now
        if (prevRx < 0 || prevTx < 0 || prevAt == 0L) return 0L to 0L
        val dt = now - prevAt
        if (dt <= 0) return 0L to 0L
        val rxSpeed = ((rx - prevRx).coerceAtLeast(0L)) * 1000L / dt
        val txSpeed = ((tx - prevTx).coerceAtLeast(0L)) * 1000L / dt
        return rxSpeed to txSpeed
    }

    @Synchronized
    fun reset() {
        lastRx = -1L
        lastTx = -1L
        lastAt = 0L
    }

    fun format(bytesPerSec: Long): String = when {
        bytesPerSec < 1024L -> "$bytesPerSec B/s"
        bytesPerSec < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", bytesPerSec / 1024.0)
        bytesPerSec < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB/s", bytesPerSec / (1024.0 * 1024.0 * 1024.0))
    }
}
