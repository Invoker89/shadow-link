package com.shadow.linknet

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Включение и выключение туннеля «снаружи экрана» — из плитки, виджета и уведомления.
 *
 * Зачем отдельным местом. Последовательность останова состоит из пяти шагов, и
 * все пять обязательны: три признака снимаются, состояние записывается, и только
 * потом служба получает намерение. Пропущенный признак не роняет ничего сразу —
 * он оживает позже: `transient_connecting_pending` заставит экран показывать
 * «подключение» над остановленным туннелем, а `restart_session` поднимет туннель
 * обратно через секунду после того, как человек его выключил. Копий этой
 * последовательности было три, слово в слово; четвёртая ради уведомления — это
 * ровно тот способ, которым в этом проекте уже расходились списки (G49).
 *
 * **Почему это не может жить в службе.** Три из пяти шагов пишут в
 * `SharedPreferences`, а они кэшируются попроцессно (I2). Служба живёт в `:vpn`,
 * и снятые ею признаки интерфейс не увидел бы. Поэтому вызывать это обязан
 * компонент **основного** процесса — плитка, приёмник виджета или приёмник
 * действий уведомления, но не сама `LinkNetVpnService`.
 *
 * Главный экран сюда намеренно не переведён: его остановка — это другая операция,
 * с отменой регистрации и перерисовкой экрана, и общей у них только последняя
 * строка.
 */
object LinkNetTunnelControl {

    /**
     * @param reason кто именно остановил — попадает в журнал. Без него в логе
     *        три одинаковые строки «остановка туннеля», и понять, нажали плитку,
     *        виджет или уведомление, нельзя.
     */
    fun stop(context: Context, reason: String) {
        val appContext = context.applicationContext
        // Сначала команда службе, потом признаки — и только если команду приняли.
        //
        // Раньше порядок был обратный: признаки снимались, а `startService` шёл
        // следом и без присмотра. Стоит ему не дойти — фоновый запуск отклонён
        // прошивкой, службы уже нет, что угодно, — и получается худшее из
        // возможных расхождений: экран говорит «НЕ ПОДКЛЮЧЕНО», а туннель
        // работает, и ключик в строке состояния висит. Признаки при этом уже
        // сняты, так что даже перезаход на экран правды не покажет.
        //
        // `startService` к уже поднятой foreground-службе разрешён и из фона —
        // именно так это работает у виджета с самого начала, — но «разрешён» и
        // «дошёл» это разные вещи (I4: молчащего возврата в пути подключения не
        // бывает).
        val intent = Intent(appContext, LinkNetVpnService::class.java).apply { action = ACTION_STOP_VPN }
        val component = try {
            appContext.startService(intent)
        } catch (error: Throwable) {
            // Признаки не трогаем: пусть экран показывает живой туннель, потому
            // что он и правда живой.
            LogManager.log(
                "$reason: команда останова не дошла до службы — " +
                    "${error.javaClass.simpleName}: ${error.message}. " +
                    "Туннель остался поднятым, признаки не снимаем."
            )
            return
        }
        if (component == null) {
            // Службы нет — останавливать нечего, но признаки снять надо: иначе
            // они переживут смерть службы и оживят сеанс.
            LogManager.log("$reason: службы уже нет, снимаем только признаки.")
        }
        val clientData = ClientData(appContext)
        clientData.clearTransientConnectingPending()
        clientData.clearSoftReapplyPending()
        clientData.clearRestartSession()
        clientData.saveServiceState(LinkNetVpnService.STATE_STOPPED)
        LogManager.log("$reason: остановка туннеля.")
    }

    /**
     * Запуск туннеля «снаружи экрана» — из плитки, виджета и уведомления.
     *
     * Отдельным местом по той же причине, что и [stop], только беда здесь другая.
     * Намерение подключения несёт с собой **весь срез настроек**: служба живёт в
     * `:vpn`, её копия `SharedPreferences` своей жизнью не обновляется (I2), и
     * применяет она пришедшее через `commit()`. Урезанное намерение поэтому не
     * «не доедет» — оно сбросит на диск устаревший срез и сотрёт выбор человека
     * (режим импортированных профилей, маскировка, раздельное туннелирование,
     * обход по доменам). Это I19 дословно.
     *
     * Копий этого списка было две — в плитке и в виджете, слово в слово. Третья
     * ради уведомления — ровно тот способ, которым в этом проекте уже расходились
     * списки (G49), поэтому список один на всех.
     *
     * @param reason кто именно подключил — попадает в журнал.
     */
    fun start(context: Context, reason: String) {
        val appContext = context.applicationContext
        val clientData = ClientData(appContext)
        val intent = Intent(appContext, LinkNetVpnService::class.java).apply {
            action = LinkNetVpnService.ACTION_CONNECT_SMART
            putExtra(LinkNetVpnService.EXTRA_EXIT_REGION, clientData.getExitRegionPreference())
            // Выбор источника профилей едет вместе с регионом: без него служба
            // применяла только регион, а commit() сбрасывал на диск устаревший
            // срез и стирал режим импортированных.
            putExtra(
                LinkNetVpnService.EXTRA_IMPORTED_CONFIG_SOURCE_ENABLED,
                clientData.isImportedWarpOnlyModeEnabled(),
            )
            putExtra(
                LinkNetVpnService.EXTRA_IMPORTED_PROTOCOL_PREFERENCE,
                clientData.getImportedProtocolPreference(),
            )
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_SPLIT_MODE, clientData.getSplitMode())
            putStringArrayListExtra(
                LinkNetVpnService.EXTRA_REAPPLY_SPLIT_APPS,
                ArrayList(clientData.getSplitApps()),
            )
            // «Прямой поток» едет тем же путём: настройки процесса `:vpn` своей
            // копией не обновляются, и без этих extras выбор человека до службы
            // просто не доезжает.
            putStringArrayListExtra(
                LinkNetVpnService.EXTRA_REAPPLY_DIRECT_APPS,
                ArrayList(clientData.getDirectApps()),
            )
            putStringArrayListExtra(
                LinkNetVpnService.EXTRA_REAPPLY_DIRECT_EXCLUDED,
                ArrayList(clientData.getDirectAppsExcluded()),
            )
            putExtra(
                LinkNetVpnService.EXTRA_REAPPLY_RUSSIAN_DIRECT_ENABLED,
                clientData.isRussianDirectAppsEnabled(),
            )
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_TRAFFIC_MASK_ENABLED, clientData.getTrafficMaskEnabled())
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_TRAFFIC_MASK_MODE, clientData.getTrafficMaskMode())
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_TRAFFIC_MASK_HOST, clientData.getTrafficMaskHost())
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_SNI_MASK_MODE, clientData.getSniMaskMode())
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_SNI_MASK_LIST, clientData.getSniCustomListRaw())
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_TUNNEL_MTU, clientData.getTunnelMtu())
            putExtra(LinkNetVpnService.EXTRA_REAPPLY_DNS_SETTINGS_JSON, clientData.getDnsSettingsJsonRaw())
            // «Обход по доменам» - по той же причине: список, записанный экраном, в
            // процессе `:vpn` не виден, и без extras он бы сохранялся и не действовал.
            putExtra(
                LinkNetVpnService.EXTRA_REAPPLY_DOMAIN_BYPASS_ENABLED,
                clientData.isDomainBypassEnabled(),
            )
            putExtra(
                LinkNetVpnService.EXTRA_REAPPLY_DOMAIN_BYPASS_ZONES,
                clientData.getDomainBypassZonesRaw(),
            )
            putExtra(
                LinkNetVpnService.EXTRA_REAPPLY_DOMAIN_BYPASS_CUSTOM,
                clientData.getDomainBypassCustomRaw(),
            )
        }
        // Отказ старта нельзя проглотить (I4): на Android 12+ фоновый запуск
        // foreground-службы прошивка вправе отклонить, и без строки в журнале это
        // выглядит как «кнопка не нажимается».
        runCatching { ContextCompat.startForegroundService(appContext, intent) }
            .onSuccess { LogManager.log("$reason: запуск туннеля.") }
            .onFailure { error ->
                LogManager.log(
                    "$reason: команда запуска не дошла до службы — " +
                        "${error.javaClass.simpleName}: ${error.message}."
                )
            }
    }

    /**
     * Перезапускает живой туннель с актуальными настройками из этого процесса.
     *
     * Вызывается после автоматической смены сетевого профиля: настройки в
     * SharedPreferences только что обновлены в основном процессе, а `:vpn`
     * держит собственную копию prefs, поэтому ключевые значения передаются
     * явными extras через [SessionReapply.buildIntent].
     */
    fun reapply(context: Context, reason: String) {
        val appContext = context.applicationContext
        runCatching {
            val clientData = ClientData(appContext)
            val intent = SessionReapply.buildIntent(appContext, clientData)
            ContextCompat.startForegroundService(appContext, intent)
            LogManager.log("$reason: туннель перезапускается с новым сетевым профилем.")
        }.onFailure { error ->
            LogManager.log("$reason: не удалось перезапустить туннель - ${error.message}")
        }
    }

    /**
     * Переподключение из уведомления: живой туннель пересобирается с текущими
     * настройками через [SessionReapply], а остановленный — поднимается заново.
     * Для tun2proxy-транспортов SessionReapply сам выбирает безопасный
     * stop-then-start, поэтому здесь не дублируем эту логику.
     */
    fun reconnect(context: Context, reason: String) {
        val appContext = context.applicationContext
        val clientData = ClientData(appContext)
        if (clientData.getServiceState() == LinkNetVpnService.STATE_STOPPED) {
            start(context, reason)
            return
        }
        runCatching {
            if (SessionReapply.applyToLiveSession(appContext, clientData)) {
                LogManager.log("$reason: переподключение туннеля.")
            } else {
                LogManager.log("$reason: не удалось переподключить туннель.")
            }
        }.onFailure { error ->
            LogManager.log("$reason: ошибка переподключения туннеля — ${error.message}")
        }
    }

    /**
     * Ручное переключение на следующий профиль VLESS (кнопка «Сменить узел»
     * в уведомлении). Показывается только когда профилей больше одного.
     */
    fun nextVlessNode(context: Context, reason: String): Boolean {
        val appContext = context.applicationContext
        val clientData = ClientData(appContext)
        val next = clientData.nextVlessProfileLink()
        if (next.isNullOrBlank()) {
            LogManager.log("$reason: нет следующего узла VLESS.")
            return false
        }
        return runCatching {
            val intent = SessionReapply.buildIntent(appContext, clientData).apply {
                action = LinkNetVpnService.ACTION_SWITCH_VLESS_PROFILE
                putExtra(LinkNetVpnService.EXTRA_VLESS_TARGET_LINK, next)
            }
            ContextCompat.startForegroundService(appContext, intent)
            LogManager.log("$reason: переключение на следующий узел VLESS.")
            true
        }.getOrElse { error ->
            LogManager.log("$reason: не удалось переключить узел VLESS — ${error.message}")
            false
        }
    }

    /** Действие службы. Строка историческая, менять её нельзя. */
    const val ACTION_STOP_VPN = "STOP_VPN"
}
