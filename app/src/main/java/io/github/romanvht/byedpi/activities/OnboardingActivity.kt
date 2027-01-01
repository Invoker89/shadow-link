package io.github.romanvht.byedpi.activities

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.MenuItem
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import com.google.android.material.button.MaterialButton
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.PermissionUtils
import io.github.romanvht.byedpi.utility.ShadowLinkMode
import io.github.romanvht.byedpi.utility.getPreferences
import java.io.File

/**
 * Мастер первого запуска: выбор режима и базовые разрешения.
 *
 * Показывается один раз для новой установки; для уже настроенного приложения
 * (есть рабочие файлы/настройки) автоматически помечается завершённым, чтобы
 * обновление не встречало пользователя мастером. Повторно открыть можно из
 * настроек («Повторить мастер настройки»).
 */
class OnboardingActivity : BaseActivity() {
    private lateinit var modeGroup: RadioGroup
    private lateinit var modeSummary: TextView
    private lateinit var vpnStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var notificationsStatus: TextView
    private lateinit var vpnButton: MaterialButton
    private lateinit var batteryButton: MaterialButton
    private lateinit var notificationsButton: MaterialButton

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshStatuses()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, R.string.onboarding_notifications_denied, Toast.LENGTH_SHORT).show()
        }
        refreshStatuses()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)
        setupToolbar()
        supportActionBar?.title = getString(R.string.onboarding_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        modeGroup = findViewById(R.id.rg_onboarding_mode)
        modeSummary = findViewById(R.id.tv_onboarding_mode_summary)
        vpnStatus = findViewById(R.id.tv_onboarding_vpn_status)
        batteryStatus = findViewById(R.id.tv_onboarding_battery_status)
        notificationsStatus = findViewById(R.id.tv_onboarding_notifications_status)
        vpnButton = findViewById(R.id.btn_onboarding_vpn)
        batteryButton = findViewById(R.id.btn_onboarding_battery)
        notificationsButton = findViewById(R.id.btn_onboarding_notifications)

        val existing = getPreferences().getString("shadow_link_mode", null)
        if (existing == ShadowLinkMode.MODE_TUNNEL) {
            modeGroup.check(R.id.rb_onboarding_tunnel)
        } else if (existing == ShadowLinkMode.MODE_DPI) {
            modeGroup.check(R.id.rb_onboarding_dpi)
        }
        modeGroup.setOnCheckedChangeListener { _, _ -> renderModeSummary() }
        renderModeSummary()

        vpnButton.setOnClickListener {
            val prepare = runCatching { VpnService.prepare(this) }.getOrNull()
            if (prepare == null) {
                Toast.makeText(this, R.string.onboarding_vpn_already, Toast.LENGTH_SHORT).show()
            } else {
                runCatching { vpnPermissionLauncher.launch(prepare) }.onFailure {
                    Toast.makeText(this, R.string.onboarding_vpn_failed, Toast.LENGTH_SHORT).show()
                }
            }
            refreshStatuses()
        }
        batteryButton.setOnClickListener {
            PermissionUtils.requestBatteryOptimization(this)
        }
        notificationsButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !PermissionUtils.hasNotificationPermission(this)
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Toast.makeText(this, R.string.onboarding_notifications_already, Toast.LENGTH_SHORT).show()
            }
            refreshStatuses()
        }
        findViewById<MaterialButton>(R.id.btn_onboarding_finish).setOnClickListener {
            finishOnboarding()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun tunnelSelected(): Boolean =
        modeGroup.checkedRadioButtonId == R.id.rb_onboarding_tunnel

    private fun renderModeSummary() {
        modeSummary.setText(
            if (tunnelSelected()) R.string.onboarding_mode_tunnel_summary
            else R.string.onboarding_mode_dpi_summary
        )
    }

    private fun refreshStatuses() {
        val vpnGranted = runCatching { PermissionUtils.hasVpnPermission(this) }.getOrDefault(false)
        val batteryExempt = PermissionUtils.isBatteryOptimizationDisabled(this)
        val notificationsGranted = PermissionUtils.hasNotificationPermission(this)

        vpnStatus.text = getString(
            R.string.onboarding_status_line,
            getString(R.string.onboarding_vpn_permission),
            getString(if (vpnGranted) R.string.onboarding_status_granted else R.string.onboarding_status_missing),
        )
        vpnButton.isEnabled = !vpnGranted
        vpnButton.text = getString(
            if (vpnGranted) R.string.onboarding_vpn_granted else R.string.onboarding_vpn_grant
        )

        batteryStatus.text = getString(
            R.string.onboarding_status_line,
            getString(R.string.onboarding_battery_permission),
            getString(if (batteryExempt) R.string.onboarding_status_granted else R.string.onboarding_status_battery_needed),
        )
        batteryButton.isEnabled = !batteryExempt
        batteryButton.text = getString(
            if (batteryExempt) R.string.onboarding_battery_granted else R.string.onboarding_battery_grant
        )

        notificationsStatus.text = getString(
            R.string.onboarding_status_line,
            getString(R.string.onboarding_notifications_permission),
            getString(
                if (notificationsGranted) R.string.onboarding_status_granted
                else R.string.onboarding_status_notifications_needed
            ),
        )
        notificationsButton.isEnabled = !notificationsGranted
        notificationsButton.text = getString(
            if (notificationsGranted) R.string.onboarding_notifications_granted
            else R.string.onboarding_notifications_grant
        )
    }

    private fun finishOnboarding() {
        if (tunnelSelected()) {
            ShadowLinkMode.prepareTunnelMode(this)
        } else {
            ShadowLinkMode.set(this, ShadowLinkMode.MODE_DPI)
        }
        getPreferences().edit(commit = true) {
            putBoolean(PREF_DONE, true)
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(intent)
        finish()
    }

    companion object {
        const val PREF_DONE = "onboarding_completed"

        private fun hasExistingInstall(context: Context): Boolean {
            val prefs = context.getPreferences()
            if (prefs.contains("byedpi_proxy_port") ||
                prefs.contains("byedpi_mode") ||
                prefs.contains("shadow_link_mode") ||
                prefs.contains("byedpi_cmd_args") ||
                prefs.contains("byedpi_enable_cmd_settings") ||
                prefs.contains("tg_ws_mode_enabled") ||
                prefs.contains("app_auto_update_enabled") ||
                prefs.contains("is_test_running")
            ) {
                return true
            }
            return runCatching {
                File(context.filesDir, "dpi-traffic.log").exists() ||
                    File(context.filesDir, "proxy_test_results.json").exists() ||
                    File(context.filesDir, "service_state.json").exists()
            }.getOrDefault(false)
        }

        /** Возвращает true, если мастер был запущен. */
        fun maybeLaunch(context: Context): Boolean {
            val prefs = context.getPreferences()
            if (prefs.getBoolean(PREF_DONE, false)) return false
            if (hasExistingInstall(context) || appStatus.first == AppStatus.Running) {
                prefs.edit(commit = true) { putBoolean(PREF_DONE, true) }
                return false
            }
            val intent = Intent(context, OnboardingActivity::class.java).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { return false }
            return true
        }
    }
}
