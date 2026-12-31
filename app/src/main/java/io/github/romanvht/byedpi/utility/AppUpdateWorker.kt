package io.github.romanvht.byedpi.utility

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Периодическая фоновая проверка обновлений Shadow Link (WorkManager, раз в 12 часов
 * при наличии сети). Ничего не делает, если автообновление выключено в настройках.
 */
class AppUpdateWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
    override fun doWork(): Result {
        runCatching { AppUpdateManager.runBackgroundCheck(applicationContext) }
        return Result.success()
    }
}
