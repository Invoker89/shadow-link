package io.github.romanvht.byedpi.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.ewenloy.tgws.EwenloyTgWsServiceExtension
import io.github.romanvht.byedpi.receiver.ServiceActionReceiver
import io.github.romanvht.byedpi.utility.*

@SuppressLint("VpnServicePolicy")
class ByeDpiVpnService : VpnService() {
    companion object {
        private const val PAUSE_NOTIFICATION_ID = 3
        private const val NOTIFICATION_CHANNEL_ID = "ByeDPIVpn"
        private const val TAG = "ByeDpiVpnService"
    }

    private val tgWsExt = EwenloyTgWsServiceExtension()

    private val session by lazy { NativeSession(this, ::createTunnel) }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runCatching {
                sendBroadcast(
                    Intent(this@ByeDpiVpnService, ServiceActionReceiver::class.java)
                        .setAction(ServiceActionReceiver.ACTION_NETWORK_CHANGED)
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, NOTIFICATION_CHANNEL_ID, R.string.vpn_channel_name)
        tgWsExt.initialize(this, getPreferences())
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(networkCallback)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        }
        session.destroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        val systemBinder = super.onBind(intent)
        return when (intent.action) {
            SERVICE_INTERFACE -> systemBinder
            EngineProtocol.CONTROL_ACTION -> session.binder
            else -> null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            START_ACTION -> {
                startForeground()
                session.onStarted()
            }
            null, SERVICE_INTERFACE, RESUME_ACTION -> {
                startForeground()
                session.onStarted()
                sendControl(START_ACTION)
            }
            STOP_ACTION -> {
                sendControl(STOP_ACTION)
                session.stop()
            }
            PAUSE_ACTION -> {
                sendControl(PAUSE_ACTION)
                session.stop()
            }
            else -> session.stop()
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        sendControl(STOP_ACTION)
        session.stop()
    }

    private fun startForeground() {
        val notifications = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notifications.cancel(PAUSE_NOTIFICATION_ID)
        val notification = RuntimeNotification.build(this, Mode.VPN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(RuntimeNotification.ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(RuntimeNotification.ID, notification)
        }
    }

    private fun createTunnel(configuration: Configuration): ParcelFileDescriptor {
        Log.d(TAG, "DNS: ${configuration.dns}")
        val builder = Builder()
        builder.setSession("ByeDPI")
        builder.setConfigureIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        )

        builder.addAddress("10.10.10.10", 32)
            .addRoute("0.0.0.0", 0)

        if (configuration.ipv6) {
            builder.addAddress("fd00::1", 128)
                .addRoute("::", 0)
        }

        val effectiveDns = if (configuration.dohEnabled) "10.10.10.2" else configuration.dns
        if (effectiveDns.isNotBlank()) {
            builder.addDnsServer(effectiveDns)
            when (effectiveDns.trim()) {
                "8.8.8.8" -> builder.addDnsServer("8.8.4.4")
                "94.140.14.14" -> builder.addDnsServer("94.140.15.15")
                "1.1.1.1" -> builder.addDnsServer("1.0.0.1")
                "9.9.9.9" -> builder.addDnsServer("149.112.112.112")
                "185.228.168.9" -> builder.addDnsServer("185.228.169.9")
                "76.76.2.0" -> builder.addDnsServer("76.76.10.0")
                "45.90.28.0" -> builder.addDnsServer("45.90.30.0")
                "8.26.56.26" -> builder.addDnsServer("8.20.247.20")
                "64.6.64.6" -> builder.addDnsServer("64.6.65.6")
                "77.88.8.8" -> builder.addDnsServer("77.88.8.1")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        when (configuration.appListType) {
            "blacklist" -> {
                for (packageName in configuration.apps) {
                    try {
                        builder.addDisallowedApplication(packageName)
                    } catch (e: Exception) {
                        Log.e(TAG, "Не удалось добавить приложение $packageName в черный список", e)
                    }
                }

                builder.addDisallowedApplication(applicationContext.packageName)
            }

            "whitelist" -> {
                for (packageName in configuration.apps) {
                    try {
                        builder.addAllowedApplication(packageName)
                    } catch (e: Exception) {
                        Log.e(TAG, "Не удалось добавить приложение $packageName в белый список", e)
                    }
                }
                // Себя исключаем всегда. Иначе при пустом белом списке в туннель уходят
                // и сокеты самого ByeDPI (движок 1080 и TG WS 1082), получается петля
                // 1080 <-> 1082: туннель поднимается, живёт пару секунд и рвётся.
                try {
                    builder.addDisallowedApplication(applicationContext.packageName)
                } catch (e: Exception) {
                    Log.e(TAG, "Не удалось исключить себя из белого списка", e)
                }
            }

            "disable" -> {
                builder.addDisallowedApplication(applicationContext.packageName)
            }
        }

        return builder.establish() ?: throw IllegalStateException("VPN connection failed")
    }

    private fun sendControl(action: String) {
        sendBroadcast(Intent(this, ServiceActionReceiver::class.java)
            .setAction(action)
            .putExtra("pid", Process.myPid())
            .putExtra(ServiceActionReceiver.EXTRA_MODE, Mode.VPN.name))
    }
}
