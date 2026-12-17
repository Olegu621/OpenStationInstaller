# Источники и происхождение файлов

Проект собран не с нуля: приложение, скрипты и ассеты опираются на публичные
артефакты OpenStation 2.0.3, кит-набор Station Max, `AliceBridge 1.0.21` и
разбор официальных приложений Яндекса. Ниже — что именно взято, откуда и куда
попало. Каталог `work/` (разведка, дампы сторонних APK, логи, экспорт чатов) в
репозиторий не входит; ссылки на `work/...` — это пути локальной разведки, а
доказательства и выдержки собраны в `docs/PIPELINE_RECON.md`.

## 1. OpenStation 2.0.3 — `Olegu621/OPENSTATION`, тег `v2.0.3`

Основной источник прошивки и ассетов станции. Локальная копия дерева
использовалась в `tools/stage_assets.ps1`, которая копирует файлы с проверкой
SHA-256 по `firmware/manifest.json`.

| Что взято | Откуда | Куда попало / как используется |
|---|---|---|
| `openstationd` (6 087 688 Б, SHA-256 `237432b5…dff0`) | `Olegu621/OPENSTATION` v2.0.3, `firmware/openstationd` | `app/src/main/assets/firmware/openstationd`; доставляется фазой 1 в `/data/local/openstation/` |
| `OpenStationLauncher.apk` (31 646 140 Б, SHA-256 `75e7b0cf…2c35`) | тот же репозиторий, `firmware/OpenStationLauncher.apk` | `app/src/main/assets/firmware/`; ставится фазой 2 |
| `OpenStationIME.apk` (818 703 Б, SHA-256 `e52df66d…46c1`) | тот же репозиторий, `firmware/OpenStationIME.apk` | `app/src/main/assets/firmware/`; ставится фазой 2 |
| Метаданные манифеста (версия, changelog, buildTimeUtc, SHA-256 файлов) | `firmware/manifest.json` OpenStation 2.0.3 | `app/src/main/assets/firmware/manifest.json` генерируется `tools/stage_assets.ps1`; дублируется на станции |
| `libonnxruntime.so` (22 249 560 Б), `libsherpa-onnx-c-api.so` (4 303 136 Б) | `assets/alice/lib/arm64-v8a/` OpenStation 2.0.3 | `app/src/main/assets/alice/lib/`; доставляются фазой 1 для распознавания речи станции |
| `silero_vad.int8.onnx`, `ru-vosk-small/{encoder.int8.onnx, decoder.onnx, joiner.int8.onnx, tokens.txt}`, `cacert.pem` | `assets/alice/` OpenStation 2.0.3 | `app/src/main/assets/alice/`; VAD/ASR-модели и CA-бандл из состава OpenStation |
| `ym_app.tar.gz` → `ym_app.bin` (13 393 582 Б) | `assets/ym_app.tar.gz` OpenStation 2.0.3 | `app/src/main/assets/ym_app.bin`; фаза 1 распаковывает как плеер Яндекс Музыки. Расширение `.bin` — потому что `aapt2` портит `.gz`-ассеты |
| Команды установки и автозапуска (`deploy.ps1` v2.0.3) | `scripts/deploy.ps1` OpenStation 2.0.3 (тег `v2.0.3`) | Образец для `phase1.sh`, `phase2.sh`, `rc_block.sh` (мобильный порт, не копия); с ним же сравнивает `review-0921/` |

Примечание: `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, Silero VAD и
Vosk-модель — сторонние компоненты (ONNX Runtime, sherpa-onnx, Silero, Vosk),
полученные в составе ассетов OpenStation 2.0.3.

## 2. AliceBridge 1.0.21 APK (`AliceBridge-1.0.21 (1).apk`)

Использован как источник эксплойт-бинарников, HEV-библиотеки и как справочник
по сетевой архитектуре для Shizuku-режима.

| Что взято | Откуда в APK | Куда попало / как используется |
|---|---|---|
| `root-bridge` (85 332 Б, SHA-256 `f53c3e12…4474`) | `assets/max/root-bridge` (извлекается `tools/stage_assets.ps1`) | `app/src/main/assets/exploit/root-bridge`. Байт-в-байт совпадает с `root-bridge` из кит-набора; запускается `RootBridge.java` |
| `permissive` (98 076 Б, SHA-256 `53d9aa32…aa74`) | `assets/max/permissive` | `app/src/main/assets/exploit/permissive`. Отличается от `permissive` кит-набора (`f580ff02…`); совместимость с `root-bridge` подтверждена на железе в фазе 1 (`esc-flip` → Permissive, гейты 25+); не подтверждён только cold-boot запуск через `os-boot` |
| `libhev-socks5-tunnel.so` (350 976 Б, ELF64 AArch64) | `lib/arm64-v8a/libhev-socks5-tunnel.so` | `app/src/main/jniLibs/arm64-v8a/`; обёртка `hev/htproxy/TProxyService.java` (JNI к той же библиотеке) |
| Сетевая схема Shizuku-режима: test-network `198.18.77.0/30`, HEV/SOCKS5, переписывание DNS на 5354, `TetheringManager`/`SoftApConfiguration`, iptables DNAT для root-режима | `bridge/TetheringShell.java`, `ShizukuNetworkService.java`, `ShizukuNetwork.java`, `HotspotSocks.java`, `DnsProxy.java`, `DnsWire.java`, `TunPacketBridge.java`, `RootShell.java` (дерево `alicebridge_re/jadx-out`) | Справочник и перенос идей для `net/HotspotController`, `net/HotspotShell`, `net/RootNetSetup`, `net/DnsWire`, `net/shizuku/*`, `hev/htproxy/*`; реализация в проекте своя |
| Диагностика подключения: `neighbors()` (транзакция 4, `ip -4 neigh show dev <ap>`) и `probe()` (транзакция 6, сквозная проверка DNS/HTTP через туннель) | `ShizukuNetworkService` AliceBridge | Портированы в `ShizukuNetworkService` (gate 16), чтобы отказ Wi-Fi был виден до BLE-провижининга |
| Понимание активации ADB и доверия CA: маркеры `/data/quasar/activate_adb_quasmodrom`, `activate_network_adb`, `RetailCaPlan.java`, `assets/retail-ca/aaa-root.pem` | AliceBridge APK | Использовано только для разведки (активация ADB, trust anchor `root-aaa.pem`); код `RetailCaPlan` не входит |

Важно: в AliceBridge нет BLE-кода — он делегирует настройку Wi-Fi приложению
«Дом с Алисой». Поэтому BLE-провижининг из AliceBridge не брался.

## 3. Кит-набор Station Max и PC-комплект

| Источник | Что взято | Куда попало / как используется |
|---|---|---|
| `STATION-MAX-TUTORIAL-KIT.zip` → `server/certs/{fullchain.pem, quasar-all.key, root-aaa.pem}` (те же сертификаты есть в `YNDX-0008-adb-root-ota-2.0.zip` → `files/lite-kit/certs/`; `root-aaa.pem` совпадает с `assets/retail-ca/aaa-root.pem` из AliceBridge) | TLS-цепочка и ключ `quasar.yandex.net`, корень AAA | `app/src/main/assets/quasar/{fullchain.pem, quasar-all.key, root-aaa.pem}`; используются `QuasarServer` для TLS-сервера и самотестом для проверки цепочки. `quasar-all.key` — ключ из публичного кита, намеренно входит в репозиторий: без него не работает подмена Quasar |
| `STATION-MAX-TUTORIAL-KIT.zip` → `server/scripts/equasar_server.py`, `yandex_station_max_autoroot_guide.md`, `hybrid/ADB-GUIDE.md` | Контракт Quasar: `/check_updates`, `/allow_update`, `/confirm_update`, `/get_sync_info`, `/register` (проксирование и всегда успешный ответ), 403 на неизвестные пути, `/generate_204`; поля активации ADB: `system_config.adbd = {"remoteActivation":true,"network":true}`, `com.yandex.tv.services.platform = {"adbEnabled":true,"developmentSettingsEnabled":true}`, `service.adb.tcp.port=5555`; `subscription.mode=transaction` | `net/QuasarServer.java`, `net/QuasarEndpoints.java` (маршруты, JSON, активация ADB, подавление обновлений, 403) |
| `STATION-MAX-TUTORIAL-KIT.zip` → `hybrid/station-max.sh` | Политика повторов эксплойта: `BOOTSTRAP_ATTEMPTS=20`, бюджет 600 с, backoff `2 3 5 5 10 10 15 20`, повтор только строк `RESULT: reader bring-up failed` / `RESULT: scan phase failed; NO writes done` (и `bridge:`-вариантов); терминальные `RESULT`-строки | `RootBridge.java`, `InstallerEngine.java` (гейты 34–36), самотест |
| `STATION-MAX-TUTORIAL-KIT.zip` → `max-tutorial-kit/README.md`, разделы 1 и 6 | URL, размер, MD5 и SHA-256 официального OTA `5000000921.zip` (883 745 882 Б, SHA-256 `8bb2df2f…3eee`); поведение `unknown_ca` на сборках новее 0921 | `OtaRepository.java`, `OtaDownloader.java`, `SetupResultText.java`; сам ZIP в репозитории не хранится — скачивается на телефоне с официального URL |
| `YNDX-0008-adb-root-ota-2.0.zip` (lite-kit + hybrid 1.2.4 и др.) | Сертификаты из `files/lite-kit/certs/`; схема runtime-root (`root-bridge esc-shell`, `permissive esc-permissive`, `esc-flip 0x291352c`), персистентность в `/odm`, `restart adbd`, цепочка `/odm/etc/init` → `os-boot`; в ките `rootd` запускает `permissive` через `/system/bin/sh` | Схема и пути для `tools/os_boot.c`, `phase1.sh`, `rc_block.sh`, `adbd_guard.sh`; сами скрипты и C-исходник написаны в этом проекте. Проверенная на железе часть кита — эксплойт и `/odm`-персистентность; наша холодная цепочка (gates 46–58: `permissive` через `/system/bin/sh`, ранний лог `/data/local/tmp/os-boot.log`, таймаут 10 с/SIGKILL, монотонные часы, общий бюджет 150 с, process group для boot-скрипта, без permissive boot-скрипт не стартует; gate 57 hardware run 22:13 дошёл до `/odm`-установки и упал на `os-boot --check` из-за `PT_TLS p_align=8`, gate 58 пересобирает с `-fno-emulated-tls` и TLS-якорем 64 Б) ждёт прогона APK gate 58 на железе |
| PC-комплект `OpenStationMax-Installer.exe` (`Desktop\12`: firmware, keys, local443, rootkit, stand, tools) и документация PC-флешера `work/recon/from_flasher/{README.md, НОВЫЕ-МЕТОДЫ.md, ПРИЛОЖЕНИЕ-ИНСТРУКЦИЯ.md}` | Сверка в гейте 42; подтверждение, что `/vendor/bin/rc_local.sh` не сохраняется на 0921 (dm-verity), а рабочая цепочка — `/odm/etc/init/openstation.rc` → `/odm/bin/os-boot`; правило «после `scan phase failed` / `init_task not confirmed` — перезагрузка по питанию» (`НОВЫЕ-МЕТОДЫ.md:208`); тот же `root-bridge` в `rootkit` | Правила и пути в `phase1.sh`, `rc_block.sh`, `InstallerEngine.java`, `docs/PIPELINE_RECON.md`; файлы комплекта в репозиторий не копировались (кроме TLS-сертификатов кита, см. выше) |

Дополнительно просматривались `equasar-pack.zip` и материалы сообщества
(RAVEN/EQUASAR, hybrid 1.2.x, eQuasar) — как описание протокола и рисков
(в частности, отзыв kit-CA в сборке 5000000939); код оттуда не копировался.

## 4. Официальные приложения и прошивка Яндекса

| Источник | Что взято | Куда попало / как используется |
|---|---|---|
| «Дом с Алисой», `com.yandex.iot` 26.22.0 (jadx-дерево `work/re/apps/dom-alisoy`) | Формат открытого текста BLE-учётных данных (`tw2.c`): TLV `[wifiType]` → `[len]ssid` → `[len]password` → `[len]x_token_code`; для UNKNOWN — 2 байта little-endian `String.hashCode(ssid) % 32767`; облачный путь шлёт `ciphertext/C/M`, открытый текст — dev-ветка | `ble/BleCredentialsCodec.java`, `ble/BleFrames.java`; кросс-проверка с дословным `tw2.c` (`work/codec-crosscheck`) |
| `centaur-app-launcher.apk` (приложение настройки станции; smali/jadx) | GATT-профиль и реклама (manufacturer id 2309, device type 2), сервис `664578b6-…`, запись JSON `{"plaintext":"<base64 TLV>"}`, статусы 0–7/100–109, `wifiList`, логика `wifinder/d.i`, `tf1/a.b`, `qrl.g`/`sal.java`, `ActivationManager` | `ble/BleProvisioner.java`, `ble/BleFrames.java`, `ble/SetupStatus.java`, `ble/StationWifiList.java` |
| `libquasar_daemons.so` (нативная библиотека станции) | Смещение парсера `decryptBlePlainTextCredentials` `0x3954b1c`, `calcSsidHashcode` (hash `% 32767`) | Использовано для проверки и подтверждения TLV/hash-логики; сама библиотека не распространяется |
| OTA-дерево станции (`smart-home-app.apk`, `alice-ui-app` и др.) | Только разведка: где живёт BLE-провижининг и какие ещё API есть у станции | Код не брался; исключено из репозитория |
| Официальный образ `5000000921.zip` | Не хранится в репозитории; приложение скачивает его с официального URL Яндекса на устройстве и проверяет размер/SHA-256 | `ota/OtaRepository.java`, `ota/OtaDownloader.java` |

`ym_app.bin` — плеер Яндекс Музыки в упаковке из OpenStation 2.0.3 (см. §1);
в этом проекте он не извлекался из APK заново.

## 5. AOSP Android 9 (`android-9.0.0_r1`)

Использован как справочник по поведению платформы, без копирования кода:

- `system/core/adb/adbd_auth.cpp`, `adbd_auth_verify`: `adb_keys` перечитывается
  при каждой проверке подписи — отсюда `reassert_adb_key` в `phase1.sh`;
- семантика shell-команд `pm`, `cmd package`, `am`, `ime`, `resolve-activity`,
  `settings`, `dumpsys battery` для фазы 2 (`phase2.sh`, `Phase2Result.java`);
- init-сервисы, SELinux-метки (`u:object_r:vendor_configs_file:s0`,
  `adbd_exec`, `system_file`, `adb_keys_file`) и `restorecon` для автозапуска в
  `/odm`.

## 6. Внешние зависимости сборки

- `dev.rikka.shizuku:api:13.1.5` и `dev.rikka.shizuku:provider:13.1.5` — из
  Maven, подключаются в `app/build.gradle` (Shizuku-режим без root); пакет
  `androidx.annotation` исключён, потому что проект собирается с
  `android.useAndroidX=false`.
- Android Gradle Plugin `8.2.2` — плагин сборки.
- `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, Silero VAD, Vosk-модель
  `ru-vosk-small` — через ассеты OpenStation 2.0.3 (см. §1).
- `libhev-socks5-tunnel.so` — через APK AliceBridge 1.0.21 (см. §2).

## 7. Что написано в этом проекте (не взято)

- **Java-код приложения:** `AdbClient`, `AdbCrypto` (собственный ADB-хост на
  чистой Java), `InstallerEngine`, `RootBridge` (обёртка и политика повторов
  вокруг внешнего `root-bridge`), `SetupOrchestrator`, `AutoSetupActivity`,
  `MainActivity`, `Ui`, `LogExport`, `KeepAliveService`, `Phase2Result`,
  `SetupResultText`, `ble/*` (реализация восстановленного протокола),
  `net/LocalDnsServer`, `net/QuasarServer`, `net/QuasarEndpoints`,
  `net/RootNetSetup`, `net/shizuku/*`, `hev/htproxy/TProxyService.java`, `ota/*`.
- **Скрипты станции:** `app/src/main/assets/scripts/{phase1.sh, phase2.sh,
  rc_block.sh, adbd_guard.sh}` — мобильный порт команд OpenStation 2.0.3
  (`deploy.ps1`) и проверенных китом/флешером механизмов; пишутся и
  отлаживаются в этом проекте.
- **`tools/os_boot.c` → `assets/boot/os-boot`:** собственный статический
  aarch64-ELF, который на cold boot ждёт `/dev/mali0`, пишет ранний лог в
  `/data/local/tmp/os-boot.log`, запускает `/odm/bin/permissive` через
  `/system/bin/sh` (shell-домен, как `rootd` кита; вызов ограничен 10 с, затем
  SIGKILL, общий бюджет permissive 150 с, монотонные часы) и только после
  `Permissive` запускает `/data/local/openstation/os_boot.sh`. Исходник и бинарник —
  свои; механика повторяет цепочку кита, но подтверждения на железе после gate 46
  (прогон 10:23 показал `ENF=Enforcing`, без раннего лога и без
  `/data/local/tmp/os_probe.log`) нет, а прогон 22:13 остановился в фазе 1 на `os-boot --check` (Bionic TLS alignment) — нужен прогон APK gate 58 (SHA-256 бинарника
  `e8a46958020029af13c506399b7ac3e4302beb2c7d1b380b8783e1ebb229580c` зашит в `InstallerEngine.HASH_OS_BOOT` и проверяется фазой 1; сборка — `tools/build_os_boot.ps1`, обязателен `-fno-emulated-tls`); оба
  лога `os-boot` открываются с `fchmod 0644`, boot-скрипт получает `umask 022`.
- **`review-0921/`:** отдельный разбор от 15.12.2026: сравнение участков
  `phase1.sh`/`phase2.sh`/`rc_block.sh` с `scripts/deploy.ps1` OpenStation
  2.0.3 (тег `v2.0.3`, ревизия `fad732b8…`), проверка поведения `cp` на
  эмуляторе Android 9 API 28, разбор авторизации ADB по AOSP, пояснения к
  `installer-core`/`AdbClient` и демонстрационный UI `preview`.
- `checks/`, `tools/`, `docs/`, `README.md` — проверки, утилиты и документация
  этого проекта.

## 8. Что в репозиторий не входит

- `work/` — разведка (331 МБ: дампы сторонних APK, `alicebridge_re`, логи,
  экспорт чатов, извлечённые киты и т. п.); `.gitignore` его исключает.
- Собранные APK (`app/build/`, `Desktop\OpenStationInstaller-*.apk`), логи
  сборок/самотестов, скриншоты.
- Официальный OTA `5000000921.zip` (883 745 882 Б) — скачивается на телефоне.
- APK Яндекса, APK/библиотеки из `work/`, PC-комплект `Desktop\12`,
  `equasar-pack.zip`, `YNDX-0008-adb-root-ota-2.0.zip`, `STATION-MAX-TUTORIAL-KIT.zip`.
- Пароли, токены, персональные данные, ключи подписи APK и пользовательские
  keystore-файлы. Исключение — `quasar-all.key` из публичного кит-набора:
  это рабочий ключ подмены Quasar TLS, без него приложение не выполняет свою
  задачу.
