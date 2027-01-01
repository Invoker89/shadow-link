package com.shadow.linknet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Экран «Диагностика Link NET»: отчёт [DiagnosticSnapshot.buildReport] на экране
 * с кнопками «Обновить», «Копировать» и «Поделиться».
 *
 * Раньше отчёт можно было получить только через «Экспорт логов» в настройках,
 * а сам раздел было легко не заметить среди карточек. Отдельная строка в разделе
 * «ДИАГНОСТИКА» ведёт сюда.
 */
class DiagnosticsReportActivity : AppCompatActivity() {

    private lateinit var tvReport: TextView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loadJob: Job? = null
    private var loading = false
    private var reportText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        // Тему ставим до super.onCreate: позже окно уже создано со старым фоном.
        LinkNetTheme.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics_report)
        LinkNetFontHelper.apply(findViewById(android.R.id.content))
        LogManager.setAppContext(this)

        tvReport = findViewById(R.id.tv_diagnostics_report)
        findViewById<TextView>(R.id.btn_diag_refresh).setOnClickListener { loadReport() }
        findViewById<TextView>(R.id.btn_diag_copy).setOnClickListener { copyReport() }
        findViewById<TextView>(R.id.btn_diag_share).setOnClickListener { shareReport() }
        loadReport()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun loadReport() {
        if (loading) return
        loading = true
        val appContext = applicationContext
        val collecting = LinkNetLanguage.tr(this, "Собираем отчёт…")
        tvReport.text = collecting
        loadJob = scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    DiagnosticSnapshot.buildReport(appContext, maxLogChars = REPORT_LOG_LIMIT)
                }.getOrElse { error ->
                    LinkNetLanguage.tr(appContext, "Не удалось собрать отчёт: {0}")
                        .replace("{0}", "${error.javaClass.simpleName}: ${error.message}")
                }
            }
            if (isFinishing || isDestroyed) return@launch
            loading = false
            reportText = text
            tvReport.text = text
            findViewById<android.widget.ScrollView>(R.id.sv_diagnostics_report)?.scrollTo(0, 0)
        }
    }

    private fun copyReport() {
        if (reportText.isBlank()) return
        runCatching {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("Shadow Link diagnostics", reportText))
            Toast.makeText(this, LinkNetLanguage.tr(this, "Отчёт скопирован"), Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, LinkNetLanguage.tr(this, "Не удалось скопировать отчёт"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareReport() {
        val text = reportText
        if (text.isBlank()) return
        runCatching {
            val logsDir = File(cacheDir, "logs").apply { mkdirs() }
            logsDir.listFiles()?.forEach { it.delete() }
            val stamp = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT+3")
            }.format(Date())
            val file = File(logsDir, "NA_$stamp.log").apply { writeText(text, Charsets.UTF_8) }
            val uri = FileProvider.getUriForFile(this, packageName + ".fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Link NET diagnostic log")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, LinkNetLanguage.tr(this, "Поделиться")))
        }.onFailure {
            Toast.makeText(this, LinkNetLanguage.tr(this, "Не удалось поделиться отчётом"), Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        /** Предел журнала в отчёте на экране: отчёт остаётся лёгким для буфера обмена. */
        const val REPORT_LOG_LIMIT = 120_000
    }
}
