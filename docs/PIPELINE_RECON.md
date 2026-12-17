# Station Max pipeline — recon ledger

Status: current through gate 58 (2026-12-17); this file is the historical evidence ledger — see README.md and docs/HARDWARE_TEST.md for current state.

## Target outcome

A standalone phone app that takes a factory-reset Yandex Station Max (YNDX-0008, `yandexstation_2`) to OpenStation 2.0.3:

1. station joins the phone's hotspot (setup via "Дом с Алисой" / BLE);
2. phone answers Quasar DNS/HTTPS and offers official firmware `5000000921`;
3. station installs 0921, reboots, and comes up with network ADB;
4. app obtains root on 0921 (root-bridge / permissive) and makes ADB+root persistent;
5. app installs OpenStation 2.0.3 (existing phase1/phase2 scripts).

## Verified inputs (measured or quoted)

### Factory reset → 0921 downgrade

`STATION-MAX-TUTORIAL-KIT.zip` → `max-tutorial-kit/README.md`, sections 1 and 6:

- Original device was on `3.367.1.34.5000000982.20261031.tv/130:406254555`.
- From 0982 the local server got `TLS_ALERT_CERTIFICATE_UNKNOWN`; the downgrade did **not** work before a factory restore.
- After factory restore the server saw `1.56.1.34.1278844160.20220415.22`, then offered official `5000000921`; the station downloaded and installed it.
- Target fingerprint: `Yandex/yandexstation_2/yandexstation_2:9/PPR1.180610.011/5000000921:user/release-keys`, kernel `4.9.113`.
- Official package URL in the kit:
  `https://quasar.s3.yandex.net/yandexstation_2/ota/user/6b08cebf-8f4d-413a-931c-6f5cacdb93f7/5000000921.zip`
  size `883745882`, MD5 `54071c289bdbe7ba1e7ff7724dc6d105`,
  SHA-256 `8bb2df2f34ab09b81017b56c511e4fd32178cd30248f92a1c2fc0f389ae13eee`.
- The kit's server listens on DNS 53, HTTP 80, HTTPS 443; the station's DHCP DNS must point at it, secondary DNS empty; only the station IP is answered, other clients are forwarded upstream.
- The kit does **not** include the 884 MB ZIP; it downloads it from Yandex on the PC.

### ADB activation through Quasar config

`STATION-MAX-TUTORIAL-KIT.zip` → `server/scripts/equasar_server.py` and `yandex_station_max_autoroot_guide.md`:

- Station Max (Android) does not use the Buildroot `quasmodromNetworkActivateCmd`; ADB is enabled through platform settings:
  `system_config.adbd = {"remoteActivation": true, "network": true}` and
  `com.yandex.tv.services.platform = {"adbEnabled": true, "developmentSettingsEnabled": true}`.
- The guide's CGI also returns `"subscription": {"mode": "transaction"}`.
- Guide states the firmware writes `/data/quasar/activate_adb_quasmodrom` and
  `/data/quasar/activate_network_adb`, and `onboot.sh` re-activates ADB on later boots while the markers exist.
- With `remoteActivation`, ADB accepts raw TCP without RSA authentication (guide section "ADB без аутентификации").

### TLS material

`STATION-MAX-TUTORIAL-KIT.zip` → `server/certs/{fullchain.pem,quasar-all.key,root-aaa.pem}`;
`YNDX-0008-adb-root-ota-2.0.zip` → `files/lite-kit/certs/`; AliceBridge `assets/retail-ca/aaa-root.pem`.

- `station-max-alice-guide-20261027.md` states the Quasar certificate/key pair must be **compatible with the station**, and that a normal public certificate for a personal DNS host is a different pair; `curl -k` from a PC does not prove station trust.
- `root-aaa.pem` is the trust anchor candidate. AliceBridge's `RetailCaPlan` mounts a factory UBI `system` volume and adds `aaa-root.pem` to `system/vendor/quasar/certs/ca-certificates.crt` on Lite 2 / Mini 3 factory mode only. Whether stock Max factory firmware already trusts this anchor is an open question (agent `certs-analysis`).
- AliceBridge `RetailCaPlan.java` also touches `/bkupgrade/data/quasar/activate_adb_quasmodrom` and `activate_network_adb`, rewrites `/bkupgrade/data/wpa_supplicant.conf` with `update_config=0`, and sets `fw_setenv upgrade_step 1` / `boot_to_recovery 0`.

### Phone-side network stack in AliceBridge

Sources under `alicebridge_re/jadx-out/sources/dev/alicebridge/`:

- `bridge/TetheringShell.java`: starts the phone hotspot via `android.net.TetheringManager.startTethering` and `SoftApConfiguration` reflection; configures SSID/password/2.4 GHz; privileged/system context required.
- `bridge/HotspotSocks.java`: SOCKS5 server on `127.0.0.1`, binds outbound sockets to a physical `Network`, rewrites DNS (port 53) to a chosen resolver, supports TCP+UDP.
- `bridge/DnsProxy.java`, `DnsWire.java`, `ShizukuNetworkService.java`: DNS handling and special-casing of `quasar.yandex.net`, `quasar.yandex.ru`, `scbh.yandex.net`.
- `app/ManualFirmware.java`: talks to `resolver:80` with `Host: quasar.yandex.net` and path `/__alicebridge/manual`; default resolver `78.24.223.83`; upload/select/remove firmware. This is the AliceBridge project's server, not a local server.
- Grep of the entire `dev/alicebridge` source tree found **no Bluetooth/BLE code**. AliceBridge delegates station Wi-Fi setup to the "Дом с Алисой" app.

### Station-side / other APKs

- `station-remote(3).apk` is `ru.station.remote` 1.3, a plain LAN TCP remote (ports 8096/8097), only INTERNET permission, no Bluetooth or Wi-Fi code. Not usable for provisioning.
- `YandexBleRemote.apk` (decoded smali) is the RCU voice/remote protocol, not setup; GATT profile is being extracted by agent `ble-rcu`.
- Station OTA tree contains `smart-home-app.apk` (14 MB) and Alice UI APKs; BLE analysis in progress.

### Existing installer state

`OpenStationInstaller` already contains:

- pure-Java ADB host (`AdbClient`) with CNXN/AUTH, shell v2, sync push; validated by a 5 MB push + SHA-256 self-test against Android 9 adbd;
- `RootBridge` for `root-bridge esc-shell`, permissive, and phase1 execution as uid 0;
- `phase1.sh` / `phase2.sh` / `rc_block.sh` ported from `deploy.ps1` for OpenStation 2.0.3;
- assets: daemon, launcher, IME, models, `ym_app.bin`, exploit binaries; ~107 MB total.

## Pipeline decomposition (target app)

| Stage | Component | Evidence / blocker |
|---|---|---|
| 1. Hotspot | `HotspotController` (TetheringManager + SoftApConfiguration; Shizuku/root path) | AliceBridge `TetheringShell`; Android API feasibility agent |
| 2. Station joins Wi-Fi | `BleProvisioner` emulating "Дом с Алисой" | Implemented and hardware-validated (runs 06:37/07:49/10:23: 101 NETWORK_CONNECT_OK / 104 / 109); protocol in the BLE section below |
| 3. DNS + HTTPS | `LocalDnsServer` + `QuasarServer` with cert assets | eQuasar server map agents; DHCP DNS control is the key phone constraint; gate 50 bounds DNS queues/TCP connections, validates upstream answers and adds FORMERR/TC handling |
| 4. Offer 0921 | `OtaRepository` / `OtaDownloader` serving official ZIP | Official URL + hash known; 884 MB cannot be bundled in APK — download/cache or user-supplied file needed; gate 55 requires exact 200 Content-Length, bounds SAF import and resets state on Throwable |
| 5. ADB activation | `InstallerEngine` connect/probe (`AdbActivator` role) | Quasar config fields documented; raw ADB client exists |
| 6. Root | `InstallerEngine` + `RootBridge`: push root-bridge/permissive, open bridge, run phase1 | Protocol verified in source; root/permissive proven on hardware in phase 1 (runs 05:22/06:33/10:14); cold-boot permissive via `/odm` pending |
| 7. Persistence | `/odm/etc/init/openstation.rc` → `openstation_boot` (`/odm/bin/os-boot`) → `os_boot.sh` / `rc_block.sh` + ADB guard; separate `openstation_adb.rc` restarts adbd, `openstation_probe.rc` is the init probe | Gate 32 moved persistence to `/odm`; gates 46–54 add the early log/shell-domain permissive, split rc actions, init probe, monotonic deadlines, 150 s permissive budget, boot-script process group and teardown, and 0644/fchmod log readability. Hardware run 22:13 reached `/odm` install but aborted at `os-boot --check` because static `os-boot` had `PT_TLS p_align=8`; gate 58 adds a 64-byte TLS anchor + `-fno-emulated-tls`, build script and selftest check `PT_TLS p_align >= 64` (proof pending gate-58 run) |
| 8. OpenStation | `InstallerEngine.install` phase1/phase2 | Phase 2 APKs/IME/HOME installed and launcher opened on hardware (runs 06:37, 07:49, 10:23); phase 2 now waits 7 min, requires `:8080` in the final snapshot (`AB_PANEL=1`); gate 49 verifies every pushed file's SHA-256 on the station; gate 55 keeps the one-button continuation/result across rotation; `AB_DAEMON`/`AB_PANEL`/`PHASE2_DONE` proof pending a gate-58 hardware run |

## BLE provisioning protocol — VERIFIED (2026-12-13)

Decompiled from `centaur-app-launcher.apk` (station `priv-app`, 223,805,950 B, 7 dex; extracted at
`C:\Users\admin\Documents\Codex\2026-11-15\new-chat\outputs\duo-max-ota\apk\system\system\priv-app\centaur-app-launcher\centaur-app-launcher.apk`).
It is the only station APK that uses `BluetoothGattServer` + `BluetoothLeAdvertiser`. All other
Yandex apps (quark-app, alice-ui-app, smart-home-app, …) only carry the shared `BleCredentials` model.

Obfuscated peripheral package: `uo1.*` (classes2+classes6). Semantics recovered from Kotlin
`@Metadata` and log strings.

### GATT service and characteristics (hardcoded default config)

`ru.yandex.quasar.common.ble.config.a.a()` builds the default `BlePeripheralConfig`:

| Role | Key | UUID | Permissions |
|---|---|---|---|
| Service | `configuration` | `664578b6-c390-42d8-956e-c1ae8b646436` | — |
| char | `connect` | `f25d4a0d-6266-4254-943e-3e20606f2fa6` | write |
| char | `deviceId` | `4276d829-46ce-4ce9-9f30-30dbb9a43724` | read |
| char | `longWriteTest` | `29d49103-16f4-4fcd-85c7-42d0e43d16d9` | write |
| char | `status` | `9879f69f-510f-4a0c-b500-79de90342997` | read + notify |
| char | `token` | `5b66e7df-1b0f-4a9d-8492-5c3f3b866c80` | write (not wired in launcher flow) |
| char | `wifiList` | `e985aa00-e701-4d5d-96b9-f38ae3d7ee16` | read |

`uo1.s` adds a CCCD `00002902-0000-1000-8000-00805F9B34FB` to every notify characteristic.
Permission strings map in `uo1.o.b`: `read`=1, `write`=2, `notify`=4.

### Advertising

`uo1.m` / `uo1.l` / `uo1.k`:
`AdvertisingSetParameters`: legacy=true, connectable=true, scannable=true, txPower=1, interval=160.
`AdvertiseData` manufacturer data: manufacturerId **2309 (0x0905)**, payload
`byte[]{ deviceType, colorChar, flag }` (`kk.s.a`):
- `deviceType` = `xo1.a` byte; Station 2 = **2** (`YandexStation2`), Station 1 = 1, Centaur = 8.
- `colorChar` = ASCII colour from `ar1.i` (default `'K'`, black).
- `flag` = `ik.a.a()`, default **true**.

### Framing (all reads and writes)

Every GATT read response and write request uses `[version:u8][totalLen:i32 BE][payload…]`
(`uo1.u.c`, `uo1.r`): version must be ≤ 1; first packet carries the 5-byte header; further
packets are raw payload up to `MTU-1` (reads) / `MTU-5` (writes). The client must keep issuing
read requests until the accumulated payload reaches `totalLen`; likewise write in chunks until
`totalLen` is written. `longWriteTest` additionally requires the last 8 bytes of payload to be
the CRC32 (long) of the preceding bytes (`uo1.c$a`).

### Connect payload

`connect` write completes a JSON string (`uo1.c$b`). Two accepted forms
(`ru.yandex.quasar.common.contract.model`):

- `{"plaintext":"<base64>"}` — `Base64PlaintextCredentials`; used when the station has no device key
  ("Device key is presumably empty, let's assume credentials are unencrypted"). `<base64>` decodes
  to protobuf `quasar.proto.BleCredentials`:
  `1 is_initialized:bool, 2 wifi_type:enum, 3 ssids:repeated string, 4 ssid_hash_code:int32,
  5 password:string, 6 x_token_code:string` (field numbers from `ModelObjects$BleCredentials.smali`).
  `WifiType`: WEP=0, WPA=1, OPEN=2, UNKNOWN=3, NONE=4.
  Native parser `decryptBlePlainTextCredentials` exists in `lib/arm64-v8a/libquasar_daemons.so`
  (74,299,232 B) together with the protobuf field-name strings and `.quasar.proto.BleCredentials`;
  error string "Failed to decrypt credentials".
- `{"ciphertext":"…","C":"…","M":"…"}` — `Base64EncodedEncryptedCredentials` for stations with a
  device key; decrypts through `lv.a.decryptBleCredentials(EncryptedSetupCredentialsMessage)` (JNI).
  Not needed on a factory-reset device.

### Status notifications

`status` characteristic is notified with JSON `{"status":<int>}` (`ru.yandex.quasar.common.ble.SetupStatus`).
`ModelObjects$SetupStatusMessage$SetupStatus` values:
NONE=0, SOMETHING_WENT_WRONG=1, CANNOT_CONNECT_TO_THE_WIFI=2, WRONG_WIFI_PASSWORD=3,
NO_ACCESS_WIFI=4, NO_ACCESS_ETHERNET=5, PROTOCOL_NOT_SUPPORTED=6, GENERIC_BLE_ERROR=7,
STARTED=100, NETWORK_CONNECT_OK=101, BACKEND_REGISTER_OK=102, UPDATE_DOWNLOAD_START=103,
UPDATE_NOT_REQUIRED=104, UPDATE_DOWNLOAD_FINISH=105, UPDATE_DOWNLOAD_INTERRUPTED=106,
UPDATE_IS_REQUIRED=107, CONFIGURATION_FINISHED=108, OK=109.

### Other reads

- `deviceId`: device id string set from `zq1.b.b.a` (`uo1.c.invokeSuspend` → `sVar5.d(uuidDeviceId, d.j)`).
- `wifiList`: JSON array `[{"ssid":str,"signal":int,"secure":bool}, …]` built from the station's
  Wi-Fi scan (`uo1.d.a`, key `getWifiListJson got items: `).

### Phone-side flow (our BleProvisioner)

1. Scan legacy advertisements, filter manufacturerId 2309 and `deviceType==2`.
2. Connect GATT; subscribe to `status` CCCD; read `deviceId` (optional).
3. Write `connect`: `[01][len][{"plaintext":"<base64(proto BleCredentials)>"}]`
   with ssid(s), `wifi_type=WPA(1)`, `ssid_hash_code`, `password`, `x_token_code=""`.
4. Watch `status` until `NETWORK_CONNECT_OK` (101) / `BACKEND_REGISTER_OK` (102) /
   `CONFIGURATION_FINISHED` (108); handle 2/3/4 error statuses.

## Network architecture for the phone (bypass internet)

Two modes, both evidenced from AliceBridge (`alicebridge_re/jadx-out/sources/dev/alicebridge`):

### Root mode (simple, primary)

- `bridge/RootShell.java` (lines 65–93) installs iptables chains `ALICE_DNS` / `ALICE_DNS_IN`:
  DNAT `--dport 53` to `<gateway>:5354` for every client, ACCEPT on 5354.
- `bridge/DnsProxy.java` binds gateway:5354 (UDP+TCP) and forwards to an upstream resolver.
- Hotspot is the phone's normal tethering → station has real internet; only DNS is redirected.
- Need the same model: iptables DNAT 53 → local DNS; DNAT 443/80 for the station IP → local
  Quasar HTTPS/HTTP server (or keep DNS answers pointing at the gateway and bind 80/443 there).

### Shizuku mode (no root, Android 13+)

- `bridge/ShizukuNetworkService.java`: Shizuku user service (shell UID) creates a **test network**
  via `TestNetworkManager.createTunInterface("198.18.77.1/30")`, publishes `LinkProperties` with
  `setDnsServers(resolver)` and `setupTestNetwork(...)`, sets
  `TetheringManager.setPreferTestNetworks(true)`, configures `SoftApConfiguration` (SSID/password,
  band 2.4 GHz) and calls `startTethering` — so the hotspot's upstream and DHCP DNS are the test
  network's.
- `bridge/ShizukuNetwork.java`: app side runs `TunPacketBridge` + `libhev-socks5-tunnel.so`
  (`hev.htproxy.TProxyService`, native lib 350,976 B in AliceBridge-1.0.21.apk) and a local
  SOCKS5 server `bridge/HotspotSocks.java` bound to the phone's physical `Network`.
- `HotspotSocks` rewrites **only port 53** to the chosen resolver; TCP/UDP otherwise goes to the
  physical network. AliceBridge points that resolver at its own remote backend (default
  `78.24.223.83`), which serves fake Quasar + OTA.
- For our app the same SOCKS layer can instead route quasar-destined TCP 80/443 to
  `127.0.0.1:<local server>` and answer quasar DNS locally — no external backend needed.

## Fake Quasar server contract (from `equasar_server.py`)

- `/check_updates` (also `/allow_update`, `/quasar/check_updates…`) returns
  `{"hasUpdate":true,"version":"5000000921","downloadUrl":"https://quasar.yandex.net/<platform>/ota/5000000921.zip","crc32":<crc32>,"critical":true,"fallbackUrl":same,"fallbackIp":<server ip>,"updateId":"150484"}`.
  The ZIP is served from the same host at `/<platform>/ota/<name>` — **no S3 needed**.
- `/get_sync_info` config for Max must inject (`_inject_adbd`, `_inject_tv_platform`):
  `system_config.adbd = {"remoteActivation":true,"network":true,"fullDurationMs":31536000000}`,
  same under `config.system_config`, `config.adbd`, plus
  `system_config["com.yandex.tv.services.platform"]={"adbEnabled":true,"developmentSettingsEnabled":true}`
  (and the same key directly under `config`). `network:true` follows the hardware-verified
  `ADB-GUIDE.md` 289-byte JSON; the TV-platform flags are the mechanism that actually enables
  ADB on Max, and `service.adb.tcp.port=5555` is already in `/vendor/build.prop`. The earlier
  `network:false` reading of `equasar_server.py` is superseded — see "Resolved discrepancy"
  below. (The `get_sync_info` handler also sends `Cache-Control: no-store`, per `ADB-GUIDE.md:112`.)
- `subscription: {"mode":"transaction"}` is part of the returned config.

## Open questions (ranked)

1. ~~**BLE provisioning protocol.**~~ **RESOLVED** — full GATT/profile/framing/credentials format recovered from
   `centaur-app-launcher.apk` (see section above). The `ssid_hash_code` algorithm is
   **`String.hashCode(ssid) % 32767`** (signed remainder, Java/C semantics), proven by ble-audit
   from the native `calcSsidHashcode` in `libquasar_daemons.so` (magic 0x80010003 + `sxth`,
   0x1b27e48/0x1b27e84) and the `ActivationManager` comparison at
   `smali_classes2/tf1/a.smali:1098-1130`; e.g. "test" 3556498 → 17662, "OpenStation" −426093718
   → −24417. Sending the full hash fails activation for practically every SSID.
2. **Hotspot DHCP DNS.** Resolved architecturally: root mode via iptables DNAT; Shizuku mode via
   test-network DNS + HEV/SOCKS interception. A normal unprivileged app cannot do it.
3. **Station trust.** Does factory `1.56` trust `root-aaa` / the provided `fullchain.pem` without
   patching the CA store? Kit reports success after factory reset on real Max hardware, which is the
   only evidence; keep as hardware-verification item.
4. **OTA acceptance.** `/check_updates` JSON shape and same-host `downloadUrl` verified in
   `equasar_server.py`; hardware acceptance still to be observed.
5. **884 MB delivery.** Design: download on the phone (Wi-Fi recommended), verify size + SHA-256
   (`8bb2df…`), cache in app storage, serve from `/yandexstation_2/ota/5000000921.zip`, and expose a
   user-supplied-file import path for offline installs.
6. **Persistence semantics.** What exactly must survive reboot: ADB markers (config re-applied by
   onboot while `/data/quasar/activate_*` exist), rootd/rc block from the 0921 root method, and
   OpenStation's own autostart. Depends on the chosen root method after 921; existing phase1/rc_block
   contract covers OpenStation side.

## Agent wave 1 ledger

| # | Agent | Track | Status |
|---|---|---|---|
| 1 | ble-smarthome-app | BLE in station smart-home APK | running |
| 2 | ble-setupwizard | BLE in SetupWizard/PlatformServices | running |
| 3 | ble-rcu | RCU GATT profile | running |
| 4 | ble-station-remote | station-remote APK | **done — negative** (LAN TCP only) |
| 5 | ble-platform-home | Alice UI / platform-home APKs | running |
| 6 | ble-firmware-bins | BLE strings in 0921 firmware | running |
| 7 | ble-public-research | public protocol sources | running |
| 8 | alicebridge-flow | Max flow in AliceBridge | running |
| 9 | alicebridge-network | DNS/network internals | running |
| 10 | alicebridge-hotspot | hotspot internals | running |
| 11 | alicebridge-backend | manual OTA backend | running |
| 12 | equasar-server | fake Quasar endpoints | running |
| 13 | equasar-ota | OTA serving logic | running |
| 14 | equasar-adb | ADB activation fields | running |
| 15 | certs-analysis | cert chain/trust | running |
| 16 | ota-0921-check | local ZIP availability | running |
| 17 | litekit-installer | lite-kit firmware installer | running |
| 18 | rootbridge-verify | root-bridge protocol | running |
| 19 | openstation-phase | phase1/phase2 contract | running |
| 20 | android-hotspot | hotspot APIs/permissions | running |
| 21 | android-dns-intercept | DNS interception design | running |
| 22 | android-vpn-tun | VPN/TUN feasibility | running |
| 23 | android-ble-central | BLE central design | running |
| 24 | android-adb-raw | raw ADB client review | running |
| 25 | yandex-app-apk | locate "Дом с Алисой" APK | running |
| 26 | yandex-app-ble | phone-app BLE protocol | running |
| 27 | session-ble-history | prior session evidence | running |
| 28 | quasar-sync-schema | Quasar config schema | running |
| 29 | docs-synthesis | end-to-end pipeline spec | running |
| 30 | pipeline-risks | adversarial blockers | running |
| 31 | app-architecture | class/file plan | running |
| 32 | build-baseline | current APK build check | running |

## Decisions

- Do not bundle the 884 MB OTA in the APK; design a downloader/cache and verify size+SHA-256 before serving.
- Reuse the existing ADB/root/OpenStation code; new code is limited to BLE provisioning, hotspot/DNS/Quasar server, OTA provider, and orchestration.
- BLE path is now evidence-backed: implement the central from Station Max's own `centaur-app-launcher` protocol. No accessibility automation, no dependency on the Yandex app.
- Network path: implement **root mode first** (iptables + local DNS/HTTP/HTTPS on the hotspot gateway), then **Shizuku mode** (test network + HEV socks5-tunnel + local SOCKS/DNS). Reuse `libhev-socks5-tunnel.so` (MIT, heiher/hev-socks5-tunnel) as a bundled jniLib.
- Serve the OTA from `https://quasar.yandex.net/yandexstation_2/ota/5000000921.zip` on our own TLS server; no S3 dependency.

## Next actions

1. Freeze the pipeline spec and split wave 2 into non-overlapping file lanes (see below).
2. Implement modules; build with Gradle at lowest priority; verify each lane by unit test or emulator where possible.
3. Hardware run on a factory-reset Max: BLE join → local DNS/TLS → 0921 → ADB → root → OpenStation.

## Wave 2 lanes (implementation)

| Lane | Files (new) | Contract |
|---|---|---|
| A. BLE central | `ble/BleProvisioner.java`, `ble/BleFrame.java`, `ble/BleCredentialsCodec.java`, `ble/SetupStatus.java` | scan/connect/frame read+write/notify; TLV encoding for the plaintext credentials record; status callbacks |
| B. Local DNS | `net/LocalDnsServer.java`, `net/DnsWire.java` | UDP+TCP :53, answers quasar domains with the server IP, forwards everything else upstream |
| C. Quasar TLS server | `net/QuasarServer.java`, `net/QuasarEndpoints.java`, `assets/quasar/{fullchain.pem,quasar-all.key}` | `/check_updates`, `/get_sync_info`, `/yandexstation_2/ota/*`, OTA status endpoints; embedded cert/key |
| D. OTA provider | `ota/OtaRepository.java`, `ota/OtaDownloader.java` | download official ZIP, verify size+SHA-256, serve bytes, import from file |
| E. Hotspot/root net | `net/HotspotController.java`, `net/RootNetSetup.java` | start SoftAp via root shell; iptables DNAT 53/80/443 from station IP to local ports |
| F. Shizuku net | `net/ShizukuNetworkService.java`, `net/ShizukuNetwork.java`, `net/HotspotSocks.java`, `net/TunPacketBridge.java`, `jniLibs/arm64-v8a/libhev-socks5-tunnel.so` | test network + preferred tethering + HEV/SOCKS with local quasar interception |
| G. Orchestrator/UI | `SetupOrchestrator.java`, `MainActivity` rewrite | stage state machine + status display |

### Resolved discrepancy: `adbd.network` (2026-12-13)

- `equasar_server.py` forces `"network": false` for `yandexstation_2` (reasoning: no `quasmodromNetworkActivateCmd`; `service.adb.tcp.port=5555` already in `/vendor/build.prop`).
- `hybrid/ADB-GUIDE.md` documents the **hardware-verified** 0921 subscription-Max response as `"adbd": {"remoteActivation": true, "network": true}` (289-byte JSON, SHA-256 `f8b3ab73…f0f7`) and states it enabled ADB after toggling debugging off.
- **Decision: `network: true`** in all injected `adbd` blocks, with the `com.yandex.tv.services.platform` flags (the mechanism that actually enables ADB on Max) under both `config.system_config` and `config`. Residual risk is limited to a quasar-daemon log line; the TV-platform path is what matters. Recorded in the quasar-server brief.
- **Host routing**: `updater.mobile.yandex.net` → 200 `{"hasUpdate":false}` for update paths, 403 otherwise (never proxied); `quasar.s3.yandex.net` → 403 always; quasar hosts → local handlers; unknown Host → 403.
- **Reinstall-loop guard**: `QuasarEndpoints.offerOta` (volatile boolean, default true) makes `/check_updates`/`/allow_update` return no-update once 921 is installed.

### Delivered (wave 2, verified so far)

- `ble/BleFrames.java` — encode (5-byte header, first chunk `MTU-5`, later `min(MTU-5,2048)`) + `Assembler` (validates version ≤1, totalLen ≤1 MB, no overflow). Pure Java.
- `ble/BleCredentialsCodec.java` — the station's compact TLV record (see below) + `{"plaintext":"<base64>"}` envelope. *(Rewritten 2026-12-14; the earlier proto3 `quasar.proto.BleCredentials` encoding was wrong for the plaintext path and produced status 1 on hardware.)*
- `ble/SetupStatus.java` — code table 0–7/100–109, tolerant JSON parse, terminal-success set {101,102,108,109}.
- `ble/BleSelfTest.java` — exact-hex TLV vectors (`"test"/"pw"/WPA` → `02047465737402707700` since gate 20; `"OpenStation"` / UNKNOWN hash → `039fa002707700`; NONE → token only), literal wire-type bytes, a `tlvRecord()`-equals-golden check for the journal accessor, and framing round-trips; pure Java, wired into `DeviceSelfTestActivity` as stage 0.

### BLE plaintext format — official app vs station (2026-12-14)

Reverse-engineering evidence for the credentials write, which previously failed on hardware with `100 STARTED` → `1 SOMETHING_WENT_WRONG`:

- **Official app** (`com.yandex.iot` «Дом с Алисой» 26.22.0, jadx tree in `work/re/apps/dom-alisoy/jadx/sources/defpackage`): its primary provisioning path asks the **server** to encrypt the payload and writes `{"ciphertext":…,"C":…,"M":…}` (base64 fields). `x-quasar-encrypt-mode` is 3 for cloud peripherals, 2 for Station/Mini, 1 for other devices (`ab2.java`), with the OAuth token in the request. Plaintext `{"plaintext": <bytes>}` is only a fallback when encryption returns HTTP 204 **and** the device is not a cloud device ("Developer's peripheral"); a cloud Station Max never takes it. So we cannot reuse the app's cloud path offline — and do not need to: the station accepts the plaintext record.
- **Record builder in the app** (`tw2.c`): `[wifiType BYTE]` → for types 0/1/2 `[len BYTE][SSID UTF-8]` → `[len BYTE][password UTF-8]` → `[len BYTE][x_token_code UTF-8]`. For type 3 (`UNKNOWN_WIFI_TYPE`) the SSID is replaced by a **2-byte little-endian** `(short)(ssid.hashCode() % 32767)`; type 4 (`NONE_WIFI_TYPE`) carries only the token. The byte written here is the **wire** value `OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4` (see the gate-20 correction below); the protobuf enum `ModelObjects$WifiType` (`WEP=0, WPA=1, OPEN=2, UNKNOWN=3, NONE=4`) is only the station's internal representation, and the native parser translates between the two. (`tw2.b` appends a CRC32-low16 for the *sound* path only, not BLE.)
- **Station parser** (`centaur-app-launcher`): GATT write → status `STARTED` → Gson `Base64EncodedEncryptedCredentials`; when `ciphertext/C/M` are all null it logs "Device key is presumably empty, let's assume credentials are unencrypted", parses `Base64PlaintextCredentials` (`plaintext` field), and calls JNI `NativeCryptographyModule_doNativeDecryptBlePlainTextCredentials` (`uo1/c$b`, `kk/b0`, `xo1/b$a`, `qv/d`). Any exception → status 1.
- **Native parser** in `libquasar_daemons.so`: function at `0x3954b1c` (JNI worker `0x14849b8`) reads byte 0 and compares it to 0–4, extracting length-prefixed strings with `std::string::substr` — i.e. exactly the TLV above, **not** a protobuf. Feeding it a proto3 message made byte 0 `0x08`, which the parser rejects as an invalid wifi type ("Input wifi type is invalid"), hence status 1.
- Our payload therefore is `{"plaintext":"<base64(TLV)>"}` with **wire** `wifiType=2` (WPA2 hotspot; see the 2026-12-14 wire-map correction below — an earlier build sent `1`, which the station decodes as WEP), fixed SSID `OpenStation`, a fresh random password per run, empty x-token. Golden vectors live in `BleSelfTest` and pass on device.

### Station-side credentials path — direct vs hash (2026-12-14, second pass)

The station consumes the decrypted record in `tf1/a.b` (`smali_classes2/tf1/a.smali`, lines 693–1470). The decisive branch:

- `v4 = wifiType == UNKNOWN || ssid == null || ssid.length() == 0`. The **direct path** (v4 false, security non-null) builds `WifiNetwork(ssid, null, security, hidden = !v4, …)`, i.e. a WPA record with an SSID is saved with **`hidden=true`**, independent of the station's scan.
- Otherwise the **hash path** iterates the station's scan `StateFlow` and compares `wo1.b.a(scannedSsid)` (the same `calculateSsidHash` exposed through the cryptography provider) to the record's `ssidHashCode`. A miss raises `WIFI_DATA_IS_INCORRECT` almost immediately; a hit builds the network from the **scan entry** (its security when the record's is null) with `hidden=false`. The UNKNOWN wire type maps to a **null** security (`yo1/a.a(proto)`: WPA→PSK, WEP→WEP, OPEN→NONE, NONE→NONE, UNKNOWN→null; the ordinal map in `yo1/a$a` has no entry for UNKNOWN, so the mapped value is 0 and the method returns null), so the scan entry supplies it. An UNKNOWN record carries no SSID, and the empty-SSID test (`tf1/a.smali:922` → `goto_3`) reaches the hash path before the security test, so that record can never fall into the direct branch regardless of what security the native layer reports.
- Security reaches the record through `IoSdkCryptographyContentProvider.decryptBleCredentials` → sealed `kc0.a` (plaintext `C0019a` / encrypted `b`) → use case `x9.c`/`x9.d` (`s9.a` JNI) → protocol `BleCredentials` with `ssids[0]`, `ssidHashCode`, `wifiType`, `password`, `xTokenCode`.
- The native plaintext parser (`0x3954b1c`) decodes the **wire type byte** as OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4 and re-encodes it into the protobuf `ModelObjects.WifiType` numbers (OPEN→2, WEP→0, WPA→1, UNKNOWN→3, NONE→4); disassembly at `0x3954b4c..0x3954bc8` (raw 0 → `mov w21,#2`, raw 1 → `mov w21,wzr`, raw 2 → `mov w21,#1`, raw 3 → `ldurh w23,[x9,#1]`). The wire enum is therefore **not** the protobuf enum, and sending WPA as byte 1 makes the station build a **WEP** config. The UNKNOWN record stores the hash as an **unsigned 16-bit LE** halfword (`ldurh`, builder stores it with `strh`), and the JNI worker reads it back **sign-extended** (`ldrsh w13,[sp,#0x88]`) — confirming the official app's `(short)(ssid.hashCode() % 32767)` (Java truncating remainder, not floor mod): `"OpenStation"` → −24417 (`0xA09F`), `"test"` → 17662. `calculateSsidHash` is native at `0x1b27e48` and computes `h=31*h+c` over UTF-16 chars, then the true remainder by 32767 with the dividend's sign.
- The station's `wifiList` GATT character (`uo1/d.smali`) is a Gson array of `{ssid, signal, secure}` (from `xo1/c`), republished every 3 s (`scheduleAtFixedRate(…, 0xbb8)`). Seeing «OpenStation» there is the precondition for the hash path; `secure` tells whether its scan classifies the AP as WPA.
- The wifinder connect (`f.invokeSuspend`) saves the network (`d.k` builds the `WifiConfiguration`, `hiddenSSID` from the network), calls `enableNetwork(id,true)`, then waits on the state flow filtered by `network.b(state)` = **SSID string equality + security enum identity**. Connected-state security is re-derived from the `ScanResult` capabilities (`"WEP"→WEP; "PSK"+"SAE"→PSK_SAE; "SAE"→SAE; "PSK"→PSK; "EAP"→EAP; else NONE`), so a WPA2-PSK AP matches the direct path's PSK and the scan-path entry alike.
- All join failures collapse into SetupStatus 2 (`kk/g`, `qt1/a` map WIFI_DATA_IS_INCORRECT, WIFI_CONNECT_TIMEOUT, WIFI_BAD_AUTHENTICATION, WIFI_REJECTED_BY_AP, WIFI_UNKNOWN, WIFI_CONNECTION_STATUS_FAILED → 2), hence the app's timing instrumentation: a hash miss reports in <2 s, an association timeout in ~20–30 s. Gate 19 sends UNKNOWN+hash when the station lists the AP and WPA+SSID otherwise (wire byte 2 since the gate-20 correction), logs the raw status timing, and keeps reading `wifiList` during the join attempt.

### Why UNKNOWN+hash is the normal shape — official app source (2026-12-14)

The official app's `ProvideConfig` handler (`sal.java`, `qrl.g`/`qrl.f`) passes the user's **hidden** flag straight into the record builder:

```java
bArrC = z3 ? tw2.c(i, ssid, password, token)      // hidden network: typed record, SSID in plaintext
           : tw2.c(4, ssid, password, token);     // visible network: UNKNOWN + SSID hash
```

and `tw2.c` maps the app-side index `i` to the wire byte (1→0, 2→1, 3→2, 4→3 UNKNOWN+hash, 5→4 NONE token-only); `qrl.g` assigns `i` from the JS `wifiType` string — `open`→1 (wire 0 = OPEN), `wep`→2 (wire 1 = WEP), `wpa`→3 (wire 2 = WPA), `none`→5, any unlisted string→4 UNKNOWN+hash. The assignments were re-read at bytecode level in the `classes5.dex` dump (`Lqrl;` method containing the `Can't build plaintext` log): sparse-switch at `3a3b3a` offset `02a5`, `open`→`const/4 v0,#1` at `02b1`, `none`→`move v0,v10` (`v10=5`) at `02bc`, `wpa`→`const/4 v0,#3` at `02c7`, `wep` falls to `02d2` with the pre-set `i=2`, and every non-equality/default path lands on `02d1 move v0,v9` (`v9=4`); `tw2.c` itself builds the byte with `b = 1; if (i==1) b=0; else if (i!=2) { b=3; if (i==3) b=2; else if (i!=4) { if (i!=5) throw; b=4; } }` and writes the UNKNOWN hash as `putShort((short)(ssid.hashCode() % 32767))` on a little-endian buffer. So the typed record with the SSID is sent **only when the user marked their network hidden**; a normal visible SSID always travels as UNKNOWN+hash and is resolved against the station's own scan — exactly the `hidden=true` (typed) vs `hidden=false` (scan) split in `tf1/a.b`. `ProvideAuthOnlyConfig` (`kal.java`) sends `tw2.c(5, "", "", token)` — the token-only NONE record — for the auth-only path, which is why NONE carries no SSID. The JS bridge signature (`provideConfig(id, ssid, password, hidden, wifiType, setupStatus)`) confirms the flag's meaning. Gate 19's AUTO mode therefore reproduces the official choice: the station lists the AP → UNKNOWN+hash; it does not → the typed WPA record (what the official app sends for hidden networks, which a station joins by active scanning).

### Wire-type correction found in gate 20 (2026-12-14) — the WPA byte was wrong

Re-checking the native dispatch against the official-app bytecode exposed an error in the earlier reading: the **wire** type byte is `OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4` (the parser's `0x3954b1c` switch: raw 0 → protobuf OPEN=2, raw 1 → protobuf WEP=0, raw 2 → protobuf WPA=1). The earlier table (`WEP=0, WPA=1, OPEN=2`) was the protobuf enum, not the wire format. Consequences:

- Every typed record this app sent through gate 18 went out as wire `1`, i.e. **WEP** — the station's direct path resolved it to `WifiNetwork$b.WEP` (`rn1/a.a`: WEP→WEP), built a `WifiConfiguration` with key management NONE and WEP keys (builder `d.g`, `pswitch_4`), and could never associate with a WPA2-PSK SoftAP. `WIFI_BAD_AUTHENTICATION`/timeout → SetupStatus 2. The UNKNOWN+hash shape was unaffected (wire 3 in both readings), but gates 16–18 never sent it.
- Third independent confirmation of the wire table: the QR-code parser (`st1/e.smali`, byte at offset 5) maps 0→OPEN, 1→WEP, 2→WPA, 3→UNKNOWN, 4→NONE before converting to the protobuf enum — identical to the BLE parser and to the official app's `tw2.c` usage.
- First-hand re-disassembly of the native parser (`work/re/tools/disasm_wiretype.py`, capstone, output `disasm_wiretype.txt`): `0x3954b48 ldrb w21,[x9]` reads the type; `cmp w21,#1; b.le` dispatches raw 0→`0x3954bc8 mov w21,#2` and raw 1→`0x3954ba0 mov w21,wzr`; raw 2→`0x3954ba8 mov w21,#1`; raw 3→`0x3954bb0 ldurh w23,[x9,#1]` (2-byte LE hash at offset 1); raw 4→`0x3954b6c` (NONE, all fields zero); anything else→error. The same listing proves the layout offsets the codec writes: typed SSID length at `[type+1]` (`0x3954bcc`), password length at `2+ssidLen` (typed, `0x3954bf8/0x3954c04`) or `3` (UNKNOWN, `w8=3` at `0x3954bc0`), token length right after the password bytes (`0x3954c40`, `w10 = passwordOffset + 1 + passwordLen`). The result-struct initializer called at `0x3954d68` stores the protobuf type as a 32-bit field (`str w1,[x0,#4]` at `0x3954480`) and the hash as a **16-bit** field (`strh w23,[x19,#0x20]` at `0x395544ac`, `work/re/tools/creds-ctor.txt`), so a negative `% 32767` remainder survives as its low 16 bits exactly as the codec writes them; for the typed and NONE paths `w23` is zeroed (`0x3954be8`, `0x3954b6c`).
- First-hand hash-function check (`work/re/tools/ssid-hash-fn.txt`): the native SSID hash at `0x1b27e48` loops `ldr w12,[x9],#4` + `add w10,w12,w10,lsl#5` (i.e. `h = 31*h + unit` over **32-bit units**) and reduces with the signed-division-by-32767 sequence (`smull` by `0x80010003`, `sub w9,w9,w9,lsl#15`, `add w20,w10,w9`), which is exactly `h % 32767` with C/Java sign semantics. For ASCII and BMP SSIDs one 32-bit unit equals one UTF-16 code unit, so this equals Java `String.hashCode() % 32767` — the value the codec writes; only astral (non-BMP) characters would diverge, and the SSID is the fixed ASCII `OpenStation`.
- Gate 20 fixes the constants (`BleCredentialsCodec`: OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4), the range guard (`wifiType < WIFI_TYPE_OPEN`), the golden vectors (`02047465737402707700`, `AgR0ZXN0AnB3AA==`, OPEN `0001610000`, token `020474…`), and adds literal wire-byte checks to `BleSelfTest` (`wireType()` asserts 0/1/2/3/4).
- Security path re-verified end-to-end for wire 2: native returns `bleWifiType` = protobuf WPA=1 and `bleWifiSecurity` = `PSK`; `jh1/b` builds `BleCredentials(ssid, ssidHashCode, wifiType, password, xTokenCode, PSK)`; `tf1/a.b` takes the direct path (`h()` false, SSID non-empty, security non-null) and `rn1/a.a(PSK)` → `WifiNetwork$b.PSK` → `d.g` `pswitch_1` sets `allowedKeyManagement` bit 1 (WPA_PSK) with the quoted `preSharedKey`. `xo1/d` order is WEP, PSK, EAP, SAE, NONE and `rn1/a$a` maps each to itself, so `PSK` is identity.
- Limit of the typed path worth knowing: the wire enum has no PSK_SAE variant, so a typed record is always plain `PSK`. If the phone's SoftAP runs WPA3-transition (`security 2`) or SAE-only (`security 3` in the readback), the station's scan entry is `PSK_SAE`/`SAE` and the wifinder's SSID+security identity match will not accept the PSK config — the hash path (which takes the scan entry's security) is then the only correct shape. On a WPA2-PSK SoftAP (`security 1`) both shapes can match.
- Independent host-JVM cross-check (`work/codec-crosscheck/`, 2026-12-14): `CodecCrossCheck` compares `BleCredentialsCodec.tlvRecord` byte-for-byte with `Tw2Reference`, a literal transcription of the official `tw2.c` (same index space 1..5, same 200-byte little-endian buffer, same `(short)(ssid.hashCode() % 32767)`). Matrix: all five wire types × SSIDs `OpenStation`/`test`/`a`/`Сеть-2.4ГГц`/`My Home Wi-Fi` × passwords empty/`pw`/12-char/63-char × tokens empty/`tok`/UUID = **300 cases, 0 mismatches**. This pins the layout (including UTF-8 lengths and the UNKNOWN hash) independently of the in-app goldens.
- Sabotage check for the wire invariant (2026-12-14): the pure-Java `BleSelfTest` was compiled on the host against a copy of the codec with the old bug (`WIFI_TYPE_WPA = 1`): it fails with `AssertionError: wire type of WPA`; the same harness against the committed sources prints `OK`. Working copies under `work/selftest-sabotage/` (the app tree was never edited). So the gate-20 regression is guarded by a test that was shown red under perturbation, not only green by construction.
- The rejection-retry shape flip now reuses the same `StationWifiList.preferHashPath` predicate as AUTO: a retry flips WPA→UNKNOWN only when the station listed the SSID and did not mark it `secure:false` (otherwise the pass would be spent on a hash path that cannot match or would build OPEN); UNKNOWN→WPA always flips, and an unknown visibility keeps WPA. This closes the case where pass 1 was AUTO→WPA precisely because `secure=false`, and the old retry rule still forced an UNKNOWN pass.
- An independent review of the gate-20 delta (codec, self-test, wifiList helpers, provisioner decision code, orchestrator retry/warning) found **no defects**; five nits were all fixed: the retry `secure` rule above, the ATT-MTU guard raised to `< 9` (a 5-byte frame header needs one payload byte, previously masked by the 23 floor), the "wifiList characteristic is absent" log no longer claims WPA when a repeat forced UNKNOWN, the codec comment now spells out that `tw2.c(1/3, …)` are app-side indices, and `tlvRecord`/`plaintextJson` tolerate a null SSID for NONE (the self-test pins `0403746f6b` for that case).
- Re-read of `tf1/a.b` on the full station smali tree (`D:/OpenStation-work/centaur/smali/smali_classes2`, 2026-12-14, post-gate-20) re-confirmed the branch exactly: typed records with a non-empty SSID go direct with `hidden = H xor 1`, where `H` (the "record type is UNKNOWN" flag from `BleCredentials.h()`) is 0 for a typed record with a non-empty SSID, so the **typed path is saved as a hidden network**; UNKNOWN+hash matches `wo1/b.a(scannedSsid) == record.e()` and builds from the scan entry with that entry's security and `hidden=false` (`Passphrase$Plain(password)` for non-NONE security, `Passphrase$None` for NONE). Typed records with a null SSID or null security fall through to the hash block, which is why the two shapes are exclusive.
- Payload/record identity (final gate-20 build, 2026-12-14): `writeConnectPayload` builds the TLV record once and wraps that exact array with `plaintextJsonForRecord`, so the `TLV: wire-тип …` journal line dumps the very bytes that are framed and sent — a second independent encoding can no longer drift from the wire. `BleSelfTest` pins the envelope of both production shapes against the convenience overloads. Re-run on the final sources: host cross-check **300 cases, 0 mismatches**; sabotage `FAILED: java.lang.AssertionError: wire type of WPA` vs clean `OK`; and `work/codec-crosscheck/StationView.java`, an independent decoder written from the native parser's field offsets (not from the codec), reads both production records correctly (`UNKNOWN record: type=3 hash=-24417 password=…`, `WPA record: type=2 ssid=OpenStation …`, `station-view: all fields round-trip`), including a UTF-8 SSID and a token-bearing record. On `emulator-5556`: `SELFTEST RESULT: PASS` — **28** PASS lines with the staged OTA firmware, **25** after a clean install (the three OTA-Range checks skip with `INFO: прошивка не готова`). The operator upgrade path was exercised for real: the Desktop gate-17 APK was installed, then gate 20 over it with `adb install -r` (`Success`, same debug certificate `77659745…`) and the post-upgrade self-test printed `SELFTEST RESULT: PASS` (25 checks). Final gate-20 APK 98 798 771 B, SHA-256 `563bb4e8e1212b79b174067971618918c80c6875bafc116379410acba808c61c`.

### Gate 21 — post-join status 1 and the plain-HTTP fallback (2026-12-14, phone log 13:39)

- Hardware run of the gate-20 APK finally cleared the Wi-Fi step: the station generated DNS and TCP through the tunnel (`oauth.yandex.ru`, NTP pools, `quasar.yandex.net`, `startup.mobile.yandex.net`, `uniproxy.alice.yandex.net`), opened TLS to `198.18.77.2:443` (517 → 3807 B) and the app logged `Станция: GET /check_updates -> 200`. Then, at 13:39:20, the station reported `status 1 (SOMETHING_WENT_WRONG)`, `+19906 ms после записи` — a post-join failure, not `status 2`.
- The 13:39:14 request to `198.18.77.2:80` (373 → 97 B) is consistent with the `/generate_204` reply (204 + `X-Start-Time` + headers ≈ 97 B), and the pasted log has no Quasar OTA-path listener line; so the exact failing request is **not proven**. The proven part is the stage: the station had network and had received the update manifest.
- Plain-HTTP routing was a real incompatibility regardless: `servePlain` redirected every quasar request except `/generate_204` to HTTPS with a 301, while the kit server (`equasar_server.py`) answers HTTP and HTTPS from the same routes. The station's update fallback is `http://<fallbackIp>/…`; it now reaches the same handlers, including OTA with Range/206. `DeviceSelfTestActivity` checks `HTTP OTA Range: 206` (code, `Content-Range`, 1024 B) and `HTTP /check_updates: 200`; with the staged 884 MB ZIP the run is **32 PASS**, clean data **26 PASS** (the three HTTPS and three HTTP OTA-Range checks skip).
- Post-join errors are no longer ignored: `SetupOrchestrator.blePostJoinError` is set when any error status arrives after `bleJoined` **or** after `stationReachedNetwork` (the first DNS/HTTP request from the station, proof it associated and routed packets even when the BLE build stays silent after 100). `waitBleJoin` throws immediately on that error instead of retrying, and `waitForOta` checks the same field at the top of its loop. The 5-minute retry budget is also enforced again: the old condition `bleStationRefused || left > 45 s` let a station refusal bypass the deadline and start another ~5-minute pass (the 13:39 log stayed alive until the operator cancelled at 13:48); it is now `left > 45 s` only. The run ends with a clear message and teardown.
- `check_updates` now emits a listener note with only `version`/`platform` and `offer`/`no-update` (never `device_id` or a token). The next hardware run shows whether the station already reports 0921 (manifest suppressed) or asked for the update (manifest offered), and the existing `GET /yandexstation_2/ota/… -> 206` line shows whether the ZIP was fetched.
- APK 98 799 849 B, SHA-256 `f868b5d5609256743a4d7e97e65b883249cbc4bf9e775b3e59132c8e81b73809`; Desktop copy `OpenStationInstaller-1.0.0-gate21.apk` (hash verified). On `emulator-5556`: `SELFTEST RESULT: PASS` (32 checks with the staged ZIP, 26 clean). Since a 0921 BLE build does not always send 101/102/108, a 5-second window of station DNS/HTTP traffic after the write also confirms the join (`STATION_NETWORK_GRACE_MS`), so the 90-minute OTA wait is entered without depending on the terminal notification.
- Next hardware run: if status 1 repeats, read `check_updates version=… -> offer|no-update` and the OTA GET code before changing anything else. If it was `no-update`, the station is already 0921 and the failure is in backend registration/ADB activation, not the update download.

### Gate 22 — `/register` and the post-join backend stage (2026-12-14, phone log 15:05)

- The 15:05 hardware run **disproves** the earlier note that 0921 never sends 101: the station sent `status 101 NETWORK_CONNECT_OK` at `+6240 ms` after the connect write (`BLE: Provisioning complete: station joined "OpenStation"`), then generated DNS (`quasar.yandex.ru`, `scbh.yandex.net`, `uniproxy.alice.yandex.net`, `report.appmetrica.yandex.net`, NTP pools), a plain-HTTP `/generate_204` (198.18.77.2:80, 373 → 97 B), and real-Yandex TLS flows through the SOCKS proxy. At `+20056 ms` it sent `status 1 SOMETHING_WENT_WRONG`, and the app stopped itself (Shizuku network released, WakeLock released, service destroyed). So the fail-fast and the 101 path both work.
- Status 1 is the station's backend-registration stage. The kit (`equasar_server.py`) proves the contract: `register_passthrough()` proxies `/register` to the real Yandex but **always** answers the station `{"message":"allvalid","status":"ok"}`; the file also warns that a canned “OK” in place of a real response makes the column report “что-то не так” (SOMETHING_WENT_WRONG). Our `QuasarServer` answered every non-faked path with 403, including `/register`.
- Implemented: `lowerPath.contains("register")` → 200 `{"message":"allvalid","status":"ok"}`. Every other non-faked quasar-host path is now replayed over TLS to the real backend (buffered, SNI from the `Host` header, 64 KB request / 1 MB response caps, 6 s connect / 10 s read) and relayed with `Content-Length`; when the exchange fails the station gets a local `{"status":"ok"}` instead of 403. Telemetry (`/glagol/`, `/telemetry`, `/metrics`) is answered locally. The self-test pins the register contract: **34 PASS, 0 FAILED**.
- The “Скачать лог” button (SAF `ACTION_CREATE_DOCUMENT`, `LogExport`, secret redaction) is present on both activities and survives rotation via the saved-state pending log.
- APK 98 802 496 B, SHA-256 `e258ea972b8af7665fae82dd1a9ae573dec76e3c609657fa9ee1e2d97d5b0df6`; Desktop copy `OpenStationInstaller-1.0.0-gate22.apk` (hash verified). On `emulator-5556`: `SELFTEST RESULT: PASS` (34 PASS, 0 FAILED with the staged ZIP).
- Next hardware run: read the full journal via the new export button. The key lines are `Станция: POST /register -> 200` (local allvalid), any `POST /… -> 200` relayed from the real backend, `check_updates version=… -> offer|no-update`, and `GET /yandexstation_2/ota/… -> 206`. A repeated status 1 without a register request would move the suspect to the SOCKS/UDP lane (NTP) or the backend proxy.

### Gate 23 — status 1 is the passport stage, and it is answered locally (2026-12-14, phone log 16:03)

- The exported gate-22 log (`OpenStation-20261214-160331.txt`) **has no `/register` request at all**. After `101` at `+6319 ms` the station resolves `oauth.yandex.ru` (16:03:08, TYPE28 and TYPE1), opens TLS to `87.250.251.227:443` at 16:03:09 — resolved on this machine as exactly `oauth.yandex.ru` — probes `scbh.yandex.net` on our hijacked `198.18.77.2:80`, and asks our fake Quasar for `check_updates` (16:03:13, `version=1.56.1.34.1278844160.20220415.22 platform=yandexstation_2 -> offer`). At 16:03:21 it sends `status 1`, 13 768 ms after 101, and stops. No OTA GET follows.
- The status-1 chain, proven from the stock smali: `kk/g.smali` maps only `SETUP_DEVICE_FAILED`, `DECRYPT_BLE_CREDENTIALS_ERROR`, `PASSPORT_AUTHORIZATION_FAILED` and `REGISTRATION_IN_BACKEND_FAILED` to `SOMETHING_WENT_WRONG` (Wi-Fi failures map to `CANNOT_CONNECT_TO_THE_WIFI`); `REGISTRATION_IN_BACKEND_FAILED` is never constructed at runtime in this build; the ~20 s activation failure is `tf1.a.a` → `AUTH_FAILED` (`ot1.j` error branch → `qt1.e` → `kk.g.a` → `PASSPORT_AUTHORIZATION_FAILED`). `tf1.a.a` submits `BleCredentials.g()` — the `x_token_code` field — to the passport provider (`yf1/f.q`: `authByCode`, `ADD_ACCOUNT_WITH_CODE` in `kn.s` with a 15 s timeout), so our empty code is what the station tried to redeem. The official app aborts provisioning when it cannot obtain an x-token (`qrl.java`, «Can't get xTokenCode»), confirming the field is mandatory. The diary hypothesis that the token is unnecessary is refuted.
- The kit certificate covers the whole auth leg: SANs include `oauth.yandex.ru`, `login.yandex.ru`, `mobileproxy.passport.yandex.net` (plus `startup.mobile.yandex.net`, `report.appmetrica…`, `uniproxy…`). The chain `leaf ← EM OV TLS CA - G3C ← AAA Certificate Services` is already accepted by the station: `check_updates` was served over TLS by our server in the same run. So the auth traffic can be terminated locally without a Yandex account.
- Implemented: `oauth.yandex.ru`, `login.yandex.ru`, `mobileproxy.passport.yandex.net` added to `HIJACK_NAMES`; `QuasarServer` routes them to a passport handler that answers every path locally — `POST /token` → `{"access_token":…,"expires_in":…,"token_type":"bearer",…}`, `login.yandex.ru` → a synthetic account (`id=1000000001`, `login=openstation`) — and never forwards anything upstream. The journal gets one deduplicated line per request: `passport <host> <method> <path> grant_type=… code_len=…` — the code value itself is never logged.
- Self-test on `emulator-5556`: `HTTPS oauth /token: 200` + `access_token`, `HTTPS login /info: 200` + `id`, `Passport listener: oauth POST в журнале`, `Passport listener: код не журналируется` — **38 PASS, 0 FAILED**, `SELFTEST RESULT: PASS`. Sabotage (both branches replaced by `{"status":"ok"}`) produced exactly `FAIL: HTTPS oauth /token: access_token` and `FAIL: HTTPS login /info: id` with `SELFTEST RESULT: FAIL`; reverted and re-run green.
- APK 98 803 148 B, SHA-256 `77ca85827ecef362c3e2880ab59ef47fc87421e66c53dd7c4eff26b789c9bdf6`; Desktop copy `OpenStationInstaller-1.0.0-gate23.apk` (hash verified). Open risk for the next hardware run: if the station's `authd` pins the passport certificate or verifies the token against BlackBox (a host outside the kit certificate), the passport lane will show a TLS/HTTP error instead of advancing; the first `passport …` lines and whether status 102/`/register` now arrives decide that.

### Gate 24 — the kernel exploit needs the kit's retry policy (2026-12-14, phone log 20:04)

- The gate-23 hardware run (`OpenSta1tion-20261214-200404.txt`) proves the passport bypass end-to-end: `passport oauth.yandex.ru POST /token grant_type=authorization_code code_len=0 …` → `POST /token -> 200` (a second call with `grant_type=x-token` follows), then statuses 102, 104, 109 and 103, an OTA `GET /yandexstation_2/ota/5000000921.zip -> 200`/`206` of ~600k TUN packets (~883 MB), the station rebooted into 0921, ADB over TCP answered `uid=2000(shell)`, and both exploit binaries were staged with matching SHA-256.
- The exploit itself failed: `RESULT: init_task not confirmed; abort` followed by `bridge: scan phase failed; NO writes done` (43 candidates reported, cap 8), ~20 s after the post-OTA boot. This is the kit's documented transient failure of the Mali reclaim race. `hybrid/station-max.sh` retries exactly this shape: `BOOTSTRAP_ATTEMPTS=20`, `BOOTSTRAP_BUDGET=600` s, backoff `2 3 5 5 10 10 15 20` (last repeats), per-attempt timeout `min(remaining, 300)` s; retriable only when stdout ends with `RESULT: (reader bring-up failed|scan phase failed; NO writes done)` (or the `bridge:` variants), with no other RESULT line, no transport-loss marker in stderr, and no `shell: exec …` / `RESULT: ESCALATION OK` / `RESULT: PERMISSIVE`; every attempt re-checks `pidof root-bridge`, live locks, the in-flight marker and that `/odm` is still `ro`.
- Our app had a single attempt and set the per-boot lock before it, so the run aborted and a rerun on the same boot was refused. Gate 24 implements the kit policy: `InstallerEngine.waitForStationSettle` reads `/proc/uptime` over ADB and waits until 150 s of uptime before the first attempt (the kit also warns against installing right after boot); `openBridgeWithRetries` makes up to 20 attempts inside a 600 s budget with the kit backoff and `min(remaining, 300 s)` per-attempt timeout. `RootBridge.awaitLine` classifies the two documented terminal lines (plus `RESULT: init_task not confirmed`) as `RetryableFailure`; every other fatal line, a READY timeout or an EOF stays fatal and is not retried. On clean exhaustion the `max_attempt_<boot>` lock is cleared (evidence: NO writes done) so the user can rerun without a power-cycle; any ambiguous outcome keeps the lock.
- Self-test on `emulator-5556`: `retryDelaySeconds(1..9)` = `2 3 5 5 10 10 15 20 20`, 20 attempts / 600 s budget, `attemptTimeoutMs(600s)=300s`, `attemptTimeoutMs(120s)=120s`, settle 150 s — **44 PASS, 0 FAILED**, `SELFTEST RESULT: PASS`; sabotage (backoff index shifted by one) produced `FAIL: Эксплойт: backoff 2 3 5 5 10 10 15 20 20 — 3 5 5 10 10 15 20 20 20` and `SELFTEST RESULT: FAIL`; reverted, rebuilt, green.
- APK 98 805 600 B, SHA-256 `955be9cdf756bfdaeee007c7c0c09e22ace49be7caff2d25d0d240515d359c99`; Desktop copy `OpenStationInstaller-1.0.0-gate24.apk`. Open risk: whether the scan failure was purely boot-time load. The next run journal logs the uptime wait, every attempt and every backoff, so it will show either `Runtime root получен` or up to 20 attempts ending in the clean-exhaustion message.

### Gate 25 — `esc-bridge` is not a shell; use the kit's `esc-shell` (2026-12-14, phone log 20:51)

- The gate-24 hardware run (`OpenStatio2n-20261214-205154.txt`) proves the retry policy and the exploit itself: the station was already on 0921, `waitForStationSettle` logged nothing (uptime > 150 s), ADB answered `uid=2000(shell)`, both binaries staged with matching SHA-256, and the first attempt escalated: `escalate: pid=…`, `mali: UK 11.13`, 15 reject cycles, `scan: 5689 pages, 2 hits -> init_task tasks@0x26b8cd8 comm@0x26b8f98`, `init_cred PA 0x26cb268 (cand 2): caps permitted=0x3fffffffff … uid_off=0x4`, `cred: usage=4 uid=0 …`, and `bridge: writing ids=0 caps=0x3fffffffff securebits=0 sid=57 (init)` at +7 s. The retriable scan failure of the previous run did not recur on a settled station.
- The next step failed: the app sent `id; cat /proc/self/status | grep CapEff; cat /proc/self/attr/current` and got no answer for 30 s, then `ОШИБКА: root-bridge: обрыв соединения при выполнении: id; …`. Root cause is the mode, not the exploit: `esc-bridge` is the kit's builtin command loop. Its string table documents the grammar — `\cat PATH | \ls DIR | \dmesg | \stat PATH | \chmod PATH MODE | \chown PATH UID GID | \write PATH [BASE64] | \append PATH [BASE64] | \cache-probe | \sid [NAME]` — and `[exec denied under sid=%u: plain commands run only under \sid shell; use \cat/\ls/\dmesg or \sid shell]`. Plain shell lines are therefore refused while the worker keeps the init SID, and the denial goes to stderr. Our `shell,v2,raw` pump only appended stream id 1 (stdout) and dropped id 2 (stderr), so the denial never reached the journal and the reader saw silence.
- The kit never uses `esc-bridge` for the install; its only invocation is `./root-bridge esc-shell < hybrid/install-run.sh`. The binary's own line for that mode is `shell: exec /system/bin/sh (root, u:r:shell:s0, stdio inherited)`. Gate 25 switches `RootBridge` to `esc-shell`: the worker execs a root shell with stdin/stdout inherited, there is no READY banner, and the first command doubles as the readiness probe (it waits in the pipe and runs once `sh` starts). The SID check accepts `u:r:shell:s0` (esc-shell keeps the shell domain by design: `shell: writing ids=0 caps=…; NO sid change`) as well as init.
- Also fixed while in there: `AdbClient.ShellStream` now merges stream id 2 (stderr) into the journal, so worker denials and shell errors are visible; `RootBridge` classifies the shell-mode terminal lines (`RESULT: scan phase failed`, `shell: cred write failed`, `shell: exec failed`, `shell: read-back check failed`) as fatal, while only the kit's documented no-writes lines remain retriable.
- Self-test on `emulator-5556`: **44 PASS, 0 FAILED**, `SELFTEST RESULT: PASS`. The root path itself is hardware-only; the next run journal should show `Root worker готов: uid=0, CapEff=0x3fffffffff, u:r:shell:s0` instead of the silent 30 s timeout.
- APK 98 805 500 B, SHA-256 `50c5310ead431020dec4860c09d5cdd1463c884d373183f6d68c7909c3478538`; Desktop copy `OpenStationInstaller-1.0.0-gate25.apk`.

### Gate 26 — adbd is a `disabled` init service: guard it, detach phase 1 (2026-12-15, phone log 00:09:50)

- The gate-25 hardware run reached further than any previous one: `Root worker готов: uid=0, CapEff=0x3fffffffff, u:r:shell:s0`, `Runtime root получен`, `SELinux переведён в Permissive (esc-flip)`, ADB key published, then the payload pushes: openstationd 5.8 MB, libonnxruntime 21.2 MB, libsherpa 4.1 MB, silero 0.2 MB, encoder 25.0 MB — all OK. At `00:09:09` the start of decoder.onnx failed with `ADB: канал 7 закрыт станцией до подтверждения записи (Connection reset)`, and the reconnect got `ECONNREFUSED` until the app aborted at `00:09:18`. The station never rebooted: the same journal shows `Станция: GET /tv/api/v4/settings -> 200` at 00:09:14 and `POST /tv/api/v4/updates -> 200` at 00:09:16, and the DNS/HTTP side kept answering.
- That combination — station healthy, adbd refusing TCP — identifies the failure as adbd **stopped**, not crashed. Evidence from the 0921 `system.img` (`D:\OpenStation-work\sys921`):
  - `service adbd /system/bin/adbd --root_seclabel=u:r:su:s0` has `class core`, `socket adbd stream 660 system system`, **`disabled`**, `seclabel u:r:adbd:s0`. A `disabled` service is never started by the class machinery; only an explicit `start adbd` (init command, `ctl.start`, or a property trigger) starts it.
  - `init.usb.rc` contains `on property:sys.usb.config=none && property:sys.usb.configfs=0` → `stop adbd`, and the only starts are the USB-config triggers (`sys.usb.config=adb`, `mtp,adb`, …). A crashed service would be restarted by init (it is not `oneshot`); a *stopped* one stays stopped. The nine seconds of `ECONNREFUSED` therefore mean `stop adbd` ran and nothing re-armed it.
  - The station's own APKs do not manage adbd: decompressed `classes*.dex` of ServicesIosdk, YandexSetupWizard, YandexTvPlatformServices, YandexTvPrivilegedServices and YandexUpdater contain no `adbd` / `service.adb.tcp.port` / `persist.adb.tcp.port` strings (the earlier "10 matches" in `ServicesIosdk` were false positives from the 0xda…0xff increment table in `libleds*.so`/`libquark_tv.so`/`libquasar_daemons.so`). The teardown comes from the platform's own USB-config path, most plausibly `UsbDeviceManager` re-initialising after a system_server restart.
  - The kit's own `install-device.sh`/`phase1.sh` never relies on adbd across its `stop`: it starts a short USB guard right before the system_server restart (`Короткий сторож USB на время перезапуска system_server`), which checks `init.svc.adbd`, and on a fault does `setprop sys.usb.config none` → wait for `stopped` → `setprop sys.usb.config adb` → `start adbd`. That guard exists precisely because this teardown happens on hardware.
- Gate-25 deviations that turned a normal teardown into a fatal abort:
  1. `stopStockUpdaterAndPersistAdbPort` (added before the pushes) ran `settings put global ota_disable_automatic_update 1`, `am force-stop com.yandex.launcher.updaterapp` and `pm disable-user --user 0 com.yandex.launcher.updaterapp` ~19 s before adbd went away. Package/device-admin changes are exactly the kind of event that makes the platform restart system_server (and `UsbDeviceManager` with it). `phase1.sh` already performs the same OTA/updater blocking at the kit's point — immediately before the reboot, under its own USB guard — so the premature copy is removed, not reordered.
  2. The app had no way to bring a stopped adbd back: it gave up after 6 attempts × (1.5…12 s) and `connectPushClient` returned `ECONNREFUSED` after ~9 s. The kit waits `RECONNECT_TIMEOUT=60` s for ADB to return.
  3. Phase 1 was executed synchronously over the ADB socket (`bridge.exec("sh os_phase1.sh …; echo AB_PHASE1_EXIT=$?")`). `phase1.sh` runs bare `stop` and `start` (system_server restart) — that is guaranteed to kill adbd in the middle of the script, and the app would have lost the exit status and never issued the reboot. The old `waitForBoot` then returned on the *same* boot (its only check was `sys.boot_completed=1`), so phase 2 would run against a station that had not rebooted yet.
- Gate 26 changes:
  - New asset `scripts/adbd_guard.sh`, staged *before* the exploit (in `stageExploit`, so it exists the moment root does) and started from the root shell right after `ensurePermissive`. It is a detached `setsid` shell with `/dev/null` stdio, so it does not depend on the adbd socket and survives `stop adbd`. While `$DATA/tmp_guard.pid` exists it checks **only** `init.svc.adbd`; when the service is not `running` it sets `persist.adb.tcp.port=5555`, `service.adb.tcp.port=5555`, `sys.usb.config=adb` and runs `start adbd` (fallback `setprop ctl.start adbd`). It never stops or reconfigures a running adbd — the kit's teardown-and-restart loop is only safe inside its short pre-`start` window, and running it for minutes would flap adbd every few seconds during the 74 MB push. ~300 iterations ≈ 10 min; `phase1.sh` removes the same pid file before its own `stop` (line 600) and re-creates it for its kit guard, so exactly one guard owns the file at a time.
  - Push policy: `PUSH_MAX_ATTEMPTS=9` with backoff `2000 3000 5000 8000 12000 20000 30000 45000` ms, and `connectPushClient` waits up to 45 s for adbd to return instead of ~9 s. Every reconnect reads `/proc/sys/kernel/random/boot_id` and throws `StationRebootedException` if the boot changed, so a mid-run reboot aborts with a clear message rather than continuing against the wrong boot.
  - Phase 1 is now launched detached: `rm -f phase1.exit; ( sh os_phase1.sh </dev/null > install-phase1.log 2>&1; rc=$?; echo $rc > phase1.exit; [ $rc -eq 0 ] && reboot ) </dev/null >/dev/null 2>&1 & echo AB_PHASE1_STARTED`. The subshell's stdio are files, its parent session is the root shell (a pty session that survives `stop adbd`), so the script completes through the init restart and reboots the station itself on success. `awaitPhase1` then polls `phase1.exit` over fresh ADB connections (3 s period, 20 min budget, re-scanning the /24 every 30 s for a changed DHCP lease), dumps `install-phase1.log` into the journal on a non-zero code, and only returns once the station answers `sys.boot_completed=1` on a **different** `boot_id`.
  - `openstation.rc` gained an explicit `start adbd` at `sys.boot_completed=1` (the file already set `persist/service.adb.tcp.port` there), so phase 2 always has ADB even if the USB trigger did not fire. Gate 31 (2026-12-15) changed that directive to `restart adbd`: by `sys.boot_completed=1` adbd is usually already running (`persist.sys.usb.config=adb` starts it USB-only), and `start adbd` is a no-op on a running service, so the TCP port set on the line above never reached the daemon. The kit's own hardware-proven `/odm/etc/init/adbd_tcp.rc` uses exactly `setprop service.adb.tcp.port 5555` + `restart adbd`.
- Self-test on `emulator-5556`: 71 PASS lines, 0 FAIL, `SELFTEST RESULT: PASS`, including the new checks `ADB push: backoff 2..45 с, 9 попыток под сторожа adbd`, `Фаза 1: отвязанный запуск, exit-файл и self-reboot`, `adbd_guard.sh: поднимает остановленный adbd и не трогает работающий` (also asserts no top-level `stop adbd` / `setprop sys.usb.config none` in the guard), `phase1.sh: снимает pid сторожа adbd перед своим stop`, `openstation.rc: стартует adbd после загрузки`. Sabotage (one backoff value 20000 → 15000) produced exactly `FAIL: ADB push: backoff 2..45 с, 9 попыток под сторожа adbd — 2000 3000 5000 8000 12000 15000 30000 45000 45000` and `SELFTEST RESULT: FAIL`; reverted, rebuilt, green.
- APK 99 239 121 B, SHA-256 `72cc5e036543300c961a85b4ff3bbc7bd3f248c6f45b1075da534c4f679d6ff4`; Desktop copy `OpenStationInstaller-1.0.0-gate26.apk`.
- What the next hardware run must show if the diagnosis is right: the pushes complete (the guard only shows work in `/data/local/openstation/adbd-guard.log` if adbd actually stopped); if the bridge dies with adbd, the app re-opens it (one more Mali run) and continues; phase 1's outcome arrives as a `phase1.exit` file and the station reboots by itself.

### Wave 2 build status (2026-12-13 19:5x)

- Gate build `:app:assembleDebug` exit 0 with: `BleFrames`, `BleCredentialsCodec`, `SetupStatus`, `BleSelfTest`, `BleProvisioningListener`, `BleProvisioner` (1050 ln), `DnsWire`, `LocalDnsServer` (528 ln), `QuasarEndpoints`, `QuasarServer` (1283 ln), `OtaRepository` (450 ln), `OtaDownloader` (424 ln), `HotspotShell` (488 ln), `RootShell` (177 ln). Log: `work/build-gate2.log`.
- `fullchain.pem` SANs include `quasar.yandex.net`, `*.quasar.yandex.net`, `scbh.yandex.net`, `quasar.s3.yandex.net`, `quasar.yandex.ru`, `startup.mobile.yandex.net`, `rpc.alice.yandex.net`, `uniproxy.alice.yandex.net`, `login.yandex.ru`, … (SAN list verified). So every host we hijack can terminate TLS on this one cert.
- `LocalDnsServer`: UDP+TCP, exact + suffix hijack, A→answerIp, AAAA/other→NOERROR empty, upstream forward with TCP retry on truncation/timeout.
- `QuasarServer`: Range/206 with `Accept-Ranges`, 416 handling, streaming from `OtaRepository.open(offset)`.
- Phone-root mechanics confirmed: AliceBridge root mode = `su -c` (`RootShell.run`), i.e. requires a rooted phone; Shizuku is the unrooted path. `HotspotShell` = `app_process` privileged helper.
- Existing `InstallerEngine.install()` already performs: probe → root via bundled exploit (only on 0921/kernel 4.9.113/SDK 28/boot id) → permissive → ADB key publish → payload push → `os_phase1.sh` (on 0921 since gate 32: `/odm/etc/init/openstation.rc` → `/odm/bin/os-boot` → `os_boot.sh`, persistent ADB guard + `openstationd` autostart; older note below about `rc_local.sh` is historical gate 32) → reboot → `os_phase2.sh` → "OpenStation 2.0.3".
  - Gate 32 (2026-12-15) makes the `rc_local.sh` part historical. On 0921 `/vendor` is dm-verity-protected; the flasher's own recon says the `rc_local.sh` boot hook "не работает на 0921 — раздел read-only + dm-verity; запись ломается или откатывается" (`work/recon/from_flasher/README.md:152`, `НОВЫЕ-МЕТОДЫ.md:387`), while `probe_vendor_rw` can still "succeed" because the probe write sits in page cache. The 05:38 log took exactly that `/vendor` branch (`Внедрение автозапуска openstationd в /vendor/bin/rc_local.sh`) and its `/vendor` audio writes failed in the same run — so the station got no durable boot hook. `phase1.sh` now sets `VENDOR_RC_PERSIST=0` and always installs the kit-proven `/odm/etc/init/openstation.rc` → `/odm/bin/os-boot` → `os_boot.sh` chain; `VENDOR_RW` gates only the best-effort audio patch. In the same gate, `rc_block.sh` drops a stale `pause_usb_guard` when it is sourced at boot: a phase 1 that died between its `touch` and its own `rm` would otherwise pause the ADB guard on every boot, leaving a station whose adbd came up USB-only without TCP ADB and no way to re-run the installer without USB.

### Emulator verification (API 28, x86_64, 2026-12-13 20:0x)

- Gate-6 APK (98,702,417 B, full tree incl. Shizuku lane) installs; `MainActivity` launches; the "Автонастройка (сброс → 921 → OpenStation)" button opens `AutoSetupActivity` (runtime location permission auto-granted on the emulator).
- AutoSetupActivity UI verified via `uiautomator dump`: hotspot SSID (default `OpenStation-<androidId4>`) and password fields; OTA card shows "нет: скачайте 5000000921.zip или импортируйте файл" with Скачать/Импорт; **Старт disabled while `repo.isReady()` is false**; log pane shows the stage banner and permission grants.
- APK contents: `lib/arm64-v8a/libhev-socks5-tunnel.so` present; Shizuku classes present; `localhost OTA import` end-to-end test pending (884 MB push to the emulator in flight).
- Official ZIP on disk verified SHA-256 `8bb2df2f…13eee` (= `OtaRepository.EXPECTED_SHA256`).

### Wave 3 (queued)

1. **Shizuku mode** (`shizuku-lane` in flight): `net/shizuku/{ShizukuNetworkService,ShizukuNetwork,HotspotSocks,DnsProxy,TunPacketBridge}`, `hev/htproxy/TProxyService`, `jniLibs/arm64-v8a/libhev-socks5-tunnel.so`; build.gradle deps `dev.rikka.shizuku:api/provider`; manifest provider entry must be added by the manifest owner after the lane reports it.
2. **Orchestrator mode selection**: use ShizukuNetwork instead of HotspotController+RootNetSetup when `su` is unavailable and Shizuku is granted; same DNS/Quasar servers on 127.0.0.1 ports.
3. **OTA staging UI**: download/import buttons + progress (requested from the orchestrator lane).
4. **Hardware test** per `docs/HARDWARE_TEST.md`.

### Wave 2 gate result (2026-12-13 19:46)

`:app:assembleDebug` **exit 0**, APK 98,308,940 B at `app/build/outputs/apk/debug/app-debug.apk`. Log `work/build-gate4.log`.
APK verified with aapt2 34.0.0: package `dev.openstation.installer`; permissions include BLUETOOTH_SCAN (neverForLocation), BLUETOOTH_CONNECT, legacy BLUETOOTH/ADMIN/LOCATION (maxSdk 30), CHANGE_WIFI_STATE, FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS; two activities (`.MainActivity`, `.AutoSetupActivity`) + KeepAliveService; assets contain `quasar/fullchain.pem|quasar-all.key|root-aaa.pem` and the Alice/exploit payloads.

Lane evidence (agent-run, no Gradle in lanes):
- dns-lane: 66 PASS / 1 SKIP (system DNS on :53) / 0 FAIL harness; A/AAAA/suffix/forward/TCP-retry semantics as specified.
- quasar-server: live TLS 1.3 handshake with SNI `quasar.yandex.net`; routing probe 24/24; `/check_updates` 278 B; `/get_sync_info` 563 B with three `network:true` adbd blocks; all Range cases; javac clean.
- root-net-lane: javac clean; reflection variants for SoftApConfiguration passphrase and TetheringManager/ConnectivityManager; legacy API 26–29 fallback added (SoftApConfiguration is API 30+, premise corrected).
- ble-provisioner: ATT chunk ceiling fix (`frameMtu = mtu - 3`), javac clean.

Known follow-up before hardware: `SetupOrchestrator.DNS_PORT` is still `53` (must be `5354`; app UID cannot bind sub-1024 — the DNAT maps station:53 → gateway:5354). Being fixed by the orchestrator lane.

### Residual risks (record)

1. **TLS notBefore vs station clock**: cert valid from 2026-10-20. A factory-reset station must have correct time before the first HTTPS to us. Hardware-verified kit run (2026-11-08) implies NTP over the tethered internet happens first; watch `UPDATE_DOWNLOAD_START` and log TLS failures during hardware test.
2. **`network:true`** kept per ADB-GUIDE; if ADB does not come up, retry `network:false` (single field, server-side switch).
3. **Write chunk cap** raised to `MTU-3` in BleProvisioner (ATT limit) — station assembler is chunk-agnostic.

### Frozen interfaces (wave 2)

```java
package dev.openstation.installer.ble;
interface BleProvisioningListener {
    void onLog(String line);
    void onStatus(int statusCode, String name);
    void onProvisioned(String ssid);          // NETWORK_CONNECT_OK received
    void onError(String message, Throwable t);
}
final class BleProvisioner {
    BleProvisioner(Context ctx, BleProvisioningListener l);
    void start(String ssid, String password, String xTokenCode);
    void stop();
}

package dev.openstation.installer.net;
final class HotspotController {          // FINAL, on disk 19:56
    HotspotController(Context ctx);
    String start(String ssid, String password) throws Exception;  // returns tethered iface
    void stop();
    String gatewayIp(String iface);
    boolean isRunning(String iface);
}
final class RootNetSetup {               // FINAL, on disk 19:58
    RootNetSetup(Context ctx);
    void apply(String apIface, String gatewayIp, int dnsPort, int httpPort, int httpsPort)
            throws IOException;
    void revert();
}
final class LocalDnsServer implements AutoCloseable {
    LocalDnsServer(String listenIp, int port, String answerIp,
                   Set<String> hijackNames, InetAddress upstreamDns);
    void start(); void close();
}
final class QuasarServer implements AutoCloseable {
    QuasarServer(Context ctx, int httpsPort, int httpPort,
                 OtaRepository ota, QuasarEndpoints endpoints);
    void start(); void close();
}
final class QuasarEndpoints {           // config/data for handler
    String platform;                    // "yandexstation_2"
    String otaVersion;                  // "5000000921"
    long otaCrc32;
    String localIp;
}

package dev.openstation.installer.ota;
final class OtaRepository {
    File file(); boolean isReady(); long length();
    InputStream open(long offset) throws IOException;
    void importFrom(Uri uri) throws IOException;   // SAF, then size+SHA-256 verify
}
final class OtaDownloader {
    interface Listener { void onProgress(long read, long total); void onDone(); void onError(Exception e); }
    OtaDownloader(OtaRepository repo, Listener l);   // resumes .part, verifies, promotes
    void start(); void cancel();
}
```

### Wave 3 progress — on-device self-test round (2026-12-13 20:31–20:45)

- Gate 7 (20:31:46) and gate 8 (20:37:00): `:app:assembleDebug` BUILD SUCCESSFUL, APK 98 745 144 B; `DeviceSelfTestActivity` present in the manifest (exported=true, no permissions beyond the app's).
- On-device self-test on `emulator-5554` (API 28, system image built 2026-10-21), all on the real Android runtime:
  - `LocalDnsServer`: A `quasar.yandex.net` → 192.168.43.1 with QR+AA, ANCOUNT=1; AAAA → NOERROR/0 answers; outside-hijack `example.com` forwarded via 8.8.8.8 → rcode 0, 2 answers. **PASS**.
  - `QuasarServer` (18443/18080): `/get_sync_info` 200 with `remoteActivation:true`, `network:true`, `com.yandex.tv.services.platform`, `"spotter":"alisa"` (5/5); `/check_updates` 200 `hasUpdate:false` with `offerOta=false`; Host `quasar.s3.yandex.net` → 403; plain `/generate_204` → 204; OTA `Range: bytes=0-1023` → 206, `Content-Range: bytes 0-1023/883745882`, exactly 1024 bytes. **PASS** (15 checks).
- Found on-device (desktop JVM cannot see it): `KeyStore.getInstance("JKS")` is absent on Android → `QuasarServer` failed to start (`JKS not found`). Fixed to `PKCS12` (`QuasarServer.java:1112`); lane re-verified with a desktop TLS probe (TLSv1.3, peer CN=quasar.yandex.net).
- Fixed per kit `ADB-GUIDE.md:112`: `/get_sync_info` now sends `Cache-Control: no-store` (`QuasarServer.java:320`).
- Fixed per AliceBridge `RootShell.java:90-91` and net-audit BLOCKER: the 80/443 DNAT rules are now scoped `-d <gateway>` (only traffic already addressed to the hotspot gateway, i.e. our DNS answers/`fallbackIp`), DNS 53 stays destination-agnostic. Generated-script evidence (root-net-lane):
  `-A OPENSTATION_NAT -i 'wlan0' -p udp --dport 53 -j DNAT --to-destination '192.168.43.1:5354'`
  `-A OPENSTATION_NAT -i 'wlan0' -d '192.168.43.1' -p tcp --dport 443 -j DNAT --to-destination '192.168.43.1:8443'`
  Other station traffic now falls through to the FORWARD ACCEPT rules untouched, so music/Alice/video keep their real destinations.
- Certificate: host `openssl verify -CAfile root-aaa.pem -untrusted fullchain.pem` → `fullchain.pem: OK` (leaf 2026-10-20 → 2029-01-22; intermediate `EM OV TLS CA - G3C` 2025-05-14; root AAA 2004 → 2028). The emulator's system store rejects the intermediate with "Certificate blacklisted by public key": its image is from 2026-10-21 and blacklists a 2025 CA; the 0921 image (2021) cannot contain that entry, and the hardware kit run proves the station accepts this pair. The self-test is being reworked to verify the chain against the bundled AAA root (definitive) and log the emulator blacklist as INFO.
- net-audit findings fixed (verified by the quasar-server lane with a real-class probe):
  - `/check_updates` and `/allow_update` now parse `version`, `platform` (fallback `device_type`) and suppress the offer for a station already on 0921 or on another platform (`QuasarServer.java:395-452`, logic mirrors `equasar_server.py:784-818`) — closes the re-download/reinstall window before ADB flips `offerOta`. Probe: `version=5000000921` → `{"hasUpdate":false}`, `version=1.56.1.34` → `hasUpdate:true`, `platform=yandexmini` → false, `500000` / `5000000921.1` / `999.5000000921.0` prefixes → false.
  - `/generate_204` now returns `X-Start-Time: <epoch µs>` (`System.currentTimeMillis()*1000`) with `Content-Length: 0` on GET and HEAD, over both HTTPS (`QuasarServer.java:301`) and plain HTTP (`:471`) via `sendNoContentWithStartTime` (`:888`). Kit evidence `equasar_server.py:550-557`, `:763-768`: the station sets its clock through this endpoint — directly mitigates residual risk 1. Probe: header present in all four GET/HEAD × HTTP/HTTPS cases.
- Shizuku lane delivered `net/shizuku/*` + `hev/htproxy/TProxyService` + `libhev-socks5-tunnel.so` + build.gradle deps, javac clean against android-34 and Shizuku 13.1.5; no device/emulator run. `hotspotAddress()` getter being added; orchestrator mode selection (ROOT vs SHIZUKU) in flight.

### Wave 3 close-out — gate 9, UI gating, HEV ELF (2026-12-13 21:05–21:15)

- Gate 9 (21:05): `:app:assembleDebug` BUILD SUCCESSFUL; `:app:compileDebugJavaWithJavac` actually executed (not up-to-date) with only the 7 pre-existing androidx-annotation warnings; APK reinstalled on `emulator-5554` (`Success`).
- Gate 9 on-device self-test: every DNS / Quasar / OTA check PASS again (A 192.168.43.1 QR+AA ANCOUNT=1; AAAA empty; outside-hijack forwarded; `/get_sync_info` 200 with `remoteActivation:true` + `network:true` + platform block + local config; `/check_updates` 200 `hasUpdate:false`; Host `quasar.s3.yandex.net` 403; HTTP `/generate_204` 204; OTA `Range: bytes=0-1023` → 206, `Content-Range: bytes 0-1023/883745882`, exactly 1024 bytes). TLS handshake fetched the real chain: TLSv1.2, `TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256`, 3 certs, subjects leaf `CN=quasar.yandex.net` → `CN=EM OV TLS CA - G3C` → `CN=AAA Certificate Services`.
- **Self-test defect found (not a product defect)**: the "definitive" check used `TrustManagerFactory` initialised with a PKCS12 holding only `root-aaa.pem`. On Android that factory is Conscrypt's `TrustManagerImpl`, which applies the **system certificate blacklist even to a custom KeyStore**, so the 2026-10-21 emulator image rejected the chain with `Certificate blacklisted by public key … EM OV TLS CA - G3C`. The 0921 image (2021) cannot contain that blacklist entry, and the hardware kit accepts the pair. Fix in flight: validate the chain directly with JCA (`leaf.verify(intermediate)`, `intermediate.verify(root)`, root self-signature, `checkValidity()`, CA basicConstraints, SAN/EKU) — no Conscrypt trust machinery; the system handshake stays informational (blacklist → INFO).
- UI gating check on API 28 (no root, no Shizuku): `AutoSetupActivity` shows `Режим: Shizuku требует Android 13+ (arm64); root не найден`, `Старт` `enabled=false`, OTA card `готова: 5000000921.zip (884 МБ, SHA-256 проверен)`; minor: the status line still reads `Готов к автонастройке` while Start is disabled (status ignores `modeReady`) — queued as a minor fix.
- HEV library verified on the host: `libhev-socks5-tunnel.so` 350 976 B, SHA-256 `2D3EF84D…B739AF`, ELF64 AArch64 `DYN`, `NEEDED` only `libc/libm/libdl`, `GNU_STACK` RW (non-executable), exports `JNI_OnLoad` + `hev_socks5_tunnel_main[_from_str|_from_file]`; the JNI registration strings (`hev/htproxy/TProxyService`, `TProxyStartService`, `TProxyStopService`, `TProxyIsRunning`, `TProxyGetStats`) exactly match `app/src/main/java/hev/htproxy/TProxyService.java`. Runtime still untested: the x86_64 emulator cannot load arm64 code and Shizuku mode needs Android 13+/arm64.
- Gate 10 (21:19–21:24): the definitive TLS check was replaced with pure-JCA X.509 verification (`verifyChainAgainstRoot`: leaf/intermediate/root `checkValidity`, `verify(PublicKey)` down the chain plus root self-signature, intermediate CA bit, leaf SAN dNSName `quasar.yandex.net`, EKU serverAuth if present). `trustManagerFor()`/`TrustManagerFactory` removed. On-device result: `PASS: TLS: цепочка против AAA root`, `PASS: TLS: CN=quasar.yandex.net в цепочке`, the Conscrypt blacklist line stays INFO, `SELFTEST RESULT: PASS`. Sabotage (anchor replaced by the leaf from `fullchain.pem`) produced `FAIL: TLS: цепочка против AAA root — подпись intermediate не сходится с root (SignatureException)` and `SELFTEST RESULT: FAIL`; sabotage reverted, final run PASS. Caveat: this is not full PKIX (no CRL/OCSP, name constraints or policies, deliberately) and the check assumes leaf→intermediate order; cert expiry after 2028-12-31 (root) / 2029-01-22 (leaf) will fail it until the kit is updated.
- Shizuku audit close-out: finding 2 (DNS redirect without a live loopback listener) was stale — `runShizuku` binds `127.0.0.1:5354` and starts Quasar `8443/8080` before `network.start()` (`SetupOrchestrator.java:452-460, 493-511`). Fixed: TUN PFD written with `PARCELABLE_WRITE_RETURN_VALUE` (fd leak per prepare, `IShizukuNetwork.java:125`), `stop()` no longer runs the synchronized binder `service.stop()` on the caller thread (ANR up to 20 s during hotspot start), and the liveness gap (MAJOR 1): a 2 s monitor now checks `TProxyIsRunning()`, `packets.error()`, `service.status()`, treats a non-empty `error` or three consecutive `!ready` ticks as failure, refreshes the physical `Network` via `HotspotSocks.updatePhysical()` (closes sockets bound to the old network) and fails after 15 s without a usable network. Deferred deliberately: an end-to-end DNS/HTTP probe through the test network before `onReady` — a dead HEV path therefore still surfaces only as a station-side timeout on the first hardware run (recorded as a residual risk).
- Wave-3 audit fixes that landed on top of gate 10: BLE (no chunk retry after a failed `onCharacteristicWrite` callback — retry only when `writeCharacteristic()` returned false; `x_token_code` wired through a 3-arg codec overload and self-test; watchdog 330 s; wifiList read before the connect write); OTA (`importFrom` hashes the `.part` before replacing anything, `.bak`-protected `moveReplacing`, strict 200/206 length checks, free-space prechecks, interrupt-responsive `crc32`); orchestrator/UI (`importing` is process-wide and survives rotation, shared io executor, 2 h `PARTIAL_WAKE_LOCK` for download/import, identity-CAS on `sharedDownloader` under `DOWNLOAD_LOCK`, status line shows the mode reason instead of "Готов к автонастройке", Shizuku requires SDK 33); dead proxy cluster and the `passThrough` flag removed from `QuasarServer`/`QuasarEndpoints`.
- Gate 11 (21:33–21:36, full tree with all of the above): `:app:assembleDebug` BUILD SUCCESSFUL, `:app:compileDebugJavaWithJavac` executed (only the 7 pre-existing androidx-annotation warnings); APK installed (`Success`); after the force-stop ritual the on-device self-test printed all DNS/Quasar/OTA checks PASS, `PASS: TLS: цепочка против AAA root`, `PASS: TLS: CN=quasar.yandex.net в цепочке`, the blacklist line as INFO, and `SELFTEST RESULT: PASS` with no FAIL lines. UI re-check on API 28: `Режим: Shizuku требует Android 13+ (arm64); root не найден`, `Старт` disabled, status `Старт недоступен: нужен root или Android 13+ с Shizuku`.

### Wave 4 close-out — engine/orchestrator/manifest audits and gate 12 (2026-12-13 22:00–22:45)

Test device for every on-device step below: `emulator-5556` (LDPlayer `ostest`, API 28); the operator's `emulator-5554` was not touched.

- **Installer-engine audit (1 blocker, 4 major, 4 minor), all fixed and evidenced:**
  - BLOCKER `AdbCrypto`: `publicKeyString()` used to publish the base64 X.509 SubjectPublicKeyInfo (294 B), which `adbd_auth.cpp`/`android_pubkey_decode` rejects. It now emits the 524-byte `android_pubkey` blob (u32 64 LE, n0inv, 256-byte LE modulus, rr = 2^4096 mod N, u32 65537 LE) followed by the `adb_keys` comment. `AdbKeyHarness`: `RESULT: PASS (23 checks)`, including byte-identity with a real `adb keygen` fixture and a token-signature verify; sabotage `sabotage-exponent` and `sabotage-length` both exit 1 with `RESULT: FAIL … sabotage detected`.
  - `AdbClient.shell()` now returns `-1` when no exit frame arrived (previously 0 → dead channel looked like success); `CLSE` no longer releases an OKAY permit; `channelWrite`/`SyncReader.readExact` wait in 250 ms slices, fail on `remoteClosed`/`readerError`/90 s deadline. `FakeAdbdHarness`: `RESULT: PASS (14 checks)` — FIN-on-write fails in 253 ms, CLSE-before-OKAY throws, RootBridge close no longer hangs. (RootBridge itself needed no change.)
  - `InstallerEngine.install()` gates on `supportedBuild()` (`AB_BUILD_ID`/`AB_DISPLAY_ID` == `PPR1.180610.011.5000000921`) before the `adbRoot`/exploit branch, so the direct `MainActivity` path cannot bypass it; `ensurePermissive()` now throws when `getenforce` stays Enforcing (kit treats it as fatal) before unpacking; the per-boot exploit marker is written only after `stageExploit` succeeded; `verifyPhase2()` checks `pm path` for both packages, `default_input_method`, and `pidof openstationd`; `waitForBoot` rescans every 30 s (merged `wifiSubnetHosts(false)` + last-known /24, `looksLikeMax` filter) and updates `last_ip`; manual/saved addresses are filtered by `looksLikeMax`. `WaitBootHarness`: `RESULT: PASS (11 checks)` (lease change .50→.77 found, stale .50 not probed, 253-candidate hotspot fallback, de-dup/union); `ScanLeaseHarness`: `RESULT: PASS (8 checks)` — the real private `scanHosts` over `subnetHostsOf(anchor)` with a fake station answering the real probe on `127.0.1.77` while the anchor was `.50` found it in 0.7–2.9 s, and the same scan returned null after the fake station stopped (negative control). The fake-adbd harness is non-vacuous: against the old `AdbClient` the same cases return exit 0 without an exit frame, wait ~90 s on FIN/CLSE, and `RootBridge.close` does not throw.
  - Residual: `assets/exploit/permissive` is extracted from AliceBridge 1.0.21 (`53d9aa32…`) while the kit uses `f580ff02…`; compatibility with our `root-bridge` (`f53c3e12…`) is a hardware-test item. On an `adbRoot` debug build the exploit/permissive path is skipped; phase 1 then relies on that build's SELinux state.
- **Orchestrator audit (2 blockers, 2 major, 4 minor), all fixed and traced:** start/stop of BLE, root hotspot, DNS/Quasar, iptables and the Shizuku network is serialized by one static `RESOURCE_LOCK`; `cleanup()` clears the worker interrupt first (RootShell was silently returning "Interrupted"); a cancel teardown thread is joined (≤30 s) before `running=false`/`onFinished`, and `KeepAliveService` release is generation-guarded; `Thread.interrupted()` + field clearing only after the real stop calls. Shizuku death is polled in `waitForOta`/`confirmBuild`; wake lock is 3 h and renewed per stage, released last; a follow-up review found and fixed a Shizuku `network.start()` race (teardown's `stop()` could be erased by `start()` resetting `stopRequested`, leaving the test network/SoftAP up after cancel). `setupFinished=true` on a failed synchronous start keeps the honest "Не запущено: <причина>" status. `javac` EXIT=0.
- **Manifest/UI audit (2 major, 4 minor):** FGS owner `setup` is now acquired on the UI thread in `doStart` before `fresh.start()` (Android 12+ refuses background FGS starts; the worker's acquire is idempotent) and released in the synchronous-failure catch; permanent Bluetooth/location denial is detected with `shouldShowRequestPermissionRationale`, surfaced in the status line and an `AlertDialog` with `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`; SAF import takes/releases a persistable read grant; the unconditional `FLAG_KEEP_SCREEN_ON` from `onCreate` was kept (the manifest `android:keepScreenOn` attributes are inert). Deliberately deferred: `DeviceSelfTestActivity` stays `exported=true` (launched via `adb shell am start`, no privileged actions, loopback-only), background BLE scan on API 29–30 has no `ACCESS_BACKGROUND_LOCATION` (the screen stays on while AutoSetup is alive), `CHANGE_WIFI_STATE`/`ACCESS_COARSE_LOCATION` left for compatibility.
- **APK packaging audit (0 blocker, 0 major, 2 minor):** all 21 assets referenced by code are present byte-for-byte (root-bridge `f53c3e…`, permissive `53d9aa…`, openstationd `237432…`, launcher/IME match `firmware/manifest.json`); only `arm64-v8a` native code; v2 debug signature verifies; no stray private keys beyond the intended `quasar-all.key`. `libhev-socks5-tunnel.so` is not 16-KB-aligned in the ZIP (irrelevant on SDK 28, matters on Android 15+/16-KB pages), and the standard debug keystore is shared with the bundled launcher/IME — keep `debug.keystore` or `pm install -r` on the station will fail `INSTALL_UPDATE_INCOMPATIBLE`.
- **Gate 12 (22:40–22:42, full tree):** fresh `javac` of all 32 sources against `android-34` + Shizuku 13.1.5 → EXIT=0; `:app:assembleDebug` BUILD SUCCESSFUL in 7 s (`:app:compileDebugJavaWithJavac` executed, only the 7 androidx-annotation warnings), APK 98 829 136 B, SHA-256 `11ed1368…8340f`; installed on `emulator-5556` (`Success`), OTA fixture intact; self-test `SELFTEST RESULT: PASS` with all DNS/A/AAAA, `/get_sync_info`, `/check_updates`, s3→403, `/generate_204`, OTA 206/1024 B and `PASS: TLS: цепочка против AAA root`. UI on API 28: `Режим: Shizuku требует Android 13+ (arm64); root не найден`, `Старт` `enabled=false`. Runtime FGS check: tapping «Найти станцию» put `dev.openstation.installer/.KeepAliveService` into `isForeground=true foregroundId=1001`; after the operation failed/ended the service record was gone (owner refcount released).

### Gates 14–15 — one-button UI and TLV credential codec (2026-12-14)

- **Gate 14 (UI, one button):** `AutoSetupActivity` no longer has SSID/password fields or a separate download button. The hotspot is always `OpenStation` (`HOTSPOT_SSID`), the WPA2 password is regenerated per run and never shown as editable; the credentials card only explains that the station joins this network by itself. The single primary button «Настроить станцию» = start setup, or download the OTA first and continue automatically (`pendingStart`, survives rotation); a small muted link «Или импортировать файл прошивки» remains for SAF import. Verified by `uiautomator dump` on `emulator-5556` (`work/ui-gate14.xml`, `work/ui-gate14-auto.xml`): no SSID/password input nodes, fixed-network hint present, button text/singular flow as above, `:app:assembleDebug` BUILD SUCCESSFUL (11 s).
- **Gate 15 (BLE codec):** `BleCredentialsCodec` rewritten from proto3 to the station's TLV record (`encodeTlv`, `plaintextJson` → `{"plaintext":"<base64(TLV)>"}`), see the RE section above. `BleSelfTest` vectors updated; `DeviceSelfTestActivity` now runs the codec as stage 0 (`PASS: BLE: кодек и фрейминг`). Build `BUILD SUCCESSFUL in 3 s`, installed on `emulator-5556` (`Success`); logcat 01:12:06: `PASS: BLE: кодек и фрейминг` followed by all DNS/Quasar/OTA/TLS checks and `SELFTEST RESULT: PASS`. APK 98 771 229 B, SHA-256 `75FBECEE382294DA4055EFD057E9789F3961F9535F960EBF453574FAFC0E8B16`.

### Gate 16 — tunnel diagnostics ported from AliceBridge (2026-12-14)

Hardware run of gate 15 (phone log, screenshots): the station accepted the TLV credentials (`Station status 100 STARTED` at 01:28:41) and reported `CANNOT_CONNECT_TO_THE_WIFI (2)` at 01:29:24 — ~43 s later, i.e. one connect timeout. The 0921 BLE build collapses every cause into status 2 (see `kk/g` mapping), ADB does not exist yet, and the app had no evidence whether the station ever associated or whether the Shizuku tunnel carried any packet. Gate 16 ports the two missing transactions of the reference `IShizukuNetwork` (our port had them removed while keeping stop=5):

| tx | method | implementation |
|---|---|---|
| 4 | `neighbors(iface)` | `/system/bin/ip -4 neigh show dev <iface>`, 3 s timeout, 64 KiB cap; interface name validated against the service's own AP name and `[a-zA-Z0-9_.-]{1,32}` |
| 6 | `probe()` | through `testNetwork`: hijacked names (`quasar.yandex.net`, `quasar.yandex.ru`, `scbh.yandex.net`) over DNS UDP and TCP must answer exactly `[198.18.77.2]`; AAAA for quasar must have `ANCOUNT=0`; `example.com` A must be non-empty; TCP to `198.18.77.2:80` with `HEAD /generate_204` + `Host: scbh.yandex.net` must return `HTTP/1.1 204 No Content` (QuasarServer:624, allowed host list includes `scbh.yandex.net`) |

`status()` additionally reads the framework's stored SoftAP config (`getSoftApConfiguration()` → `ap_ssid`, `ap_band`, `ap_security`, plus `getConnectedClients()` size when the shell UID is permitted; failures leave the fields out). `DnsWire` gained public `u16`, `responseCode`, `answerCount`, `ipv4Answers` (compression-pointer-aware). App-side `ShizukuNetwork` gained `statusJson()`, `neighbors()`, `probe()`; its user service version was bumped to 1000004 so Shizuku spawns a process with the new transactions. `SetupOrchestrator.runShizuku` logs the AP readback and fails the run before BLE when the probe fails; `waitBleJoin` polls the neighbour table every 5 s and logs changes only. Build `BUILD SUCCESSFUL`, installed on `emulator-5556`, `SELFTEST RESULT: PASS`. APK 98 771 229 B, SHA-256 `31DB34F38261A96C350715BC3D4313F94B2A2C9CEDF8ED4D21708131975F7216`. Shizuku mode needs Android 13+, so the probe itself is only exercised on the phone; the next hardware log decides between "no association" and "associated, validation failed".

### Gate 17 — association telemetry and what status 2 actually means (2026-12-14)

The gate-16 hardware run on the phone repeated the failure with every visible check green: AP readback `SSID «OpenStation», band 1, security 1`, probe `DNS [198.18.77.2] (UDP и TCP), HTTP HTTP/1.1 204 No Content`, then station `status 100 STARTED` → `status 2 CANNOT_CONNECT_TO_THE_WIFI` after ~35 s. Meanwhile the answer path the station uses was reconstructed from the 0921 smali:

- `BleCredentials` carries `ssid, ssidHashCode, wifiTypeInt, password, xTokenCode, security`.
- `tf1/a` connect flow: non-empty SSID and non-null security → build `WifiNetwork` directly from the TLV (no dependence on the station's scan list); otherwise resolve by `ssidHashCode` among scanned networks; a null network is an immediate `WIFI_DATA_IS_INCORRECT`.
- `wifinder/f.invokeSuspend`: `isWifiEnabled` → `setWifiEnabled` if off → save (`addNetwork`/`updateNetwork`) → `enableNetwork(netId, true)` → wait with a timeout for a state flow emitting a network that matches; null → TIMEOUT + disconnect.
- `wifinder/d.k`: SSID quoted/escaped, PSK → `allowedKeyManagement` bit 1, `preSharedKey` quoted; `WifiNetwork.b()` compares **SSID and security only** — not DHCP, not internet.
- Failure reasons map `WRONG_PASSWORD → WIFI_BAD_AUTHENTICATION`, `TIMEOUT → WIFI_CONNECT_TIMEOUT`, else `WIFI_UNKNOWN`; all three surface over BLE as `status 2`.

So status 2 = within the wifinder's 20 s timeout the station's state flow never emitted a network matching «OpenStation» + PSK. The match (`d.i`) accepts `g$b` (SAVED: AUTHENTICATING/ASSOCIATING/ASSOCIATED/FOUR_WAY/GROUP_HANDSHAKE), `g$a` (COMPLETED) and `g$d` (DISCONNECTED with a known network) — so success fires when association *starts*, not when it completes (corrected in gate 18; gate 17 said COMPLETED). It is still association-layer, independent of our tunnel and DHCP. Gate 17 makes that measurable from the phone side while the station is still connected by BLE:

| signal | meaning |
|---|---|
| `TunPacketBridge` counters, logged as `Shizuku: через туннель от станции N пакетов, к станции M` | N > 0 proves the station joined and routed packets through the test network; N = 0 with unchanged AP rx counters means it never transmitted |
| first neighbour sample always logged, even `на точке доступа пока нет соседей` | an empty table is no longer indistinguishable from a failed poll |
| `apTelemetry()` (binder transaction 7, logged on BLE failure before teardown) | AP sysfs counters (`rx/tx_packets`, `rx/tx_bytes`, `rx/tx_errors`, `rx/tx_dropped`), `ip -4/-6 neigh`, `dumpsys wifi` windows around `softap|tether|openstation`, full `dumpsys tethering`, and `logcat -d -b all -t 1200` filtered for `hostapd|wpa_supplicant|ap-sta|softap|tethering|openstation|wlan1` (hostapd `AP-STA-CONNECTED` / `deauthenticated ... reason=` is the decisive line) |
| `wifiList:` excerpt in the BLE log | the station's own scan payload — whether «OpenStation» was visible to it at all (the read already existed as a listener-registration barrier; the content was previously discarded) |

User service version bumped to 1000005. `shell()` dropped "Can't find service:" output so a missing service (e.g. `dumpsys tethering` on API 28) reads as an empty section. Build `BUILD SUCCESSFUL`; installed on `emulator-5556`; `SELFTEST RESULT: PASS`. The `logcat -d -b all -t` / `dumpsys wifi` syntax was verified over `adb shell` on the emulator. APK 98 747 048 B, SHA-256 `1D3FBF1828AAA28876CCD75E9A3B4FF5A78B5F079444A50DA82AC2A4BFA647F0`. The next hardware run answers: did the station associate at all, and if it did, what did hostapd see.

### Gate 18 — ATT-queue fix, join retry, and the exact wifinder success condition (2026-12-14)

Two phone runs of gate 17 failed before any Wi-Fi attempt, and the new telemetry leaked its own bugs:

- 03:11: `GATT status 62` on all four connect attempts — the station was not connectable from the phone at that moment; no credentials were ever written.
- 03:13: BLE connected, deviceId read, `wifiList read timed out after 3 s`, then `writeCharacteristic() rejected chunk 1/1` twice and `giving up after one retry`. Root cause: Android's GATT layer keeps its operation queue busy (`mDeviceBusy`) until the *timed-out* read's callback arrives, so the connect write is locally rejected; the single 150 ms retry fired far too early and the run aborted.
- Telemetry self-bugs: `readTextFile` used `Files.readAllBytes`, which returns nothing for sysfs files (they report stat size 0) — hence the blank `rx / tx` counters; `shell()` called `waitFor()` before draining stdout, so `dumpsys wifi`/`logcat` filled the 64 KiB pipe, blocked, and were killed empty at the timeout.

Gate 18 fixes:

| fix | detail |
|---|---|
| sysfs counters | `readTextFile` uses `FileInputStream` and reads to EOF |
| shell dumps | stdout drained on a daemon thread while the child runs; partial output kept on timeout; `dumpsys tethering` windowed like the rest |
| AP policy visibility | `status()` adds `getClientControlByUserEnabled`, `getAutoShutdownEnabled`, `getMacRandomizationEnabled`, allowed/blocked client counts; `startHotspot` sets client-control-off and auto-shutdown-off when the builder has them (reflection, per-call try/catch) |
| AP link state | `apTelemetry()` adds `ip -s link show <iface>` |
| BLE connect | 6 attempts instead of 4, backoff `1.2 s + 0.5 s × (n−1)` |
| BLE write queue | on `writeCharacteristic() == false` (nothing was sent, so retry is safe) retries with 250 ms → 2 s backoff until a 12 s deadline, then fails naming the pending read; logs `ATT queue freed after N ms` when the queued read finally lands |
| station refusal | a BLE status error now triggers another full provisioning pass (`BLE_JOIN_ATTEMPTS = 3`, 2.5 s pause, fresh latch) inside the same 5-minute budget, with diagnostics logged before each attempt |

Station-side RE corrections measured this session from the 0921 smali:

- `f$a` collects the wifinder state `StateFlow` and takes the first state whose `d.i(g)` (`g$b` SAVED / `g$a` COMPLETED / `g$d` DISCONNECTED-with-network) yields a `WifiNetwork` matching SSID + security. Success therefore fires at association *start*.
- `f.invokeSuspend`: fast path — an already-`g$a` state on the same networkId succeeds without waiting; `enableNetwork` returning false yields `Ltd1/l.UNKNOWN` immediately; only a saved+enabled network that waits out the 20 s emits `TIMEOUT` → `WIFI_CONNECT_TIMEOUT`. Gate-16/17 status 2 at ~35 s after STARTED is that path: the TLV was valid, the network was saved and enabled, and the supplicant never began associating with «OpenStation» within 20 s.
- `d.l` needs `WifiInfo.getNetworkId() >= 0`; observed security comes from ScanResult capabilities first (`d.e`), falling back to the saved config (`d.f`, SDK 28 → bit 1 PSK). Both give PSK for our WPA2 AP, so a security mismatch cannot explain the timeout while the AP is visible.
- `wifiList` value format: `Gson([{"ssid":…,"signal":…,"secure":…}])`, deduplicated by SSID keeping the stronger signal, `secure = security != NONE`. The logged excerpt is directly readable.

User service version bumped to 1000006. The self-test now runs the two failing helpers directly (reflection into `ShizukuNetworkService` from the app process): `PASS: Shizuku: sysfs-счётчик читается` and `PASS: Shizuku: shell-дренаж большого вывода` — the latter captures a 200 000-byte dump that the old `shell()` provably could not (`waitFor` first, pipe full at 64 KiB). Also `status()` now returns `ap_channel`/`ap_bssid` and, when permitted, `client_ids` (connected-client MACs — association without DHCP still shows there, unlike `ip neigh`), and `apTelemetry()` reads a 4000-line logcat window. Build `BUILD SUCCESSFUL`; installed on `emulator-5556`; `SELFTEST RESULT: PASS` (21 PASS checks). APK 98 793 148 B, SHA-256 `f2db0e3b8e64ce10cac5706742382098d50be67da530c13103817a5075a03425`.

### Gate 18b — журнал видит, что станция делает после подключения (2026-12-14)

Gate 17/18 telemetry explained the *failure*; the next hardware run needs the *success path* visible too. Both local servers now accept an optional listener, and the orchestrator (root and Shizuku alike) turns each callback into a journal line prefixed `Станция: `:

| server | line | dedupe |
|---|---|---|
| `QuasarServer` | `Станция: GET /get_sync_info -> 200`, `Станция: GET / -> 403` | once per method + path + status (≤ 500 entries), reported from the connection `finally` |
| `LocalDnsServer` | `Станция: DNS quasar.yandex.net (тип 1)` | once per hijacked name + type (≤ 500 entries) |

The same build turns the AP telemetry into a *verdict* so the next hardware log need not be read with the smali open:

- `status()` (binder 3) now also returns the `ap_rx_packets`/`ap_tx_packets` sysfs counters — one cheap call can baseline and diff them; `apTelemetry()` stays the heavy dump.
- `waitBleJoin` takes an AP baseline next to the tunnel baseline, and re-baselines on every automatic re-provisioning pass, so each pass has its own window.
- On failure `logApVerdict` classifies the run from the delta and the hostapd window: station reached the network (`clients > 0` or tunnel packets from the station) → the refusal happened *above* association; frames but no client → the station saw the AP and tried, association did not finish (auth/security/deauth); no frames at all → the station never scanned/probed «OpenStation» (visibility: band/channel), so the password is not the suspect. `AP-STA-CONNECTED` + `deauthenticated` in the window refines the middle case to "associated and was thrown off".
- The hostapd window is now time-bounded in the service: `apTelemetry()` keeps only logcat lines at or after `hotspotSince` (each logcat line starts with `MM-DD HH:MM:SS.mmm`, so a timestamp-prefix compare suffices; the self-test proves the filter and that lines from an earlier attempt are dropped). Without this, a stale `AP-STA-CONNECTED` from a previous gate run could invert the verdict. `logcat -T` was rejected: on the API-28 emulator a `-b all -T` dump took ~100 s, far beyond the service timeout.

The 5-argument constructors delegate with `null`, so the self-test and any other caller keep the server quiet. Two new self-test checks per server prove the callback fires and that a repeated identical request/query does not produce a second line — 6 checks in total (`DNS listener: перехват A/AAAA/повтор не дублируется`, `Quasar listener: GET /get_sync_info -> 200`, `GET / -> 403`, `повтор не дублируется`). A station that associates but never fetches `/get_sync_info`, or resolves a name we do not hijack, now leaves that fact directly in the run log instead of silently failing at the OTA stage.

RE addendum measured while wiring the verdict (all from the 0921 smali):

- `rn1/b` calls `Ltd1/h.f(J)` with `0x1e` = **30 s**: while the setup app runs, the station issues `WifiManager.startScan()` every 30 s (`Ltd1/k$a` collector → `Ltd1/m.c()` → `startScan`). The wifinder connect timeout at the same call site is `0x14` = 20 s. So the station's scan cadence (30 s) is longer than the connect window (20 s): a pass whose 20 s window contains no scan can never associate. The automatic retry covers this by construction (two windows ≈ 40 s > 30 s), which is a second, independent reason the gate-18 retry matters.
- The `wifiList` characteristic is not a cached snapshot: `uo1/d.d(ZZ)` schedules a task every 3000 ms that logs `setWifiCharacteristicValue` and re-writes the value from the station's `WifiNetwork` flow, so the excerpt logged over BLE reflects a live (≤30 s old) scan.
- `WifiNetwork.b(network)` really compares only SSID and security (field `b`/`d`), and the constructor boolean maps 1:1 to `WifiConfiguration.hiddenSSID` (`d.smali` writes `e:Z` into `hiddenSSID`). With a non-empty SSID the station always stores `hiddenSSID=true` — the same shape every production Alice setup writes for a home network, so hidden handling is not our failure mode.

The BLE client now names what the station's own scan contains: on the pre-connect `wifiList` read it logs `wifiList: «OpenStation» в сканировании станции есть` or `… НЕТ — станция не видит точку (band/channel/мощность)`, keeps the result (`stationSeesSsid()`), and the orchestrator folds it into the failure verdict (`станция видит SSID: да/НЕТ`): "no frames and the station does not list the SSID" is a radio-level cause, not credentials. The quote-aware match lives in the pure-Java `StationWifiList.mentions`, so the same code is covered by `BleSelfTest` (exact name, prefix `Open`, longer `OpenStation2`, empty/null), and the whole self-test can be run on a host JVM with no Android classpath:

```
# Runner.java: class Runner { public static void main(String[] a) {
#     System.out.println(BleSelfTest.run()); } }
javac -d out app/src/main/java/dev/openstation/installer/ble/{BleFrames,BleCredentialsCodec,SetupStatus,StationWifiList,BleSelfTest}.java Runner.java
java -cp out Runner        # prints "OK"
```

Both BLE provisioning and the extra retry treat a dead GATT session (status 62/8, stalled ATT queue) like a station refusal: up to 3 passes inside the 5-minute budget, the 45-second floor preventing a retry that cannot finish.

Build `BUILD SUCCESSFUL`; emulator self-test run at 04:23 verified the listener checks (`SELFTEST RESULT: PASS`, 27 checks at that build); the host-JVM BLE self-test passes with the `StationWifiList` checks. APK 98 733 220 B, SHA-256 `f4913ea022d9eddd003ab0925aba4de0eaa772d478f9de1ead28f2470d86c57f`.


## Gate 27 addendum — the /vendor probe is not a guarantee

`probe_vendor_rw` only proves that a fresh file can be created directly in `/vendor`; the audio patch then writes `/vendor/etc/<name>.tmp` and renames it in place. On the 01:25 operator run the probe returned `VENDOR_RW=1`, yet `cp` of `hardvol_ti.xml.tmp` failed with `No such file or directory` (diagnostics from that run: `OpenStation-20261215-014410.txt`). The exact filesystem reason is still unknown, but the pipeline no longer depends on it: the 0921 kit already has a read-only path — openstationd bind-mounts `$DATA/hardvol_passthrough.xml` over the vendor XML at start — so every write under `/vendor` is now best-effort and cannot abort phase 1; failures land in `$DATA/audio_patch.failed`.

The ADB key has the same "written once, read at service start" property: adbd is a `disabled` init service and loads `/data/misc/adb/adb_keys` only when the service starts. The installer therefore pushes its public key as `$TMP/os_adb_key.txt` and re-asserts it immediately before `stop` (system_server restart), after `sys.boot_completed=1`, before `PHASE1_DONE`, and in `adbd_guard.sh` before every `start adbd`, each time reading the count back.

## Gate 34 — `init_task not confirmed` is not a retriable Mali race (2026-12-15, logs 17:36/20:38)

- Both exported hardware logs die the same way: after `scan: read fail at 0x…` the bridge prints `RESULT: init_task not confirmed; structural fallback (diagnostic only):`. In 17:36 attempt 1 was the documented `RESULT: reader bring-up failed` (retriable), attempt 2 was init_task; in 20:38 attempt 1 was already init_task. Our `RootBridge` (gate 24) classified init_task as retryable — a deviation from `hybrid/station-max.sh`. The kit's `bootstrap_transient_failure` (lines 1076–1111) refuses a retry if any RESULT line is outside `RESULT: reader bring-up failed` / `RESULT: scan phase failed; NO writes done`, and requires stdout to END with one of them (or the `bridge:` forms). `init_task not confirmed` is never retried.
- Consequence on hardware: in 20:38 attempts 1–6 ran (five of them init_task), then the next `curAdb.isAlive()` was false; `reconnectBootstrapAdb` never got a connection and the run ended with ECONNREFUSED at 20:10:12, ~100 s after attempt 6. In 17:36 attempts 1–6 ran (two init_task), attempt 7 lost the ADB stream, and the station never accepted :5555 again. adbd on 0921 is a `disabled` init service (`on property:sys.usb.config=none → stop adbd`), so it does not restart by itself — a dead adbd ends the installation until a power cycle.
- Fix (gate 34): `RootBridge.isRetryableFailure` matches only the four documented strings; `init_task not confirmed` and the other abort RESULT lines (`image base not found`, `own task not located`, `ESC-SCAN FAILED`, `access fault`, `own cred re-check INVALID`) are terminal. The boot lock `max_attempt_<boot>` then stays set and the UI maps the failure to "power-cycle the station and retry" (as НОВЫЕ-МЕТОДЫ.md:208 prescribes). No exploit binary or exploit parameter was changed, per the operator's instruction.
- Evidence: self-test on emulator-5556 **85 PASS / 0 FAIL** (`work/gate34-selftest.log`); sabotage (init_task returned to retryable) → exactly `FAIL: Эксплойт: повтор только двух документированных ошибок «NO writes done»` + `SELFTEST RESULT: FAIL` (`work/gate34-sabotage.log`); host `SetupResultText: 6 checks passed`. APK 99 250 199 B, SHA-256 `bc7f03aed485465adea191700981b4bd6221182753aa2dca1f456e8884c36b06`; Desktop copy `OpenStationInstaller-1.0.0-gate34.apk`.
