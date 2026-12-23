<a href="https://github.com/legendaveka777-lgtm/svwin/releases/latest"><img src="https://img.shields.io/badge/⬇_Скачать_SvWin_1.6.2_APK-2ea44f?style=for-the-badge" alt="Скачать SvWin 1.6.2 APK"></a>

# SvWin 1.6.2

**Новая версия 1.6.2.** Быстрый, лёгкий и предсказуемый VPN-клиент для Android
и Linux на общем Rust-ядре. Ядро, протоколы, транспорт, Android-клиент и
десктопная версия проектировались, писались и проверялись вручную.

VPN-клиент для Android и утилита для Linux на общем Rust-ядре. Android-клиент —
Kotlin и Jetpack Compose (Material 3), ядро подключается через JNI и работает
в процессе приложения. Десктопный клиент использует то же ядро и умеет
SOCKS5/HTTP-прокси и TUN.

## Что нового в 1.6.2

- **Иконка в уведомлении/строке состояния** — монохромный логотип Atom; плитка в «шторке» остаётся прежней кнопкой.

## Что нового в 1.6.1

- **HWID**: плитка открывает меню «По умолчанию (1)» / «HWID телефона» / «Свой HWID»; значение сохраняется сразу.
- **Диагностика подключения** скрыта по умолчанию; переключения серверов не считаются ошибками, их логирование — отдельная галочка в «Диагностике».
- **Несколько подписок одновременно**: тумблер «Включена» на карточке; серверы всех включённых подписок доступны в Connect, быстром выборе и авто-выборе.

## Что нового в 1.6.0

- **Несколько подписок отдельными карточками**: у каждой записи свой заголовок
  провайдера (`meta.title`), список серверов, остаток трафика и срок
  действия, расписание фонового обновления и выбранный сервер. Активная подписка
  переключается, остальные обновляются и удаляются (удаление — с
  подтверждением) независимо. Каждая запись хранится отдельным
  AES-256-GCM-блобом (ключ Android Keystore, id записи как AAD), старый
  одиночный снапшот и plaintext-кэш мигрируют в первую запись.
- **Мастер импорта из 3 шагов**: «Ссылка» → «Проверка» → «Готово». Источник —
  URL подписки или share-ссылка из поля, буфера обмена, QR-сканера, deep-link
  `svwin://` или системного share; шаг проверки показывает превью (серверы,
  предупреждения, трафик) и ничего не сохраняет до подтверждения.
- **Понятный рейтинг серверов**: одна оценка 0–100 и подпись «Отлично /
  Хорошо / Средне / Плохо» вместо перегруженной калибровки. Считается по
  задержке (кривая 30 мс = 100 … 1000 мс = 0), скорости (логарифмическая
  шкала, 100 Мбит/с — максимум) и стабильности (штраф за джиттер до 20
  баллов): `0,6·задержка + 0,4·скорость − штраф`. Пороги: ≥80 «Отлично»,
  ≥60 «Хорошо», ≥40 «Средне», иначе «Плохо»; «≈» означает один замер.
- **Честный авто-выбор**: проверяются все серверы подписки (bandit только
  задаёт порядок обхода и не сужает список), TCP-only ответ никогда не
  обгоняет реальное открытие туннеля. Два лучших кандидата получают замер
  скорости последовательно: 3 замера по 256 КБ, первый отбрасывается как
  прогрев, берётся медиана; кэш на 10 минут привязан к серверу и сети.
- **Белые списки**: серверы помечаются маркерами из видимого имени/тега
  (по умолчанию 🏳️, регистр и вариационные селекторы emoji не важны) и по
  умолчанию идут последним средством, когда обычные серверы не ответили.
  Новая опция «на мобильном интернете проверять все серверы, включая белый
  список» (включена по умолчанию): на сотовой сети оба пула проверяются
  вместе, потому что операторы часто пропускают только whitelist.
- **Переоценка раз в минуту**: пока открыт экран подключения или серверов и
  VPN не в состоянии `CONNECTED`, выбранный сервер перепроверяется раз в 60
  секунд; уход с экрана или подключение останавливают цикл.
- **Настройки по разделам**: «Подключение», «Сеть», «Внешний вид»,
  «Дополнительно», «Диагностика», «О приложении» — с человеческими подписями
  вместо сырых ключей.
- **Новый интерфейс Aurora Glass и логотип Atom**: экран подключения со
  сферой-замком и кольцами, быстрый выбор сервера, анимации на пружинах,
  тактильный отклик, системная/светлая/тёмная/AMOLED темы.

## Скачать

Актуальный релиз: **[SvWin 1.6.2](https://github.com/legendaveka777-lgtm/svwin/releases/tag/v1.6.2)**

- APK: [SvWin-1.6.2-arm64.apk](https://github.com/legendaveka777-lgtm/svwin/releases/download/v1.6.2/SvWin-1.6.2-arm64.apk)
- Размер: 18 624 570 Б; `versionCode 26`, `versionName 1.6.2`
- SHA-256: `8cdd8285d3048a74677f0db9d3f9844c4cd04339df0650a2af5a32eea1525ee6`
- Требования: Android 7.0+ (`minSdk 24`), `arm64-v8a`
- Подпись: `CN=SvWin, OU=SvWin, O=SvWin, C=US`, SHA-256 сертификата
  `e2a8a697f9fffe7e8aa36f94b0ae22b67391896ea24045631e09723c407069b7`

```bash
sha256sum SvWin-1.6.2-arm64.apk
apksigner verify --print-certs SvWin-1.6.2-arm64.apk
```

## Реализация ядра

Ядро — Rust workspace (`edition 2024`, `rust-version 1.91`), не зависящий от
Android. В Android оно собирается как `cdylib` `libsvwin_jni.so` и грузится в
процесс приложения; в Linux — как нативный бинарь `svwin-desktop`.

### Путь пакета

1. `VpnService` создаёт TUN и передаёт файловый дескриптор через JNI.
2. `svwin-transport::tun` читает пакеты из TUN; при активном `io-uring`
   (Linux, feature `io-uring`) TUN и сокеты обслуживаются одним кольцом на
   воркер: provided buffers, пакетные `submit`, зарегистрированные файлы,
   готовые completion'ы без future на каждый пакет (`dp2`). Кольцо TUN в
   `dp2`: окно RX на 32 чтения (пере-взвод батчами по 16, окно адаптируется),
   64 TX-слота (батч 32, низкая вода 8), слот `max(2 КиБ, MTU + 64)`; кольцо
   `io_uring`: 128 RX/TX записей, 64 provided-буфера (16 крупных по 16 КиБ),
   батчи по 32.
3. `svwin-transport::fragment` собирает IPv4/IPv6-фрагменты до netstack
   (до 16 сегментов на датаграмму, бюджет `max_bytes` на очередь сборки) и
   фрагментирует IPv6 на выходе; `buffer`/`memory`/`shard` дают пулы буферов,
   бюджеты памяти и шардирование состояния.
4. `smoltcp 0.14` поднимает TCP/IP в userspace. Соединения приложений
   становятся потоками; наружу выходят только сокеты ядра к прокси-серверам и
   DNS. На Android каждый такой сокет исключается из VPN через
   `VpnService.protect(fd)` (`protect.rs`), иначе пакеты вернулись бы в TUN.
   Пределы стека: до 1024 TCP- и 1024 UDP-сокетов, accept-очередь 128,
   бюджет TCP-потоков 32 МиБ, пул сокетов 4 МиБ; при `delay = 0` от smoltcp
   цикл делает не больше 1024 немедленных поллов, затем ждёт 10 мс или
   событие TX.
5. `svwin-core::outbound` оборачивает поток в выбранный протокол, `mux.rs` /
   `XUDP` мультиплексируют TCP/UDP поверх одного соединения, `relay` ведёт
   сессии и учёт трафика, `router`/`routing` выбирают выход (туннель, direct,
   block) по правилам, geoip/geosite и приложениям. `mux.cool` v1
   (`v1.mux.cool:9527`): бюджет очереди 8 МиБ, входная очередь 64 кадра
   (до 512 КиБ), concurrency 8, idle 16 с. Кэш решений маршрутизации —
   8192 записи; доменные ключи длиннее 255 байт не кэшируются.

### Транспорт и управление перегрузкой

- `pacing.rs`: token bucket и BBR-подобный контроллер скорости; пакетная
  отправка стека размазывается по времени, чтобы не создавать burst на
  мелком bottleneck. Оценщик держит окна min-RTT и max-BW,
  `BDP = min_rtt × max_bw`, усиление окна 2,0 в обычном режиме, 2,25 в
  ProbeBW_UP и 0,5 в ProbeRtt; четыре состояния Startup → Drain → ProbeBw →
  ProbeRtt; смена скорости меньше 10 % выдерживается пол-RTT (гистерезис).
- `regime.rs`: режим соединения (окна, размеры буферов, таймауты, batching,
  ширина mux) выбирается до горячего пути, а не пересчитывается на каждом
  пакете. Профилей двенадцать: 2 класса устройства × 3 класса RTT
  (репрезентативы 15/60/200 мс) × 2 класса потерь. Окно userspace-стека:
  телефон 128–256 КиБ при бюджете 16 МиБ, десктоп 64–128 КиБ при 32 МиБ.
- `gso.rs`: GSO/GRO на сокетах (буфер до 65 535 Б, до 64 сегментов),
  `zc_tx.rs`: `MSG_ZEROCOPY` на TX с разбором completion-очереди;
  `sockopts.rs`, `timers.rs`, `ticket_key.rs` — низкоуровневые настройки и
  ключи TLS-сессий, в том числе `TCP_NOTSENT_LOWAT = 1 МиБ`.
- `dns.rs`: UDP/TCP/DoH-резолвер с кэшем; `stack`/`router` перехватывают DNS и
  отдают его выбранному апстриму. 5 с на попытку upstream и 10 с на цепочку,
  UDP-пул ≤8 на upstream, DoH h2-пул ≤2 на authority с idle 60 с,
  персистентный кэш ≤512 КиБ; TTL по умолчанию 300 с, отрицательный ≤300 с.
- `sniff.rs`: определение домена по TLS SNI, HTTP Host, HTTP/2, QUIC и
  BitTorrent, когда DNS недостаточно.
- `wireguard.rs`: собственный Noise-транспорт для WireGuard-пиров.

### Протоколы (`svwin-core`) и TLS/REALITY (`svwin-transport`)

- Исходящие адаптеры (`crates/svwin-core/src/outbound/`): `vless`, `vmess`,
  `trojan`, `shadowsocks`, `anytls`, `hysteria2`, `tuic`, `naive`, `shadowtls`
  — девять протокольных модулей плюс `direct`/`block`; `wireguard` собирается
  фабрикой поверх одноимённого транспорта; общая фабрика соединений и
  preconnect — `factory.rs`, `preconnect.rs`.
- Транспортные обёртки: TCP, WebSocket, gRPC, HTTPUpgrade, XHTTP (h1/h2),
  mKCP — шесть потоковых транспортов в `TransportKind`; TLS/REALITY ложится
  поверх TCP, QUIC используется для Hysteria2/TUIC, плюс
  fragment/obfuscation.
- VLESS включает XTLS-Vision; REALITY реализован через форк `shaped-rustls`
  0.23.4600: восемь профилей uTLS (Chrome 133, Firefox 148, Safari 26.3,
  iOS 14, Android 11 OkHttp, Edge 106, 360 11, QQ 11.1) плюс
  `random`/`randomized`, с проверкой сертификата сервера, включая ML-DSA-65
  (`ml-dsa`, 1952-байтовый публичный ключ), если сервер его объявляет.
- TLS: `rustls 0.23` + `aws-lc-rs`, AES-GCM/ChaCha20-Poly1305; для Hysteria2/TUIC
  — `quinn 0.11` с 0-RTT и отдельным QUIC-планировщиком/rebind-логикой
  (`quic_session`, `quic_pacing`, `quic_rebind`, `quic_replay`).
- Протоколы и их конфиги/парсеры вынесены в `svwin-proto`.

### Android-слой

- `svwin-jni`: тонкая граница `startVpn/stop/stats`, 17 экспортируемых
  JNI-символов; `jni_guard` ловит панику на FFI-границе и превращает её в
  Java-исключение. В профиле `android-release` включён `panic = "unwind"`,
  в desktop-release — `panic = "abort"`.
- JNI-библиотека собирается с выравниванием под 16-КБ страницы Android.
- Kotlin: `VpnService` (foreground `specialUse`), экраны подключения, серверов,
  статистики, приложений, настроек и «О приложении», DataStore-настройки,
  импорт по QR/deep-link/share, шифрование подписок и HWID ключом из Android
  Keystore (AES-256-GCM), split tunneling по приложениям, виджет и плитка
  Quick Settings. MTU: `auto` по умолчанию (1500 для обычного линка), ручной
  диапазон 1280–9000; underlay-сокет получает MSS-clamp (`snd_mss=1140` на
  узком пути вместо 1460).
- Подписки: `SubscriptionRecord` на каждую запись (url, разобранный документ,
  трафик, выбранный сервер, расписание обновления), отдельный блоб на запись с
  AAD по id, миграция старого снапшота, фон обновления через WorkManager:
  интервал провайдера 15 мин…7 дней (по умолчанию 12 ч) с джиттером ±10 %,
  backoff ошибок от 1 минуты до 24 часов.
- Автовыбор сервера: единый рейтинг «Отлично/Хорошо/Средне/Плохо»
  (задержка, стабильность, скорость), проверка всех серверов, Thompson bandit
  только задаёт порядок, health-монитор; белые списки — последнее средство или
  единый пул на мобильной сети (галочка `whitelistOnMobile`, по умолчанию
  включена), переоценка раз в минуту.
- Интерфейс: Aurora Glass (акценты cyan/violet/lime на глубоком фоне,
  стеклянные поверхности), системная/светлая/тёмная/AMOLED темы, мастер
  импорта из 3 шагов и быстрый выбор сервера.

### Десктопный клиент

Linux-клиент живёт в этом же workspace, в `crates/svwin-desktop`: демон
SOCKS5/TUN с HTTP-прокси, per-app маршрутизацией, супервизором и кэшем
подписок, CLI (`run`, `ping`, `bench`, `apps`, `hwid`, `control`) и опциональный
GUI на egui (`--features gui`, бинарь `svwin-desktop-gui`). Он использует те же
крейты ядра (`svwin-core`, `svwin-transport`, `svwin-proto` и др.).

## Цифры и замеры

Всё снято на release-сборке под AMD Ryzen 5 8400F (6C/12T), CachyOS; машина
общая, поэтому абсолютные числа сравнимы только внутри одного окна, а
отношения устойчивее абсолютов. У каждой строки указан стенд или команда.

| Метрика | Значение | Стенд / источник |
|---|---|---|
| relay, loopback | **199,9 MiB/s**; roundtrip 64 КиБ p50 **0,305 мс**, p99 **0,447 мс**; **2,98 мкс CPU/пакет** | `cargo bench -p svwin-bench --bench transport_stack -- relay_throughput`, 10 с прогрев + 30 с, ~6 ГиБ за прогон |
| UDP-батчи стека, in-memory 32×512 Б | **924 нс CPU/пакет**; раунд p50 **32,7 мкс**, p99 **60,6 мкс** | `cargo bench -p svwin-bench --bench stack_batching`, 4000 раундов, 5 чередующихся прогонов |
| VLESS Vision, loopback | **840 мкс CPU/МиБ** на 1 соединении (16 МиБ duplex, 8 КиБ буфер); **1,50 мс/МиБ** на 8 соединениях; **~1,57 мс/МиБ** на 64 | `bench_loopback_throughput` в `crates/svwin-core/src/outbound/vless/bench_wake.rs`, release без LTO |
| Download, живой сервер США | **34,3 Мбит/с** против **32,9** у Xray 26.10.31; CPU **2,50** против **6,56 мс/МиБ**; TTFB p50 **148** против **421 мс** | VLESS+REALITY+Vision, 8 МиБ, 5 раундов × 4 скачивания |
| RSS в том же окне | **11,8 МиБ** (HWM 12,6) против **32,7** (HWM 35,1) у Xray | `/proc/<pid>/status` после прогрева |
| Download, loopback против Xray REALITY+Vision | **10 228 [9 492–11 150] Мбит/с** против **8 012 [7 478–8 410]**; CPU **67,9** против **84,6 мкс/Мбит** | локальный Xray-сервер, один прогон, медиана |
| Upload CPU, 20 МиБ POST | **572 мкс/МиБ** при `TCP_NOTSENT_LOWAT = 1 МиБ` (32 КиБ: 1026; Xray в том же окне 474–535) | schedstat, FI-сервер, VLESS+REALITY+Vision |
| 15-минутный soak | RSS **24,7 → 24,9 МиБ** (HWM 26,9), PSS 20,5; fd 99 → 94; ≤8 потоков; **~153 MiB/s** down и up; TTFB p50 **2,2 мс** | `scripts/bench/local-soak.py`, 900 с, 40 download + 8 upload, обрывы сокетов и рестарты сервера |
| A/B soak против Xray-клиента | RSS **22,0** против **46,3 МиБ** (×2,10); потоки 8 против 18; fd 55 против 95; CPU 19,7 % против 27,1 %; TTFB p50 2,5 против 2,9 мс | 3 раунда × 60 с, чередование |
| TUN на живом сервере | WAN-предел **36–72 Мбит/с** по окнам; MTU 1500 по умолчанию; MTU 9000 проверен: p99 **89 мс**, 0 потерь UDP/NTP, +3–4 МиБ RSS | `scripts/bench/tun-e2e.sh`, netns + veth, FI-сервер |
| Rust-тесты | **2789 passed, 0 failed, 152 ignored** (замер до добавления десктоп-крейта) | `cargo test` по крейтам, 2026-12-17 |
| Kotlin/JVM-тесты | **737 тестов в 83 сьютах**, 0 failures/errors/skipped | `./gradlew --offline :app:testDebugUnitTest` |
| Код | **9 крейтов в `crates/` (8 в workspace + spike `svwin-reality-poc`), 294 Rust-файла, 297 037 строк**; Android: **195 Kotlin-файлов, 35 634 строки** (111 основных + 84 тестовых) | `find crates -name '*.rs' \| wc -l`, `wc -l` |
| Тестовые файлы | **183** Rust-файла с тестами (в том числе 52 интеграционных набора и 29 бенчмарков), **84** Kotlin-тестовых файла | аннотации `#[test]`/`#[tokio::test]` в `crates/`, `find android/app/src/test -name '*.kt'` |
| JNI | **17** экспортируемых символов, `arm64-v8a`, выравнивание под 16-КиБ страницы | `scripts/check-jni-libs.sh --strict` |
| Конфигурация сборки | edition 2024, rust-version 1.91; release: fat LTO, 1 codegen unit, `panic = "abort"`; android-release: `panic = "unwind"` | `Cargo.toml` |
| Зависимости | rustls 0.23.48, shaped-rustls 0.23.4600, quinn 0.11.12, smoltcp 0.14.0, tokio 1.54.1, io-uring 0.7.17, aws-lc-rs 1.19.0, ml-dsa 0.1.3 | `Cargo.lock` |

## Структура репозитория

| Путь | Назначение |
|---|---|
| `crates/svwin-transport` | TUN, userspace netstack (`smoltcp`), buffer pools, `io-uring` data plane, pacing/regime, fragment, DNS, sniff, TLS/REALITY, WireGuard, GSO/zero-copy |
| `crates/svwin-core` | Оркестрация туннеля, маршрутизация, relay, mux/XUDP, исходящие протоколы, автовыбор, health, QUIC-сессии |
| `crates/svwin-proto` | Модели конфигов и протоколов VLESS/VMess/Trojan/Shadowsocks и др. |
| `crates/svwin-jni` | JNI-мост Android ↔ Rust |
| `crates/svwin-subscription` | Загрузка и разбор подписок, meta-параметры, конвертация конфигов, редакция секретов |
| `crates/svwin-identity` | HWID и метаданные устройства |
| `crates/svwin-bench` | Criterion-бенчмарки и стенды пакетного пути |
| `crates/svwin-desktop` | Linux-клиент: демон SOCKS5/TUN, HTTP-прокси, per-app, CLI и опциональный egui-GUI |
| `crates/svwin-reality-poc` | Отдельный spike-крейт REALITY-клиента на `shaped-rustls` (вне workspace) |
| `android/` | Kotlin/Compose-приложение, `VpnService`, ресурсы и иконки |
| `contracts/` | JNI-контракт (`jni.md`) и таблицы редакции диагностики (fuzz-паритет) |
| `scripts/` | Сборка и проверка Android-релиза/APK, устройство, бенчмарки, JNI/подпись/секреты |

## Сборка и проверка

```bash
cargo check --workspace --locked
cargo test --workspace --locked
cargo clippy --workspace --all-targets -- -D warnings

cd android
./gradlew :app:testDebugUnitTest --offline

# релизная arm64-сборка и подпись APK
SVWIN_KEYSTORE=~/.svwin/svwin-release.keystore.new \
SVWIN_KEYSTORE_PASS_FILE=~/.svwin/keystore.new.pass \
scripts/release-apk.sh
```

## Тесты и проверки

В репозитории 183 Rust-файла с тестами (юнит/интеграционные/fuzz-наборы; из
них 52 файла в `tests/` и 29 бенчмарков) и 84 файла JVM-тестов Kotlin;
основные группы:

- `crates/svwin-core/tests/` — relay, mux-бюджеты и память, router, bandit,
  шифрование VLESS против Xray, конкурентная конфигурация;
- `crates/svwin-transport/tests/` — userspace-стек, TCP/UDP, pacing/regime,
  fragment, DNS/parity, REALITY/TLS, WireGuard, GSO/zero-copy;
- `crates/svwin-proto/tests/`, `crates/svwin-jni/tests/`,
  `crates/svwin-subscription/tests/` — модели протоколов, JNI-граница,
  redaction/fuzz-паритет, подписки и share-ссылки;
- `crates/svwin-desktop/tests/` — CLI, TUN, socks5/http-прокси, per-app,
  супервизор, кэш подписок;
- `crates/svwin-bench/tests/`, `crates/svwin-bench/benches/` — бенчмарки и
  стенды пакетного пути, mux, relay, DNS, sniff, QUIC congestion control;
- `android/app/src/test/` — JVM-тесты Kotlin: redaction и её паритет с Rust,
  deep-link/импорт, DataStore/настройки, SessionGuard, VPN-сессия, IPv6/MTU,
  health-check, split tunneling, рейтинг серверов, UI-модели.

```bash
# Rust: юнит + интеграционные + fuzz-наборы
cargo test --workspace --locked

# Kotlin/JVM
cd android && ./gradlew :app:testDebugUnitTest --offline

# статические гейты
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo deny check
./scripts/check-secrets.sh
./scripts/check-jni-libs.sh --strict
```

CI (`.github/workflows/ci.yml`) прогоняет оба набора: Rust (fmt, clippy,
`cargo test --workspace`, `cargo deny`, секреты, JNI-символы) и Android
(`testDebugUnitTest assembleDebug lintDebug`).

## Возможности

- VLESS (XTLS-Vision, REALITY), VMess, Trojan, Shadowsocks (AEAD/2022),
  Hysteria2, TUIC v5, AnyTLS, naive, WireGuard, ShadowTLS v3, mKCP.
- Транспорты: TCP, WebSocket, gRPC, HTTPUpgrade, XHTTP (h1/h2), mKCP, QUIC.
- TUN/VpnService без tun2socks и локального SOCKS; IPv4/IPv6, авто-MTU и
  MSS-clamp для мобильных сетей, переключение Wi-Fi ↔ сотовая сеть.
- DNS UDP/TCP/DoH, sniffing, geoip/geosite, split tunneling по приложениям,
  исключения для локальной сети.
- Импорт подписок (несколько записей), QR, deep-link и share, редакция
  секретов в логах, журнал подключений с уровнями и очисткой.
- Системная/светлая/тёмная/AMOLED темы, виджет и плитка быстрых настроек.

## Лицензия

Проект распространяется по лицензии **Apache License 2.0**. Полный текст — в
файле [LICENSE](LICENSE). Сторонние библиотеки распространяются под своими
лицензиями (см. `Cargo.lock` и метаданные крейтов).
