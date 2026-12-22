package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.DpiTrafficLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Живой журнал трафика DPI-движка: OPEN/FIRST/FLOW/STALL/RETRY/CLOSE по соединениям,
 * а также события UDP/QUIC. Пишется нативным ядром в filesDir/dpi-traffic.log.
 */
class DpiLogsActivity : BaseActivity() {

    private lateinit var logsTextView: TextView
    private lateinit var logsScroll: ScrollView
    private var lastLength = -2L
    private var lastModified = -2L

    private companion object {
        private const val MAX_INLINE_CHARS = 80_000
    }

    private val updateRunnable = object : Runnable {
        override fun run() {
            renderLogs()
            logsTextView.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tg_ws_logs)

        logsTextView = findViewById(R.id.logsTextView)
        logsScroll = findViewById(R.id.logsScroll)

        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            DpiTrafficLog.clear(this)
            lastLength = -2L
            lastModified = -2L
            renderLogs(force = true)
        }

        findViewById<Button>(R.id.btnShareLogs).setOnClickListener {
            shareLogs()
        }

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
    }

    override fun onResume() {
        super.onResume()
        logsTextView.removeCallbacks(updateRunnable)
        logsTextView.post(updateRunnable)
    }

    override fun onPause() {
        super.onPause()
        logsTextView.removeCallbacks(updateRunnable)
    }

    private fun renderLogs(force: Boolean = false) {
        val file = DpiTrafficLog.file(this)
        val length = if (file.exists()) file.length() else -1L
        val modified = if (file.exists()) file.lastModified() else -1L
        if (!force && length == lastLength && modified == lastModified) {
            return
        }
        lastLength = length
        lastModified = modified
        val text = DpiTrafficLog.readTail(this)
        logsTextView.text = if (text.isBlank()) {
            getString(R.string.dpi_logs_empty)
        } else {
            text
        }
        logsScroll.post { logsScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun shareLogs() {
        try {
            val text = DpiTrafficLog.readAll(this)
            if (text.isBlank()) {
                Toast.makeText(this, R.string.dpi_logs_empty, Toast.LENGTH_SHORT).show()
                return
            }
            val dir = File(cacheDir, "logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "dpi_${stamp}.log")
            file.writeText(text)

            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.dpi_logs_title))
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, text.take(MAX_INLINE_CHARS))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.tg_ws_logs_share)))
            Toast.makeText(
                this,
                getString(R.string.tg_ws_logs_shared, file.absolutePath),
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Log.e("DpiLogs", "share failed", e)
            Toast.makeText(this, R.string.tg_ws_logs_share_failed, Toast.LENGTH_LONG).show()
        }
    }
}
