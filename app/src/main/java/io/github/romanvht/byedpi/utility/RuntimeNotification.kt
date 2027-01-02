package io.github.romanvht.byedpi.utility

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.START_ACTION
import io.github.romanvht.byedpi.data.STOP_ACTION
import io.github.romanvht.byedpi.data.TG_WS_START_ACTION
import io.github.romanvht.byedpi.data.TG_WS_STOP_ACTION
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.ewenloy.tgws.TgWsProxyService
import io.github.romanvht.byedpi.receiver.ServiceActionReceiver
import io.github.romanvht.byedpi.services.appStatus

/**
 * Одно уведомление на всё приложение: ByeDPI и TG WS в одной карточке.
 *
 * Кнопки — переключатели: у работающего сервиса «Остановить», у выключенного
 * «Запустить». Обе идут через ServiceActionReceiver, поэтому работают из любого
 * процесса и не зависят от pid сервиса.
 *
 * Режим ByeDPI передаётся явно: сервис работает в отдельном процессе (:native),
 * и общий appStatus там ещё не обновлён в момент старта.
 */
object RuntimeNotification {
    const val ID = 1

    private const val CHANNEL_SERVICE = "ByeDPI_Service_v1"

    private const val REQ_BBD = 10
    private const val REQ_TG = 11
    private const val SPEED_UPDATE_MS = 1000L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var tickerContext: Context? = null
    private var tickerRunning = false
    @Volatile
    private var speedLine: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            val context = tickerContext ?: run { tickerRunning = false; return }
            val mode = runningMode()
            val tgRunning = TgWsProxyService.isRunning.value
            if (mode == null && !tgRunning) {
                stopTicker()
                return
            }
            val (rx, tx) = SpeedMeter.sample()
            speedLine = context.getString(
                R.string.notification_speed,
                SpeedMeter.format(rx),
                SpeedMeter.format(tx),
            )
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.notify(ID, build(context, mode))
            mainHandler.postDelayed(this, SPEED_UPDATE_MS)
        }
    }

    private fun startTicker(context: Context) {
        if (tickerRunning) return
        tickerRunning = true
        tickerContext = context.applicationContext
        SpeedMeter.reset()
        SpeedMeter.sample()
        mainHandler.postDelayed(ticker, SPEED_UPDATE_MS)
    }

    private fun stopTicker() {
        tickerRunning = false
        mainHandler.removeCallbacks(ticker)
        speedLine = null
        SpeedMeter.reset()
    }

    fun build(context: Context, mode: Mode?, tgMessage: String? = null): Notification {
        val tgRunning = TgWsProxyService.isRunning.value
        startTicker(context)

        val lines = buildList {
            if (mode != null) add(
                context.getString(
                    if (mode == Mode.VPN) R.string.vpn_notification_content
                    else R.string.proxy_notification_content
                )
            )
            val effectiveTgMessage = tgMessage ?: TgWsProxyService.lastTraffic.value
            when {
                tgRunning -> {
                    add(context.getString(R.string.tg_ws_status_idle))
                    effectiveTgMessage?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
                tgMessage != null -> add(tgMessage)
            }
            speedLine?.let { add(it) }
        }

        // Одна карточка — один канал. Иначе обновление статуса (например, снятие
        // «Остановка прокси») молча отбрасывается: Android не даёт менять канал
        // у уже показанного уведомления, а канал раньше зависел от активного режима.
        ensureChannel(context)

        val builder = NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            // Заголовок не задаём: системная шапка уже показывает название
            // приложения «Shadow Link», второй раз его выводить не нужно.
            .setContentText(lines.firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )

        builder.addAction(
            0,
            context.getString(
                if (mode != null) R.string.notification_stop_bbd else R.string.notification_start_bbd
            ),
            action(
                context,
                REQ_BBD,
                if (mode != null) STOP_ACTION else START_ACTION,
                context.getPreferences().mode().name,
            )
        )

        if (tgRunning) {
            builder.addAction(
                0,
                context.getString(R.string.notification_stop_tg),
                action(context, REQ_TG, TG_WS_STOP_ACTION, null)
            )
        } else if (context.getPreferences()
                .getBoolean(EwenloyTgWsServiceExtension.EWENLOY_TG_WS_MODE_KEY, false)
        ) {
            builder.addAction(
                0,
                context.getString(R.string.notification_start_tg),
                action(context, REQ_TG, TG_WS_START_ACTION, null)
            )
        }

        return builder.build()
    }

    /** Текущий режим ByeDPI по общему состоянию приложения. */
    fun runningMode(): Mode? = if (appStatus.first == AppStatus.Running) appStatus.second else null

    /** Обновляет общее уведомление или убирает его, если ничего не запущено. */
    fun sync(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val mode = runningMode()
        val running = mode != null || TgWsProxyService.isRunning.value
        if (running) {
            manager.notify(ID, build(context, mode))
        } else {
            stopTicker()
            manager.cancel(ID)
        }
    }

    /** Канал для карточки ID 1. Создаётся идемпотентно: уведомление без канала не покажется. */
    private fun ensureChannel(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_SERVICE) != null) return
        val channel = android.app.NotificationChannel(
            CHANNEL_SERVICE,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = context.getString(R.string.notification_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun action(context: Context, requestCode: Int, action: String, mode: String?): PendingIntent {
        val intent = Intent(context, ServiceActionReceiver::class.java).setAction(action)
        if (mode != null) intent.putExtra(ServiceActionReceiver.EXTRA_MODE, mode)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
