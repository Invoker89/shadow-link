package com.shadow.linknet

import android.content.Intent
import android.os.Bundle
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Отдельное меню под внешний вид уведомления службы: что в нём показывать и
 * сворачивать ли его в узкую строку.
 *
 * Отдельное намеренно: в общем списке настроек эти переключатели встали бы
 * между «маскировкой SNI» и «локальным прокси», то есть между вещами, от
 * которых зависит работа туннеля. Внешний вид шторки к ним не относится.
 */
class NotificationSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Тему ставим до super.onCreate: позже окно уже создано со старым фоном,
        // и выбор доехал бы только до следующего открытия экрана.
        LinkNetTheme.apply(this)
        super.onCreate(savedInstanceState)
        LogManager.setAppContext(this)
        setContentView(R.layout.activity_notification_settings)
        LinkNetFontHelper.apply(findViewById(android.R.id.content))
        findViewById<TextView>(R.id.tv_notification_details_hint).collapseToInfoIcon()
        findViewById<TextView>(R.id.tv_notification_collapse_hint).collapseToInfoIcon()

        val clientData = ClientData(this)
        val switch = findViewById<Switch>(R.id.sw_notification_details)
        val collapseSwitch = findViewById<Switch>(R.id.sw_notification_collapsed)
        val preview = findViewById<TextView>(R.id.tv_notification_preview)

        fun renderPreview(details: Boolean, collapsed: Boolean) {
            val speeds = "↓ 1,4 МБ/с  ↑ 0,2 МБ/с"
            val line = if (details) {
                "🇩🇪 Германия · 185.123.45.67  $speeds\nWARP"
            } else {
                "🇩🇪 Германия · 185.123.45.67  $speeds"
            }
            preview.text = if (collapsed) {
                "В шторке: $line. Кнопки «Отключить» и «Переподключить» — после разворота карточки."
            } else {
                "В шторке: $line\n+ кнопки «Отключить» и «Переподключить» под адресом."
            }
        }

        switch.isChecked = clientData.isNotificationDetailsEnabled()
        collapseSwitch.isChecked = clientData.isNotificationCollapsed()
        renderPreview(switch.isChecked, collapseSwitch.isChecked)
        switch.setOnCheckedChangeListener { _, checked ->
            clientData.setNotificationDetailsEnabled(checked)
            renderPreview(checked, collapseSwitch.isChecked)
            // Служба перерисовывает уведомление своим тиком, но тик заводится
            // только при смене состояния туннеля. Без этого толчка выключенная
            // строка висела бы до следующего переподключения.
            if (clientData.getServiceState() != LinkNetVpnService.STATE_STOPPED) {
                runCatching {
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, LinkNetVpnService::class.java).apply {
                            action = LinkNetVpnService.ACTION_REFRESH_NOTIFICATION
                            // Значение обязано ехать полем: настройки кэшируются на
                            // процесс, и `:vpn` читал бы своё прежнее (I19). Без
                            // этого переключатель гас на экране, а в шторке
                            // подробности оставались до переподключения.
                            putExtra(LinkNetVpnService.EXTRA_NOTIFICATION_DETAILS_ENABLED, checked)
                        },
                    )
                }
            }
        }

        collapseSwitch.setOnCheckedChangeListener { _, checked ->
            clientData.setNotificationCollapsed(checked)
            renderPreview(switch.isChecked, checked)
            // Тот же толчок, что и у подробностей: `startForeground` в службе
            // перерисовывает шторку на любом намерении, но значение обязано ехать
            // полем — настройки кэшируются на процесс (I2, I19).
            if (clientData.getServiceState() != LinkNetVpnService.STATE_STOPPED) {
                runCatching {
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, LinkNetVpnService::class.java).apply {
                            action = LinkNetVpnService.ACTION_REFRESH_NOTIFICATION
                            putExtra(LinkNetVpnService.EXTRA_NOTIFICATION_COLLAPSED, checked)
                        },
                    )
                }
            }
        }
    }
}
