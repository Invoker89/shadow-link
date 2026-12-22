package io.github.romanvht.byedpi.utility

/**
 * Файлы настроек и пользовательских профилей Link NET, которые имеют смысл
 * в сетевом профиле (Wi-Fi / мобильная сеть) и в резервной копии Shadow Link.
 *
 * Сюда намеренно не входят служебные файлы состояния сеанса, статистика и
 * журналы: их перенос между сетями или устройствами только запутывает
 * диагностику. Список — белый: при импорте бэкапа пишутся только эти имена.
 */
object LinkNetDataFiles {
    val PROFILE_FILES: List<String> = listOf(
        "exit_region.json",
        "imported_source.json",
        "dns_rules.json",
        "dns_profiles.json",
        "vless_profiles.json",
        "vless_subscription.json",
        "proton_profiles.json",
        "proton_account.json",
        "warp_generated.json",
        "warp_license.json",
        "masque_config.json",
        "imported_profiles_disabled.json",
        "pinned_profiles.json",
        "traffic_mask_state.json",
        "tor_bridges.json",
        "awg_i1_overrides.json",
    )

    /** Для бэкапа сохраняем те же пользовательские данные, что и в профиль сети. */
    val BACKUP_FILES: List<String> = PROFILE_FILES
}
