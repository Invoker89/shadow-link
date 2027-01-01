# Shadow Link

Приложение для Android и Windows с двумя независимыми режимами:

- **DPI · Shadow** — обход DPI-блокировок на ядре `ciadpi` (`byedpi`): desync-стратегии fake/split/oob, DoH, локальный VPN/прокси, «Подбор стратегий» и логи трафика.
- **Туннель · Link NET** — туннель для сайтов и сервисов, недоступных по IP: VLESS Reality, VMess, MASQUE, WARP/Opera, DNS-туннели, split tunneling и виртуальный DNS внутри TUN.

На Android оба режима работают в одном приложении (`io.github.ewenloy.byedpixtg`) и переключаются на главном экране; дополнительно доступен **TG WS** — локальный MTProto-прокси для Telegram через Cloudflare WebSocket. На Windows доступны **DPI · Shadow**, вкладка **«WinDivert · весь ПК»** (обход DPI для всех приложений через `winws2`/WinDivert) и **Туннель · Link NET** на ядре Mihomo: публичный список узлов, проверка/автоподбор, маршрутизация YouTube через прокси, **TUN-режим (wintun)** для всего трафика или только YouTube, выбор DoH, split tunneling по доменам и **профили/подписки**.

## Основа проекта

Shadow Link основан на двух открытых проектах:

- **ByeByeDPI** — [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI) (GPL-3.0-or-later): база Android-приложения и DPI-режима.
- **NOVA** — [confeden/Nova-Android](https://github.com/confeden/Nova-Android) (GPL-3.0): база туннельного модуля Link NET.

## Возможности

### DPI · Shadow

- VPN (TUN + локальный DoH) и локальный SOCKS-прокси.
- Наборы стратегий **Zapret2**, **Основной**, **Резерв**, **DreddTV** (TCP-only стратегии с полным отсечением QUIC, идеи из DreddZapretTV); в «Подборе» выбираются галочками в любой комбинации (кнопка ОК применяет выбор). Поддерживаются `{blob:...}` и `{sni}` и пользовательские команды.
- **Списки доменов:** ChatGPT, Claude, Cloudflare, Discord, General, Googlevideo, Instagram, Mistral (Vibe), OpenCode (`opencode.ai`, `models.opencode.ai`, `opentunnel.xyz`, `rune.ai`, `agentlabs.cc`), Social, Telegram, WhatsApp, YouTube.
- **Профили по доменам:** отдельная стратегия для выбранных хостов; есть пресет **OpenCode Android** (`opentunnel.xyz`, `opencode.ai`, `rune.ai`, `iroh.link`).
- **«Подбор стратегий»:** полная HTTPS-проверка сайтов, Blockcheck2-классификация сети, проверка реальной Range-загрузки видео с `googlevideo`, учёт `youtubei.googleapis.com` (API приложения YouTube), динамическое обнаружение текущего GGC-узла через `redirector.googlevideo.com/report_mapping` (`rr1---sn-*.googlevideo.com`), перебор нескольких IP из host-map, перепроверка лучших кандидатов и доводка стратегии.
- **DoH в VPN:** Cloudflare, Google, Quad9, AdGuard или свой URL; режим «Авто» выбирает провайдера по задержке до GGC. Проверка «Проверить провайдеров DoH сейчас» теперь различает «DoH не ответил» и «DoH ответил, но TCP+TLS до GGC (rr*.googlevideo.com) не прошёл» (типично при блокировке GGC/SNI провайдером или активном VPN/DPI): во втором случае показываются ответившие DoH-провайдеры с задержками, а запасным выбирается Google, если его DoH ответил, иначе быстрейший ответивший DoH.
- **Профили сетей:** отдельные настройки DPI/DNS/DoH для Wi‑Fi и мобильной сети.
- **Логи DPI:** `filesDir/dpi-traffic.log` с OPEN/FIRST/FLOW/STALL/CLOSE по соединениям, причинами закрытия, объёмами, TTFB и скоростью; ротация после 1 МБ.
- **Автообновление (Android):** приложение раз в 6 часов (и по кнопке «Проверить обновления» в настройках, плюс фоновая проверка WorkManager раз в 12 часов) смотрит последний релиз `Invoker89/shadow-link` на GitHub, выбирает APK под ABI устройства, скачивает его в `files/updates`, проверяет имя пакета, версию и совпадение подписи APK с установленным приложением, затем показывает уведомление/диалог и открывает системный установщик. Полностью молча установить APK Android не позволяет без root/device owner — пользователь подтверждает установку в системном окне. Переключатель «Автообновление» — в настройках (раздел «О программе»).
- **Watchdog:** мелкие зависшие `googlevideo`-соединения (<64 КБ) закрываются после 10 с простоя; уже отдавшие данные потоки (>=64 КБ) не обрываются по таймауту.
- **TG WS:** локальный MTProto-прокси для Telegram через Cloudflare WebSocket. Во время работы сервис удерживает `PARTIAL_WAKE_LOCK` и Wi-Fi lock, чтобы прокси не засыпал вместе с экраном, и следит за «залипанием» туннеля: если данные уходят в туннель, а ответа нет 45 с, ядро автоматически перезапускается (сбрасываются залипшие WS-сессии и кулдауны доменов).

### DPI · Shadow для Windows (0.3.11)

- Отдельное приложение `ShadowLink.exe` (WinForms, .NET 8, self-contained) в папке `windows/`: запуск/остановка `ciadpi.exe`, выбор стратегии из наборов **Zapret2 / Основной / Резерв / DreddTV**, редактирование команды, подстановка `{blob:...}`, `{sni}` и путей к blob-файлам. Иконка приложения — та же, что в Android-версии (многоразмерный `app.ico` 16–256 px в exe, окне и диалогах).
- Локальный **SOCKS5-прокси** (`ciadpi.exe`) + встроенный **HTTP-прокси** (CONNECT и обычный HTTP → SOCKS5); кнопка включает **системный прокси Windows** и восстанавливает прежние настройки при остановке/закрытии.
- **DoH host-map** (Cloudflare/Google/Quad9; для `googlevideo`/`.c.youtube.com` — только DoH, без вредного фолбэка на подменённый системный DNS) для выбранных списков доменов; для динамических `*.googlevideo.com` (GGC-хосты видео) HTTP-мост резолвит имя через DoH и дописывает IP в host-map до подключения. Параллельные `CONNECT` к одному новому хосту ждут один и тот же DoH-резолв, поэтому движок больше не успевает сходить по системному DNS на подменённый IP.
- **Профили по доменам (вкладка «Профили доменов»):** аналог Android Host Profiles — для выбранных доменов можно назначить свою команду `ciadpi`, а для остальных оставить основную стратегию. Команда собирается как `-H ":host1 host2" <команда профиля> -A n <основная стратегия>`; домены сопоставляются по SNI/Host по суффиксу (например, `opencode.ai` покрывает поддомены; можно писать `*.domain`), порядок списка задаёт приоритет (первое совпадение выигрывает), команда профиля должна быть одной группой без `-A`/`--auto`. Есть готовый пресет **OpenCode Android** (`opentunnel.xyz`, `opencode.ai`, `rune.ai`, `iroh.link`; команда без fake-пакета). Профили применяются при реальном запуске DPI (в «Подборе» проверяется основная стратегия), изменения вступают в силу со следующего запуска.
- **Быстрый отказ мёртвых GGC-узлов:** HTTP-мост контролирует ответ `rr*---sn-*.googlevideo.com` / `.c.youtube.com` — если после запроса клиента нет данных 4 с (получено <64 КБ), соединение прерывается, а повторные `CONNECT` к этому узлу 30 с отклоняются сразу (`502`), чтобы плеер успел переключиться на рабочий узел; причина пишется в журнал. Потоки, уже получившие >=64 КБ, не обрываются.
- **«Подбор стратегий»** на Windows: проверка YouTube, InnerTube API (`youtubei.googleapis.com`), Range-загрузки видео с `googlevideo` (выборка videoId с рабочих кластеров, включая Shorts `sn-h0jelne6/7`, и с заблокированных `sn-2oi5h5`; каждый уникальный GGC-хост из кандидатов: в таблице столбец «Хосты» `OK/всего`, частичный успех ранжируется ниже полного, полный бонус за видео даётся только при проверке не менее 4 уникальных GGC-хостов — иначе `1/1` после сбоя API больше не перебивает `4/6`; старые оценки в истории пересчитываются при загрузке, в «Деталях» первыми идут рабочие и недоступные хосты), динамическое обнаружение GGC-узла через `redirector.googlevideo.com/report_mapping`; сортировка результатов кликом по заголовку столбца; лучшую/выбранную стратегию можно применить одной кнопкой. **История подбора сохраняется отдельно для каждой сети** (`%LOCALAPPDATA%\ShadowLink\podbor-history-<хеш сети>.json`; ключ — Wi‑Fi SSID или адаптер + подсеть /24) после каждой стратегии и загружается при следующем запуске. Каждый хост проверяется на стабильность (повторная загрузка + проверка `curl.exe`/Schannel как второй ClientHello), в «Деталях» выводится `[стабильно X/Y]`, а в начале подбора — baseline без DPI и Blockcheck-подобная причина сбоя (`Причина: ...`). Набор **«Каталог»** обновляется из подписанного RSA-SHA256 онлайн-каталога (`catalog/strategy-catalog.json` + `.sig`). Если ни одна стратегия не проходит все хосты, «Подбор» пишет в журнал, что часть GGC-узлов недоступна у провайдера.
- **Автопилот стратегии:** галочка на вкладке DPI (включена по умолчанию). Через 25 с после старта DPI и далее каждые 3 минуты canary-проверка через локальный SOCKS: InnerTube API + 256 КБ видео. После двух сбоев подряд приложение автоматически останавливает DPI, применяет следующую лучшую стратегию из истории «Подбора» (по оценке, исключая уже подведшие) и запускает DPI заново; при работе Link NET параллельно проверяется его узел и при двух сбоях выполняется переподбор/перезапуск узла.
- **Логи:** журнал приложения и `%LOCALAPPDATA%\ShadowLink\logs\dpi-traffic.log` с обновлением в реальном времени.
- **Автообновление (Windows, вкладка «Обновление»):** при запуске (если включено) и по кнопке «Проверить обновления» приложение смотрит последний релиз `Invoker89/shadow-link` на GitHub, находит `shadow-link-<версия>-windows-x64.zip`, скачивает его с прогрессом, сверяет SHA-256 по `SHA256SUMS.txt` из релиза и версию `ShadowLink.exe` внутри архива, затем запускает PowerShell-помощник: после закрытия приложения он заменяет файлы через `robocopy` и перезапускает `ShadowLink.exe`. Настройки и профили в `%LOCALAPPDATA%\ShadowLink` не затрагиваются. Если папка установки только для администратора, помощник запрашивает UAC. Журнал — `%LOCALAPPDATA%\ShadowLink\logs\update.log` и на вкладке.
- Ограничение: системный прокси охватывает браузеры и приложения, использующие настройки прокси Windows; для остальных приложений используйте вкладку **«WinDivert · весь ПК»** (обход DPI) или SOCKS `127.0.0.1:1080` вручную.
- **Ограничение GGC-узлов (важно для видео):** YouTube назначает роликам конкретные узлы `rr*---sn-*` (и ссылка подписана на узел; у части роликов узел может меняться между запросами). Часть GGC-диапазонов (например `sn-2oi5h5`, `sn-aj5goc`, `sn-aj5go5`, `sn-u1i5h5`, `sn-2oh0j5`, `sn-ajh0j5`, `sn-h0jeenek`) у провайдера недоступна на уровне IP/TLS — DPI-стратегия это не обходит, подмена узла даёт `400/403` или редирект на такой же недоступный узел. Играют ролики/Shorts, назначенные на доступные узлы (`sn-i5h7lnl6`, `sn-h0jelne6/7`, `sn-i5h7lner`, `sn-i5heen7s/z` и т.п.); «Подбор» показывает долю доступных хостов и предупреждает об этом. Для видео на заблокированных узлах включите **Link NET** (вкладка «Туннель · Link NET») и оставьте галочку маршрутизации YouTube — «Автоподбор узла» или «Запустить Link NET» сами проверят и выберут рабочий узел.

### WinDivert · весь ПК для Windows (0.3.11)

- Вкладка **«WinDivert · весь ПК»** в `ShadowLink.exe`: полносистемный обход DPI через `winws2.exe` + драйвер WinDivert из закреплённого бандла `Flowseal/zapret-discord-youtube` (rev `88eb5d4a…`, MIT) и `bol-van/zapret` (MIT). Работает для всех приложений Windows, а не только для использующих системный прокси.
- Пресеты **«Универсальный (Flowseal general)»** и **«Simple Fake (Flowseal)»**; выбор сохраняется в настройках. Журнал ядра — `%LOCALAPPDATA%\ShadowLink\logs\windivert.log` (+ `.err`) и отображается прямо на вкладке.
- Запуск и остановка выполняются через UAC: PowerShell-хелпер `runner.ps1` поднимает `winws2.exe` с правами администратора и следит за `stop.flag` и родительским процессом (если `ShadowLink.exe` был закрыт или аварийно завершён, дочерний процесс останавливается); приложение пишет `stop.flag` при остановке/закрытии. Компоненты копируются в `%LOCALAPPDATA%\ShadowLink\windivert`.
- WinDivert-режим нельзя одновременно запускать с DPI-мостом или Link NET (приложение предупреждает); DPI-мост и Link NET при этом остаются доступны как раньше.
- Ограничение: WinDivert требует прав администратора и может конфликтовать с антивирусами/другими WinDivert-сервисами (GoodbyeDPI, zapret).

### Туннель · Link NET для Windows (0.3.11)

- Вкладка **«Туннель · Link NET»** в `ShadowLink.exe`: публичный список узлов Link NET (загрузка с обновлением и кэш в `%LOCALAPPDATA%\ShadowLink\linknet-nodes.json`), выбор узла (VLESS Reality, Shadowsocks, Hysteria/Hysteria2, AnyTLS, SOCKS5), локальный SOCKS5/HTTP на `127.0.0.1` (порт по умолчанию 10808).
- Ядро туннеля — `mihomo.exe` (Mihomo v1.19.36, GPL-3.0) в `engine/` рядом с `ciadpi.exe`; CI скачивает закреплённую версию и проверяет SHA-256, приложение запускает ядро без окна и останавливает при выходе.
- **«Проверить узел»:** выходной IP, доступность InnerTube API (`youtubei.googleapis.com`) и реальная загрузка 256 КБ видео с `googlevideo`; показывает скорость и узел GGC.
- **«Автоподбор узла»:** параллельно (пачками по 4, у каждого ядра свой рабочий каталог) проверяет узлы — сначала выбранный, затем приоритетные типы (hysteria, hysteria2, vless, anytls, ss, socks5); останавливается на первой пачке с рабочими и выбирает самый быстрый. **«Запустить Link NET»** сам проверяет выбранный узел (или использует свежий результат моложе 30 минут) и при неудаче запускает автоподбор. Статус, скорость (`КБ/с`) и выходной IP показываются в таблице и сохраняются в `%LOCALAPPDATA%\ShadowLink\linknet-tests.json`; подбор можно прервать кнопкой «Остановить подбор».
- **Маршрутизация YouTube через Link NET:** при включённой галочке HTTP-мост направляет `youtube.com`/`youtu.be`/`youtube-nocookie.com`, `youtubei.googleapis.com`, `ytimg.com`, `googlevideo.com` и `*.c.youtube.com` через локальный SOCKS Link NET. Страница, API и видео идут с одного выходного IP, поэтому ссылки `googlevideo` подписаны под тот же IP и видео играют даже на заблокированных провайдером GGC-кластерах. **При запуске DPI с включённой галочкой Link NET запускается автоматически:** если выбранный узел не проверен/не работает, приложение делает до 3 пачек автоподбора (до 12 узлов); если рабочий узел не найден, DPI продолжает работать без туннеля и пишет предупреждение в журнал. При остановленном Link NET YouTube снова идёт через DPI; остальной трафик браузера продолжает идти через DPI/системный прокси.
- **TUN-режим (wintun):** выпадающий список «Режим» на вкладке Link NET позволяет выбрать «Прокси + YouTube через DPI-мост» (как раньше), **«TUN (wintun): только YouTube, UAC»** или **«TUN (wintun): весь трафик, UAC»**. В TUN-режимах `mihomo.exe` запускается с правами администратора через UAC-хелпер `windivert\runner.ps1` (с остановкой по `stop.flag` и при завершении `ShadowLink.exe`); драйвер `wintun.dll` v0.14.1 (WireGuard LLC, Prebuilt Binaries License, SHA-256 проверяется в CI) лежит в `engine\wintun.dll` и копируется в рабочий каталог ядра. Ядро создаёт адаптер `ShadowLink` с `auto-route`, fake-ip DNS (DoH Google/Cloudflare) и перехватом DNS (`dns-hijack`). В режиме «только YouTube» через узел идут `youtube.com`, `youtu.be`, `youtube-nocookie.com`, `googlevideo.com`, `*.c.youtube.com`, `ytimg.com`, `youtubei.googleapis.com`, остальной трафик — напрямую; режим работает вместе с DPI-мостом. В режиме «весь трафик» через узел идёт весь трафик системы (`MATCH,LINKNET`), поэтому он заменяет DPI-мост и не запускается одновременно с DPI или WinDivert. TUN-режим не требует DPI-моста и охватывает все приложения Windows; локальный SOCKS/HTTP порт `127.0.0.1:10808` при этом тоже доступен. Автопилот при работе TUN-режима «только YouTube» продолжает следить за узлом и переподбирает его после двух сбоев.
- **DoH и split tunneling по доменам (0.3.3):** кнопка **«Настройки TUN…»** на вкладке Link NET позволяет выбрать DoH-провайдера для TUN-режима — **Cloudflare (1.1.1.1)**, **Google (8.8.8.8)**, **Quad9 (9.9.9.9)**, **AdGuard DNS (94.140.14.14)** или **свой DoH URL** (`https://…`, `tls://…`, `quic://…`; встроенные провайдеры заданы IP-адресами, без bootstrap-резолва). Там же задаются два списка доменов (по одному в строке или через запятую): **«Домены через Link NET»** (добавляются к YouTube-доменам в режиме «только YouTube») и **«Домены в обход туннеля»** (`DIRECT`, действуют в обоих TUN-режимах и имеют приоритет над туннелем). Локальные сети (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `224.0.0.0/4`, а также `*.local`, `*.lan`, `msftconnecttest.com`, `msftncsi.com`) всегда идут в обход. Настройки сохраняются в `settings.json` и применяются при следующем запуске Link NET.
- **Split tunneling по приложениям (0.3.11):** в «Настройках TUN…» на вкладке **«Приложения (TUN)»** задаются два списка имён процессов (по одному в строке или через запятую): **«Приложения в обход туннеля»** (`DIRECT`, приоритет выше туннеля и доменных правил) и **«Только эти приложения через туннель»** (в режиме «весь трафик» через узел идут только перечисленные процессы, остальные — напрямую; в режиме «только YouTube» эти приложения дополнительно идут через туннель целиком). Работает в TUN-режиме через правила Mihomo `PROCESS-NAME` (`find-process-mode: strict`); полный путь можно вставить целиком — берётся имя файла. Изменения применятся при следующем запуске Link NET.
- **Профили и подписки (0.3.3):** кнопка **«Профили…»** на вкладке Link NET открывает менеджер локальных профилей. Подписки добавляются по `http(s)://`-URL (поддерживаются JSON Mihomo/Clash с массивом `proxies`, base64-список ссылок и обычный список ссылок; формат Clash YAML пока не поддерживается), обновляются по одной или все сразу и удаляются. В поле «Свои ссылки» можно вставить ссылки `vless://`, `vmess://`, `ss://`, `hysteria2://`, `hy2://`, `anytls://`, `trojan://`, `socks5://` (по одной в строке или base64-блоком). Профили хранятся локально в `%LOCALAPPDATA%\ShadowLink\linknet-profiles.json`, а их узлы показываются в таблице Link NET вместе с публичным списком — их можно проверять, выбирать и использовать как обычные узлы (включая TUN-режим).
- **Полный автоподбор (0.3.4):** кнопка **«Автоподбор узла»** теперь перепроверяет **все узлы** (пачками по 4, прогресс и «Остановить подбор» доступны) и в конце выбирает самый быстрый рабочий узел по скорости загрузки видео, а не останавливается на первой удачной пачке. При автозапуске Link NET из DPI сохраняется быстрый режим (свежий кэш или первая удачная пачка, до 6 пачек при неудачах), а «Запустить Link NET» при отсутствии свежего результата также прогоняет все узлы.
- **Таблица узлов (0.3.4):** ширину всех столбцов можно менять перетаскиванием границ заголовков (и менять порядок столбцов); над таблицей появилась строка **фильтров по каждому столбцу** (узел, тип, сервер, порт, статус, КБ/с). Поля фильтров следуют за шириной/порядком столбцов и прокруткой; при автоподборе выбранный узел показывается даже если был скрыт фильтром.
- **Проверка узлов и порты (0.3.5):** если YouTube отвечает `LOGIN_REQUIRED` («Sign in to confirm you’re not a bot»), статус показывает **«вход YouTube»**, а в деталях поясняется, что туннель исправен, но выходной IP помечен YouTube (частая ситуация для публичных Hysteria/VLESS/HTTP-узлов с общими IP; браузер со входом в аккаунт может работать). Выбор локального порта для ядра теперь проверяет и TCP, и UDP, чтобы не попадать в исключённые диапазоны Windows и не давать ложные сбои запуска.
- Ограничения TUN-режима: требуются права администратора (UAC), создаётся системный сетевой адаптер и маршруты; при конфликте с другим VPN/антивирусом запуск может не удаться (журнал — `%LOCALAPPDATA%\ShadowLink\logs\linknet-tun.log` и `.err`). Прокси-режим по-прежнему покрывает только приложения, использующие системный прокси Windows. Split tunneling по приложениям для DPI-режима, WARP/Opera/MASQUE/DNS-туннели, ротация узлов, бэкапы/экспорт настроек и подписки в формате Clash YAML в Windows пока не перенесены.

### Туннель · Link NET

- VLESS Reality, VMess, MASQUE, WARP, Opera, DNS-туннели; переключение и автоподбор узлов.
- **Уведомление Link NET в шторке:** верхняя строка показывает флаг и название страны на языке интерфейса (например, «🇩🇪 Германия», «🇺🇸 США») и подключённый адрес (внешний IP, а пока он не определён — адрес подключения); вторая строка при включённых «Подробностях в шторке» — транспорт и скорость. Строка обновляется при смене снимка сессии, даже если подробности выключены.
- Stealth-пресет без DNS-over-TCP и принудительного TCP-only.
- Split tunneling, обход по доменам, виртуальный DNS в TUN, перехват IPv6.
- Быстрая плитка, диагностика, резервные копии настроек.

## Сборка

Каждый пуш в `main` собирается GitHub Actions и публикует release с подписанным Android APK (`shadow-link-<версия>-<abi>.apk`) и Windows-сборкой (`shadow-link-0.3.11-windows-x64.zip`). Коммит с `[skip ci]` сборку пропускает. APK при необходимости можно скачать отдельно из release.

Локально Android:

```bash
git clone https://github.com/Invoker89/shadow-link.git
cd shadow-link
./gradlew :app:assembleDebug
```

Требования: JDK 17, Android SDK (compileSdk 36, NDK 27.0.12077973). Для подписи release нужны `KEYSTORE_FILE/PASSWORD/ALIAS` в `local.properties` или CI-секреты. Готовые `.so` TG WS лежат в `app/src/main/tglibs/`; модуль `linknet` использует Go-ядро из `linknet/libs/nova-core-api.jar` и нативные библиотеки из `linknet/src/main/jniLibs/`.

Локально Windows (PowerShell + .NET 8 SDK + MinGW-w64 gcc):

```powershell
# 1. Собрать ciadpi.exe из тех же C-исходников ядра, что и на Android
gcc -O2 -std=gnu99 -D_DEFAULT_SOURCE -D_WIN32_WINNT=0x0601 -Iapp\src\main\cpp\byedpi `
  app\src\main\cpp\byedpi\main.c app\src\main\cpp\byedpi\proxy.c app\src\main\cpp\byedpi\conev.c `
  app\src\main\cpp\byedpi\desync.c app\src\main\cpp\byedpi\extend.c app\src\main\cpp\byedpi\mpool.c `
  app\src\main\cpp\byedpi\packets.c app\src\main\cpp\byedpi\dpi_log.c app\src\main\cpp\byedpi\autottl.c `
  app\src\main\cpp\byedpi\win_service.c -o windows\engine\ciadpi.exe -lws2_32 -lmswsock

# 2. Опубликовать Windows-приложение (assets подтягиваются из app/src/main/assets)
dotnet publish windows\ShadowLink.Windows\ShadowLink.Windows.csproj -c Release -r win-x64 `
  --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true `
  -o dist\windows\app
Copy-Item windows\engine\ciadpi.exe dist\windows\app\engine\ciadpi.exe
# 3. Ядро Link NET для Windows: mihomo.exe v1.19.36 и wintun.dll v0.14.1 в windows\engine (в CI скачиваются автоматически)
Copy-Item windows\engine\mihomo.exe dist\windows\app\engine\mihomo.exe
Copy-Item windows\engine\wintun.dll dist\windows\app\engine\wintun.dll
Compress-Archive -Path dist\windows\app\* -DestinationPath dist\shadow-link-0.3.11-windows-x64.zip
```

## Структура

- `app/` — Android-приложение (Kotlin + C/C++ ядро `byedpi`/ciadpi и `hev-socks5-tunnel`).
- `windows/` — Windows-приложение DPI · Shadow (C# WinForms .NET 8); движок `ciadpi.exe` собирается из `app/src/main/cpp/byedpi/`.
- `linknet/` — туннельный модуль Link NET (`com.shadow.linknet`).
- `third-party/tg-ws-proxy-rs/` — Rust-ядро TG WS.
- `third-party/licenses/` — лицензии сторонних компонентов (включая MIT для DreddZapretTV).
- `NOTICE`, `LICENSE` — лицензии и уведомления.

## Лицензия и благодарности

Проект распространяется под **GPL-3.0** (см. [LICENSE](LICENSE)). Уведомления сторонних компонентов — в [NOTICE](NOTICE).

- **ByeByeDPI** — [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI), **GPL-3.0-or-later**.
- **NOVA** — [confeden/Nova-Android](https://github.com/confeden/Nova-Android), **GPL-3.0**.
- **Mihomo** — [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo), **GPL-3.0** (ядро туннеля Windows Link NET, `mihomo.exe` v1.19.36).
- **byedpi / ciadpi** — [hufrea/byedpi](https://github.com/hufrea/byedpi), **MIT**.
- **Zapret2** — идеи и техники [bol-van/zapret](https://github.com/bol-van/zapret), **MIT**.
- **Igareck** — компоненты под **GPL-3.0-or-later**.
- **hev-socks5-tunnel** — [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel), **MIT**.
- **tg-ws-proxy** — [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy), **MIT**.
- **DreddZapretTV** — [PiloTDredd/DreddZapretTV](https://github.com/PiloTDredd/DreddZapretTV), **MIT** (TCP-only набор стратегий и идея динамического GGC-узла).
- **Flowseal/zapret-discord-youtube** — [Flowseal/zapret-discord-youtube](https://github.com/Flowseal/zapret-discord-youtube), **MIT** (WinDivert-бандл и пресеты `winws2` для Windows).
- **WinDivert** — [basil00/WinDivert](https://github.com/basil00/WinDivert), **LGPL-3.0 / GPL-2.0** (драйвер WinDivert в составе бандла Flowseal).
- **Wintun** — [WireGuard/wintun](https://github.com/WireGuard/wintun) / [wintun.net](https://www.wintun.net/), **Prebuilt Binaries License** (Copyright © WireGuard LLC; немодифицированный подписанный `wintun.dll` v0.14.1 в `engine/wintun.dll`, текст — `third-party/licenses/Wintun-Prebuilt-Binaries-License.txt`).
