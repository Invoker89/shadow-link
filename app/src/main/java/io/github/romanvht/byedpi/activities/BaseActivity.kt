package io.github.romanvht.byedpi.activities

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import com.google.android.material.appbar.MaterialToolbar
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.SettingsUtils
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull

abstract class BaseActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = getPreferences()

        val storedLang = prefs.getStringNotNull("language", "system")
        val lang = if (SettingsUtils.isSupportedLanguage(storedLang)) storedLang else "system"
        if (lang != storedLang) {
            prefs.edit(commit = true) { putString("language", lang) }
        }
        SettingsUtils.setLang(lang)

        // Тёмная неоновая тема Shadow Link по умолчанию; светлая остаётся опцией в настройках.
        val theme = prefs.getStringNotNull("app_theme", "dark")
        SettingsUtils.setTheme(theme)

        super.onCreate(savedInstanceState)
    }

    protected fun setupToolbar() {
        val toolbar: MaterialToolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
    }

}
