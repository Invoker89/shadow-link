# Shadow Link

Android-приложение с двумя независимыми режимами:

- **DPI · Shadow** — обход DPI-блокировок на ядре `ciadpi` (`byedpi`): desync-стратегии fake/split/oob, DoH, локальный VPN/прокси, «Подбор стратегий» и логи трафика.
- **Туннель · Link NET** — туннель для сайтов и сервисов, недоступных по IP: VLESS Reality, VMess, MASQUE, WARP/Opera, DNS-туннели, split tunneling и виртуальный DNS внутри TUN.

Оба режима работают в одном приложении (`io.github.ewenloy.byedpixtg`) и переключаются на главном экране. Дополнительно доступен **TG WS** — локальный MTProto-прокси для Telegram через Cloudflare WebSocket.

## Основа проекта

Shadow Link основан на двух открытых проектах:

- **ByeByeDPI** — [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI) (GPL-3.0-or-later): база Android-приложения и DPI-режима.
- **NOVA** — [confeden/Nova-Android](https://github.com/confeden/Nova-Android) (GPL-3.0): база туннельного модуля Link NET.

## Возможности

### DPI · Shadow

- VPN (TUN + локальный DoH) и локальный SOCKS-прокси.
- Наборы стратегий **Zapret2**, **Основной**, **Резерв**, **DreddTV** (TCP-only стратегии с полным отсечением QUIC, идеи из DreddZapretTV); в «Подборе» выбираются галочками в любой комбинации (кнопка ОК применяет выбор). Поддерживаются `{blob:...}` и `{sni}` и пользовательские команды.
- **Списки доменов:** Cloudflare, Discord, General, Googlevideo, Instagram, OpenCode (`opencode.ai`, `models.opencode.ai`, `opentunnel.xyz`, `rune.ai`, `agentlabs.cc`), Social, Telegram, WhatsApp, YouTube.
- **Профили по доменам:** отдельная стратегия для выбранных хостов; есть пресет **OpenCode Android** (`opentunnel.xyz`, `opencode.ai`, `rune.ai`, `iroh.link`).
- **«Подбор стратегий»:** полная HTTPS-проверка сайтов, Blockcheck2-классификация сети, проверка реальной Range-загрузки видео с `googlevideo`, учёт `youtubei.googleapis.com` (API приложения YouTube), динамическое обнаружение текущего GGC-узла через `redirector.googlevideo.com/report_mapping` (`rr1---sn-*.googlevideo.com`), перебор нескольких IP из host-map, перепроверка лучших кандидатов и доводка стратегии.
- **DoH в VPN:** Cloudflare, Google, Quad9, AdGuard или свой URL; режим «Авто» выбирает провайдера по задержке до GGC.
- **Профили сетей:** отдельные настройки DPI/DNS/DoH для Wi‑Fi и мобильной сети.
- **Логи DPI:** `filesDir/dpi-traffic.log` с OPEN/FIRST/FLOW/STALL/CLOSE по соединениям, причинами закрытия, объёмами, TTFB и скоростью; ротация после 1 МБ.
- **Watchdog:** мелкие зависшие `googlevideo`-соединения (<64 КБ) закрываются после 10 с простоя; уже отдавшие данные потоки (>=64 КБ) не обрываются по таймауту.
- **TG WS:** локальный MTProto-прокси для Telegram через Cloudflare WebSocket.

### Туннель · Link NET

- VLESS Reality, VMess, MASQUE, WARP, Opera, DNS-туннели; переключение и автоподбор узлов.
- Stealth-пресет без DNS-over-TCP и принудительного TCP-only.
- Split tunneling, обход по доменам, виртуальный DNS в TUN, перехват IPv6.
- Быстрая плитка, диагностика, резервные копии настроек.

## Сборка

Каждый пуш в `main` собирается GitHub Actions и публикует подписанный release APK (`v<версия>`). Коммит с `[skip ci]` сборку пропускает.

Локально:

```bash
git clone https://github.com/Invoker89/shadow-link.git
cd shadow-link
./gradlew :app:assembleDebug
```

Требования: JDK 17, Android SDK (compileSdk 36, NDK 27.0.12077973). Для подписи release нужны `KEYSTORE_FILE/PASSWORD/ALIAS` в `local.properties` или CI-секреты. Готовые `.so` TG WS лежат в `app/src/main/tglibs/`; модуль `linknet` использует Go-ядро из `linknet/libs/nova-core-api.jar` и нативные библиотеки из `linknet/src/main/jniLibs/`.

## Структура

- `app/` — Android-приложение (Kotlin + C/C++ ядро `byedpi`/ciadpi и `hev-socks5-tunnel`).
- `linknet/` — туннельный модуль Link NET (`com.shadow.linknet`).
- `third-party/tg-ws-proxy-rs/` — Rust-ядро TG WS.
- `third-party/licenses/` — текст лицензии Flowseal (MIT).
- `NOTICE`, `LICENSE` — лицензии и уведомления.

## Лицензия и благодарности

Проект распространяется под **GPL-3.0** (см. [LICENSE](LICENSE)). Уведомления сторонних компонентов — в [NOTICE](NOTICE).

- **ByeByeDPI** — [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI), **GPL-3.0-or-later**.
- **NOVA** — [confeden/Nova-Android](https://github.com/confeden/Nova-Android), **GPL-3.0**.
- **byedpi / ciadpi** — [hufrea/byedpi](https://github.com/hufrea/byedpi), **MIT**.
- **Zapret2** — идеи и техники [bol-van/zapret](https://github.com/bol-van/zapret), **MIT**.
- **Igareck** — компоненты под **GPL-3.0-or-later**.
- **hev-socks5-tunnel** — [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel), **MIT**.
- **tg-ws-proxy** — [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy), **MIT**.
- **DreddZapretTV** — [PiloTDredd/DreddZapretTV](https://github.com/PiloTDredd/DreddZapretTV), **MIT** (TCP-only набор стратегий и идея динамического GGC-узла).
