package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat
import com.google.gson.Gson
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppSettings
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object SettingsUtils {
    private const val TAG = "SettingsUtils"
    private val separatePreferenceKeys = setOf("byedpi_command_history", "selected_apps")

    private const val BACKUP_FORMAT_KEY = "shadow_link_backup"
    /** 2 — конверт с SHA-256 (открытый и зашифрованный), 1 — старый конверт/открытый JSON. */
    private const val BACKUP_FORMAT_VERSION = 2
    private const val BACKUP_MIN_VERSION = 1
    private const val BACKUP_ITERATIONS = 120_000
    private const val LINKNET_PING_PREFS = "imported_profile_pings"

    enum class Section {
        SETTINGS,
        HISTORY,
        APPS,
        DOMAIN_LISTS
    }

    private val supportedLanguages = setOf("system", "ru", "en")

    fun isSupportedLanguage(lang: String): Boolean = lang in supportedLanguages

    fun getCurrentLanguage(context: Context): String {
        val lang = context.getPreferences().getStringNotNull("language", "system")
        if (lang != "system") return if (isSupportedLanguage(lang)) lang else "system"

        val locales = AppCompatDelegate.getApplicationLocales()
        return locales[0]?.language ?: java.util.Locale.getDefault().language
    }

    fun setLang(lang: String) {
        val appLocale = localeByName(lang) ?: LocaleListCompat.getEmptyLocaleList()

        if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != appLocale.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(appLocale)
        }
    }

    private fun localeByName(lang: String): LocaleListCompat? = when (lang) {
        "system" -> LocaleListCompat.getEmptyLocaleList()
        "ru" -> LocaleListCompat.forLanguageTags("ru")
        "en" -> LocaleListCompat.forLanguageTags("en")
        else -> {
            Log.w(TAG, "Invalid value for language: $lang")
            null
        }
    }

    fun setTheme(name: String) {
        // Стиль «Теневой ретранслятор» — тёмная HUD-тема для всего приложения
        // независимо от системной темы. Выбор app_theme сохранён для совместимости.
        if (AppCompatDelegate.getDefaultNightMode() != AppCompatDelegate.MODE_NIGHT_YES) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        }
    }

    private fun themeByName(name: String): Int? = when (name) {
        "system" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        "light" -> AppCompatDelegate.MODE_NIGHT_NO
        "dark" -> AppCompatDelegate.MODE_NIGHT_YES
        else -> {
            Log.w(TAG, "Invalid value for app_theme: $name")
            null
        }
    }

    /** Возвращает SHA-256 сохранённого JSON (для показа пользователю) или null при ошибке. */
    fun exportSettings(context: Context, uri: Uri, sections: Set<Section>, password: String? = null): String? {
        return try {
            val json = settingsJson(context, sections)
            val bytes = encodeBackup(json, password)
            context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                outputStream.write(bytes)
            }
            sha256Hex(json.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            exportFailed(context, e)
            null
        }
    }

    /** Возвращает SHA-256 сохранённого JSON (для показа пользователю) или null при ошибке. */
    fun exportSettings(context: Context, file: File, sections: Set<Section>, password: String? = null): String? {
        return try {
            val json = settingsJson(context, sections)
            file.writeBytes(encodeBackup(json, password))
            sha256Hex(json.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            exportFailed(context, e)
            null
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Резервная копия — конверт с SHA-256 от JSON. Если задан пароль, JSON
     * шифруется AES-256-GCM (ключ из пароля через PBKDF2), а на диске лежит
     * конверт с солью, IV и зашифрованными данными. Пустой пароль — открытый
     * JSON внутри конверта (без пароля, но с проверкой контрольной суммы).
     */
    private fun encodeBackup(json: String, password: String?): ByteArray {
        val plain = json.toByteArray(Charsets.UTF_8)
        val checksum = sha256Hex(plain)
        val envelope = JSONObject()
            .put(BACKUP_FORMAT_KEY, BACKUP_FORMAT_VERSION)
            .put("sha256", checksum)
        if (password.isNullOrEmpty()) {
            return envelope
                .put("encrypted", false)
                .put("data", json)
                .toString()
                .toByteArray(Charsets.UTF_8)
        }
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val key = deriveKey(password, salt, BACKUP_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(plain)
        envelope
            .put("encrypted", true)
            .put("cipher", "AES-256-GCM")
            .put("kdf", "PBKDF2WithHmacSHA1")
            .put("iterations", BACKUP_ITERATIONS)
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        return envelope.toString().toByteArray(Charsets.UTF_8)
    }

    private fun isSupportedEnvelopeVersion(version: Int): Boolean =
        version in BACKUP_MIN_VERSION..BACKUP_FORMAT_VERSION

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        return factory.generateSecret(spec).encoded
    }

    fun isEncryptedBackup(bytes: ByteArray): Boolean = runCatching {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        isSupportedEnvelopeVersion(obj.optInt(BACKUP_FORMAT_KEY, 0)) &&
            obj.optBoolean("encrypted", false)
    }.getOrDefault(false)

    /**
     * Открытая резервная копия: новый конверт (проверяет SHA-256 и сообщает
     * об ошибке) или старый открытый JSON без конверта. Для зашифрованного
     * файла возвращает null — его читает [decryptBackup] после ввода пароля.
     */
    fun decodeBackupJson(context: Context, bytes: ByteArray): String? {
        val text = String(bytes, Charsets.UTF_8)
        val obj = runCatching { JSONObject(text) }.getOrNull()
        val version = obj?.optInt(BACKUP_FORMAT_KEY, 0) ?: 0
        if (obj == null || !isSupportedEnvelopeVersion(version)) return text
        if (obj.optBoolean("encrypted", false)) return null
        val data = obj.optString("data", "")
        if (data.isEmpty()) {
            checksumFailed(context)
            return null
        }
        val expected = obj.optString("sha256", "")
        if (expected.isNotBlank() &&
            !expected.equals(sha256Hex(data.toByteArray(Charsets.UTF_8)), ignoreCase = true)
        ) {
            checksumFailed(context)
            return null
        }
        return data
    }

    private fun checksumFailed(context: Context) {
        Toast.makeText(context, R.string.backup_checksum_failed, Toast.LENGTH_LONG).show()
    }

    /** Расшифровывает конверт; null — неверный пароль или повреждённый файл. */
    fun decryptBackup(bytes: ByteArray, password: String): String? {
        return try {
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            val version = obj.optInt(BACKUP_FORMAT_KEY, 0)
            if (!isSupportedEnvelopeVersion(version) || !obj.optBoolean("encrypted", false)) return null
            val salt = Base64.decode(obj.getString("salt"), Base64.DEFAULT)
            val iv = Base64.decode(obj.getString("iv"), Base64.DEFAULT)
            val data = Base64.decode(obj.getString("data"), Base64.DEFAULT)
            val iterations = obj.optInt("iterations", BACKUP_ITERATIONS).coerceIn(10_000, 2_000_000)
            val key = deriveKey(password, salt, iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val json = String(cipher.doFinal(data), Charsets.UTF_8)
            if (version >= 2) {
                val expected = obj.optString("sha256", "")
                if (expected.isNotBlank() &&
                    !expected.equals(sha256Hex(json.toByteArray(Charsets.UTF_8)), ignoreCase = true)
                ) return null
            }
            json
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt backup: ${e.javaClass.simpleName}")
            null
        }
    }

    fun readBackupBytes(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { inputStream -> inputStream.readBytes() }
        } catch (e: Exception) {
            importFailed(context, e)
            null
        }
    }

    fun readBackupBytes(context: Context, file: File): ByteArray? {
        return try {
            file.readBytes()
        } catch (e: Exception) {
            importFailed(context, e)
            null
        }
    }

    fun parseBackupJson(context: Context, json: String): AppSettings? = parseSettings(context, json)

    fun readSettings(context: Context, uri: Uri): AppSettings? {
        return try {
            val json = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                inputStream.bufferedReader().readText()
            } ?: return null

            parseSettings(context, json)
        } catch (e: Exception) {
            importFailed(context, e)
            null
        }
    }

    fun readSettings(context: Context, file: File): AppSettings? {
        return try {
            parseSettings(context, file.readText())
        } catch (e: Exception) {
            importFailed(context, e)
            null
        }
    }

    private fun settingsJson(context: Context, sections: Set<Section>): String {
        val prefs = context.getPreferences()
        val export = AppSettings(
            app = BuildConfig.APPLICATION_ID,
            version = BuildConfig.VERSION_NAME,
            history = if (Section.HISTORY in sections) {
                HistoryUtils(context).getHistory()
            } else {
                null
            },
            apps = if (Section.APPS in sections) prefs.getSelectedApps() else null,
            domainLists = if (Section.DOMAIN_LISTS in sections) {
                DomainListUtils.getAllLists(context)
            } else {
                null
            },
            settings = if (Section.SETTINGS in sections) {
                prefs.all.filterKeys { it !in separatePreferenceKeys }
            } else {
                null
            },
            linknetPrefs = if (Section.SETTINGS in sections) {
                runCatching {
                    context.getSharedPreferences("nova_warp_config", Context.MODE_PRIVATE).all
                }.getOrNull()
            } else {
                null
            },
            linknetFiles = if (Section.SETTINGS in sections) {
                runCatching {
                    LinkNetDataFiles.BACKUP_FILES.mapNotNull { name ->
                        val file = File(context.filesDir, name)
                        if (file.isFile) name to file.readText() else null
                    }.toMap()
                }.getOrNull()
            } else {
                null
            },
            linknetPingPrefs = if (Section.SETTINGS in sections) {
                runCatching {
                    context.getSharedPreferences(LINKNET_PING_PREFS, Context.MODE_PRIVATE).all
                }.getOrNull()
            } else {
                null
            }
        )
        return Gson().toJson(export)
    }

    private fun parseSettings(context: Context, json: String): AppSettings? {
        val settings = Gson().fromJson(json, AppSettings::class.java)
        if (settings?.app == BuildConfig.APPLICATION_ID) return settings

        Toast.makeText(context, R.string.import_failed, Toast.LENGTH_LONG).show()
        return null
    }

    private fun exportFailed(context: Context, exception: Exception) {
        Log.e(TAG, "Failed to export settings", exception)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, R.string.export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun importFailed(context: Context, exception: Exception) {
        Log.e(TAG, "Failed to read settings", exception)
        Toast.makeText(context, R.string.import_failed, Toast.LENGTH_SHORT).show()
    }

    fun getAvailableSections(settings: AppSettings): Set<Section> = buildSet {
        if (settings.settings != null) add(Section.SETTINGS)
        if (settings.history != null) add(Section.HISTORY)
        if (settings.apps != null) add(Section.APPS)
        if (settings.domainLists != null) add(Section.DOMAIN_LISTS)
    }

    fun importSettings(
        context: Context,
        import: AppSettings,
        sections: Set<Section>,
        onRestart: () -> Unit
    ) {
        try {
            val prefs = context.getPreferences()

            if (Section.SETTINGS in sections && import.settings != null) {
                prefs.edit(commit = true) {
                    prefs.all.keys
                        .filter { it !in separatePreferenceKeys }
                        .forEach { remove(it) }

                    import.settings
                        .filterKeys { it !in separatePreferenceKeys }
                        .forEach { (key, value) ->
                            when (value) {
                                is Int -> putInt(key, value)
                                is Boolean -> putBoolean(key, value)
                                is String -> putString(key, value)
                                is Float -> putFloat(key, value)
                                is Long -> putLong(key, value)
                                is Double -> {
                                    when (value) {
                                        value.toInt().toDouble() -> {
                                            putInt(key, value.toInt())
                                        }
                                        value.toLong().toDouble() -> {
                                            putLong(key, value.toLong())
                                        }
                                        else -> {
                                            putFloat(key, value.toFloat())
                                        }
                                    }
                                }
                                is Collection<*> -> {
                                    if (value.all { it is String }) {
                                        @Suppress("UNCHECKED_CAST")
                                        putStringSet(key, (value as Collection<String>).toSet())
                                    }
                                }
                            }
                        }
                }
            }

            if (Section.APPS in sections && import.apps != null) {
                prefs.edit(commit = true) { putStringSet("selected_apps", import.apps.toSet()) }
            }

            if (Section.HISTORY in sections && import.history != null) {
                HistoryUtils(context).saveHistory(import.history)
            }

            if (Section.DOMAIN_LISTS in sections && import.domainLists != null) {
                val normalized = import.domainLists.map {
                    if (it.isBuiltIn) {
                        it.copy(
                            isModified = it.isModified,
                            isDeleted = it.isDeleted
                        )
                    } else {
                        it.copy(
                            isModified = false,
                            isDeleted = false
                        )
                    }
                }

                DomainListUtils.saveLists(context, normalized)
            }

            if (Section.SETTINGS in sections && import.linknetPrefs != null) {
                val lnPrefs = context.getSharedPreferences("nova_warp_config", Context.MODE_PRIVATE)
                lnPrefs.edit(commit = true) {
                    clear()
                    import.linknetPrefs.forEach { (key, value) ->
                        putBackupValue(this, key, value)
                    }
                }
            }

            if (Section.SETTINGS in sections && import.linknetFiles != null) {
                import.linknetFiles.forEach { (name, content) ->
                    if (name in LinkNetDataFiles.BACKUP_FILES) {
                        runCatching { File(context.filesDir, name).writeText(content) }
                    }
                }
            }

            if (Section.SETTINGS in sections && import.linknetPingPrefs != null) {
                val pingPrefs = context.getSharedPreferences(LINKNET_PING_PREFS, Context.MODE_PRIVATE)
                pingPrefs.edit(commit = true) {
                    clear()
                    import.linknetPingPrefs.forEach { (key, value) ->
                        putBackupValue(this, key, value)
                    }
                }
            }

            if (Section.SETTINGS in sections) {
                val newLang = prefs.getString("language", "system") ?: "system"
                val newTheme = prefs.getString("app_theme", "system") ?: "system"
                setLang(newLang)
                setTheme(newTheme)
            }

            Handler(Looper.getMainLooper()).post {
                onRestart()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import settings", e)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, R.string.import_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun putBackupValue(
        editor: android.content.SharedPreferences.Editor,
        key: String,
        value: Any?,
    ) {
        when (value) {
            is Int -> editor.putInt(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is String -> editor.putString(key, value)
            is Float -> editor.putFloat(key, value)
            is Long -> editor.putLong(key, value)
            is Double -> {
                when (value) {
                    value.toInt().toDouble() -> editor.putInt(key, value.toInt())
                    value.toLong().toDouble() -> editor.putLong(key, value.toLong())
                    else -> editor.putFloat(key, value.toFloat())
                }
            }
            is Collection<*> -> {
                if (value.all { it is String }) {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, (value as Collection<String>).toSet())
                }
            }
        }
    }

    fun resetSettings(context: Context, onRestart: () -> Unit) {
        try {
            val prefs = context.getPreferences()

            prefs.edit(commit = true) {
                clear()
            }

            HistoryUtils(context).saveHistory(emptyList())
            DomainListUtils.resetLists(context)

            setLang("system")
            setTheme("system")

            Handler(Looper.getMainLooper()).post {
                onRestart()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reset settings", e)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "Failed to reset settings", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
