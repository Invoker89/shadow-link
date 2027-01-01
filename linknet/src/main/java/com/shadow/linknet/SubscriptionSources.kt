package com.shadow.linknet

/**
 * Курируемый список публичных источников подписок для Link NET.
 *
 * Ссылки не вшиваются в конфиг автоматически: пользователь выбирает источник
 * в диалоге загрузки подписки и подтверждает импорт. Для каждого источника
 * указаны лицензия и краткое описание; предпочтение отдано репозиториям с
 * явной лицензией GPL-3.0/MIT, совместимой с лицензией приложения.
 *
 * Публичные конфиги — это чужие узлы: владелец узла видит IP и метаданные
 * соединений, поэтому такие подписки не стоит использовать для банков,
 * почты и других чувствительных данных.
 */
object SubscriptionSources {
    data class Source(
        val id: String,
        val title: String,
        val url: String,
        /** Русский литерал — он же ключ перевода в `en.json`. */
        val note: String,
        val license: String,
        val publicConfigs: Boolean = true,
    )

    const val PUBLIC_WARNING =
        "Публичные конфиги бесплатны и не гарантируют конфиденциальность: " +
            "владелец узла видит ваш IP и посещаемые сайты. Не используйте их " +
            "для банков, почты и других личных данных."

    private const val IGARECK_BASE =
        "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/"

    val builtIn: List<Source> = listOf(
        Source(
            id = "warp",
            title = "Anonymous WARP · confeden/auto-warp-config",
            url = "https://raw.githubusercontent.com/confeden/auto-warp-config/refs/heads/main/config.txt",
            note = "WARP/AWG-конфиги, обновление ежечасно · MIT · confeden/auto-warp-config",
            license = "MIT",
            publicConfigs = false,
        ),
        Source(
            id = "igareck_mobile",
            title = "Igareck · BLACK VLESS (mobile)",
            url = "${IGARECK_BASE}BLACK_VLESS_RUS_mobile.txt",
            note = "VLESS для РФ, мобильный набор (~150) · GPL-3.0 · igareck/vpn-configs-for-russia",
            license = "GPL-3.0",
        ),
        Source(
            id = "igareck_all",
            title = "Igareck · BLACK VLESS (full)",
            url = "${IGARECK_BASE}BLACK_VLESS_RUS.txt",
            note = "Полный список VLESS для РФ · GPL-3.0 · igareck/vpn-configs-for-russia",
            license = "GPL-3.0",
        ),
        Source(
            id = "igareck_white_mobile",
            title = "Igareck · Reality White Lists (mobile)",
            url = "${IGARECK_BASE}Vless-Reality-White-Lists-Rus-Mobile.txt",
            note = "VLESS Reality для обхода белых списков, мобильный набор · GPL-3.0 · igareck/vpn-configs-for-russia",
            license = "GPL-3.0",
        ),
        Source(
            id = "kort0881",
            title = "kort0881 · VPN VLESS Configs Russia",
            url = "https://raw.githubusercontent.com/kort0881/vpn-vless-configs-russia/main/output/vless.txt",
            note = "Большой автоматически обновляемый список VLESS (~7800) · GPL-3.0 · kort0881/vpn-vless-configs-russia",
            license = "GPL-3.0",
        ),
        Source(
            id = "hamedcode",
            title = "hamedcode · Port-based V2Ray (VLESS)",
            url = "https://raw.githubusercontent.com/hamedcode/port-based-v2ray-configs/main/sub/vless.txt",
            note = "VLESS-конфиги по портам, обновление каждые 4 ч (~6900) · GPL-3.0 · hamedcode/port-based-v2ray-configs",
            license = "GPL-3.0",
        ),
    )
}
