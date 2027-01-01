package com.shadow.linknet

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import java.io.File

/**
 * Отчёт о последнем необработанном сбое при следующем запуске приложения.
 *
 * Файл `nova_last_crash.txt` пишут обработчики падений: [DiagnosticsCrashCatcher]
 * (основной процесс, если включён) и [LogManager] (любой процесс, включая `:vpn`).
 * При первом же показе файл забирается и удаляется — предложение отправить отчёт
 * не всплывает при каждом запуске.
 *
 * Диалог намеренно системный и без стилевой обвязки Link NET: он вызывается и из
 * DPI-приложения, где тема Link NET не подключена.
 */
object CrashReportPrompt {

    fun maybeShow(activity: Activity): Boolean {
        val appContext = activity.applicationContext
        val file = File(appContext.filesDir, DiagnosticsCrashCatcher.CRASH_FILE)
        val content = runCatching {
            if (file.isFile) file.readText(Charsets.UTF_8).trim() else ""
        }.getOrDefault("")
        if (content.isEmpty()) {
            runCatching { if (file.exists()) file.delete() }
            return false
        }
        // Забираем файл сразу: отчёт уже в памяти, повторно не показываем.
        runCatching { file.delete() }

        val version = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "?" }
        val header = "Shadow Link $version · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
            "${Build.MANUFACTURER} ${Build.MODEL}"
        val report = "$header\n\n$content"
        val preview = if (content.length > 1600) content.take(1600) + "\n…" else content

        return runCatching {
            android.app.AlertDialog.Builder(activity)
                .setTitle(LinkNetLanguage.tr(activity, "Предыдущий запуск завершился с ошибкой"))
                .setMessage(preview)
                .setPositiveButton(LinkNetLanguage.tr(activity, "Отправить")) { _, _ ->
                    share(activity, report)
                }
                .setNeutralButton(LinkNetLanguage.tr(activity, "Копировать")) { _, _ ->
                    copy(activity, report)
                }
                .setNegativeButton(LinkNetLanguage.tr(activity, "Закрыть"), null)
                .show()
            true
        }.getOrDefault(false)
    }

    private fun copy(activity: Activity, report: String) {
        runCatching {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Shadow Link crash", report))
            Toast.makeText(
                activity,
                LinkNetLanguage.tr(activity, "Отчёт скопирован"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun share(activity: Activity, report: String) {
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, LinkNetLanguage.tr(activity, "Отправить отчёт"))
                putExtra(Intent.EXTRA_TEXT, report)
            }
            activity.startActivity(Intent.createChooser(send, LinkNetLanguage.tr(activity, "Отправить отчёт")))
        }.onFailure { copy(activity, report) }
    }
}
