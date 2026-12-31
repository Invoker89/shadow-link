package com.shadow.linknet

import android.content.Context
import java.util.Locale

/**
 * Страна и флаг для шапки уведомления Link NET.
 *
 * В снимке сессии страна хранится как ISO 3166-1 alpha-2 (DE, NL, US, GB…).
 * Здесь она превращается в эмодзи-флаг и короткое название на языке интерфейса
 * Link NET (RU/EN). Неизвестный или пустой код не рисуется — лучше не показать
 * ничего, чем показать чужую страну.
 */
object CountryPresentation {

    /** Нормализует ISO-код: две латинские буквы в верхнем регистре или пустая строка. */
    fun normalize(code: String?): String {
        val cc = code?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (cc.length != 2) return ""
        if (cc[0] !in 'A'..'Z' || cc[1] !in 'A'..'Z') return ""
        return cc
    }

    /** Региональные индикаторы Unicode: DE → 🇩🇪. */
    fun flag(code: String?): String {
        val cc = normalize(code)
        if (cc.isEmpty()) return ""
        val sb = StringBuilder()
        for (ch in cc) {
            sb.appendCodePoint(0x1F1E6 + (ch - 'A'))
        }
        return sb.toString()
    }

    /** Название страны на текущем языке Link NET; при неизвестном коде — сам код. */
    fun displayName(context: Context, code: String?): String {
        val cc = normalize(code)
        if (cc.isEmpty()) return ""
        val english = runCatching { LinkNetLanguage.current(context).code == "en" }.getOrDefault(false)
        when (cc) {
            // Короткие привычные названия: они должны помещаться в строку шторки.
            "US" -> return if (english) "United States" else "США"
            "GB" -> return if (english) "United Kingdom" else "Англия"
            "RU" -> return if (english) "Russia" else "Россия"
        }
        val locale = if (english) Locale.US else Locale.forLanguageTag("ru")
        val name = runCatching {
            Locale.Builder().setRegion(cc).build().getDisplayCountry(locale).trim()
        }.getOrDefault("")
        return name.ifBlank { cc }
    }

    /** «🇩🇪 Германия»; если код неизвестен/пуст — пустая строка. */
    fun label(context: Context, code: String?): String {
        val cc = normalize(code)
        if (cc.isEmpty()) return ""
        val flag = flag(cc)
        val name = displayName(context, cc)
        return listOf(flag, name).filter { it.isNotBlank() }.joinToString(" ")
    }

    /**
     * Верхняя строка уведомления: «🇩🇪 Германия · 185.123.45.67».
     * Адрес — внешний IP из снимка сессии (или адрес подключения, если IP ещё не измерен).
     */
    fun connectedHeadline(context: Context, countryCode: String?, address: String?): String {
        val parts = ArrayList<String>(2)
        val country = label(context, countryCode)
        if (country.isNotBlank()) parts.add(country)
        val addr = address?.trim().orEmpty()
        if (addr.isNotBlank() && addr != "..." && addr != "—" && addr != "--") parts.add(addr)
        return parts.joinToString(" · ")
    }
}
