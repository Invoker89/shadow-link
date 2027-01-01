package io.github.romanvht.byedpi

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.core.content.edit
import io.github.romanvht.byedpi.receiver.ServiceActionReceiver
import io.github.romanvht.byedpi.utility.AppUpdateManager
import java.io.File

/**
 * Application для Shadow Link: сохраняет стек последнего необработанного
 * исключения, чтобы показать его в следующем запуске (файл [CRASH_FILE]),
 * и слушает смену активной сети во всех процессах приложения.
 *
 * Слушатель сети живёт здесь, а не только в [io.github.romanvht.byedpi.services.ByeDpiVpnService]:
 * при активном туннеле Link NET DPI-сервис остановлен, и без общего callback
 * профиль сети не переключался бы до возврата на экран Shadow Link.
 */
class ShadowLinkApp : Application() {
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runCatching {
                sendBroadcast(
                    Intent(this@ShadowLinkApp, ServiceActionReceiver::class.java)
                        .setAction(ServiceActionReceiver.ACTION_NETWORK_CHANGED)
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Аварийное восстановление: старый переключатель PROXY protocol v1 в TG WS
        // сохранялся в prefs и при каждом старте снова ронял нативное ядро.
        // Сбрасываем его до запуска любых сервисов/активити.
        runCatching {
            val prefs = getSharedPreferences("${packageName}_preferences", MODE_PRIVATE)
            if (prefs.getBoolean("tg_ws_proxy_protocol", false)) {
                prefs.edit(commit = true) { putBoolean("tg_ws_proxy_protocol", false) }
            }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                File(filesDir, CRASH_FILE).writeText(Log.getStackTraceString(throwable))
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(networkCallback)
        }
        runCatching { AppUpdateManager.schedulePeriodic(this) }
        // Автопилот стратегий и авто-«Подбор» на смену сети. Объект лёгкий:
        // реальные проверки начинаются только когда DPI запущен.
        runCatching {
            io.github.romanvht.byedpi.services.StrategyAutopilot.attach(this)
        }
    }

    companion object {
        const val CRASH_FILE = "shadow_link_last_crash.txt"
    }
}
