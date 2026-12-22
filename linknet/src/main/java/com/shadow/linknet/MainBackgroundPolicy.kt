package com.shadow.linknet

import android.app.ActivityManager
import android.content.Context
import android.os.Build

object MainBackgroundPolicy {
    const val MODE_IMAGE = "image"
    const val MODE_ANIMATION = "animation"
    const val MODE_NONE = "none"

    fun normalize(value: String?): String {
        return when (value?.trim()?.lowercase()) {
            MODE_IMAGE -> MODE_IMAGE
            MODE_NONE -> MODE_NONE
            else -> MODE_ANIMATION
        }
    }

    fun isAnimationSupported(context: Context): Boolean {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val lowRam = activityManager?.isLowRamDevice == true
        return !lowRam &&
            Build.VERSION.SDK_INT > Build.VERSION_CODES.P &&
            Runtime.getRuntime().availableProcessors() > 4 &&
            android.os.Process.is64Bit()
    }

    /**
     * Во что превращается запрошенный режим на этом устройстве.
     *
     * Замена анимации — **пустой фон**, а не фактура. Устройства, которые не
     * тянут анимацию, — это старые телефоны, и полноэкранный растр стоит им
     * заметно дороже пустоты: его надо построить, держать в памяти и
     * перерисовывать под всем остальным. Фактура при этом никуда не делась, она
     * остаётся третьим вариантом в настройках — просто её теперь выбирают, а не
     * получают молча вместо анимации.
     */
    fun effectiveMode(context: Context, requested: String?): String {
        val normalized = normalize(requested)
        return if (normalized == MODE_ANIMATION && !isAnimationSupported(context)) {
            MODE_NONE
        } else {
            normalized
        }
    }

    /**
     * Режим фона главного экрана из выбранной фактуры. Отдельной настройки больше
     * нет: «Созвездия» — анимация, «Без фона» — пустое поле, остальное — узор
     * ([LinkNetAppearance]). Анимация на слабом устройстве становится пустым фоном.
     */
    fun modeFor(context: Context): String {
        val requested = when (LinkNetAppearance.texture(context)) {
            LinkNetAppearance.Texture.CONSTELLATION -> MODE_ANIMATION
            LinkNetAppearance.Texture.NONE -> MODE_NONE
            else -> MODE_IMAGE
        }
        return effectiveMode(context, requested)
    }
}
