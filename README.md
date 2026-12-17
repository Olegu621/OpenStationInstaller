# OpenStation Installer

Android-приложение (`dev.openstation.installer`), которое превращает сброшенную
Yandex Station Max в станцию с OpenStation 2.0.3 — без ПК, роутера и ручных
ADB-команд. Всё делает телефон: точка доступа, локальный DNS, поддельный сервер
Quasar с настоящим сертификатом, BLE-провижининг станции, установка OTA 0921,
включение ADB, root и установка OpenStation.

Происхождение исходников, ассетов и сторонних компонентов (что взято из
OpenStation 2.0.3, кит-набора Station Max, AliceBridge 1.0.21 и разбора
официальных приложений): [SOURCES.md](SOURCES.md).

**Актуальная сборка (17.12.2026):** `Desktop\OpenStationInstaller-1.0.0-gate58.apk`
(99 341 550 Б, SHA-256 `7748942fe104c8e63661c83893c36659c1fb2fd540fac273a293043d32e33363`).
Последний железный прогон — 22:13 (лог `OpenStation-20261217-221302.txt`): станция
прошла OTA 0921, root и permissive, но фаза 1 остановилась на `os-boot --check` —
Bionic отклонил статический `os-boot` из-за `PT_TLS p_align=8` (нужно ≥64). Поэтому
лаунчер OpenStation не открылся; это исправлено в gate 58 (пересборка `os-boot` с
`-fno-emulated-tls` и 64-байтным TLS-якорем, проверка `PT_TLS p_align >= 64` в
самотесте). Gate 47–58 на железе полностью ещё не подтверждены — нужен прогон APK
gate 58 на сброшенной станции. Протокол и маркеры — `docs/HARDWARE_TEST.md` §12–23.

## Что уже реализовано

- **BLE-провижининг** (`ble/BleProvisioner`): скан advertisement'ов с
  manufacturer id 2309 / device type 2, GATT-сервис `664578b6-…`, запись
  `{"plaintext":"<base64 TLV>"}`, приём статусов 0–7/100–109. Внутри base64 —
  компактная TLV-запись, которую разбирает нативный
  `decryptBlePlainTextCredentials` станции (смещение `0x3954b1c` в
  `libquasar_daemons.so`; тот же формат строит официальное приложение в
  `tw2.c`): `[wifiType]` → для WPA/OPEN `[len]ssid` → `[len]password` →
  `[len]x_token_code`; для `UNKNOWN` вместо SSID идут 2 байта little-endian
  `String.hashCode(ssid) % 32767`. Это **не protobuf** — прежняя
  proto3-запись давала на железе `100 STARTED` → `1 SOMETHING_WENT_WRONG`.
  Кодек и фрейминг проверены самотестом (`ble/BleSelfTest`, golden-векторы TLV).
- **Точка доступа** (`net/HotspotController` + `HotspotShell`): root-путь через
  `app_process`, SoftAP 2.4 ГГц WPA2, интернет телефона раздаётся клиентам.
  Без root — Shizuku-путь (`net/shizuku/*`): user service создаёт тестовую сеть
  198.18.77.0/30, поднимает SoftAP, HEV/SOCKS-туннель и подсовывает станции DNS
  `198.18.77.2`; нужен Android 13+ и arm64.
- **Локальная сеть для станции** (`net/RootNetSetup`): iptables DNAT
  station:53 → gateway:5354 (любой адрес), :80/:443 → gateway:8080/8443 только для
  трафика на сам шлюз — остальной интернет станции проходит насквозь; IPv4 forwarding.
- **DNS** (`net/LocalDnsServer`): UDP+TCP, хайджек `quasar.yandex.net`,
  `quasar.yandex.ru`, `scbh.yandex.net`, `updater.mobile.yandex.net`,
  `quasar.s3.yandex.net`, `cdnragrcyui4owdlxwfs.svc.cdn.yandex.net`,
  `oauth.yandex.ru`, `login.yandex.ru`, `mobileproxy.passport.yandex.net`
  (A → IP точки доступа, AAAA → пусто), остальное — в реальный upstream (интернет
  через телефон).
- **Поддельный Quasar** (`net/QuasarServer`): TLS с сертификатом
  `quasar.yandex.net` из кит-набора (публичная цепочка Comodo, станция доверяет
  без патча CA), `/check_updates`, `/allow_update`, `/confirm_update`,
  `/get_sync_info` с включением ADB (`remoteActivation`, `network:true`,
  `com.yandex.tv.services.platform` `adbEnabled/developmentSettingsEnabled`),
  раздача ZIP с Range/206; `/register` всегда отвечает `allvalid`, хосты
  паспорта и телеметрия обслуживаются локально, неизвестные пути Quasar — TLS-прокси
  на upstream с локальным JSON-fallback (S3 и updater не проксируются),
  `/tv/api/v4/.../settings` переписывается (`adb_enabled=1` и др.). Плюс: `X-Start-Time` на `/generate_204` (станция ставит
  часы по этому эндпоинту), подавление апдейта для станции, уже стоящей на 0921 или
  на другой платформе, PKCS12-хранилище (на Android нет JKS).
- **Прошивка** (`ota/OtaRepository`, `ota/OtaDownloader`): скачивание официального
  `5000000921.zip` (883 745 882 Б, SHA-256 `8bb2df2f…`) с докачкой, проверкой
  размера и SHA-256, маркер `.verified`; импорт через SAF.
- **Оркестратор** (`SetupOrchestrator`) и UI (`AutoSetupActivity`): автоопределение
  режима (root через `su` или Shizuku), стадии HOTSPOT/SERVERS → BLE → WAITING_OTA
  → ADB → INSTALL, вайклок, foreground service, отмена с полной уборкой.
  Экран — одна кнопка «Настроить станцию»: точка доступа всегда называется
  «OpenStation», пароль генерируется на каждый запуск и не редактируется
  (полей SSID/пароля в UI нет); если прошивка не скачана, кнопка сначала
  скачивает её и сама продолжает настройку.
- **Установка** (`InstallerEngine`, существовавший): ADB-хост, эксплойт
  root-bridge/permissive (0921, ядро 4.9.113), фаза 1 (персистентная `/odm`-цепочка
  холодной загрузки: init-rc → `/odm/bin/os-boot` → permissive → `os_boot.sh` /
  `rc_block.sh` с автозапуском `openstationd` и ADB-сторожем), ребут, фаза 2
  (OpenStation 2.0.3).
- **Самотест на устройстве** (`DeviceSelfTestActivity`): BLE-кодек (TLV
  golden-векторы), DNS, маршруты Quasar, OTA Range и проверка цепочки
  сертификатов против `root-aaa.pem`; запуск
  `adb shell am start -n dev.openstation.installer/.DeviceSelfTestActivity`.

## Сборка

```bat
D:\Android\claude-ds\env.cmd
start /low /wait /b gradle --console=plain -q :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk` (~99 МБ, бо́льшая часть — ассеты
Алисы/эксплойта).

## Порядок работы на железе

См. `docs/HARDWARE_TEST.md`. Кратко: телефон с root (`su`) или Shizuku
(Android 13+, arm64, запущен и выдан доступ), мобильный интернет,
скачанная/импортированная прошивка 0921, сброшенная станция Max рядом.
Дальше — «Автонастройка» в приложении.

## Статус

- Волны 2–4 и аудиты: root- и Shizuku-режимы собраны; gate 12 по всему дереву
  (`BUILD SUCCESSFUL`, компиляция всех правок) и on-device самотест на эмуляторе
  (API 28) — `SELFTEST RESULT: PASS`: DNS, маршруты Quasar (`/get_sync_info`,
  `/check_updates`, s3 → 403, `/generate_204`), OTA Range и цепочка против
  `root-aaa.pem` прямыми проверками подписей X.509 (blacklist эмуляторного образа
  остаётся INFO; саботаж с неверным якорем даёт FAIL). UI-гейтинг проверен:
  «Старт» заблокирован без root/Shizuku, статус объясняет причину. FGS на
  устройстве: во время ручного поиска `KeepAliveService isForeground=true`,
  после операции сервис снят (owner-refcount).
- Аудит движка установки закрыт: ADB-ключ публикуется в формате
  `android_pubkey` (524 Б, как `adb keygen`; харнесс 23 проверки + саботаж
  exponent/length → FAIL), `shell()` без exit-кадра возвращает −1, `CLSE` не
  считается подтверждением записи (fake-adbd харнесс 14 проверок), установка
  требует сборку 0921 и до ветвления `adbRoot`, провал permissive фатален, маркер
  попытки ставится после доставки эксплойта, фаза 2 проверяется по состоянию
  системы, `waitForBoot` пересканирует подсеть при смене lease (харнесс 11
  проверок), ручной адрес фильтруется `looksLikeMax`.
- Аудит оркестратора закрыт: старт/стоп AP, iptables, серверов и Shizuku
  сериализованы одним `RESOURCE_LOCK`; уборка снимает interrupt и джойнится до
  `onFinished`; смерть Shizuku замечается в ожидании OTA/ADB; вейклок 3 ч с
  продлением; FGS по владельцам (setup/ota/import/manual). Аудит манифеста:
  FGS берётся на UI-потоке, постоянный отказ Bluetooth/локации ведёт в настройки
  приложения, SAF-grant удерживается на время импорта.
- Закрыты находки аудитов: BLE (`ssid_hash_code % 32767`, watchdog 330 с, чтение
  wifiList до connect, `x_token_code`, отказ от повтора чанка после ошибки
  callback); OTA (импорт: хэш `.part` до замены; загрузка: `.bak`-защита и проверка
  после замены; строгий 200 с обязательным Content-Length и проверка диапазона 206;
  пречек места с учётом `.part`; отзывчивая отмена); сеть (gateway-scoped DNAT, локальный fallback/TLS-прокси для
  неизвестных путей Quasar, `X-Start-Time`, подавление апдейта); Shizuku (монитор живости/маршрута, fd PFD,
  неблокирующий stop); оркестратор (поворот во время импорта, ваклок загрузки,
  identity-CAS загрузчика, гейт Android 13).
- Gate 14–15 (2026-12-14): официальное приложение «Дом с Алисой» отреверсено
  (`work/re/apps/dom-alisoy`) — облачный путь шлёт только `ciphertext/C/M`
  (серверное шифрование с OAuth), открытый текст остаётся dev-веткой; формат
  открытого текста станции — TLV, не protobuf. Кодек переписан, UI сведён к
  одной кнопке с фиксированной точкой доступа «OpenStation»; сборка gate 15
  `BUILD SUCCESSFUL`, on-device `SELFTEST RESULT: PASS` (включая BLE-кодек).
- Gate 16 (2026-12-14): на железе станция приняла TLV (`status 100 STARTED`),
  но через ~43 с ответила `status 2 CANNOT_CONNECT_TO_THE_WIFI`. Все причины
  отказа станция сворачивает в один код, а ADB на этом этапе нет, поэтому
  добавлена диагностика до вовлечения станции: из эталонного AliceBridge
  портированы `neighbors()` (транзакция 4: `ip -4 neigh show dev <ap>`) и
  `probe()` (транзакция 6: сквозная проверка туннеля — DNS UDP+TCP через
  `198.18.77.2:53`, пустой AAAA, обычный DNS и HTTP `HEAD /generate_204` →
  `204`); `status()` теперь читает из Android реальный SoftAP-конфиг
  (`ap_ssid`/`ap_band`/`ap_security`/`clients`). Оркестратор логирует readback
  и результат пробы после `awaitShizuku()` (проба падает — прогон падает с
  понятной причиной) и раз в 5 с печатает изменения таблицы соседей во время
  ожидания BLE. Версия user service поднята до 1000004, чтобы Shizuku
  перезапустил процесс с новыми транзакциями. Сборка `BUILD SUCCESSFUL`,
  on-device `SELFTEST RESULT: PASS`; проверка на станции — следующий прогон.
- Gate 17 (2026-12-14): прогон gate 16 повторил `status 2` при зелёной пробе
  туннеля и верном readback точки. По smali 0921 (`tf1/a`, `wifinder/*`)
  `status 2` — это таймаут ожидания состояния станции с совпадающими SSID и
  типом защиты (матч срабатывает уже на AUTHENTICATING/SAVED, не только на
  COMPLETED): станция строит WifiConfiguration прямо из TLV (SSID + PSK),
  делает addNetwork/enableNetwork, а WRONG_PASSWORD/TIMEOUT/UNKNOWN
  сворачивает в тот же код. Добавлена телеметрия ассоциации: счётчики TUN-моста
  (`Shizuku: через туннель от станции N пакетов`) во время ожидания BLE, первый
  (даже пустой) снимок соседей, лог собственного `wifiList` станции (видит ли
  она «OpenStation»), и при отказе BLE — `apTelemetry()` (транзакция 7:
  sysfs-счётчики AP-интерфейса rx/tx/errors, `ip -4/-6 neigh`, отфильтрованные
  `dumpsys wifi`, `dumpsys tethering`, logcat hostapd/wpa_supplicant/AP-STA).
  Версия user service 1000005. Сборка `BUILD SUCCESSFUL`, on-device
  `SELFTEST RESULT: PASS`; диагностический прогон на станции — следующий.
- Gate 18 (2026-12-14): два прогона gate 17 упали ещё до Wi-Fi (GATT 62; затем
  таймаут чтения `wifiList` оставил очередь GATT занятой, и запись TLV
  отвергалась — единственный повтор через 150 мс не успевал). Исправлено:
  sysfs-счётчики читаются через `FileInputStream` (были пустыми), `shell()`
  сливает stdout параллельно с ожиданием процесса (dumpsys/logcat упирались
  в заполненную трубу и терялись), запись TLV ждёт освобождения очереди ATT
  с backoff до 12 с, попыток BLE-подключения 6, после отказа станции вся
  BLE-настройка повторяется до двух раз в пределах тех же 5 минут. `status()`
  дополнительно логирует `clientControl`, auto-shutdown, MAC-randomization и
  allow/block-списки SoftAP; `apTelemetry()` — `ip -s link`. Уточнена
  семантика `status 2` (матч на старте ассоциации) и формат `wifiList`
  (`[{"ssid","signal","secure"}]`). Версия user service 1000006. Сборка
  `BUILD SUCCESSFUL`, on-device `SELFTEST RESULT: PASS` (21 проверка, включая
  чтение sysfs и слив 200-КБ вывода `shell()` — оба места, которые молча
  ломались в прогоне gate 17).
- Gate 18b (2026-12-14): журнал теперь показывает, что станция делает после
  подключения, и сам ставит диагноз при отказе. `QuasarServer` и
  `LocalDnsServer` получили необязательный listener; оркестратор (root и
  Shizuku) пишет `Станция: GET /get_sync_info -> 200` и `Станция: DNS
  quasar.yandex.net (тип 1)`, по разу на уникальную комбинацию
  метод+путь+код / имя+тип. Чтение `wifiList` теперь отвечает, видит ли станция
  «OpenStation» в своём сканировании; при отказе join печатается одна строка
  `Shizuku: вердикт — …` (нет кадров / кадры без клиента / был AP-STA-CONNECTED
  и deauth / станция дошла до сети), а hostapd-окно logcat ограничено временем
  запуска точки, чтобы строки прошлых прогонов не искажали вывод. Мёртвая
  GATT-сессия (status 62/8) теперь тоже повторяется, до 3 проходов в пределах
  5 минут. Самотест проверяет срабатывание и дедупликацию listener'ов и фильтр
  лога (27 проверок, `SELFTEST RESULT: PASS`); чистый BLE-самотест гоняется и
  на host-JVM без Android-классов (совпадение SSID в `wifiList`). APK
  98 733 220 Б, SHA-256
  `f4913ea022d9eddd003ab0925aba4de0eaa772d478f9de1ead28f2470d86c57f`.
- Gate 19 (2026-12-14): по второму проходу smali/native установлено, что станция
  принимает две формы учётных данных и идёт по разным путям: WPA+SSID —
  прямой путь (сеть из TLV, `hidden=true`), UNKNOWN+хеш SSID — сеть берётся из
  собственного сканирования станции (`hidden=false`, тип защиты из scan entry;
  официальное приложение шлёт именно UNKNOWN+hash для видимой сети, а
  типизированную запись с SSID — только когда сеть помечена скрытой, `qrl.g`).
  Нативный парсер хранит
  хеш как беззнаковый 16-битный LE (`ldurh`), JNI читает его со знаком
  (`ldrsh`) — то есть `(short)(ssid.hashCode() % 32767)` совпадает со станцией
  (для «OpenStation» −24417 = `0xA09F`). Перед записью приложение до 30 с
  опрашивает `wifiList` станции: видит «OpenStation» → UNKNOWN+hash, не видит →
  WPA+SSID (отсутствие SSID в списке само является диагнозом радиоуровня),
  `secure=false` — предупреждение об открытой точке. Каждый повтор после
  отказа станции меняет форму, так что один прогон проверяет оба пути; статус
  логируется с временем после записи (<2 с — промах хеша, ~20–30 с — таймаут
  ассоциации), а `wifiList` продолжает читаться во время попытки подключения.
  Прочитанный у точки пароль сверяется с переданным (`ap_passphrase_match`) и
  при расхождении фактический пароль уходит станции; вердикт при отказе несёт
  форму и задержку статуса. Сборка `BUILD SUCCESSFUL`, on-device
  `SELFTEST RESULT: PASS` (28 проверок). APK 98 798 193 Б, SHA-256
  `cbed52431cc6587a8b18a8402d0f29f6eb8c8f05e104280c607f934425b2721c`.
- Gate 20 (2026-12-14): найдена и исправлена ошибка в wi-fi типе записываемой
  записи. Нативный парсер станции (`0x3954b1c`) декодирует байт типа как
  `OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4` и уже потом перекладывает его в
  protobuf-номера (`OPEN→2, WEP→0, WPA→1`); прежняя таблица в коде была
  protobuf-нумерацией, поэтому типизированная (WPA+SSID) запись уходила байтом
  `1` — станция строила конфигурацию **WEP** (key management NONE + WEP-ключи)
  и не могла подключиться к WPA2-PSK точке: это конкретная причина отказов
  gates 16–18 на типизированном пути. Исправлены константы кодека и
  эталонные векторы (`02047465737402707700`, `AgR0ZXN0AnB3AA==`, OPEN
  `0001610000`, токен `020474…`); самотест теперь проверяет и литеральные
  байты типа (0/1/2/3/4). Путь UNKNOWN+hash (байт 3) был корректен и не
  менялся. То же изменение выбирает WPA+SSID и тогда, когда станция видит точку,
  но помечает её `secure:false` (hash-путь построил бы из её scan-entry OPEN-сеть);
  вердикт при отказе теперь печатает и `secure`. Повтор переключается с WPA на
  UNKNOWN только если станция действительно видела SSID и не пометила точку
  открытой (та же проверка `preferHashPath`, что и в AUTO): иначе hash-путь без
  записи в её сканировании или с OPEN-записью невозможен, и повтор остаётся на
  WPA+SSID, не тратя попытку. Readback Shizuku теперь
  предупреждает и о режиме точки: `security 0` (без защиты) и `security 2/3`
  (WPA3) — типизированная WPA-запись всегда PSK и не совпадёт со сканом
  PSK_SAE/SAE, так что для WPA3 рабочий путь только UNKNOWN+hash. Перед записью
  журнал печатает `TLV: wire-тип 3 (UNKNOWN)…` / `wire-тип 2 (WPA)…` и первые
  байты записи — по этой строке следующий прогон на железе сам докажет, какой
  байт ушёл станции (пароль и токен в неё не попадают); самотест сверяет
  журнальный аксессор `tlvRecord` с теми же эталонными байтами, что уходят в
  запись, а сама полезная нагрузка собирается обёрткой того же массива записи
  (`plaintextJsonForRecord`), поэтому журнал и провод физически не могут
  разойтись. Дополнительно `work/codec-crosscheck/` сверяет кодек на хосте с
  дословной записью официального `tw2.c`: 5 типов × 5 SSID (включая кириллицу)
  × 4 пароля × 3 токена = 300 случаев, 0 расхождений; независимый декодер
  `work/codec-crosscheck/StationView.java`, написанный по смещениям нативного
  парсера, читает обе производственные записи (`type=3 hash=-24417 …` /
  `type=2 ssid=OpenStation …`, все поля сходятся); саботаж (копия кодека с
  прежним `WPA=1`) роняет самотест на `wire type of WPA`, текущие исходники —
  `OK`. Сборка `BUILD SUCCESSFUL`, on-device `SELFTEST RESULT: PASS`
  (28 проверок; после чистой установки без скачанной прошивки — 25, три
  Range-проверки честно помечаются `INFO: прошивка не готова`). Проверен и путь
  обновления оператора: gate-17 → gate-20 через `adb install -r` (та же подпись,
  `Success`), после него самотест `PASS` (25 проверок). APK 98 798 771 Б, SHA-256
  `563bb4e8e1212b79b174067971618918c80c6875bafc116379410acba808c61c`.
- Gate 21 (2026-12-14): hardware-лог 13:39 показал, что станция **подключилась** к
  точке доступа (DNS и TCP через 198.18.77.2, `Станция: GET /check_updates -> 200`),
  а через ~20 с после записи сообщила `status 1 SOMETHING_WENT_WRONG`. То есть
  исправление wire-байта gate 20 сработало: это уже не отказ Wi-Fi, а следующий
  этап (обновление/регистрация). Найдена и закрыта несовместимость: станция
  использует `http://<fallbackIp>/…` как fallback для скачивания OTA, а
  plain-HTTP-listener приложения отвечал 301-редиректом на HTTPS (кит-сервер
  отдаёт оба протокола одинаково). Теперь HTTP отдаёт те же маршруты Quasar,
  включая OTA с Range/206; самотест проверяет `HTTP OTA Range: 206` и
  `HTTP /check_updates: 200` (32 PASS с прошивкой, 26 на чистых данных). Кроме
  того, ошибка станции после выхода в сеть (станция уже прислала DNS/HTTP, даже
  если 0921 не прислала 101) больше не игнорируется: приложение сразу завершает
  прогон с понятным сообщением, а не висит 90 минут и не тратит ещё два
  5-минутных BLE-прохода — повтор больше не обходит дедлайн 5 минут.
  Поскольку 0921 в BLE не всегда шлёт 101/102/108, подтверждением подключения
  считается и 5-секундное окно DNS/HTTP-трафика станции — длинная загрузка
  OTA не обрезается 5-минутным BLE-бюджетом.
  `check_updates` теперь логирует `version`/`platform` и `offer`/`no-update`
  (без device id и токенов), поэтому следующий прогон покажет, видит ли станция
  уже 0921 и был ли выдан манифест. APK 98 799 849 Б, SHA-256
  `f868b5d5609256743a4d7e97e65b883249cbc4bf9e775b3e59132c8e81b73809`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate21.apk`.
- Gate 22 (2026-12-14, phone log 15:05): станция впервые прислала
  `status 101 NETWORK_CONNECT_OK` (+6.2 с после записи) — прежняя запись
  «0921 не шлёт 101» неверна, 101 приходит. Через 20.1 с после записи она
  сообщила `status 1 SOMETHING_WENT_WRONG`, и приложение **само остановилось**
  (Shizuku-сеть снята, wake lock отпущен), т.е. fail-fast работает. Причина
  status 1 сузилась до регистрации на бэкенде: после 101 станция делает
  `/register`, а наш сервер отвечал на него 403. Кит (`equasar_server.py`)
  проксирует `/register` в Яндекс, но станции **всегда** отвечает
  `{"message":"allvalid","status":"ok"}`; там же комментарий, что заглушка
  «OK» на месте реального ответа заставляет колонку ругаться «что-то не так».
  Добавлено: `/register` → `allvalid`; остальные незнакомые пути quasar-хостов
  теперь проксируются по TLS в реальный бэкенд (small-body, лимиты 64 КБ /
  1 МБ, таймауты 6/10 с), при сбое — локальный `{"status":"ok"}` вместо 403;
  телеметрия (`/glagol/`, `/telemetry`, `/metrics`) отвечается локально.
  Самотест: `HTTPS /register: 200` + `allvalid` — **34 PASS, 0 FAILED**,
  `SELFTEST RESULT: PASS`. Кнопка «Скачать лог» (SAF + редакция секретов)
  уже в дереве (`LogExport`), доступна на обоих экранах. APK 98 802 496 Б,
  SHA-256 `e258ea972b8af7665fae82dd1a9ae573dec76e3c609657fa9ee1e2d97d5b0df6`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate22.apk`.
- Gate 23 (2026-12-14, разбор лога gate 22): причина `status 1` найдена —
  это **паспортная авторизация**, а не `/register` и не OTA. Журнал gate 22 не
  содержит ни одного запроса `/register`: после 101 станция разрешает
  `oauth.yandex.ru` (16:03:08) и идёт на `87.250.251.227:443` (этот адрес
  резолвится в oauth.yandex.ru) в 16:03:09, а через 13.8 с после 101 сообщает
  status 1. По декомпилированному коду status 1 может прийти только из
  `PASSPORT_AUTHORIZATION_FAILED` (ошибки Wi-Fi дают status 2), в
  `tf1.a.a` он строится из `AUTH_FAILED` — таймаута обмена кода x-token
  (15 с в `kn.s`), а код станция берёт из BLE-записи (`BleCredentials.g()`
  — поле `x_token_code`). Наше приложение пишет пустой код; официальное
  приложение всегда получает x-token из аккаунта и без него настройку не
  начинает (`qrl.java`: «Can't get xTokenCode»). Исправление gate 23:
  сертификат кита покрывает `oauth.yandex.ru`, `login.yandex.ru` и
  `mobileproxy.passport.yandex.net`, и та же цепочка уже принимается станцией
  (её принял `check_updates` по TLS), поэтому эти имена добавлены в DNS-перехват,
  а `QuasarServer` отвечает на них локально: `POST /token` → синтетический
  `access_token`, `login.yandex.ru/info` → синтетический аккаунт. В Яндекс
  ничего не пересылается. В журнал пишется безопасная строка
  `passport oauth.yandex.ru POST /token grant_type=… code_len=…` (сам код
  не логируется). Самотест: `HTTPS oauth /token` + `access_token`,
  `HTTPS login /info` + `id`, строка журнала и отсутствие кода в журнале —
  **38 PASS, 0 FAILED**, `SELFTEST RESULT: PASS`; саботаж (замена ответов на
  `{"status":"ok"}`) даёт ровно два FAIL и `SELFTEST RESULT: FAIL`.
  APK 98 803 148 Б, SHA-256
  `77ca85827ecef362c3e2880ab59ef47fc87421e66c53dd7c4eff26b789c9bdf6`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate23.apk`.
- Gate 24 (2026-12-14, phone log 20:04): паспортный обход gate 23 сработал на
  железе: `passport oauth.yandex.ru POST /token` → статусы 102, 104, 109, 103 →
  станция скачала OTA (~883 МБ, GET 200/206) и загрузилась в 0921, ADB ответил
  `uid=2000(shell)`; но **эксплойт ядра не прошёл**:
  `RESULT: init_task not confirmed; abort` / `bridge: scan phase failed; NO writes done`
  — это документированный в ките временный сбой Mali-reclaim, и кит повторяет
  именно его (20 попыток, бюджет 600 с, backoff `2 3 5 5 10 10 15 20` с,
  таймаут попытки min(остаток, 300) с). Наше приложение делало одну попытку
  через ~20 с после загрузки станции и запирало её до перезагрузки. Gate 24:
  перед первой попыткой ждём uptime 150 с (`/proc/uptime`), затем повторяем
  только две терминальные строки (`bridge: reader bring-up failed`,
  `bridge: scan phase failed; NO writes done`, плюс `RESULT: init_task not
  confirmed`); любая другая ошибка, таймаут или обрыв — без повтора. Перед
  попыткой `pidof root-bridge` должен быть пуст. После чистого исчерпания
  бюджета замок `max_attempt_<boot>` снимается (кит доказывает, что записей не
  было), и установку можно запустить снова без перезагрузки; неоднозначный
  исход замок сохраняет. Самотест: backoff/бюджет/таймаут/пауза —
  **44 PASS, 0 FAILED**, `SELFTEST RESULT: PASS`; саботаж (сдвиг индекса
  backoff) даёт `FAIL: Эксплойт: backoff …` и `SELFTEST RESULT: FAIL`.
  APK 98 805 600 Б, SHA-256
  `955be9cdf756bfdaeee007c7c0c09e22ace49be7caff2d25d0d240515d359c99`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate24.apk`.
- Gate 25 (2026-12-14, phone log 20:51): ретраи gate 24 сработали — эксплойт
  **прошёл** (`scan: 5689 pages, 2 hits`, `init_cred PA 0x26cb268 uid=0`,
  `bridge: writing ids=0 caps=0x3fffffffff`, `worker READY`). Но первая же
  команда `id; cat /proc/self/status…` не получила ответа: `esc-bridge` — это
  не shell, а командный loop кита с builtins `\cat`, `\ls`, `\dmesg`, `\stat`,
  `\chmod`, `\chown`, `\write`, `\append`, `\cache-probe`, `\sid`; обычные
  команды разрешены только после `\sid shell`, а отказ печатается в stderr,
  который `shell,v2` отдаёт отдельным потоком — наш pump его выбрасывал.
  Исправление: мост переведён на `esc-shell` — штатный путь кита
  (`root-bridge esc-shell < install-run.sh`), бинарник сам пишет
  `shell: exec /system/bin/sh (root, u:r:shell:s0, stdio inherited)`. Баннера
  READY у esc-shell нет, поэтому первая команда служит проверкой готовности:
  она ждёт в pipe и исполняется, как только поднимется sh; SID ожидается
  `u:r:shell:s0` (или init). stderr (id 2) теперь сливается в журнал. В
  фатальные строки shell-режима добавлены `RESULT: scan phase failed`,
  `shell: cred write failed`, `shell: exec failed`, `shell: read-back check
  failed`; повторяются по-прежнему только документированные «NO writes done».
  Самотест: **44 PASS, 0 FAILED**, `SELFTEST RESULT: PASS`. APK 98 805 500 Б,
  SHA-256 `50c5310ead431020dec4860c09d5cdd1463c884d373183f6d68c7909c3478538`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate25.apk`.
- Gate 26 (2026-12-15, phone log 00:09:50): прогон gate 25 на железе дошёл до
  `Runtime root получен` + `SELinux Permissive` + ADB-ключ и передал 56 МБ
  (openstationd, onnxruntime, sherpa, silero, encoder), а на decoder.onnx умер:
  `канал 7 закрыт станцией до подтверждения записи (Connection reset)`, затем
  девять секунд `ECONNREFUSED` — при том что станция продолжала отвечать
  `GET /tv/api/v4/settings -> 200` и `POST /tv/api/v4/updates -> 200`.
  Причина: adbd не упал, а **остановлен**. В 0921 `service adbd … disabled` —
  его поднимают только USB-триггеры, а `init.usb.rc` содержит
  `on property:sys.usb.config=none … stop adbd`. После сброса USB-конфига
  (UsbDeviceManager при перезапуске system_server) adbd остаётся остановленным,
  и сам не возвращается. Именно на такой случай в ките есть короткий USB-сторож,
  который делает `setprop sys.usb.config adb; start adbd`.
  Правки gate 26: (1) убран преждевременный `pm disable-user
  com.yandex.launcher.updaterapp` (добавка прошлого агента за 19 с до падения) —
  phase1.sh делает то же самое в точке кита, уже под собственным сторожем;
  (2) новый `scripts/adbd_guard.sh` кладётся до эксплойта и запускается с
  root-шела сразу после permissive: отделённый `setsid`-шелл, живёт по
  `$DATA/tmp_guard.pid`, смотрит только `init.svc.adbd` и поднимает
  остановленный adbd (`service.adb.tcp.port=5555`, `sys.usb.config adb`,
  `start adbd`), не трогая работающий; (3) политика передач — 9 попыток с
  backoff `2 3 5 8 12 20 30 45` с, `connectPushClient` ждёт adbd до 45 с
  (gate 25 сдавался за 9 с); (4) каждое переподключение сверяет
  `/proc/sys/kernel/random/boot_id` и обрывает прогон
  `StationRebootedException`, если станция перезагрузилась; (5) фаза 1 больше
  не исполняется через ADB-сокет: она делает `stop`/`start` (перезапуск
  system_server) и гарантированно рвёт adbd — теперь запускается отделённый
  враппер `( sh os_phase1.sh …; rc=$?; echo $rc > phase1.exit; [ rc=0 ] &&
  reboot ) &`, приложение опрашивает `phase1.exit`, при ошибке выкладывает
  `install-phase1.log` в журнал, а успех сам перезагружает станцию;
  (6) `openstation.rc` явно делает `start adbd` на `sys.boot_completed=1`,
  чтобы фаза 2 всегда имела ADB (в gate 31 заменено на `restart adbd` — см.
  ниже: `start` не перезапускает уже работающий adbd). Самотест: **71 PASS, 0 FAIL**,
  `SELFTEST RESULT: PASS`; саботаж (20000 → 15000) дал ровно
  `FAIL: ADB push: backoff 2..45 с … — 2000 3000 5000 8000 12000 15000
  30000 45000 45000` и `SELFTEST RESULT: FAIL`, затем откат и зелёный прогон.
  APK 99 239 121 Б, SHA-256
  `72cc5e036543300c961a85b4ff3bbc7bd3f248c6f45b1075da534c4f679d6ff4`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate26.apk`.
- Gate 27 (2026-12-15, лог оператора 01:25): фаза 1 умирала на необязательной
  правке `/vendor` (`cp: /vendor/etc/hardvol_ti.xml.tmp: No such file or
  directory`) под `set -e`, а приложение не показывало ошибку — `awaitPhase1`
  терял исключение и висел до 20 минут; в 01:40:40 перезапущенный adbd уже не
  знал ключа установщика, и станция показала запрос авторизации ADB; сторож
  adbd падал, если каталога `$DATA` ещё не было. Правки: (1) весь блок
  `/vendor` (hardvol_sy/ti и device_volume_tables) — best-effort: ни одна
  ошибка не валит фазу, причины пишутся в `$DATA/audio_patch.failed`,
  диагностика (`ls -ldZ`, `readlink`, `mount`) остаётся в логе, а openstationd
  применяет passthrough через bind-mount, как и при read-only `/vendor`;
  (2) `awaitPhase1` сохраняет причину (`IOException` с хвостом
  `install-phase1.log`) и бросает её после `finally`; (3) `startAdbdGuard`
  создаёт `$DATA`, убирает старый pid, проверяет наличие скрипта и подтверждает
  запуск строкой `AB_GUARD_ALIVE`/`AB_GUARD_NO_LOG`; (4) ключ ADB —
  `os_adb_key.txt` кладётся в `$TMP` вместе со скриптами, phase1 возвращает его
  в `/data/misc/adb/adb_keys` перед `stop`, после загрузки и перед
  `PHASE1_DONE` (с чтением назад), а `adbd_guard.sh` делает то же перед каждым
  подъёмом adbd; `publishAdbKey` проверяет вхождение (`AK=`) и `ro.adb.secure`,
  а не только код возврата; (5) резервная копия `rc_local` больше не удаляется
  при ошибке; (6) конфликт подписи APK в фазе 2 не удаляет пакет автоматически;
  (7) в самотест добавлены проверки `apReadbackMatches` (SSID, null),
  `plausiblePassphrase` (8–63, маска) и `grepValue`. Самотест на
  `emulator-5556`: **78 PASS, 0 FAIL**, `SELFTEST RESULT: PASS`; саботаж
  (`grepValue` перестаёт обрывать поле по пробелу) дал ровно
  `FAIL: grepValue — fields` и `SELFTEST RESULT: FAIL`, затем откат и зелёный
  прогон. APK 99 239 850 Б, SHA-256
  `e003498217d6a87f4f756b4ecd1e2527784cb92140d9de8a4d1461db862f5eb3`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate27.apk`.
- Gate 27b (2026-12-15, аппаратный прогон 04:34, лог
  `OpenStation-20261215-044719.txt`): прогон впервые прошёл весь путь до payload —
  BLE, OTA 0921, перезагрузка, ADB, root, permissive, `AB_GUARD_STARTED`/`ALIVE`, —
  и залил 71 МБ, но умер на `ym_app.tar.gz`: станция закрыла канал
  (`Connection reset`), после чего 45 с `ECONNREFUSED` на `:5555`, а одиночная
  попытка переподключения бросила исключение и оборвала установку. В том же
  прогоне `publishAdbKey` не сработал: `Не удалось добавить ключ ADB: Команда
  root-bridge слишком длинная` (ключ ~500 Б вставлялся в команду дважды). Правки:
  (1) ключ кладётся файлом `$TMP/os_adb_key.txt` ещё до эксплойта (`stageAdbKey`),
  а команда публикации стала короткой и файловой (`grep -qxFf … || cat …`,
  обратное чтение `grep -cxFf …`) — лимит root-bridge больше не участвует;
  (2) `adbd_guard.sh` проверяет не только `init.svc.adbd`, но и реальный
  TCP-листенер (`/proc/net/tcp`, порт 5555 = `:15B3`): если adbd «running», но
  порт потерян (рестарт USB-конфигурации без `service.adb.tcp.port`), после двух
  подряд плохих замеров делает `restart adbd`; остановленный поднимает, как
  раньше, и никогда не делает `stop adbd`/`sys.usb.config none`;
  (3) переподключение в `pushAssetsResilient` и `runWithPushReconnect` больше не
  обрывает прогон на одном неудавшемся 45-секундном окне — попытки идут до
  исчерпания бюджета 9 попыток, а `StationRebootedException` по-прежнему
  прерывает всё сразу. Самотест на `emulator-5556`: **79 PASS, 0 FAIL**,
  `SELFTEST RESULT: PASS`; саботаж двух новых проверок (`:15B3` → `:15B3x`,
  `grep -qxFf` → `grep -qf`) дал ровно два FAIL — контракт сторожа и команду
  ключа, — затем откат и зелёный прогон. APK 99 240 850 Б, SHA-256
  `0e82dfbf28964c1b3a6c6f6c4a70eeae7e8294abdf18e735ce5b13785cf15603`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate27.apk` (перезаписана).
  Перед следующим прогоном станцию нужно обесточить: на этой загрузке попытка
  root уже засчитана.
- Gate 27c (2026-12-15, аппаратный прогон 05:38, лог
  `OpenStation-20261215-053830.txt`): прогон дошёл до фазы 1 — ключ ADB
  опубликован (`вхождений: 1`), payload залит полностью, фаза 1 запущена, — и
  умерла на первом же `setprop`: `setprop: failed to set property
  'persist.adb.tcp.port' to '5555'` → exit 1 (property_service отклонил запрос из
  root-shell даже при `enforce=0`; приложение корректно показало
  `Фаза 1 завершилась с ошибкой (код 1)` и хвост лога). Правки: (1) новый
  `set_prop_soft` для `persist.adb.tcp.port`, `service.adb.tcp.port`,
  `persist.sys.usb.config` — если `setprop` отклонён, для `persist.*` значение
  пишется прямо в `/data/property/<name>` (legacy-подстраховка: Android 9 читает
  такие файлы только при сбое консолидированного `persistent_properties`, а ADB
  после ребута поднимает `openstation.rc`), фаза продолжается, а не падает; (2) необязательные `chmod`/`chown`/`cp` фазы 1
  (переписанные `users/0.xml`, `settings_global.xml`, `/data/property`, копия
  `firmware_manifest.json` в самом конце) стали best-effort — сбой прав или
  косметической копии больше не убивает уже успешную установку.
- Gate 28 (2026-12-15, дизайн и сборка): интерфейс переведён на программную
  дизайн-систему `Ui.java` (тёмная палитра, скруглённые карточки со штрихом,
  ripple-кнопки с градиентом, пилюля прогресса, рисованный знак станции, шаговый
  рельс из шести этапов с подписями); `AutoSetupActivity` закреплена в портрете и
  получила страничную прокрутку с ограниченным окном лога — на низких экранах
  кнопки и лог больше не обрезаются; подписи шагов в рельсе центрируются
  относительно узлов (у `TextPaint` для `StaticLayout` снят `Align.CENTER`,
  который уводил каждую строку к x=0). Самотест на `emulator-5556` с этим APK:
  **80 PASS, 0 FAIL**, `SELFTEST RESULT: PASS`; саботаж проверки `set_prop_soft`
  (`set_prop_soft … 5555` → голый `setprop`, счётчик точных строк) дал ровно
  `FAIL: phase1.sh: свойства adb не валят фазу (set_prop_soft)` и
  `SELFTEST RESULT: FAIL`, затем откат и зелёный прогон. Экран проверен
  скриншотами на 480×853dp и 360×640dp: на узком экране страница открывается
  с заголовка (первый проход фокуса прокручивал её в середину — добавлен
  повторный `scrollTo(0,0)` через 600 мс), трек прогресса виден и на нуле.
  Добавлена адаптивная иконка запуска (`res/mipmap-anydpi-v26`, vector с тем же
  знаком «вещание со станции»); на лончере эмулятора отображается корректно.
  APK 99 247 644 Б, SHA-256
  `62d7adbbf9fc4a436445c983fad1c3039b319cee0f838e316f02e5954071575a`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate28.apk`.
- Gate 29 (2026-12-15, надёжность и диагностика): `QuasarServer` распознаёт
  TLS-отказ станции (`unknown_ca` / `certificate_unknown` / `bad_certificate`),
  один раз пишет в журнал понятную строку и **прерывает ожидание OTA** с
  ошибкой-подсказкой: цепочке `eMudhra→AAA` станция не доверяет; на прошивке
  новее 0921 (например, 5000000939) нужен заводской откат на 0896, а на
  0921/1.56 сброс не обязателен — он сам может изменить trust store. Раньше
  это выглядело как общий таймаут до 90 минут. `phase2.sh` после установки
  проверяет оба пакета OpenStation и ждёт TCP-порт панели `:8080` (hex `1F90`,
  до 30 с; порт — предупреждение, пакеты — ошибка). `phase1.sh` выставляет
  `adb_enabled=1` и переводит финальные `setprop` на `set_prop_soft`;
  `rc_block.sh` пишет `boot.log` на дозапись. Исправлены комментарии: Android 9
  хранит `persist.*` в консолидированном `persistent_properties` (per-name
  файлы — только fallback), а AOSP 9 `adbd_auth_verify` перечитывает
  `adb_keys` при каждой проверке подписи. Самотест на `emulator-5556`:
  **81 PASS, 0 FAIL** (`SELFTEST RESULT: PASS`); саботаж детектора
  (`return true` → `return false`) дал ровно 1 FAIL и `SELFTEST RESULT: FAIL`,
  затем откат и зелёный прогон. APK 99 248 085 Б, SHA-256
  `7d31606edae3c31c706e22f880d6c5be85aba632bad09da1ea96bde8f2abbd0e`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate29.apk`.
- Gate 30 (2026-12-15, точность подсказки и устойчивый самотест): сообщение
  `unknown_ca` больше не утверждает «прошивка новее 0921» как факт — TLS-alert
  не содержит сборку. Текст называет оба случая: на прошивке новее 0921
  (например, 5000000939) нужен заводской откат на 0896/USB, а на 0921/1.56
  сброс не обязателен — он сам может изменить trust store. Проверка
  `Quasar listener: сброс кэша…` получила короткий retry (150 мс × 3) после
  наблюдённого флейка keep-alive; саботаж `resetNotifications` (no-op) даёт
  ровно этот FAIL. Самотест на `emulator-5556`: **82 PASS, 0 FAIL**; саботаж
  текста подсказки (`5000000939` → `5000000000`) — ровно 1 FAIL, после отката
  снова зелено. APK 99 248 353 Б, SHA-256
  `c7052e5bece08cb0e5cd8a938acb8e9da54043b3ea2ebe38b971b66b0a825664`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate30.apk`.
- Gate 31 (2026-12-15, гарантия ADB после перезагрузки): `openstation.rc` теперь
  делает `restart adbd`, а не `start adbd` на `sys.boot_completed=1`. К моменту
  `boot_completed` adbd обычно уже запущен (phase 1 выставляет
  `persist.sys.usb.config=adb`, и USB-триггер поднимает его в USB-режиме), а
  `start` для работающего сервиса — no-op: выставленный строкой выше
  `service.adb.tcp.port=5555` до демона не доходил, и TCP-ADB появлялся только
  после stop/start от `rc_block.sh`. Это ровно тот race, который решает
  собственная строка кита: его `persistence/adbd_tcp.rc` (hardware-proven,
  ставится в `/odm/etc/init/`) содержит `setprop service.adb.tcp.port 5555` +
  `restart adbd`. Самотест на `emulator-5556`: **82 PASS, 0 FAIL**
  (`SELFTEST RESULT: PASS`), включая новый
  `openstation.rc: перезапускает adbd после загрузки`; саботаж (возврат на
  `start adbd`) дал ровно
  `FAIL: openstation.rc: перезапускает adbd после загрузки — openstation.rc does not restart adbd after setting the TCP port`
  и `SELFTEST RESULT: FAIL`, после отката снова зелено. APK 99 248 412 Б,
  SHA-256 `13e362c4611e82f86aaf164add9eaf6a7ec4f051537dc70dd947fd48c0d33471`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate31.apk`.
- Gate 32 (2026-12-15, реальный путь персистентности): фаза 1 больше не выбирает
  `/vendor/bin/rc_local.sh` — на 0921 раздел `/vendor` защищён dm-verity, и правка
  rc_local «не работает на 0921» по собственной документации PC-флешера
  (`work/recon/from_flasher/README.md:152`, `НОВЫЕ-МЕТОДЫ.md:387`), а проба записи
  может «успевать» из page cache. Прогон 05:38 именно так ушёл в `/vendor`, хотя
  рядом правки `/vendor` уже падали, — и станция осталась без сохраняемого
  автозапуска. Теперь `VENDOR_RC_PERSIST=0` и всегда ставится проверенная китом
  цепочка `/odm/etc/init/openstation.rc` → `/odm/bin/os-boot` → `os_boot.sh`;
  `VENDOR_RW` остаётся только для best-effort правки аудио. Вторая правка:
  `rc_block.sh` при старте удаляет устаревший `pause_usb_guard` — иначе фаза 1,
  упавшая между `touch` и снятием флага, навсегда выключала ADB-сторож на
  последующих загрузках (ровно окно падения 05:38). Самотест на
  `emulator-5556`: **84 PASS, 0 FAIL** (`SELFTEST RESULT: PASS`, 10:05), включая
  `phase1.sh: персистентность всегда через /odm` и
  `rc_block.sh: снимает устаревший pause_usb_guard при старте`. Совмещённый
  саботаж (`VENDOR_RC_PERSIST=1` и закомментированный `rm`) дал ровно эти два
  FAIL, 82 PASS / 2 FAIL, `SELFTEST RESULT: FAIL`; после отката снова зелено, а
  повторная сборка без изменений воспроизвела тот же SHA-256. APK 99 248 867 Б,
  SHA-256 `ab4221f13f2add968ecb04571148ffa915a601b93eba9520ab3b597315d42dae`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate32.apk`; логи
  `work/gate32-build.log`, `work/gate32-sabotage.log`.
- Gate 33 (2026-12-15, команды фазы 2 и потеря ответа): фаза 2 проверяет
  наличие обоих APK перед установкой и читает настройки текущего профиля Android.
  Ошибка чтения не считается разрешением изменить настройку; при ней повторяется
  только чтение. Разрешения приложений автоматически не выдаются, их может
  потребоваться подтвердить в Android. Фаза 2 больше не трогает настройки USB/ADB.
  Итоговый отчёт (оба пути APK, IME, HOME, openstationd) снимается в том же ответе
  shell; без кода выхода результат неизвестен — ни сообщения об успехе, ни
  автоматического повторного запуска установки. `checks/phase2_apps.sh` (JDK 17
  в PATH): **32 сценария** с имитацией команд Android + **16 проверок** разбора
  ответа, все прошли; `/odm`- и `restart adbd`-инварианты gate 31–32 на месте,
  все четыре скрипта проходят `sh -n`. Саботаж на временных копиях дал ровно
  `FAIL bad_rc: exit=0 expected=1`, `FAIL changed: exit=0 expected=1`,
  `FAIL delayed: exit=1 expected=0` (`work/gate33-sabotage.log`). Самотест на
  `emulator-5556` собранного APK: **84 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate33-selftest.log`). APK 99 249 387 Б, SHA-256
  `2a9ba748f3df628fa90fe414d1f0a4afcd14f49c217c0f1ee54c04d5e7c12d5d`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate33.apk`; лог сборки
  `work/gate33-build.log`. В APK проверены обновлённые `assets/scripts/phase2.sh`
  (8611 Б) и класс `Phase2Result`. Это локальные проверки; стабильность Wi-Fi/ADB
  на станции ими не доказана.
- Gate 34 (2026-12-15, политика повторов эксплойта; логи 17:36 и 20:38): оба
  аппаратных прогона потеряли adbd на 6–7-й попытке. Причина — наше отклонение
  от кита: приложение повторяло `RESULT: init_task not confirmed; structural
  fallback (diagnostic only):`, а `hybrid/station-max.sh`
  (`bootstrap_transient_failure`) повторяет только две строки, доказывающие
  «NO writes done» — `reader bring-up failed` и `scan phase failed; NO writes
  done` (и их `bridge:`-варианты), — причём при любом другом `RESULT` в захвате
  повтора нет. В 20:38 первая же попытка была `init_task` (останавливаться надо
  было сразу), в 17:36 — вторая; после серии таких повторов adbd исчез, а на
  0921 он `disabled` и сам не поднимается → `ECONNREFUSED`. Теперь
  `RootBridge.isRetryableFailure` повторяет ровно четыре документированные
  строки, а `init_task not confirmed` и остальные аварийные `RESULT: image base
  not found / own task not located / ESC-SCAN FAILED / access fault / cred
  re-check INVALID` — терминальные: установка останавливается, замок
  `max_attempt_<boot>` сохраняется, экран говорит «выключите станцию из
  розетки, включите снова и запустите установку ещё раз» (как
  `НОВЫЕ-МЕТОДЫ.md:208`). Самотест APK на `emulator-5556`: **85 PASS / 0 FAIL**,
  `SELFTEST RESULT: PASS` (`work/gate34-selftest.log`); саботаж (возврат
  `init_task` в повторяемые) дал ровно
  `FAIL: Эксплойт: повтор только двух документированных ошибок «NO writes done»`
  и `SELFTEST RESULT: FAIL` (`work/gate34-sabotage.log`), после отката снова
  зелено; хост-проверка `SetupResultText`: **6 checks passed**. APK 99 250 199 Б,
  SHA-256 `bc7f03aed485465adea191700981b4bd6221182753aa2dca1f456e8884c36b06`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate34.apk`; лог сборки
  `work/gate34-build.log`.
- Gate 35 (2026-12-16, уточнение политики повторов и прав лаунчера):
  `shell: cred write failed` повторяется только после строки
  `cycle N: no reclaim after 24 blocks` (иначе это не transient-сбой); замок
  `max_attempt_<boot>` снимается только при чистом исчерпании retryable-попыток,
  а не после терминального `init_task`; апдейтер глушится `am force-stop` без
  `pm disable`; в `phase2.sh` возвращены `pm install -g` и `pm grant`/`appops`
  для лаунчера. Самотест: 87 PASS / 0 FAIL (`SELFTEST RESULT: PASS`).
- Gate 36 (2026-12-16, узкое исключение для `init_task`): `RESULT: init_task
  not confirmed` повторяется только если перед ним в том же захвате есть
  `no reclaim` → `scan: read fail at` (то есть чтение упало до фазы записи;
  `scanReadFailNoReclaim` / `isScanReadFailInitTask`). Остальные случаи
  `init_task` по-прежнему терминальны. Самотест: 88 PASS / 0 FAIL.
- Gate 37 (2026-12-16, живучесть фазы 1): `stop || true` и `start || true` в
  `phase1.sh` — на 64-битной 0921 `stop` без аргументов падал на
  `zygote_secondary`, и `set -e` убивал фазу 1 (лог 03:02). Перед
  `pushPayload` — `killall -9 openstationd` и `rm openstationd`, иначе
  перезапись бинарника упирается в ETXTBSY. Самотест: 89 PASS / 0 FAIL.
- Gate 38 (2026-12-16, облачные settings гасили adbd): `QuasarServer`
  перехватывает `/tv/api/v4/.../settings` (`isTvSettingsPath`,
  `rewriteTvSettingsJson`, `gunzipLimited`): ответ апстрима переписывается
  (`updatesV4Api=false`, `adbEnabled=true`, `adb_enabled=1`,
  `development_settings_enabled=1`), иначе отдаётся локальный 200. Причина —
  облачный ответ settings через BrickController выключал adbd. Самотест:
  91 PASS / 0 FAIL.
- Gate 39 (2026-12-16, permissive и остановка system_server): после
  `esc-flip` синхронизируется `/sys/fs/selinux/enforce` (`echo 0` /
  `setenforce 0`); если `stop` не остановил system_server за 20 с (лог 04:19),
  fallback: `SIGSTOP` → правки → `SIGKILL` → `start` с проверкой нового PID.
  Самотест: 92 PASS / 0 FAIL.
- Gate 40 (2026-12-16, удержание до эксплойта): `holdProvisioningCommand()`
  перед эксплойтом выставляет `device_provisioned=0` и делает `am force-stop`
  setupwizard/updaterapp; повторяется на каждой попытке. Самотест: 93 PASS /
  0 FAIL.
- Gate 41 (2026-12-16, setupwizard отключён): к hold добавлены `pm disable-user
  --user 0 com.yandex.tv.setupwizard` и `... .launcher.updaterapp`,
  диагностика `PRE_PROV/PRE_ADB/PRE_DEV/PROV/ADB_EN/DEV_EN/SUW_RC/UPD_RC/DIS`
  и повтор hold перед retry. Аппаратный прогон 19:45: `setupwizard` отключён
  (`SUW_RC=0`), `updaterapp` защищён (`SecurityException: Cannot disable a
  protected package`), но ADB пережил все 5 попыток эксплойта. Самотест:
  93 PASS / 0 FAIL.
- Gate 42 (2026-12-16, аудит против комплекта `12`): найдена и исправлена
  ошибка `phase1.sh:725` — вызов несуществующей `warn` в ветке `SS_FALLBACK`
  под `set -e` (exit 127); заменено на `say`. Самотест: 93 PASS / 0 FAIL.
  APK 99 254 014 Б, SHA-256
  `02b212d781672b39f4f0979cb9bceb5b29fa600d908aa2c526fb445966f5191a`.
  Лог `OpenStation-20261216-194536.txt` разобран: ошибок нет, фаза 1 дошла до
  конца (`PHASE1_DONE`, exit 0, штатный `reboot`), лог оборвался на 19:44:53 во
  время перезагрузки станции — прогон шёл к успеху, а не падал. Две строки
  `ADB: станция требует авторизацию ключа` в 19:39/19:40 — ложный шум от
  сканирования подсети /24 (исправлено в gate 43).
- Gate 43 (2026-12-17, тишина сканеров, protected updater, прогресс фазы 1):
  (1) пробы подсети в `scanHosts`/`awaitPhase1` идут с `InstallerEngine.QUIET`
  (`AdbClient.connect(..., logger)`), поэтому посторонние хосты на :5555 больше
  не пишут в лог пользователя «станция требует авторизацию ключа»; опрос ADB в
  `awaitPhase1` тоже без спама; (2) `holdProvisioningCommand()` распознаёт
  защищённый апдейтер 0921: `Cannot disable a protected package` → один токен
  `UPD=protected` вместо стектрейса, прочие ошибки обрезаются до 120 символов,
  `updaterOk = UPD_RC=0 || UPD=protected` (self-test проверяет `cut -c1-120`,
  `Cannot disable a protected package`, `UPD=protected`); (3) в `awaitPhase1`
  каждые 60 с — строка прогресса `Фаза 1: жду станцию (<N> с из 1200; ADB
  отвечает/недоступен) — перезагрузка 0921 занимает до 5 минут`. Проверки:
  `SetupResultTextCheck` — 7 checks passed, `checks/phase2_apps.sh` — 32 сценария
  + 16 проверок, `sh -n` всех четырёх скриптов — exit 0; самотест APK на
  `emulator-5556`: **93 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate43-selftest.log`); команда hold отдельно прогнана в `sh` эмулятора
  (компактный вывод, длинные ошибки обрезаны). APK 99 254 860 Б, SHA-256
  `bd65499a2473d21867af4cfa49cc37f0b49251bead7f154a0916c19e88999b0f`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate43.apk`; лог сборки
  `work/gate43-build.log`.
- Gate 44 (2026-12-17, потерянный exit-файл фазы 1 — лог 05:40): прогон gate 43
  дошёл до `FLIP OK` (6-я попытка), `UPD=protected` в hold подтверждён, фаза 1
  стартовала в 05:22:56. В логе — ~56 с тишины со стороны станции (05:24:04–
  05:25:00), затем последовательность загрузки (NTP, connectivity check,
  Private DNS `dns.comss.one`) и ADB на 5555 в 05:25:10: станция перезагрузилась
  после успешного завершения фазы 1. Но приложение так и ждало 15 минут
  (`Фаза 1: жду станцию … ADB отвечает`) и не перешло к фазе 2: обёртка писала
  `phase1.exit` непосредственно перед `reboot` без `sync`, и файл исчез при
  перезагрузке (в прогонах с ошибкой reboot не было — файл оставался). Правки:
  (1) `phase1.sh` в конце пишет и синхронизирует `$DATA/phase1.state`
  (`PHASE1_DONE=1`, `chmod 644`), `chmod 644 install-phase1.log`, `sync` перед
  `PHASE1_DONE`; (2) `phase1StartCommand()` делает `sync` и копирует exit-код в
  `/data/local/tmp/os_phase1.exit` (+ `chmod 644`), перед reboot; (3) `awaitPhase1`
  читает `phase1.exit` или запасной `/data/local/tmp/os_phase1.exit`, при пустом
  exit-файле проверяет `phase1.state` (`PHASE1_DONE=1`) и после смены `boot_id` +
  `sys.boot_completed=1` продолжает установку; если отметка есть, а перезагрузка
  не началась за 30 с — шлёт `reboot` через ADB; (4) если ADB отвечает, а отчёта
  нет, раз в 60 с в лог пишется последние строки `install-phase1.log` (видимость
  вместо слепого ожидания). Самотест APK на `emulator-5556`: **94 PASS / 0 FAIL**,
  `SELFTEST RESULT: PASS` (`work/gate44-selftest.log`), включая новые проверки
  `Фаза 1: отвязанный запуск, exit-файл, sync и self-reboot` и `phase1.sh: отметка
  PHASE1_DONE в phase1.state и sync перед reboot`; `SetupResultText` — 7 checks
  passed, `checks/phase2_apps.sh` — 16 checks passed, `sh -n` всех четырёх скриптов
  и сгенерированной `phase1StartCommand` — exit 0. APK 99 256 062 Б, SHA-256
  `e40131debc30b7174b1673b274bc17bd080fe8b8d6d03ee9dc7d42410b08c049`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate44.apk`; лог сборки
  `work/gate44-build.log`.
- Gate 45 (2026-12-17, первый выход фазы 2 на железо — лог 06:37): прогон gate 44
  прошёл весь пайплайн до фазы 2. OTA 0921, hold (`UPD=protected`), эксплойт
  (5-я попытка, `FLIP OK pa=0x291352c`), ~75 МБ payload, `AB_PHASE1_STARTED`
  06:33:10; после ребута `awaitPhase1` прочитал exit 0 и `sys.boot_completed=1`
  в 06:35:38. Фаза 2 установила `OpenStationIME` и `OpenStationLauncher`
  (`Success`, IME выбран, HOME запущен `Status: ok`), но через 30 с после первой
  проверки не увидела `openstationd` (`[phase2][ERROR] openstationd не запущен`,
  exit 1). Причина на стороне станции в логе не видна: цепочка
  `/odm/etc/init/openstation.rc` → `/odm/bin/os-boot` (перевод SELinux в permissive
  через Mali) → `os_boot.sh` → `rc_block.sh` может занимать больше 30 с после
  `boot_completed`, а фаза 2 подошла к проверке вскоре после загрузки (06:35:38–
  06:36:27). Правки: (1) `phase2.sh` ждёт `openstationd` до 4 минут
  (`wait_for 120 2 daemon_running`) и печатает `Ожидание openstationd (до 4 минут
  после перезагрузки)`; ожидание панели `:8080` увеличено до 60 с; (2) при
  провале `Phase2Result.verify` `InstallerEngine.logPhase2Diagnostics()` снимает
  read-only диагностику по ADB: `getenforce`, `init.svc.os-boot`, pid `os-boot` и
  `openstationd`, `ls -lZ` файлов цепочки, хвосты `os-boot.log` и `boot.log`,
  `ps` и последние строки `logcat` по `os-boot|openstationd|permissive|avc: denied`.
  Самотест APK на `emulator-5556`: **95 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate45-selftest.log`); новая проверка `phase2.sh: ждёт openstationd до
  4 минут после перезагрузки`; `checks/phase2_apps.sh` — 34 сценария PASS (новые
  `daemon_late`, `daemon_never`) + 16 проверок `Phase2Result`; `SetupResultText` —
  7 checks passed; `sh -n` `phase2.sh` — exit 0. APK 99 256 727 Б, SHA-256
  `a9d210735876af1d5ede8480a6cecf18d9dbbada004ed9b8ffe62297b6c37909`,
  копия на рабочем столе — `OpenStationInstaller-1.0.0-gate45.apk`; лог сборки
  `work/gate45-build.log`.
- Gate 46 (2026-12-17, холодная загрузка: permissive в shell-домене и ранний лог):
  лог 07:49 (прогон gate 45) — фаза 1 завершилась кодом 0 в 07:43:43, станция
  загрузилась, фаза 2 установила `OpenStationIME` и `OpenStationLauncher`
  (`Success`), выбрала IME и запустила HOME (`Status: ok`) — лаунчер на экране
  открылся, — но после полного 4-минутного ожидания `openstationd` снова не
  запустился. Диагностика показала `ENF=Enforcing`, `BOOT=1`, пустые
  `OSBOOT_SVC/PID/DAEMON_PID`; файлы цепочки на месте (`/odm/bin/os-boot`
  существует с меткой `adbd_exec` — из AVC в logcat; `ls` из shell получает
  Permission denied), а `$DATA/os-boot.log` и `$DATA/boot.log` отсутствуют.
  Холодная цепочка не перевела SELinux в permissive, и старый `os-boot` не
  оставил следов: его лог писался в `/data/local/openstation/os-boot.log`
  (`system_data_file`), недоступный adbd-домену при Enforcing. Сам сервис
  `openstation.rc` запускает `/odm/bin/os-boot` с меткой `adbd_exec` → домен
  `adbd`; старый `os-boot` делал прямой `execve("/odm/bin/permissive")` в
  этом домене. Кит запускает permissive через `/system/bin/sh`
  (adbd→shell по `domain_auto_trans(adbd, shell_exec, shell)`) — в домене, где
  фаза 1 уже успешно переключала SELinux; AOSP-политика adbd отличается от
  shell (у adbd есть `rx_file_perms` на `system_file`, т.е. сам exec разрешён,
  поэтому точный отказ — `/dev/mali0`, `/cache`-проба, capability/иной ресурс —
  до раннего лога не доказан). Правки gate 46 одновременно чинят домен и дают
  диагностику: `tools/os_boot.c` открывает ранний лог `/data/local/tmp/os-boot.log`
  (`shell_data_file`, доступен adbd и при Enforcing), пишет uid/ctx/enforce,
  `mali_waits`, начало/конец каждой попытки и вывод permissive, ошибки exec;
  permissive запускается через `/system/bin/sh -c '... exec "$0" "$@"'` в
  shell-домене (14 × `esc-flip` + 10 × `esc-permissive` как раньше); каждый
  вызов ограничен 10 с, после SIGTERM через 2 с — SIGKILL (зависание Mali-ioctl
  не держит цепочку дольше 4-минутного ожидания фазы 2); без permissive
  boot-скрипт не запускается (`boot_script=skipped reason=not_permissive`),
  лог открывается с `O_CLOEXEC|O_NOFOLLOW`, файловые дескрипторы ≥ 3; итоговый
  `$DATA/os-boot.log` сохраняется, в заголовке — путь раннего лога. Диагностика
  фазы 2 (выделена в `InstallerEngine.phase2DiagnosticsCommand()`) читает ранний
  лог (30 строк), `$DATA/os-boot.log`, `boot.log`, контексты каталогов, mtime
  раннего лога в `ls -lZ` и `logcat -t 400`. `phase1.sh` перед reboot удаляет
  старые `/data/local/tmp/os-boot.log`, `$DATA/os-boot.log`, `$DATA/boot.log`,
  чтобы диагностика не приняла прошлый лог за текущую загрузку. Самотест APK на
  `emulator-5556`: **100 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate46-selftest.log`); новые проверки gate 46: ранний лог и
  permissive через `/system/bin/sh`, `openstation.rc: start os-boot после restart
  adbd`, таймаут permissive и SIGKILL, диагностика фазы 2, очистка старых логов
  перед reboot; `checks/phase2_apps.sh` — 34 сценария PASS + `Phase2Result: 16
  checks passed`; `SetupResultText` — 7 checks passed; `sh -n` всех 4 скриптов —
  exit 0; `boot/os-boot` 696 736 Б, SHA-256
  `cba401dc94b7eb6db583bca3bdc9fe88647b6cc3c86f471dd5fcf81f44461f59`; сборка
  `BUILD SUCCESSFUL in 54s`, лог `work/gate46-build.log`; APK 99 141 066 Б,
  SHA-256 `f1c3d49a0ef98404ded37043cab1f5c21c732312b14042434f00e98bb7e00820`,
  копия — `OpenStationInstaller-1.0.0-gate46.apk`.
- Gate 47 (2026-12-17, раздельные rc-действия, `openstation_boot`, проба init и `--check`):
  прогон gate 46 (лог 10:23) снова дошёл до фазы 2: фаза 1 завершилась
  кодом 0 в 10:16:55, станция загрузилась, APK установились, IME и HOME
  выбраны (`Status: ok`), но после 4-минутного ожидания `openstationd`
  отсутствовал; диагностика показала `ENF=Enforcing`, `OSBOOT_SVC/PID=`,
  `DAEMON_PID=`, отсутствие `/data/local/tmp/os-boot.log` и
  `$DATA/os-boot.log` при наличии файлов в `/odm` (`openstation.rc` 253 Б,
  `/odm/bin/permissive` 98076 Б). Ранний лог gate 46 не появился, значит
  `os-boot` не оставил следов старта. Gate 47 повторяет проверенную
  структуру кита (`rootd.rc` + отдельный `adbd_tcp.rc`, `codex_max.rc`):
  (1) сервис переименован `os-boot` → `openstation_boot`, а `restart adbd`
  вынесен в отдельный `/odm/etc/init/openstation_adb.rc` (в `openstation.rc`
  остался только `service openstation_boot` + `start openstation_boot`);
  (2) добавлен независимый `/odm/etc/init/openstation_probe.rc` с сервисом
  `/system/bin/sh /data/local/openstation/os_probe.sh` под `seclabel u:r:shell:s0`
  и `class late_start` (как `codex_max.rc` кита); скрипт root-owned 755 с меткой
  `shell_data_file`, иначе shell-домен не прочитает его при Enforcing; пишет
  `/data/local/tmp/os_probe.log` (chmod 644) — маркер отличит отказ init/rc от
  отказа `os-boot`; (3) `/odm/bin/os-boot` получил быстрый режим `--check`
  (`os-boot-check ok`), и `phase1.sh` проверяет его до `odm_remount_ro`;
  (4) диагностика фазы 2 не читает `init.svc.*` (shell получает AVC-отказ
  `init_svc_prop`), а печатает `ENF`, `BOOT`, `OSBOOT_PID=$(pidof os-boot)`,
  `DAEMON_PID`, `ls -lZ` трёх rc-файлов, `/data/local/tmp/os_probe.log`,
  `$DATA/os_probe.sh`, ранний/`os-boot.log`/`boot.log`, `ps` и причины в
  `logcat -b all` и `dmesg` (init/no such service/`avc: denied`). `phase1.sh`
  перед reboot чистит и `/data/local/tmp/os_probe.log`.
  Проверки: `boot/os-boot` 696 800 Б, SHA-256
  `a32f1f469f74520873f7964b81612cbd853c9af904379f1fdbd50f86d4018f02`;
  сборка `BUILD SUCCESSFUL in 28s` (`work/gate47-build.log`); самотест APK
  на `emulator-5556`: **103 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate47-selftest.log`); `checks/phase2_apps.sh` — 34 сценария PASS
  + `Phase2Result: 16 checks passed`; `SetupResultText` — 7 checks passed;
  `dash -n` phase1/phase2 — exit 0; APK 99 142 203 Б, SHA-256
  `19c063e908a77d9208247e624ccef3f25a64aa3314997547041795b4368fcbe5`,
  копия — `OpenStationInstaller-1.0.0-gate47.apk` (историческая сборка;
  текущая — gate 58 ниже).
- Gate 48 (2026-12-17, глубокий аудит 16 агентов + исправления перед железом):
  исходники gate 47 на железе ещё не запускались — последний прогон 10:23 был на APK
  gate 46. По итогам аудита и повторных ревью: (1) проба init перенесена в
  root-owned `$DATA/os_probe.sh`, метка `shell_data_file`, `class late_start`, лог
  `chmod 644`; (2) `phase2.sh` ждёт `openstationd` до 7 минут (`wait_for 210 2`) и
  теперь требует порт `:8080` как часть контракта (`openstationd не слушает порт
  :8080` — ошибка фазы 2); (3) `tools/os_boot.c` переведён на монотонные часы
  `CLOCK_MONOTONIC` (часы станции на холодной загрузке прыгают), общий бюджет
  permissive ограничен 150 с, reap после SIGKILL ограничен 2 с, boot-скрипт остаётся
  в группе init, `--check` проверяет запись, EINTR ретраится; (4) `phase1.sh`
  fail-closed: при таймауте `sys.boot_completed`/PackageManager фаза падает, список
  пакетов проверяется на `package:android`, `users/0.xml` не портится на
  самозакрывающихся строках, SHA установленного ODM-файла проверяется до `mv`,
  `$DATA` лишается group/other-write; (5) ADB/сеть: passphrase SoftAP больше не
  выходит из `ShizukuNetworkService` (только `ap_passphrase_match`), `LogExport`
  скрывает `ap_passphrase`-поля и `Authorization: Bearer`, Shizuku stop идемпотентен
  и ожидается до 60 с, отмена закрывает активные ADB-сокеты, handshake имеет общий
  дедлайн, запись пакета — 90-секундный watchdog, пустой `boot_id` больше не обходит
  защиту, короткий поток не подаётся как доставленный; (6) OTA-маркер привязан к
  `lastModified`, SHA-256 прерывается при отмене, `running` снимается после
  callback'ов; (7) BLE: `StationWifiList` структурно разбирает JSON (SSID с `'`, `\`,
  `"` и имя `ssid` больше не ломают hash-путь), `SetupStatus.parse` не путает значение
  с ключом, поздние BLE-callback'и после stop игнорируются, `confirmJoined()` снимает
  общий таймаут BLE после подтверждения трафиком; (8) документация приведена к
  текущему коду. Проверки: `boot/os-boot` 697 824 Б, SHA-256
  `557d7337f9e6f2cef4a018b29f48a5e3860e5ea24ebe699e3c140d595118def4` (NDK clang
  `-Os -static -Wall -Wextra -Werror -s`, exit 0); `phase1.sh` 48 831 Б SHA-256
  `526b0212fea47156d3d4818463dcf13c22fc939465164186e71794bdc8a0f82a`; `phase2.sh`
  9 620 Б SHA-256 `b6af9b0ff2ead31049b8ed3721ea51e174e17514b6f2b2c0965e9c8d40d5aae5`;
  `dash -n` всех скриптов — exit 0; `BleSelfTest` host JVM — `OK`;
  `SetupResultText` — 7 checks; `checks/phase2_apps.sh` — 34 сценария PASS +
  `Phase2Result: 20 checks passed` (`work/gate48-phase2.log`); сборка
  `BUILD SUCCESSFUL in 23s` (`work/gate48-build.log`); APK 99 287 537 Б, SHA-256
  `8b94e44bf54ce79d87b15b958f060352e586799bf7aa16f321ca26e2cdfb687c`; самотест на
  `emulator-5556`: **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate48-selftest.log`); копия — `OpenStationInstaller-1.0.0-gate48.apk`.
  Железный прогон gate 47/48/49 ещё не выполнен: доказательство — `Permissive`, ранний лог
  `/data/local/tmp/os-boot.log`, `/data/local/tmp/os_probe.log`, `AB_DAEMON`,
  `PHASE2_DONE`, `:8080` LISTEN и работающий `openstationd`.
- Gate 49 (2026-12-17, вторая волна глубокого аудита после gate 48): (1) целостность
  доставки подтверждается станцией: после передачи каждого набора файлов
  `InstallerEngine` требует `sha256sum` с станции для всех файлов (полезная нагрузка,
  оба APK, `os_phase2.sh`), а для скриптов/загрузчика сверяет `os_phase1.sh`,
  `os_phase2.sh`, `os_rc_block.sh`, `os_boot`, `os_permissive` и файл ADB-ключа; если
  хэш не совпал — установка падает, а не считает файл доставленным; (2) детерминированный
  `FAIL` ADB sync (`SyncFailureException`) больше не ретраится 8 раз, а утечка
  переподключённого сокета при `Throwable` закрыта; (3) `phase1.sh` требует успешного
  `chcon shell_data_file` для `os_probe.sh` (без него проба нечитаема в Enforcing до
  переключения); (4) FGS `KeepAliveService` выдаёт уникальный токен на каждую ручную
  операцию, поэтому `end()`/`onDestroy` старого воркера не может снять владельца нового
  запуска; `waitBleJoin` проверяет живость Shizuku, ожидание остановки сети Shizuku — 90 с;
  `AutoSetupActivity` при отмене OTA обновляет экран до фактической остановки
  загрузчика и возобновляет `pendingStart` после пересоздания Activity; `HotspotShell`
  отключает `setClientControlByUserEnabled(false)` и `setAutoShutdownEnabled(false)`,
  как Shizuku-путь. Проверки: `phase1.sh` 48 860 Б SHA-256
  `3fe6f7f256e6f18b8789d8a41de1b15422473a89a08514801ede926dbce6335b`; `phase2.sh` и
  `boot/os-boot` без изменений (`b6af9b0f…`, `557d7337…`); `dash -n` — exit 0;
  `SetupResultText` — 7 checks; `checks/phase2_apps.sh` — 34 сценария PASS +
  `Phase2Result: 20 checks passed` (`work/gate49-phase2.log`); сборка
  `BUILD SUCCESSFUL in 30s` (`work/gate48b-build.log`); APK 99 289 499 Б, SHA-256
  `ad6ec7dffe55b10532a88b27a1a5442f6d4f0c2ae9f45389d6bb8de6b5dd72fe`
  (`Desktop\OpenStationInstaller-1.0.0-gate49.apk`); assets в APK совпали с исходниками;
  самотест на `emulator-5556`: **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate49-selftest.log`).
- Gate 50 (2026-12-17, устойчивость DNS и root-точки доступа): (1) `LocalDnsServer`
  ограничивает UDP-очередь (64 задачи, `AbortPolicy` — лишние пакеты отбрасываются, а не
  копятся) и число TCP-соединений (семафор 16); TCP-кадр короче 12 байт получает
  FORMERR/закрытие вместо вечного ожидания; (2) малформированные DNS-запросы получают
  FORMERR (`DnsWire.formerr`), а не тишину; (3) ответы upstream проверяются по QR, ID и
  вопросу (имя/тип/класс) на UDP и TCP; (4) если upstream UDP отдал TC=1, а TCP-фоллбек
  не удался, UDP-клиенту возвращается TC-ответ (клиент повторит по TCP), а не SERVFAIL;
  UDP-ответ длиннее 512 байт обрезается с TC=1 (`DnsWire.truncate`); (5) `HotspotShell
  start` получил 45-секундный watchdog внутри процесса (`HOTSPOT_TIMEOUT`, exit 3),
  чтобы зависший tethering-callback не оставлял root-помощник навсегда. Проверки:
  сборка `BUILD SUCCESSFUL in 49s` (`work/gate50-build.log`); APK 99 289 499 Б, SHA-256
  `e8b8228886c3ca4b615f131f5f8f170b0f932bc2de2cfcf08d4f3b9ea8ffb368`
  (`Desktop\OpenStationInstaller-1.0.0-gate50.apk`); хост-проверка DNS
  (`DnsGate50Check`) — `DNS GATE50 CHECKS OK` (FORMERR, truncate TC, UDP FORMERR сервера);
  самотест на `emulator-5556`: **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate50-selftest.log`), включая все DNS-проверки; assets совпали с исходниками.
- Gate 51 (2026-12-17, холодная загрузка, контракт панели, отмена и BLE-wifiList):
  (1) `tools/os_boot.c` — дочерний boot-script тоже становится лидером process group
  (`setpgid(0,0)` + `setpgid(pid,pid)`), чтобы `kill(-pid, …)` при таймауте/SIGKILL
  убивал всю группу скрипта, а не случайную; новый `os-boot` 697 888 Б SHA-256
  `030651c1beb444962a8eb7a483eeefbdcf00c908f87464e6c87942ba3ac41066`, `HASH_OS_BOOT`
  обновлён; (2) контракт фазы 2 теперь включает панель: финальная проверка
  `panel_listening || fail` и `AB_PANEL=1` в снимке, `Phase2Result` проверяет 7 строк;
  (3) `MainActivity` — `cancelRequested` закрывает гонку «Отмена до создания engine»,
  все ручные операции проверяют отмену после создания engine; (4) `ShizukuNetwork` —
  глобальный флаг `GLOBAL_STOPPING` не даёт новому запуску перекрыть ещё не завершённую
  остановку, TProxy и конфиг трогаются только если этот экземпляр их создал;
  (5) `BleProvisioner` собирает wifiList из чанков (512+33 байта в логе 10:23) до
  закрывающей `]`, поэтому SSID в хвосте или на границе чанков больше не теряется;
  (6) `RootShell` закрывает потоки и join-ит reader-ы на таймауте/прерывании,
  `HotspotShell` watchdog 40 с при таймауте `HotspotController` 50 с. Проверки:
  `dash -n` OK; APK 99 147 564 Б SHA-256
  `74af23d863cfe45308cd18733b76bdf94439696c7a8de2398e457308cafa90ba`
  (`Desktop\OpenStationInstaller-1.0.0-gate51.apk`); `checks/phase2_apps.sh` —
  **35 PASS** включая новый `panel_gone` + `Phase2Result: 22 checks passed`
  (`work/gate51-phase2.log`); `SetupResultText` — 7 checks; сборка `BUILD SUCCESSFUL
  in 27s` (`work/gate51-build.log`); самотест `emulator-5556`: **99 PASS / 0 FAIL**,
  `SELFTEST RESULT: PASS` (`work/gate51-selftest.log`); assets совпали (`os-boot`
  `030651c1…`, `phase1.sh` `3fe6f7f2…`, `phase2.sh` `021e4e6b…`).
- Gate 52 (2026-12-17, teardown boot-группы, BLE-сборщик, phase1-чистка): (1) `os_boot.c`
  при `g_stop` шлёт SIGTERM всей группе boot-скрипта и после его выхода добивает
  оставшихся членов группы `kill(-pid, SIGKILL)` — `stop openstation_boot` больше не
  оставляет watchdog/`openstationd`; новый `os-boot` 697 888 Б SHA-256
  `cc3a124d5f0e5482c680d931f423f058eab913e890274a2f1c9b8a35a19b4331`, `HASH_OS_BOOT`
  обновлён; (2) сборка wifiList вынесена в чистый `ble/WifiListAssembler` с тестами в
  `BleSelfTest` (512+33, SSID в хвосте, рестарт списка, лимит 64 КБ) — `BleHarness`
  вернул `OK`; (3) `phase1.sh`: `system-media` помечается `.seeded` только после
  успешного копирования и не bind-монтируется при неудаче; сторож приложения adbd живёт
  до `stop` (pid-файл снимается только перед `stop`, не в начале прохода 1); в
  tmp_guard исправлен `service.adb.tcp.port` вместо `persist.*`; `settings_global.xml`
  id парсится якорно от начала строки, пустой оригинал не валит фазу. Проверки: NDK
  clang exit 0; `dash -n` OK; сборка `BUILD SUCCESSFUL in 28s` (`work/gate52-build.log`);
  APK 99 147 627 Б SHA-256
  `2d1b92e1ad690536ac20a53d7b30a722a8a45cd4b0365613d1aa9dd3129ea41e`
  (`Desktop\OpenStationInstaller-1.0.0-gate52.apk`); самотест `emulator-5556`: **99 PASS
  / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate52-selftest.log`); `phase1.sh` 49 233 Б
  `1549ae03…`, `os-boot` `cc3a124d…`.
- Gate 53 (2026-12-17, Shizuku stop guard и актуализация документации):
  `ShizukuNetwork.stop()` выставляет `GLOBAL_STOPPING` только внутри `stopQueued` CAS,
  поэтому повторный `stop()` после завершённой остановки не оставляет глобальный флаг
  навсегда; README/SOURCES/HARDWARE_TEST/PIPELINE_RECON приведены к текущему
  состоянию (gate 52, `AB_PANEL=1`, актуальный APK, ожидаемая проба). Проверки: сборка
  `BUILD SUCCESSFUL in 24s` (`work/gate53-build.log`); APK 99 195 079 Б, SHA-256
  `49a44de83d16d4816ac560d49b7dd9060cc89798f5976e1116a0f75a58e3dcc5`
  (`Desktop\OpenStationInstaller-1.0.0-gate53.apk`); самотест `emulator-5556`:
  **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate53-selftest.log`).
- Gate 54 (2026-12-17, читаемость логов холодной загрузки для диагностики):
  init запускает сервисы с `umask(077)`, поэтому `os-boot.log`/`boot.log` создавались
  `root:root 0600` и были нечитаемы для ADB-диагностики (uid 2000), даже когда
  цепочка работала. `os-boot` после открытия логов делает `fchmod(..., 0644)`, а
  дочерний boot-скрипт получает `umask(022)` (redirect `boot.log` из `rc_block.sh`
  тоже становится 0644). Пересобран `os-boot` 698 848 Б SHA-256
  `47b440ad55c0b47768e238259584268950e8c3d501e6f568774e47ef097b4b20`,
  `HASH_OS_BOOT` обновлён. Проверки: NDK clang `-Wall -Wextra -Werror` exit 0; сборка
  `BUILD SUCCESSFUL in 27s` (`work/gate54-build.log`); APK 99 495 852 Б SHA-256
  `248faa7b8521820eb4a0a59c1c60b7a5aadf8b14d423a57f1907d01088732483`
  (`Desktop\OpenStationInstaller-1.0.0-gate54.apk`); самотест `emulator-5556`:
  **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate54-selftest.log`).
- Gate 55 (2026-12-17, второй аудит: one-button lifecycle, OTA-загрузка/импорт, BLE-диагностика):
  два reviewer-агента workflow `e86e8f36` упёрлись в 30-минутный таймаут, но их выводы
  восстановлены из reasoning-трейсов (без P0; 3 P1 в AutoSetup/OTA). Исправлено:
  (1) `AutoSetupActivity`: завершение загрузки при неготовом режиме/после пересоздания
  Activity больше не теряет `pendingStart` — продолжение идёт через
  `maybeResumePendingStart()` (проверяет режим и BLE-разрешения, повторяется из
  `applyModeState`/onResume); (2) FGS-передача без разрыва: `OWNER_OTA` держится до
  UI-колбэка, `doStart()` берёт `OWNER_SETUP` при живом OTA-FGS и только потом
  отпускает OTA; (3) терминальный результат фазы настройки хранится в статических
  pending-полях и показывается живой/новой Activity (`consumeFinishedResult`,
  stepper/итог не теряются при повороте; при уходе со экрана результат отмены не
  всплывает позже); (4) `OtaDownloader`: весь worker под защитой от `Throwable`
  (`running` всегда сбрасывается, ошибка старта потока уходит в `onError`),
  200 с неизвестным `Content-Length` или неверным размером отклоняется с удалением
  `.part`, добавлен `isCancelled()`; (5) `OtaRepository.importFrom`: копирование
  обрывается при превышении 884 МБ, ловятся `RuntimeException` провайдера, `.part`
  удаляется при ошибке проверки, пречек места учитывает существующий `.part`;
  (6) `AutoSetupActivity`: отмена при завершении Activity опрашивает остановку
  загрузчика, очищает слот и будит UI, `doCancel` в конце обновляет состояние,
  импорт ловит `Throwable` и сбрасывает `importing`/владельца; (7) `BleProvisioner`:
  диагностический wifiList во время join собирается отдельным `WifiListAssembler` —
  ложное «ПРОПАЛ» на хвосте 512+tail больше не пишется; (8) документация синхронизирована
  с gate 55. Проверки: сборка `BUILD SUCCESSFUL in 21s` (`work/gate55-build.log`);
  APK 99 495 852 Б SHA-256
  `4927c31f5fc5173604a42a095658911345608f2851e13be760d155d8924f2098`
  (`Desktop\OpenStationInstaller-1.0.0-gate55.apk`); ассеты из gate 54
  (`os-boot` `47b440ad…`, `phase1.sh` `1549ae03…`, `phase2.sh` `021e4e6b…`); самотест
  `emulator-5556`: **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate55-selftest.log`).
- Gate 56 (2026-12-17, подсчёт перекрывающихся остановок Shizuku):
  `GLOBAL_STOPPING` теперь снимается только последним завершившимся stop
  (`ACTIVE_STOPS`, `AtomicInteger`): две ShizukuNetwork-остановки в процессе больше не
  могут снять глобальный запрет старта раньше времени; ошибка очереди `stop()` снимает
  счётчик и пишет причину в лог. Проверки: сборка `BUILD SUCCESSFUL in 24s`
  (`work/gate56-build.log`); APK 99 495 852 Б SHA-256
  `0ca6132f5d55e1b2f40132f49efb33059e1b80aa8bb253b34c68294b85ef3cbb`
  (`Desktop\OpenStationInstaller-1.0.0-gate56.apk`); самотест `emulator-5556`:
  **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate56-selftest.log`).
- Gate 57 (2026-12-17, остаточные гонки из третьего ревью gates 54–56):
  асинхронный reviewer `7883df9f` (лимит 600 с) не успел записать итог, выводы
  восстановлены из thinking-трейса. Закрыты два подтверждённых P2: (1) `ShizukuNetwork` —
  инкремент/установка `GLOBAL_STOPPING` и декремент/сброс теперь атомарны под общим
  `STOP_LOCK` (новый `stop()` больше не может попасть в окно между декрементом
  последнего старого stop и сбросом флага, после которого старый stop снял бы чужой
  запрет); (2) `OtaRepository.importFrom` — сложение свободного места с размером
  существующего `.part` насыщается на `Long.MAX_VALUE`, иначе при отказе `StatFs`
  (`Long.MAX_VALUE`) сумма переполнялась в отрицательное значение и импорт ложно падал
  с «Недостаточно места»; формулировка README про 206 приведена к коду (строгий
  `Content-Length` только у 200). Проверки: сборка `BUILD SUCCESSFUL in 25s`
  (`work/gate57-build.log`); APK 99 495 852 Б SHA-256
  `7996bf394bdbebdf2b999d0fcf30f0def9f7b6ea2406c3c71bb6eaa1fb09c524`
  (`Desktop\OpenStationInstaller-1.0.0-gate57.apk`); ассеты совпали с исходниками
  (`os-boot` `47b440ad…`, `phase1.sh` `1549ae03…`, `phase2.sh` `021e4e6b…`,
  `rc_block.sh` `828fabe6…`); самотест `emulator-5556`: **99 PASS / 0 FAIL**,
  `SELFTEST RESULT: PASS` (`work/gate57-selftest.log`); `checks/phase2_apps.sh` RC=0,
  35 сценариев PASS + `Phase2Result: 22 checks passed` (`work/gate57-phase2.log`);
  `SetupResultText` 7 checks passed.
- Gate 58 (2026-12-17, 22:13 — аппаратный прогон вскрыл несовместимость `os-boot` с Bionic ARM64):
  лог `OpenStation-20261217-221302.txt` (1892 строки) прошёл импорт/проверку прошивки,
  hotspot → DNS/Quasar → BLE → OTA 0921 → ADB, эксплойт и `FLIP OK` (22:12:16,
  `enforce=0`), передачу ~75 МБ и `AB_PHASE1_STARTED` (22:12:49), но фаза 1 упала на
  `os-boot --check`: `error: "/odm/bin/os-boot": executable's TLS segment is
  underaligned: alignment is 8, needs to be at least 64 for ARM64 Bionic` -> `Фаза 1
  завершилась с ошибкой (код 1)`, перезагрузки и фазы 2 не было, поэтому лаунчер
  OpenStation не открылся. Причина: NDK clang по умолчанию понижал `__thread` до
  `__emutls`, а у статического `os-boot` `PT_TLS p_align` был `0x8`; Bionic
  (`bionic_elf_tls.cpp`) требует `align(2*sizeof(void*), p_align) >= 64` на ARM64.
  Исправлено: в `tools/os_boot.c` добавлен 64-байтный TLS-якорь; сборка теперь
  обязательна с `-fno-emulated-tls` через новый `tools/build_os_boot.ps1` (сам
  проверяет `PT_TLS p_align >= 64`); `os-boot` 698 952 Б SHA-256
  `e8a46958020029af13c506399b7ac3e4302beb2c7d1b380b8783e1ebb229580c`, `HASH_OS_BOOT`
  обновлён; в `DeviceSelfTestActivity` добавлена проверка `PT_TLS p_align >= 64`.
  Проверки: сборка `BUILD SUCCESSFUL in 58s` (`work/gate58-build.log`); APK
  99 341 550 Б SHA-256
  `7748942fe104c8e63661c83893c36659c1fb2fd540fac273a293043d32e33363`
  (`Desktop\OpenStationInstaller-1.0.0-gate58.apk`, совпадает); asset `os-boot`
  698 952 Б `e8a46958…` (`PT_TLS p_align=0x40`, без `__emutls`); самотест
  `emulator-5556`: **100 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate58-selftest.log`); `checks/phase2_apps.sh` RC=0, 35 PASS +
  `Phase2Result: 22 checks passed` (`work/gate58-phase2.log`); `SetupResultText` 7
  checks passed.
- На реальном железе (Station Max) полный end-to-end (до работающего `openstationd`)
  ещё не подтверждён — протокол в `docs/HARDWARE_TEST.md`. Прогоны gate 23/24 дошли на
  железе до 0921 + ADB + доставленного эксплойта; gate 25 дошёл до root + permissive и
  56 МБ передач; прогоны 17:36 и 20:38 дошли до эксплойта, но `init_task not confirmed`
  и повторы этой строки убили adbd (исправлено в gate 34, уточнено в gate 36);
  прогоны 16.12 19:45 (gate 42) и 17.12 05:40 (gate 43) дошли до `FLIP OK`,
  передали все ~75 МБ, выполнили фазу 1 и перезагрузили станцию — но приложение
  не увидело exit-файл и не запустило фазу 2 (в 05:40 доказано перезагрузкой
  станции; исправлено в gate 44). 17.12 06:37 (gate 44) — первый прогон,
  дошедший до фазы 2: APK установились, IME и HOME выбраны, но `openstationd`
  не ответил в течение 30 с (исправлено ожиданием и диагностикой gate 45).
  17.12 07:49 (gate 45 APK) — фаза 2 установила APK, лаунчер открылся, но и через
  4 минуты `openstationd` не появился; 17.12 10:23 (gate 46 APK) — фаза 1
  завершилась кодом 0, станция загрузилась, APK установились, лаунчер открылся,
  но и через 4 минуты `openstationd` не появился: `ENF=Enforcing`, ранний
  `/data/local/tmp/os-boot.log` и логи `os-boot` отсутствуют. Gate 47 разделяет
  rc-действия (`openstation.rc` / `openstation_adb.rc`), переименовывает сервис в
  `openstation_boot`, добавляет независимую пробу init и `os-boot --check`;
  gate 48 исправляет метку пробы, таймауты os-boot, fail-closed phase 1 и контракт
  `:8080`; gates 49–52 добавляют проверку SHA-256 всех переданных файлов на станции,
  `AB_PANEL=1` в финальном снимке, process group и teardown boot-скрипта, сборку
  wifiList из чанков и DNS/отмена/Shizuku-хардненинг. Прогон 22:13 (APK gate 57)
  впервые довёл установку до фазы 1 с установкой `/odm`-компонентов, но упал на
  `os-boot --check` из-за `PT_TLS p_align=8` (Bionic ARM64 требует ≥64); gate 58
  пересобирает `os-boot` с `-fno-emulated-tls` и 64-байтным TLS-якорем, добавляет
  проверку `PT_TLS p_align >= 64` в самотест и скрипт сборки. Из-за падения фазы 1
  лаунчер OpenStation в прогоне 22:13 не устанавливался/не открывался; до сих пор
  `AB_DAEMON`, `AB_PANEL`, `PHASE2_DONE` и `:8080` LISTEN не подтверждены.
  Нужен прогон APK gate 58 на сброшенной в setup станции. Отдельно:
  отчёт 17.12 по станции YNDX-00053 подтвердил, что `com.yandex.tv.services.platform`
  на 0921 нельзя отключать (это ломает adbd/даёт бутлуп); в `phase1.sh` он исключён
  из `PKGS_DISABLE` и это закреплено самотестом.
- Разбор протоколов и доказательства: `docs/PIPELINE_RECON.md`.

## Ограничения и риски

- Сертификат действителен с 2026-10-20. Смягчено: сервер отдаёт `X-Start-Time`
  на HTTP `/generate_204`, через который станция ставит часы. Если станция успела
  перейти на HTTPS раньше — перезапустить её.
- Первый ADB-коннект может потребовать подтверждения ключа на экране станции.
- Эксплойт поддерживает только 0921 / Android 9 / ядро 4.9.113 / aarch64;
  повторный запуск на том же boot запрещён (маркер `max_attempt_<boot_id>`).
- Shizuku-режим требует Android 13+/arm64, запущенного Shizuku с выданным
  доступом и отсутствия VPN; на MediaTek может понадобиться форк Shizuku с
  исправленным UserService. С gate 16 перед BLE выполняется end-to-end проба
  туннеля (`probe()`), так что мёртвый HEV-путь падает сразу и с причиной, а
  не таймаутом на станции.
- Если станция заведомо в радиусе, но не находится по BLE, первый подозреваемый —
  флаг `neverForLocation` у `BLUETOOTH_SCAN`: часть ROM фильтрует рекламу. Тогда
  пересобрать без флага и заново выдать разрешение на скан.
- HEV-библиотека только arm64-v8a, поэтому на 32-битном телефоне Shizuku-режим
  недоступен. В ZIP она не выровнена на 16 КБ: для Android 15+ с 16-КБ
  страницами нужна пересборка с `zipalign -P 16`, станции (SDK 28) это не мешает.
- APK подписан стандартным debug-ключом; вложенные launcher/IME подписаны тем же
  сертификатом. Сохраняйте `debug.keystore`: при пересборке другим ключом
  `pm install -r` на станции упадёт `INSTALL_UPDATE_INCOMPATIBLE`.
- `DeviceSelfTestActivity` экспортирована для запуска через
  `adb shell am start`; стороннее приложение может поднять её loopback-серверы,
  но привилегированных действий там нет.
- Сертификат: notBefore 2026-10-20 смягчён `X-Start-Time`; сроки истекают в
  2028 (корень AAA) и 2029 (лист) — после этого kit и самотест потребуют
  обновления.
