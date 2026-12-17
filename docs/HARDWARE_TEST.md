# Hardware test protocol — factory reset → 0921 → ADB → root → OpenStation

Status: hardware-tested through the `0921 → ADB → root → payload → phase 1 → reboot →
phase 2 APK/IME/HOME` path (gates 23–46, 2026-12-15..17; runs 06:37, 07:49 and 10:23
on 2026-12-17 installed OpenStationIME/Launcher and opened the launcher). The cold-boot
SELinux permissive chain is not proven on hardware: all runs so far ended with
`openstationd` absent, so `AB_DAEMON`, `AB_PANEL`, `PHASE2_DONE` and `:8080` LISTEN are
still unobserved. The 22:13 hardware run (`OpenStation-20261217-221302.txt`, APK gate 57)
reached root/permissive, installed the `/odm` boot chain and then failed at `os-boot
--check` because the static `os-boot` had `PT_TLS p_align=8` (ARM64 Bionic requires
≥64), so phase 1 aborted with code 1 and the OpenStation launcher was never installed.
Gate 58 rebuilds `os-boot` with a 64-byte TLS anchor and `-fno-emulated-tls`, and the
APK self-test now rejects `PT_TLS p_align < 64`; the gate-58 hardware run is next
(sections 12–23). The 05:38 run exposed two earlier
phase-1 blockers: a bare `setprop persist.adb.tcp.port` rejected for the shell caller
(fixed by gates 28–29) and a false-positive `/vendor` write probe that selected the
`rc_local.sh` boot hook, which does not survive a reboot on 0921 (fixed by gate 32 —
persistence is always the kit-proven `/odm` chain). Gate 31 makes the post-reboot ADB
follow the kit's proven `restart adbd`; gate 32 also drops a stale `pause_usb_guard`
at boot.
Everything below follows the verified kit flows in
`work/re/extracted/station-max/max-tutorial-kit` (README, AI-HANDOFF.md, hybrid/ADB-GUIDE.md)
and the recovered BLE protocol in `docs/PIPELINE_RECON.md`.

## 0. Prerequisites

- Phone: **either** Android 11+ with root (`su`), **or** Android 13+ on arm64 with
  Shizuku installed and running (started via wireless-debugging pairing or root) and the
  API permission granted to OpenStation Installer; no VPN on the phone. Mobile data ON
  (the station will use the phone's internet), Bluetooth ON, location ON.
- Phone storage: ~1.5 GB free (the OTA ZIP is 883,745,882 bytes plus a `.part`).
- The APK installed (`dev.openstation.installer`), all runtime permissions granted
  (Bluetooth Scan/Connect, Location on ≤ Android 12, Notifications).
- Station unplugged, then factory-reset per Yandex's procedure (hold the Alice button,
  plug power while holding, wait for the yellow ring, release; wait for the greeting).

## 1. Prepare the OTA (do this before the reset if the phone's internet is slow)

The app downloads the official ZIP from
`https://quasar.s3.yandex.net/yandexstation_2/ota/user/6b08cebf-…/5000000921.zip`
and verifies size + SHA-256 (`8bb2df2f…13eee`), resuming after interruptions. There is
no separate download button: if the file is not ready, the main button downloads it
first and continues the setup automatically. A previously saved `5000000921.zip` can be
imported through the small «Или импортировать файл прошивки» link.

The status line must read `прошивка готова` before starting the station flow; the
orchestrator refuses BLE provisioning without a verified file.

## 2. Start the autopilot

In the app: press the single button **«Настроить станцию»**. Nothing to fill in — the
hotspot is always named `OpenStation`, its WPA2 password is generated for the run, and
the same credentials are sent to the station over BLE. The app auto-selects the network
mode and logs it: `Режим: root (su)` when `su` is available, otherwise `Режим: Shizuku`
(both the button and the status line reflect this; with neither root nor Shizuku the
button stays disabled with an explanation).

Expected stage sequence in **root mode** (all logged with timestamps):

| Stage | What happens | Success signal |
|---|---|---|
| HOTSPOT | `app_process` helper starts a 2.4 GHz WPA2 SoftAP | `TETHERED_IFACE=wlan…`, log shows gateway IP |
| SERVERS | `LocalDnsServer` on :5354, `QuasarServer` on :8443/:8080 | both log their bind ports |
| RULES | `RootNetSetup` DNATs station:53/80/443 to the gateway ports | `iptables -t nat -S` shows the chain |
| BLE | scan for mfr id 2309 / type 2, connect, subscribe `status`, read `wifiList` up to 30 s, write `connect` with the chosen shape | `wifiList: «OpenStation» в сканировании станции есть` (or `НЕТ`), `Форма учётных данных: UNKNOWN+hash` / `WPA+SSID`, `Station status 100 (STARTED), +N ms после записи` |
| — | station joins the hotspot | log `Station status 100 STARTED`, then `101 NETWORK_CONNECT_OK` when the join completes (observed 2026-12-14 15:05 at +6.2 s; some runs skip 101, so a 5-second window of station DNS/HTTP traffic also confirms the join). 102/103/105/107/108 are still unobserved; the terminal notification is `109 OK` |
| WAITING_OTA | station calls `/check_updates`, downloads 884 MB from the phone | download progress on the station; phone log shows the byte count; the BLE stream ends with `109 OK` |
| — | station reboots into `PPR1.180610.011.5000000921` | it re-joins the hotspot by itself |
| ADB | station fetches `/get_sync_info` and enables adbd on 5555 | `InstallerEngine.discover()` finds it, probe shows build 5000000921 |
| INSTALL | root exploit (root-bridge/permissive), phase1, reboot, phase2 | log ends with `OpenStation 2.0.3 установлен` |

### 2a. Shizuku mode (phone without root)

The stage order differs: the local servers must already listen when the station joins.

| Stage | What happens | Success signal |
|---|---|---|
| SERVERS | `LocalDnsServer` on `127.0.0.1:5354` with answerIp `198.18.77.2`; `QuasarServer` on `:8443/:8080` | both log their bind ports |
| SHIZUKU | shell user service creates the test network `198.18.77.0/30`, publishes DNS `198.18.77.2`, starts HEV/SOCKS and the WPA2 SoftAP | `Сеть Shizuku готова: интерфейс …, DNS 198.18.77.2:53` |
| AP READBACK | `status()` reads what Android actually stored for the SoftAP, including `hidden` and a passphrase match against the requested key | `Shizuku: точка доступа — SSID «OpenStation», band 1, security 1, hidden false, пароль совпадает, клиентов …` |
| PROBE | end-to-end through the tunnel: hijacked names over DNS UDP+TCP → `198.18.77.2`, AAAA empty, ordinary DNS works, `HEAD /generate_204` → `204` | `Shizuku: туннель в порядке — DNS [198.18.77.2] (UDP и TCP), HTTP HTTP/1.1 204 No Content`; a failure fails the run before BLE with `Туннель Shizuku не проходит проверку: …` |
| BLE | same as root mode | `Station status 100 STARTED` |
| WAITING_OTA | hijacked names resolve to `198.18.77.2`; HEV/SOCKS maps `198.18.77.2:443/80` → `127.0.0.1:8443/8080` and DNS 53 → `127.0.0.1:5354`; everything else exits through the phone's physical network. Every ~5 s the app logs changes of the AP neighbour table (`ip -4 neigh`): a station MAC with `lladdr` means it associated and took a DHCP lease | `Shizuku: соседи на точке доступа — 192.168.43.x lladdr … REACHABLE`, then station downloads 884 MB |
| ADB | station subnet comes from the SoftAP address (`hotspotAddress()`, e.g. `192.168.43.0/24`) | probe shows build 5000000921 |
| INSTALL | same as root mode | OpenStation 2.0.3 installed |

There is no RULES stage: Shizuku mode has no iptables — HEV/SOCKS does the redirection.

The station screen may ask to confirm the ADB key the first time (`unauthorized` in the
log). If it does, allow it on the station; the app retries. If it never appears, the
factory adbd accepted the key directly.

Phase 1 publishes the installer's key into `/data/misc/adb/adb_keys` in the `adbd`
wire format (a 524-byte `android_pubkey` blob, not X.509), so after the phase-1 reboot
the station must not prompt again. If it does, check on the station that the file's
first token base64-decodes to 524 bytes (`android_pubkey_decode` rejects anything else)
and has mode 640 / SELinux label `u:object_r:adb_keys_file:s0`; the app logs
`Ключ ADB установщика добавлен в adb_keys станции` after a successful phase-1 publish.

## 3. Failure triage

- **No BLE advertisement**: station not in setup mode (repeat the reset), Bluetooth off,
  or the app lacks the Scan permission. Log line: `No Station Max found in range`.
  If the station is definitely in range, suspect the `neverForLocation` flag on
  `BLUETOOTH_SCAN`: some ROMs filter advertisements when it is set. Rebuild without the
  flag (and re-grant the scan permission) before blaming the station.
- **BLE write failure mid-frame**: the app deliberately does not retry a chunk whose
  GATT write callback reported an error — Android can report it after the station has
  already consumed the write, and a retried chunk corrupts the frame or produces a false
  status 6/7. Restart the flow; if the station keeps the old BLE session, power-cycle it
  or repeat the factory-reset setup mode.
- **Status 1/2/6/7 over BLE**: the station could not parse the frame (1), join the hotspot
  or reach the network (2/6/7). Check that mobile data works and the hotspot still has
  internet (hotspot clients must reach the real internet for the backend registration).
  Status 1 right after `STARTED` means the station rejected the credentials record:
  the base64 inside `{"plaintext":"…"}` must be the TLV record (wire first byte 2 for
  WPA, 3 for UNKNOWN+hash — not 1, which the station reads as WEP; see
  `docs/PIPELINE_RECON.md`), not a protobuf — gates 15 and 20 fixed exactly this. Capture an
  HCI snoop log before retrying if it persists. In Shizuku mode status 2 after ~40 s is
  disambiguated by the gate-16 lines: a green `туннель в порядке` plus a station entry in
  `соседи на точке доступа` means it associated and got DHCP, so status 2 is its own
  post-join validation; empty neighbours during the whole wait means association or
  security failed (compare the `ap_ssid`/`ap_band`/`ap_security` readback with the
  credentials sent). `Туннель Shizuku не проходит проверку` fails before BLE and points at
  the HEV/DNS path, not the station. Gate 17 refines the verdict: `Shizuku: через туннель
  от станции 0 пакетов` together with unchanged `AP rx` counters after `status 2` means
  the station never transmitted — association died at the RF/scan level (or it never
  tried); a non-zero station packet count means it joined and the failure is in its own
  connect bookkeeping. The `logcat hostapd/wpa` section gives the decisive line:
  `AP-STA-CONNECTED`/`EAPOL`/`deauthenticated ... reason=`; `wifiList:` shows whether the
  station's own scan saw «OpenStation» at all. Gate 18 makes these sections real (the
  gate-17 printout was empty because of a sysfs read bug and a stdout pipe deadlock) and
  adds `ip -s link` plus the AP policy fields (`clientControl`, `allow/block` counts) to
  the AP readback. Gate 18 also retries the whole BLE pass once after a station refusal,
  and no longer aborts when the connect write lands while the timed-out `wifiList` read
  still holds the GATT queue: look for `ATT queue freed after N ms` in the log. If the
  second attempt also ends in status 2, the next diagnosis step is the AP side only:
  whether `AP rx` counters moved and what hostapd logged during the station's 20 s
  window. The current build writes that conclusion as one line, `Shizuku: вердикт — …`,
  computed per pass from the AP rx delta taken at BLE start and the time-bounded hostapd
  window: `точка не приняла ни одного кадра` (station never saw/probed «OpenStation» —
  visibility/band, not the password), `кадров … но клиент не подключён` (it probed and
  association did not finish), `hostapd видел ассоциацию, но клиента уже нет` (joined
  and was thrown off — look for the deauth reason), or `станция дошла до сети` (the
  refusal is above association). With `wifiList:` in the same log this separates "the
  station cannot see the AP" from "the station sees it but does not join".
- **Gate 19 — credentials shape driven by the station's own scan.** The station accepts
  two differently shaped records and takes a different code path for each (details in
  `docs/PIPELINE_RECON.md`): wire type WPA + SSID is used directly (saved with
  `hidden=true`), while type UNKNOWN + the SSID hash is looked up in the station's own
  scan list (saved with `hidden=false`, the shape the official app's plaintext fallback
  sends). Before writing, the app now polls the station's `wifiList` characteristic for up
  to 30 s (station scan ~30 s, list republished every 3 s):
  `wifiList: «OpenStation» в сканировании станции есть` → UNKNOWN+hash;
  `… НЕТ — станция не видит точку (band/channel/мощность)` → WPA+SSID, and an absent
  SSID is itself the radio-level diagnosis. `secure=false` in the list means the station
  sees the AP as open — a WPA2 misconfiguration. The first BLE pass runs the shape the
  visibility chose; each rejection retry flips the forced shape whenever the other
  path can work (`WPA`→`UNKNOWN` only if the station listed the SSID and did not mark
  it `secure:false`; otherwise the retry stays on WPA and the log says why), so a
  single run exercises both viable paths (`Форма учётных данных: …`). Every status line
  carries
  elapsed time (`Station status 2 …, +N ms после записи`): a hash-path miss fails in
  well under a second, a real association attempt burns the station's ~20 s timeout.
  After the write the app keeps reading `wifiList` in the background and logs
  `wifiList во время попытки подключения: …` whenever the list changes — the last such
  line shows whether the station still saw the AP while it was failing.
  The AP readback now includes `hidden` and `пароль совпадает/ДРУГОЙ`: the service asks
  Android for the stored SoftAP passphrase and compares it with the requested one. If an
  OEM image stored a different key, the app adopts the actual passphrase for the BLE
  credentials and logs `ВНИМАНИЕ: Android сохранил точке другой пароль …` — the secret
  itself is never printed.
- **Gate 20 — wire Wi-Fi type corrected (WPA was being sent as WEP).** Re-reading the
  station's native parser (`0x3954b1c`) against the official app's bytecode showed the
  wire type byte is `OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4` — not the protobuf enum.
  Builds up to gate 19 sent the typed fallback as byte `1`, which the station decodes as
  **WEP**; its direct path then built a `WifiConfiguration` with key management NONE and
  WEP keys, which can never associate with the WPA2-PSK SoftAP (BAD_AUTHENTICATION →
  status 2). This is a concrete root cause for the gates 16–18 refusals whenever the
  typed path was used. Gate 20 fixes the constants and golden vectors and adds literal
  wire-byte assertions to the BLE self-test. In the log the fallback line is still
  `Форма учётных данных: WPA+SSID`, but the record now carries byte 2, so a typed
  attempt is a real PSK join (direct path, `hidden=true`, station probes actively).
  The UNKNOWN+hash path was already correct (byte 3) and is unchanged. One more rule
  in the same change: if the station lists «OpenStation» but with `secure:false`, the
  hash path would build an OPEN config from that scan entry (it can never join a
  WPA2 AP), so AUTO now picks WPA+SSID for that case and the log says
  `станция считает точку открытой — hash-путь дал бы OPEN, выбран WPA+SSID`; the
  failure verdict now also prints the station's `secure` value next to the SSID.
  The SoftAP readback also warns when the AP is not WPA2: `security 0` (open — the
  station would build an OPEN config) and `security 2/3` (WPA3 transition/SAE — the
  typed record is always plain PSK and can never match a PSK_SAE/SAE scan entry, so
  only UNKNOWN+hash with a visible SSID can work). Seeing either warning means the
  hotspot did not come up as requested; retry the run after checking the phone's
  hotspot settings rather than chasing the station's parser.

- **What a healthy gate-20 run looks like.** In the journal, in order:
  `wifiList: «OpenStation» в сканировании станции есть` (+ `secure=true`) →
  `Форма учётных данных: UNKNOWN+hash … SSID виден станции` →
  `TLV: wire-тип 3 (UNKNOWN), запись N Б, начало 03…` (the journal now prints the
  actual wire byte and record head — it must say 3 for this shape, 2 for `WPA+SSID`,
  and `начало 02…`/`03…` must agree; a `1` here means the gate-20 bug is back) →
  `Station status 100 (STARTED), +N ms после записи` → then either
  `101 NETWORK_CONNECT_OK` (observed 2026-12-14 15:05 at +6.2 s) or a 5-second
  window of station DNS/HTTP traffic confirms the join; 102/103/105/107/108 are
  still unobserved. The phone-side server shows the stage: `Станция: DNS …` /
  `Станция: POST /register -> 200` / `Станция: GET /check_updates -> 200` and then
  the OTA download requests → the terminal notification ends the BLE wait
  (`Provisioning complete: station joined "OpenStation"` on `109 (OK)`, surfaced by
  the orchestrator as `BLE: станция подтвердила подключение к Wi-Fi`). A typed pass
  prints `Форма учётных данных: WPA+SSID …` instead, and a `TLV: wire-тип 2 (WPA)`
  line must accompany it.
  Two failure signatures remain distinguishable by timing and shape: a **fast**
  status 2 after an UNKNOWN write means the hash did not match the station's scan
  (its scan string differs or the list went stale between the read and the write —
  re-run; the app re-reads the list next pass); a **slow** (~20–35 s) status 2 after
  a WPA write means the station built a PSK network but could not associate (check
  `ap_passphrase_match`, hostapd deauth lines, `secure` in the verdict). If both
  shapes fail the same way with the AP visible, the remaining suspects are above
  association (band/channel) and the verdict's AP rx delta says which.

- **Gate 23 — status 1 after the station reached the network.** If the journal shows
  station DNS/HTTP lines and then `Station status 1 (SOMETHING_WENT_WRONG)` — as in
  the 2026-12-14 13:39, 15:05 and 16:03 runs — Wi-Fi is already working; the failure
  is the **passport activation**, not `/register` and not the OTA: the 16:03 log has
  no `/register` request, but it does resolve `oauth.yandex.ru`, open TLS to it at
  16:03:09 and fail 13.8 s after `101`. The station submits the BLE record's
  `x_token_code` as the auth code; an empty code times out (15 s) into
  `AUTH_FAILED` → `PASSPORT_AUTHORIZATION_FAILED` → status 1. Gate 23 hijacks
  `oauth.yandex.ru`, `login.yandex.ru` and `mobileproxy.passport.yandex.net` (all in
  the kit certificate) and answers them locally with a synthetic token/account, so
  no Yandex account is needed. The journal now carries `passport …` lines (host,
  method, path, `grant_type`, `code_len` — never the code itself): a `passport
  oauth.yandex.ru POST /token` line followed by status 102/`/register` means the
  auth step was passed. If the passport lines are absent, the auth stage never
  reached the network; if they show a TLS error at the server, the station rejected
  the certificate for that host. The app still aborts immediately
  (`BLE: станция сообщила ошибку уже после выхода в сеть`) instead of retrying or
  waiting 90 minutes. After a successful `/register` (always `allvalid` here), read
  `Станция: check_updates version=… platform=… -> offer|no-update` and the first
  `GET /yandexstation_2/ota/… -> 206` line: `no-update` means the station already
  reports 0921; no OTA GET after `offer` means the download did not start. Plain HTTP
  serves the same routes as HTTPS (the fallback `http://<fallbackIp>/…` OTA request
  no longer gets a 301).
- **Gate 24 — root-bridge `scan phase failed; NO writes done`.** The 20:04 run reached
  ADB on 0921 and staged both binaries, then the exploit ended with
  `RESULT: init_task not confirmed; abort` / `bridge: scan phase failed; NO writes done`
  ~20 s after the station's post-OTA boot. Only `reader bring-up failed` and
  `scan phase failed; NO writes done` are the kit's retriable Mali-reclaim race;
  `init_task not confirmed` is terminal (gate 34) — the app stops, keeps the per-boot
  lock and asks for a power-cycle. This is not a staging or ADB problem. Gate 24 first
  waits for 150 s of station uptime
  (`Станция загрузилась N с назад — жду M с…`), then retries only those two lines up
  to 20 times within 600 s (backoff `2 3 5 5 10 10 15 20` s, per-attempt ≤300 s):
  expect `root-bridge: попытка N/20` and `… не прошла: … — повтор через X с`. Success
  shows `Root worker готов` and `Runtime root получен`. If the budget ends cleanly the
  journal shows `root-bridge не прошёл за отведённое время: … В /odm ничего не
  записано…`; that clears the per-boot lock, so the installer can be started again
  after a pause without a power-cycle. Any other failure (`pidof root-bridge`
  non-empty, READY timeout, EOF, uid/caps mismatch) is not retried and still requires
  a station power-cycle.
- **Gate 34 — `init_task not confirmed` must not be retried (dead adbd).** The 17:36
  and 20:38 runs show `scan: read fail at 0x…` → `RESULT: init_task not confirmed;
  structural fallback (diagnostic only):` at attempts 1–6, then adbd gone
  (`ECONNREFUSED`; on 0921 adbd is a `disabled` init service and never restarts by
  itself). The kit's `bootstrap_transient_failure` retries only a capture whose
  terminal line is exactly `RESULT: reader bring-up failed` or `RESULT: scan phase
  failed; NO writes done` (or the `bridge:` forms), with no other `RESULT` line.
  Gate 34 implements exactly that: `init_task not confirmed`, `ESC-SCAN FAILED`,
  `image base not found`, `own task not located`, `access fault` and `own cred
  re-check INVALID` are terminal. The journal ends with the raw
  `root-bridge: RESULT: init_task not confirmed…`; the screen shows
  `эксплойт не подтвердил структуру ядра (init_task not confirmed)… выключите
  станцию из розетки…`, and the `max_attempt_<boot>` lock stays set, so the next run
  must start after a power cycle (НОВЫЕ-МЕТОДЫ.md:208).
- **Gate 25 — root-bridge escalated but the first command timed out.** The 20:51 run
  reached `bridge: worker READY - type commands, 'exit' to end` (+7 s) after a
  successful scan (`init_cred … uid=0`), then our `id; cat /proc/self/status …` got no
  answer for 30 s and the app reported `root-bridge: обрыв соединения при выполнении`.
  `esc-bridge` is a builtin command loop (`\cat`, `\ls`, `\dmesg`, `\stat`, `\chmod`,
  `\chown`, `\write`, `\append`, `\cache-probe`, `\sid`); plain shell lines are denied
  until `\sid shell`, and that denial is printed to stderr. Gate 25 uses the kit's own
  mode instead — `root-bridge esc-shell`, which execs `/system/bin/sh` as uid=0 with
  stdio inherited — and merges stderr into the journal. There is no READY banner in
  this mode: the first command is the readiness probe. Expect
  `Root worker готов: uid=0, CapEff=0x3fffffffff, u:r:shell:s0`; if the journal shows
  `[exec denied under sid=…]` or a 30 s gap before an error, the bridge is back on
  the wrong mode. A `RESULT: scan phase failed; NO writes done` line is still the only
  retried failure; anything else stops the install.
- **Gate 26 — adbd stops on the station mid-install (`ECONNREFUSED`, station alive).**
  The 00:09 run pushed 56 MB after root/permissive, then the next sync channel was
  reset and reconnects got `ECONNREFUSED` while the station still served
  `GET /tv/api/v4/settings -> 200`. On 0921 adbd is a `disabled` init service started
  only by the USB-config triggers, and `init.usb.rc` stops it on
  `sys.usb.config=none`; a stopped service never comes back by itself. Gate 26 starts
  `os_adbd_guard.sh` from the root shell immediately after permissive: a detached
  `setsid` shell that re-arms only a *stopped* adbd (`service.adb.tcp.port=5555`,
  `sys.usb.config adb`, `start adbd`) while `$DATA/tmp_guard.pid` exists. If adbd drops
  again, read `/data/local/openstation/adbd-guard.log` over ADB (`adb shell cat …`):
  `adbd=stopped — поднимаю заново` lines mean the guard worked and the pushes resumed
  after a reconnect; an empty log with `ECONNREFUSED` means the guard did not survive
  (check that the pid file exists). Pushes now retry 9 times with backoff up to 45 s
  and `connectPushClient` waits 45 s for adbd, so a `Сбой передачи … переподключение
  ADB (N/8)` line is expected, not fatal. Phase 1 is launched detached and writes
  `/data/local/openstation/phase1.exit`; after it the station must reboot by itself —
  if the journal says `Фаза 1 не отчиталась за 20 минут`, read
  `/data/local/openstation/install-phase1.log` (the app also dumps its tail on a
  non-zero exit code).
- **No `/check_updates` request**: DNS not reaching our server. In root mode:
  `adb shell su -c 'iptables -t nat -S'` on the phone; confirm the DNAT rules and that
  the station's DNS is the hotspot gateway. In Shizuku mode check the service log
  (`Сеть Shizuku готова`, `Android не выбрал тестовую сеть`, `Ошибка запуска хотспота`)
  and that DHCP advertised `198.18.77.2`. The run journal now echoes the traffic itself
  (gate 18b): `Станция: DNS <имя> (тип N)` for every distinct hijacked query and
  `Станция: GET /get_sync_info -> 200` (or the 403/404/500 actually served) for every
  distinct HTTP(S) request. A station that associated but produced no `Станция:` lines
  never reached our resolver; a DNS line with no matching HTTP line means the station
  resolved the name but did not connect — then the TLS/clock path is the suspect.
- **TLS errors on the station** (`WRONG_WIFI_PASSWORD` is not TLS; the updater fails
  silently): the cert is valid from 2026-10-20. Our server now returns
  `X-Start-Time` on HTTP `/generate_204` (the station sets its clock through this
  endpoint), so a plain-HTTP probe before TLS fixes the clock. If TLS still fails, the
  station probed HTTPS before setting its clock — power-cycle it once and record the
  failure.
- **Shizuku mode refuses to start**: Android < 13, non-arm64, Shizuku not running,
  API permission not granted, VPN on, or an already-running Wi-Fi hotspot — the log
  states which one. MediaTek phones may need the Shizuku fork with the UserService fix.
- **Stuck after download**: the station may have failed signature/CRC. Re-verify the
  local ZIP SHA-256; the served bytes must be the untouched official file.
- **`unauthorized` forever**: accept the key on the station, or delete the app's ADB key
  and retry.

## 4. Post-install checklist

- `adb -s <ip>:5555 shell id` → `uid=2000(shell)` (phase1 publishes the app key and the
  persistent rc block; after root, `su 0 id` → `uid=0`).
- `getprop ro.build.display.id` → `PPR1.180610.011.5000000921`.
- `getprop service.adb.tcp.port` → `5555`; survives a power cycle (phase1 rc block).
- Web console: `http://<ip>:8080/#wizard` opens.
- OpenStation 2.0.3 present: `pm path com.openstation...` (phase2 log lists it).

## 5. Rollback / recovery

- Before any destructive step, the phone keeps the verified OTA file; re-flashing is
  possible by repeating the flow after another factory reset.
- The station's own update server must stay pointed at the phone while ADB is being
  made permanent; do not restore real DNS (the cloud answer clears `adb_enabled`).
- If root already ran on the current boot, the installer refuses a second attempt
  (`max_attempt_<boot_id>`); power-cycle the station instead of retrying.

## 6. Gate 27: what to check after the next run

- `install-phase1.log` on the station: the line `[phase1] Ключ ADB в /data/misc/adb/adb_keys (вхождений: 1)` appears three times (before `stop`, after boot, before `PHASE1_DONE`). A `[WARN]` instead means the key file did not reach `$TMP` — read the app journal for `os_adb_key.txt не доставлен`.
- `/data/local/openstation/audio_patch.failed`: its presence means a `/vendor` write failed and was skipped; the run must still continue to phase 2, and audio is applied by openstationd's bind-mount. This file is not an install failure.
- `/data/local/openstation/adbd-guard.log`: `ключ ADB возвращён в adb_keys` must appear before any `adbd=stopped — поднимаю заново`.
- A phase-1 exit code other than 0 must surface in the app as `Фаза 1 завершилась с ошибкой (код N)` with a log tail, not as a 20-minute wait.
- The app-side `AK=` readback (count of the key in adb_keys) must be >= 1 on every `publishAdbKey` call; `ro.adb.secure` is printed next to it.

## 7. Gate 32: expectations for the next run

- **Build newer than 0921** (e.g. 5000000939): the station completes TCP but refuses the
  kit certificate. The app journal must show `Станция: TLS: станция отклонила сертификат
  (unknown_ca)…` and the run must fail **immediately**, not sit in `Ожидание обновления`
  for 90 minutes. The alert cannot prove the build, so the message names both cases:
  a known newer build needs a rollback to 0896 (hold the mic-mute button while applying
  power, 5–10 s until the yellow ring) or the USB flasher; on 0921/1.56 a reset is not
  required (a factory reset can itself change the trust store) — check the build and
  retry.
- **Phase 1**: `[WARN] setprop persist.adb.tcp.port=5555 отклонён — продолжаю` is an
  expected line when property_service rejects the shell caller; it must be followed by
  more phase-1 steps and `PHASE1_DONE`, never by exit 1.
- **Phase 1 final block**: `setting global adb_enabled=1` is applied; after reboot
  `settings get global adb_enabled` must print `1`.
- **Phase 2**: the journal must contain `[phase2] Установка OpenStationIME` and
  `[phase2] Установка OpenStationLauncher` with `Success`, `Порт :8080 слушает`,
  and `[phase2] PHASE2_DONE`; a missing package or a daemon/panel check failure is
  `[phase2][ERROR]` and a non-zero phase-2 result.
- **Persistence path**: the journal must show `Персистентность: /odm (rc_local на 0921
  не сохраняется)` and `Установка автозапуска холодной загрузки в /odm` — and must
  **not** show `Внедрение автозапуска openstationd в /vendor/bin/rc_local.sh`. On
  0921 `/vendor` is dm-verity-protected and that hook does not survive a reboot; the
  write probe can still succeed from page cache (the 05:38 run took that branch and
  its `/vendor` audio writes failed in the same run). Gate 32 pins `VENDOR_RC_PERSIST=0`.
  After phase 1, `/odm/etc/init/openstation.rc`, `/odm/bin/os-boot` and
  `/odm/bin/permissive` must exist with labels `vendor_configs_file`, `adbd_exec`,
  `system_file` (`ls -lZ`).
- **Stale guard flag**: `rc_block.sh` deletes `pause_usb_guard` when sourced at boot,
  so a phase 1 that died between its `touch` and its own `rm` cannot disable the ADB
  guard on later boots. After a crashed run and a power cycle,
  `adbd-guard.log` must show fresh guard work, never a silently paused loop.
- **Cold-boot ADB**: `/odm/etc/init/openstation_adb.rc` runs `setprop
  service.adb.tcp.port 5555` + `restart adbd` at `sys.boot_completed=1` (separate
  from `openstation.rc`, which only starts `openstation_boot`), matching the kit's
  hardware-proven `adbd_tcp.rc`. Right after the phase-1 reboot, `getprop init.svc.adbd`
  must be `running` and `/proc/net/tcp` must show `:15B3` without waiting for the
  guard. If `/data/local/openstation/adbd-guard.log` contains
  `adbd running без TCP-порта — restart adbd`, the rc trigger did not fire — check the
  file content and its label (`ls -lZ`, must be `u:object_r:vendor_configs_file:s0`).
- **ADB key**: an AUTH request on a new connection is **not** proof that adbd lost the
  key — AOSP 9 re-reads `adb_keys` on every verification. For a failure, inspect
  `ls -lZ /data/misc/adb/adb_keys` and the three `вхождений: N` lines (`N >= 1`).
- **Persistence**: after a power cycle, `pidof openstationd`, `getprop
  service.adb.tcp.port` = `5555`, and `http://<ip>:8080/#wizard` must all be alive; the
  boot chain is `/odm/etc/init/openstation.rc` → `/odm/bin/os-boot` (permissive) →
  `/data/local/openstation/os_boot.sh` → `rc_block.sh` (mounts, openstationd, guard).

## 8. Gate 43: expectations for the next run

- **No false AUTH noise**: while waiting for phase 1, the journal may show the 60-second
  progress line, but must not show `ADB: станция требует авторизацию ключа` from subnet
  scans (`scanHosts`/`awaitPhase1` probe with a silent logger). A real prompt on the TV
  can still appear on an actual station connection.
- **Hold line is compact**: the pre-exploit hold echo keeps
  `PRE_PROV/PRE_ADB/PRE_DEV/PROV/ADB_EN/DEV_EN/SUW_RC/UPD_RC/DIS`; on 0921 the protected
  updater is reported as `UPD=protected` instead of dumping a `SecurityException`
  stack trace. Any other package error is truncated to 120 characters. The hold is
  considered OK when `PROV=0`, `ADB_EN=1`, `SUW_RC=0` and (`UPD_RC=0` or `UPD=protected`).
- **Phase 1 progress**: during the up-to-20-minute wait the journal logs every 60 s
  `Фаза 1: жду станцию (<N> с из 1200; ADB отвечает/недоступен) — перезагрузка 0921
  занимает до 5 минут`. The absence of `Фаза 1 завершена с кодом 0` before the log upload
  is not a failure if the last lines are `PHASE1_DONE` and the station is rebooting.
- **Never disable `com.yandex.tv.services.platform`**: the 17.12 report on YNDX-00053
  rev5 confirmed that disabling it on 0921 breaks adbd startup and can bootloop. It must
  stay enabled; `phase1.sh` excludes it from `PKGS_DISABLE` and removes only its brick
  device-admin receiver.

## 9. Gate 44: phase 1 completion must survive the reboot

- **Why**: in run 17.12 05:40 phase 1 finished and the station rebooted (~56 s of
  station silence 05:24:04–05:25:00, then NTP/connectivity/Private DNS and ADB back at
  05:25:10), but the wrapper wrote `phase1.exit` right before `reboot` without `sync`;
  the file vanished, the app waited 15 minutes with `ADB отвечает`, and phase 2 never
  ran. The station was left with phase 1 applied but no OpenStation Launcher/IME.
- **Journal after the phase-1 reboot**: the app must print either
  `Фаза 1 завершена с кодом 0 — станция перезагружается` or
  `Фаза 1: на станции отметка PHASE1_DONE (exit-файл не сохранился) — станция
  перезагружается`, then `Станция загрузилась: …` and proceed to
  `Фаза 2: передача приложений`. It must not sit on `Фаза 1: жду станцию` while ADB
  answers for minutes.
- **On-station proof**: `/data/local/openstation/phase1.state` contains `PHASE1_DONE=1`
  (mode 644) and `/data/local/openstation/phase1.exit` plus
  `/data/local/tmp/os_phase1.exit` contain the exit code (mode 644). Both are written
  and synced before the reboot; either one lets the app continue.
- **Diagnostics**: if ADB answers but neither report nor marker is visible, every 60 s
  the journal shows `Фаза 1: ADB отвечает, отчёта нет (<N> с из 1200);
  install-phase1.log: …` with the last phase-1 lines from the station. If the marker or
  exit 0 is seen but the station has not rebooted after 30 s, the app logs
  `Фаза 1 завершена, но перезагрузка не началась — отправляю reboot` and sends
  `reboot` over ADB.

## 10. Gate 45: phase 2 must outwait the cold-boot os-boot chain

- **Why**: run 17.12 06:37 was the first run to reach phase 2. After the phase-1
  reboot the app read exit 0 and `sys.boot_completed=1` at 06:35:38; phase 2 pushed
  both APKs, installed them (`Success`), selected the IME and started HOME
  (`Status: ok`), but its 30-second `openstationd` check failed at 06:36:27 with
  `[phase2][ERROR] openstationd не запущен`. The station's cold-boot chain
  (`openstation.rc` at `boot_completed=1` → `/odm/bin/os-boot`, which flips SELinux
  via Mali → `/data/local/openstation/os_boot.sh` → `rc_block.sh` → `openstationd`)
  may simply not have finished in the first ~50 seconds after boot; the run log has
  no station diagnostic to distinguish a slow chain from a broken one.
- **New behaviour (current after gate 48)**: `phase2.sh` logs `Ожидание openstationd
  (до 7 минут после перезагрузки)` and polls `pidof openstationd` for up to
  210 × 2 s. The `:8080` LISTEN check (up to 60 s) is now part of the contract: a daemon
  that does not listen fails phase 2 with `openstationd не слушает порт :8080`.
  Success requires the snapshot contract (`AB_IME`, `AB_LAUNCHER`, `AB_DEFAULT_IME`,
  `AB_HOME`, `AB_DAEMON`, `PHASE2_DONE`). Gate 45 originally introduced a 4-minute
  wait; gate 48 raised it to 7 minutes.
- **Failure diagnostics**: if `Phase2Result.verify` rejects the phase-2 reply or the
  phase-2 shell throws, the app logs a `---- диагностика фазы 2 ----` block (read-only
  ADB shell, 60 s): `getenforce`, `sys.boot_completed`, `OSBOOT_PID=$(pidof os-boot)`,
  `DAEMON_PID=$(pidof openstationd)`; `ls -lZ` of `/odm/bin/os-boot`,
  `/odm/bin/permissive`, all three `/odm/etc/init/openstation*.rc` files,
  `$DATA/os_boot.sh`, `$DATA/os_probe.sh`, `$DATA/rc_block.sh`,
  `$DATA/openstationd`; `/data/local/tmp/os_probe.log`, early and main logs;
  `ps`; and init/AVC lines from `logcat -b all` and `dmesg 2>/dev/null`.
  `init.svc.*` is deliberately not read: shell gets `avc: denied init_svc_prop`.
- **What proves success**: `Фаза 2: оба APK, клавиатура, домашний экран и openstationd
  проверены`, `AB_DAEMON=<pid>`, `PHASE2_DONE`, `Порт :8080 слушает`, and
  `OpenStation 2.0.3 установлен. Веб-пульт: http://<ip>:8080/#wizard`.
- **If diagnostics show** (current field names):
  - `OSBOOT_PID` present, `getenforce=Permissive` yet no daemon — look at
    `boot.log` tail for the daemon's own error and `ps` for a crash loop;
  - `OSBOOT_PID` present, `getenforce=Enforcing` — os-boot is still retrying the
    Mali flip; if it never reaches Permissive, inspect `/data/local/tmp/os-boot.log`
    (flip attempts) and `logcat` AVC denials;
  - `OSBOOT_PID` empty, no early log and no probe log — `openstation_boot` did not
    start and the probe did not run: check `/odm/etc/init` label/context and init
    parse/trigger lines in the `logcat` block; if the probe log exists but the early
    log does not, init works and `os-boot` itself failed.

## 11. Gate 46: cold-boot permissive must run in the shell domain and leave an early log

- **Why** (run 17.12 07:49, gate 45 APK): after the phase-1 reboot the launcher
  installed and opened on screen (`OpenStationLauncher`, `Status: ok`), but phase 2's
  now 4-minute wait still ended with `[phase2][ERROR] openstationd не запущен`.
  The diagnostic block showed `ENF=Enforcing`, `BOOT=1`, empty
  `OSBOOT_SVC/PID/DAEMON_PID`, no `$DATA/os-boot.log` and no `$DATA/boot.log`.
  The files were present: `/odm/bin/os-boot` exists with context `adbd_exec` (the
  logcat AVC for the shell's `ls` names that context), `/odm/bin/permissive` is
  `system_file`, `/odm/etc/init/openstation.rc` is `vendor_configs_file`.
- **What is proven and what is hypothesis**: proven — SELinux stayed Enforcing,
  the old `os-boot` produced no log in `$DATA/os-boot.log` (the adbd domain has
  no write access to `system_data_file` while Enforcing), and the files/labels are
  in place. Hypothesis — the flip failed because the gate-45 `os_boot.c` ran
  `/odm/bin/permissive` directly in the `adbd` domain instead of the `shell`
  domain where phase 1 proved it. Note: AOSP `private/adbd.te` grants
  `rx_file_perms` on `system_file` (`rx_file_perms = r_file_perms x_file_perms`,
  and `x_file_perms` includes `execute execute_no_trans`), so an exec-permission
  denial is **not** proven; adbd and shell differ on other resources (for example
  `/cache` probe access, capabilities/ptrace, vendor-labeled `/dev/mali0`). The
  kit's rootd invokes `/odm/bin/permissive esc-permissive` through
  `/system/bin/sh`, which transitions `adbd` → `shell` via
  `domain_auto_trans(adbd, shell_exec, shell)`. Gate 46 does the same and, more
  importantly, captures the helper's own output in the early log so the next run
  will show the exact failure if it repeats.
- **New behaviour** (`tools/os_boot.c`):
  - opens an early log `/data/local/tmp/os-boot.log` (`shell_data_file`, writable
    from `adbd` even under Enforcing) at start; records `pid`, `uid`, `enforce`,
    `ctx`, `mali_waits`, every permissive attempt's begin/end mode and exit or
    signal, the child's own output, `enforce` after each attempt, boot-script
    access and exec errors;
  - runs permissive through `/system/bin/sh -c 'echo ...; exec "$0" "$@"'
    /odm/bin/permissive <args>` so it runs in the `shell` domain where phase 1
    proved the flip (14 × `esc-flip 0x291352c 1 0`, then 10 × `esc-permissive`);
  - bounds every permissive helper attempt to 10 s (the kit's rootd uses the same
    per-attempt timeout), sends SIGTERM and escalates to SIGKILL after 2 s; logs
    `timed out after 10s` / `still alive after SIGTERM; SIGKILL` into the early log,
    and sets the child process group before exec so a wrapper shell cannot escape;
  - opens logs with `O_CLOEXEC | O_NOFOLLOW` and file descriptors ≥ 3, resets
    SIGPIPE in children, and fails closed: if permissive did not succeed it logs
    `boot_script=skipped reason=not_permissive` and exits 1 without running the
    boot script; after permissive it waits at most 30 s for the script and records
    the child's exit/signal status in the early log;
  - after permissive succeeds, opens `$DATA/os-boot.log` as before with a header
    naming the early log, and starts `/system/bin/sh $DATA/os_boot.sh`;
  - `phase1.sh` removes `/data/local/tmp/os-boot.log`, `$DATA/os-boot.log` and
    `$DATA/boot.log` immediately before its final `sync`/reboot so diagnostics can
    never read a stale log from the previous boot;
  - `InstallerEngine.phase2DiagnosticsCommand()` (extracted static method) tails
    the early log (30 lines) and `$DATA/os-boot.log` (12 lines), prints directory
    contexts and `ls -lZ` of `/data/local/tmp/os-boot.log`, and uses
    `logcat -d -t 400` with the same filter (tail 20).
- **Expected proof on hardware**: `getenforce` becomes `Permissive`; early log
  contains `start ... ctx=u:r:adbd:s0`, an attempt with
  `sh ... ctx=u:r:shell:s0`, a `RESULT: FLIP OK ... enforce=0` line,
  `permissive ok flips=<N>`, `boot_script=readable`; `pidof openstationd` returns a
  pid, phase 2 reports `AB_DAEMON=<pid>`, `PHASE2_DONE`, `Порт :8080 слушает`.
- **Reading the new diagnostics**:
  - early log missing — `openstation.rc` was not parsed or `start os-boot` did not
    execute (check `ls -ldZ /odm/etc/init`, init logcat lines and whether
    `openstation.rc` is 253 bytes with mode 644);
  - early log has `start` but no `attempt=` lines — look at `mali_waits` (up to 90 s
    waiting for `/dev/mali0`) or an early exit;
  - `permissive ... exit=126/127` or `execve ... failed` — shell transition/exec
    failure; `sh uid=... ctx=...` shows which domain the wrapper reached;
  - `timed out after 10s` / `still alive after SIGTERM; SIGKILL` — the helper hung
    (likely a Mali ioctl race); the chain continued to the next attempt instead of
    stalling; if all 24 attempts time out, look for `RESULT:`/AVC evidence;
  - `RESULT:` lines show a Mali failure and `enforce=Enforcing` after all 24
    attempts — the flip itself failed; keep the permissive output and AVC lines
    (this is the evidence that distinguishes a resource denial from a Mali race);
  - `boot_script=skipped reason=not_permissive` — fail-closed path: permissive
    failed, so `os_boot.sh` was deliberately not run;
  - `permissive=1` but `boot_script=unreachable` or daemon still absent — inspect
    `$DATA/boot.log`, `rc_block.sh` mounts and the daemon pid (a missing
    `/data/local/tmp/os-boot.log` on gate 46 means `os-boot` never started; a stale
    log from the previous boot is impossible because phase 1 deletes it before
    rebooting).
- **Caveat about the old diagnostic lines**: `OSBOOT_SVC=` is empty when shell's
  `getprop init.svc.os-boot` is denied (`init_svc_prop`) and
  `ls /odm/bin/os-boot` is Permission denied for `shell` because the file is
  `adbd_exec`; neither proves the service or file is absent. The early log at
  `/data/local/tmp/os-boot.log` is the authoritative indicator of whether
  `os-boot` started.

## 12. Gate 47: split rc actions, rename service, init probe and `--check`

- **Hardware result of gate 46 (log `OpenStation-20261217-102359.txt`)**: phase 1
  finished with code 0 at 10:16:55, the station rebooted and came up at 10:16:56.
  Phase 2 installed both APKs (`Success`), selected OpenStation IME and HOME
  (`Status: ok`), then waited the full 4 minutes (its output is buffered and
  printed at 10:21:20–21). The daemon was absent; the diagnostics block at
  10:21:21 showed `ENF=Enforcing`, `BOOT=1`, empty `OSBOOT_SVC/PID/DAEMON_PID`,
  no `/data/local/tmp/os-boot.log`, no `$DATA/os-boot.log`, and the files in
  `/odm` present (`openstation.rc` 253 B, `/odm/bin/permissive` 98076 B
  `system_file`). `ls /odm/bin/os-boot` was denied for shell (`adbd_exec`), and
  `init.svc.os-boot` was denied as before. The absence of the early log means
  the gate-46 `os-boot` left no trace of having started; this did not yet
  distinguish init parse/action failure from an os-boot execution failure.
- **Changes (gate 47)**:
  - `openstation.rc` now defines only `service openstation_boot /odm/bin/os-boot`
    plus `on property:sys.boot_completed=1 → start openstation_boot` (mirroring
    the kit's `rootd.rc`, which only starts its service). `restart adbd` moved to
    a separate `/odm/etc/init/openstation_adb.rc` (`setprop
    service.adb.tcp.port 5555` + `restart adbd`), mirroring the kit's separate
    `adbd_tcp.rc`; the old combined action is gone.
  - A separate `/odm/etc/init/openstation_probe.rc` starts
    `/system/bin/sh /data/local/openstation/os_probe.sh` as root in the shell domain
    (`seclabel u:r:shell:s0`, `class late_start`, the kit's `codex_max.rc` pattern) at
    `sys.boot_completed=1`; the script is root-owned 755 with label
    `shell_data_file` (otherwise the shell domain cannot read it under Enforcing) and
    writes `/data/local/tmp/os_probe.log` (chmod 644). Presence of that file proves
    init parsed `/odm/etc/init` and ran the action; its absence points at init/rc
    parsing or the trigger.
  - `/odm/bin/os-boot --check` prints `os-boot-check ok` and exits 0;
    `phase1.sh` runs it after install and before `odm_remount_ro`, so a binary
    that cannot execute on the station fails in phase 1 instead of silently at
    cold boot.
  - Diagnostics do not read `init.svc.*` (shell is denied `init_svc_prop`); they
    print `OSBOOT_PID=$(pidof os-boot)`, `DAEMON_PID`, list and print all three rc
    files (`openstation.rc`, `openstation_adb.rc`, `openstation_probe.rc`), print
    `/data/local/tmp/os_probe.log` and `$DATA/os_probe.sh`, and collect
    init/no-such-service/AVC lines from `logcat -b all` and `dmesg 2>/dev/null` in
    addition to the previous early-log and file checks. `phase1.sh` also removes
    stale `/data/local/tmp/os_probe.log` before reboot.
- **Expected proof**: if init/rc is healthy, `/data/local/tmp/os_probe.log`
  exists and the early `/data/local/tmp/os-boot.log` shows `start ...`; if the
  probe exists but the early log does not, the failure is inside `os-boot`
  execution (or its service definition); if neither exists, init did not parse
  or trigger the rc. Full success is still `Permissive`, `AB_DAEMON`,
  `PHASE2_DONE`, `:8080` LISTEN, and a running `openstationd`.

## 13. Gate 48: deep-audit hardening before the next hardware run

- **Status**: hardware run not yet performed. The last hardware log
  (`OpenStation-20261217-102359.txt`, 10:23) belongs to the gate-46 APK; gate 47
  and gate 48 changes await a fresh factory-reset station run. This section is the
  current expected behaviour and supersedes older field names in sections 10–12.
- **Changes**:
  - probe init: `/data/local/openstation/os_probe.sh` is root-owned 755 with
    `chcon u:object_r:shell_data_file:s0` (shell domain can read it under
    Enforcing), `openstation_probe.rc` uses `class late_start`, probe log is
    `chmod 644`; `phase1.sh` keeps the probe out of shell-writable `/data/local/tmp`.
  - `tools/os_boot.c` (697 824 B, SHA-256
    `557d7337f9e6f2cef4a018b29f48a5e3860e5ea24ebe699e3c140d595118def4`):
    `CLOCK_MONOTONIC` deadlines (station clock can jump on cold boot), total
    permissive budget capped at 150 s, bounded post-SIGKILL reap (2 s, WNOHANG),
    boot script stays in the init service process group, EINTR retries, `--check`
    returns non-zero on a short write. Fail-closed: no boot script without
    Permissive.
  - `phase2.sh`: waits 210 × 2 s (7 min) for `openstationd`; `:8080` LISTEN is now
    mandatory (`openstationd не слушает порт :8080` fails phase 2); snapshot and
    `Phase2Result` contract unchanged (20 checks in `Phase2ResultCheck`).
  - `phase1.sh` (48 831 B, SHA-256
    `526b0212fea47156d3d4818463dcf13c22fc939465164186e71794bdc8a0f82a`):
    fail-closed `sys.boot_completed`/PackageManager readiness waits, package listing
    validated with `package:android`, `users/0.xml` restriction stripper ends only
    on `</device_policy_restrictions>` and refuses to replace a file with an
    unclosed block, ODM file SHA-256 checked before `mv`, `chmod -R go-w "$DATA"`
    at the end.
  - ADB/network: `AdbClient` handshake uses one absolute deadline for all reads, a
    90 s socket watchdog covers blocking writes, `AdbClient.closeActive()` closes
    live sockets on cancel, short sync input throws instead of reporting success,
    `chunkSize` never exceeds negotiated `maxPayload`, close wakes opened waiters.
    Empty/unreadable `boot_id` no longer bypasses the reboot guard.
    `ShizukuNetworkService` no longer exposes the SoftAP passphrase; `LogExport`
    redacts `ap_passphrase`-style names and `Authorization: Bearer`; Shizuku stop is
    idempotent/awaitable (60 s); MainActivity cancel cannot recreate an engine and
    continue installation; OTA marker is bound to `lastModified`, SHA-256 cancels on
    interrupt, and `running` clears after callbacks; BLE `StationWifiList` parses
    JSON structurally (escaped SSID/quote/backslash and key-named SSID safe),
    `SetupStatus.parse` skips key-name/nested false hits, stale scan callbacks after
    a retry/stop are ignored, and `BleProvisioner.confirmJoined()` clears the overall
    timeout after traffic confirms the join.
  - docs: README gates 47–48, this section, `PIPELINE_RECON.md` state and `SOURCES.md`
    provenance status updated to the current tree.
- **Expected hardware proof on the next run**: `getenforce` → `Permissive`; early
  log `/data/local/tmp/os-boot.log` contains `start ... ctx=u:r:adbd:s0`, a
  `sh ... ctx=u:r:shell:s0` line, `RESULT: FLIP OK ... enforce=0`, `permissive ok
  flips=<N>`, `boot_script=readable`, then `boot_script exit=0` or a live script;
  `/data/local/tmp/os_probe.log` exists with `probe pid=... ctx=... enforce=...`
  (if only this exists, init works and `os-boot` failed; if neither exists, init
  did not parse/start the rc); phase 2 logs `Порт :8080 слушает`,
  `AB_DAEMON=<positive pids>`, `PHASE2_DONE`, and
  `OpenStation 2.0.3 установлен. Веб-пульт: http://<ip>:8080/#wizard`; the
  diagnostic block (if anything fails) shows `OSBOOT_PID`, `DAEMON_PID`, three rc
  files, probe/early logs, and init/AVC lines.
- **Verification of this build (no hardware)**: NDK clang `-Os -static
  -Wall -Wextra -Werror -s` exit 0; `dash -n` all four scripts exit 0;
  `BleSelfTest` host JVM `OK`; `SetupResultText` 7 checks; `checks/phase2_apps.sh`
  34 scenarios PASS + `Phase2Result: 20 checks passed` (`work/gate48-phase2.log`);
  Gradle `BUILD SUCCESSFUL in 23s` (`work/gate48-build.log`); APK 99 287 537 B,
  SHA-256 `8b94e44bf54ce79d87b15b958f060352e586799bf7aa16f321ca26e2cdfb687c`
  (`Desktop\OpenStationInstaller-1.0.0-gate48.apk`); emulator-5556 selftest
  **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate48-selftest.log`).
  APK zip assets matched source (`os-boot` 697 824 B, `phase1.sh` 48 831 B,
  `phase2.sh` 9 620 B).

## 14. Gate 49: delivery integrity, lifecycle tokens and OTA edge cases

- **Status**: still no hardware run after gate 46 (latest log 10:23). Gate 49 supersedes
  the gate-48 APK; run `OpenStationInstaller-1.0.0-gate49.apk` on a factory-reset station.
- **Changes**:
  - Delivery integrity: `InstallerEngine.pushAssetsResilient` re-hashes every file on the
    station after the last byte (strict `sha256sum`; a shell failure aborts instead of
    returning an empty map); `pushScripts` verifies `P1/P2/RB/OB/OP` and the pushed ADB
    key file hash before continuing; `pushPhase2Files` verifies `os_phase2.sh`.
    `AdbClient.SyncFailureException` marks deterministic sync `FAIL` replies as
    non-retryable; reconnected clients are closed on any `Throwable`.
  - Phase 1: `chcon shell_data_file` on `$DATA/os_probe.sh` is fatal on failure, so the
    probe cannot fail silently under Enforcing before the permissive flip.
  - Lifecycle: `KeepAliveService.uniqueOwner()` gives every manual operation its own FGS
    owner token (`manual:<nanoTime>`); `MainActivity` captures the token per worker and
    `onDestroy` releases only that token, so a stale worker cannot stop a newer run's
    foreground service. `SetupOrchestrator.waitBleJoin` calls `checkShizukuAlive`;
    Shizuku cleanup waits up to 90 s. `AutoSetupActivity` polls `refreshOtaState()`
    until a cancelled OTA worker really stops, and resumes `pendingStart` after Activity
    recreation when the firmware became ready while no listener was attached.
  - `HotspotShell` (root SoftAP builder) applies reflective
    `setClientControlByUserEnabled(false)` and `setAutoShutdownEnabled(false)` when the
    OEM builder exposes them, matching the Shizuku path.
- **Verification**: `dash -n` all scripts rc 0; `SetupResultText` 7 checks;
  `checks/phase2_apps.sh` 34 scenarios PASS + `Phase2Result: 20 checks passed`
  (`work/gate49-phase2.log`); Gradle `BUILD SUCCESSFUL in 30s`
  (`work/gate48b-build.log`); APK 99 289 499 B, SHA-256
  `ad6ec7dffe55b10532a88b27a1a5442f6d4f0c2ae9f45389d6bb8de6b5dd72fe`
  (`Desktop\OpenStationInstaller-1.0.0-gate49.apk`); asset hashes in APK match source:
  `boot/os-boot` 697 824 B `557d7337…`, `phase1.sh` 48 860 B `3fe6f7f2…`,
  `phase2.sh` 9 620 B `b6af9b0f…`; emulator-5556 selftest **99 PASS / 0 FAIL**,
  `SELFTEST RESULT: PASS` (`work/gate49-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–13 — `Permissive`, early
  `/data/local/tmp/os-boot.log` (`start … ctx=u:r:adbd:s0`, `sh … ctx=u:r:shell:s0`,
  `RESULT: FLIP OK … enforce=0`, `permissive ok flips=N`, `boot_script=readable`),
  `/data/local/tmp/os_probe.log`, `AB_DAEMON`, `PHASE2_DONE`, `Порт :8080 слушает`,
  running `openstationd`. New gate-49 failure markers: `SHA-256 не совпал`,
  `os_phase2.sh на станции повреждён`, `chcon os_probe.sh не выполнен`.

## 15. Gate 50: DNS server hardening and root hotspot watchdog

- **Status**: no hardware run yet (last log 10:23, gate 46 APK). Current APK:
  `OpenStationInstaller-1.0.0-gate50.apk`.
- **Changes**:
  - `LocalDnsServer`: UDP work queue is bounded (`ArrayBlockingQueue(64)`, `AbortPolicy`);
    at most 16 concurrent TCP connections via `Semaphore`; TCP frames shorter than a DNS
    header get FORMERR (2+ bytes) or are closed instead of hanging; malformed queries get
    `FORMERR` (`DnsWire.formerr`) on UDP/TCP instead of silence; upstream responses must
    match QR, ID and question name/type/class on both UDP and TCP; when upstream UDP
    returns TC=1 and TCP fallback fails, a UDP client gets the truncated TC response
    instead of SERVFAIL; any UDP response over 512 bytes is truncated with TC=1 by
    `DnsWire.truncate` so the client retries over TCP.
  - `HotspotShell start`: a 40 s in-process watchdog (`HOTSPOT_TIMEOUT`, exit 3; lowered
    from 45 s by gate 51, below `HotspotController`'s 50 s) bounds
    the privileged helper even if a tethering callback never arrives, so `RootShell`
    timeout cannot leave a late AP start orphaned forever.
- **Verification**: Gradle `BUILD SUCCESSFUL in 49s` (`work/gate50-build.log`); APK
  99 289 499 B, SHA-256
  `e8b8228886c3ca4b615f131f5f8f170b0f932bc2de2cfcf08d4f3b9ea8ffb368`
  (`Desktop\OpenStationInstaller-1.0.0-gate50.apk`); host DNS check (`DnsGate50Check`):
  `DNS GATE50 CHECKS OK` (FORMERR 12-byte answer, truncate TC, UDP FORMERR from the
  server); emulator-5556 selftest **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate50-selftest.log`) including the live DNS hijack checks; assets in APK match
  source (`os-boot` 697 824 B `557d7337…`, `phase1.sh` 48 860 B `3fe6f7f2…`,
  `phase2.sh` 9 620 B `b6af9b0f…`).
- **Expected hardware proof**: unchanged from sections 12–14.

## 16. Gate 51: boot-script process group, panel contract, cancel and BLE chunks

- **Status**: no hardware run yet (last log 10:23, gate 46 APK). Current APK:
  `OpenStationInstaller-1.0.0-gate51.apk`.
- **Changes**:
  - `tools/os_boot.c`: the boot-script child now calls `setpgid(0, 0)` and the parent
    `setpgid(pid, pid)`, closing the fork/exec race so the timeout/SIGKILL path reaches
    the script's own process group (matching `run_permissive`). Rebuilt asset:
    697 888 B SHA-256
    `030651c1beb444962a8eb7a483eeefbdcf00c908f87464e6c87942ba3ac41066`;
    `InstallerEngine.HASH_OS_BOOT` updated.
  - Phase 2 success snapshot now has 7 lines including `AB_PANEL=1`; the final snapshot
    re-checks `panel_listening` (`При завершении openstationd не слушает порт :8080`).
    `Phase2Result` rejects a missing or non-1 `AB_PANEL` (`не подтверждена панель :8080`),
    and `checks/phase2_apps.sh` gained the `panel_gone` scenario.
  - `MainActivity`: `cancelRequested` closes the race where Stop is pressed before the
    worker created its `InstallerEngine` (worker now checks cancellation after creating
    the engine and after discovery).
  - `ShizukuNetwork`: static `GLOBAL_STOPPING` prevents a new start while a previous stop
    is still running; TProxy/config teardown touches only resources this instance
    created (`tproxyStarted`, `configWritten`).
  - `BleProvisioner`: reassembles split wifiList reads (hardware log 10:23 showed
    512-byte prefix + 33-byte tail) until the array closes, resetting on a new list start
    and capping at 64 KB; visibility/secure checks run on the full payload.
  - `RootShell`: closes process streams and joins drain threads on timeout/interrupt;
    `HotspotShell` start watchdog is 40 s inside the helper and
    `HotspotController.START_TIMEOUT_SECONDS` is 50 s.
- **Verification**: NDK clang `-Wall -Wextra -Werror` exit 0; `dash -n` phase1/phase2 OK;
  `checks/phase2_apps.sh` RC 0 with **35 PASS** (including `panel_gone`) and
  `Phase2Result: 22 checks passed` (`work/gate51-phase2.log`); `SetupResultText` 7 checks;
  Gradle `BUILD SUCCESSFUL in 27s` (`work/gate51-build.log`); APK 99 147 564 B SHA-256
  `74af23d863cfe45308cd18733b76bdf94439696c7a8de2398e457308cafa90ba`
  (`Desktop\OpenStationInstaller-1.0.0-gate51.apk`); assets in APK match source
  (`os-boot` 697 888 B `030651c1…`, `phase1.sh` 48 860 B `3fe6f7f2…`,
  `phase2.sh` 9 734 B `021e4e6b…`); emulator-5556 selftest **99 PASS / 0 FAIL**,
  `SELFTEST RESULT: PASS` (`work/gate51-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`.

## 17. Gate 52: boot-script group teardown, WifiListAssembler and phase-1 cleanup

- **Status**: no hardware run yet (last log 10:23, gate 46 APK). Current APK:
  `OpenStationInstaller-1.0.0-gate52.apk`.
- **Changes**:
  - `tools/os_boot.c`: on `g_stop` the boot-script group receives SIGTERM and after the
    script exits any remaining group members (watchdog / `openstationd`) get
    `kill(-pid, SIGKILL)`, so `stop openstation_boot` tears the whole group down. Rebuilt
    asset: 697 888 B SHA-256
    `cc3a124d5f0e5482c680d931f423f058eab913e890274a2f1c9b8a35a19b4331`;
    `HASH_OS_BOOT` updated.
  - New pure-Java `ble/WifiListAssembler` (chunk accumulation, restart detection, 64 KB
    cap) used by `BleProvisioner`; `BleSelfTest` covers the hardware 512+33 split with
    SSID in the tail, restart, single chunk and oversized chunk. Host harness
    (`BleHarness`) prints `OK` (`work/gate52-ble.log`).
  - `phase1.sh`: `/system/media` is marked `.seeded` only after a successful copy and is
    not bind-mounted when seeding failed; the app's adbd guard stays alive through
    package pass 1 (pid file removed only right before `stop`); the short guard sets
    `service.adb.tcp.port` (not `persist.adb.tcp.port`); `settings_global.xml` ids are
    parsed anchored at the start of the line and an empty original no longer aborts
    phase 1.
- **Verification**: NDK clang `-Wall -Wextra -Werror` exit 0; `dash -n` OK; Gradle
  `BUILD SUCCESSFUL in 28s` (`work/gate52-build.log`); APK 99 147 627 B SHA-256
  `2d1b92e1ad690536ac20a53d7b30a722a8a45cd4b0365613d1aa9dd3129ea41e`
  (`Desktop\OpenStationInstaller-1.0.0-gate52.apk`); assets match source (`os-boot`
  `cc3a124d…`, `phase1.sh` 49 233 B `1549ae03…`, `phase2.sh` `021e4e6b…`); emulator-5556
  selftest **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate52-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`.

## 18. Gate 53: Shizuku stop guard and documentation sync

- **Changes**: `ShizukuNetwork.stop()` now sets `GLOBAL_STOPPING` only when it actually
  queues the stop (`stopQueued` CAS); a second `stop()` after the stop completed can no
  longer leave the global flag set and block future Shizuku runs in the same process.
- **Documentation**: README, SOURCES, HARDWARE_TEST and PIPELINE_RECON now name the
  current APK (gate 53), the last hardware run (10:23, gate 46) and `AB_PANEL=1`.
- **Verification**: Gradle `BUILD SUCCESSFUL in 24s` (`work/gate53-build.log`); APK
  99 195 079 B SHA-256
  `49a44de83d16d4816ac560d49b7dd9060cc89798f5976e1116a0f75a58e3dcc5`
  (`Desktop\OpenStationInstaller-1.0.0-gate53.apk`); emulator-5556 selftest **99 PASS /
  0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate53-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`.

## 19. Gate 54: cold-boot logs readable by ADB diagnostics

- **Why**: Android init starts services with `umask(077)`. `os-boot` created
  `/data/local/tmp/os-boot.log` and `$DATA/os-boot.log` with mode `0600` (`root:root`),
  and `rc_block.sh`'s redirection created `$DATA/boot.log` with the same umask. ADB
  diagnostics run as uid 2000 (shell), so the logs would have been hidden even on a
  successful cold-boot chain.
- **Changes**: `open_log_file()` in `tools/os_boot.c` now calls `fchmod` to `0644` right
  after opening (both logs), and the boot-script child calls `umask(022)` before exec so
  `rc_block.sh` creates `boot.log` as `0644`. Rebuilt asset `os-boot` 698 848 B SHA-256
  `47b440ad55c0b47768e238259584268950e8c3d501e6f568774e47ef097b4b20`; `HASH_OS_BOOT`
  updated.
- **Verification**: NDK clang `-Wall -Wextra -Werror` exit 0; Gradle `BUILD SUCCESSFUL
  in 27s` (`work/gate54-build.log`); APK 99 495 852 B SHA-256
  `248faa7b8521820eb4a0a59c1c60b7a5aadf8b14d423a57f1907d01088732483`
  (`Desktop\OpenStationInstaller-1.0.0-gate54.apk`); assets match source; emulator-5556
  selftest **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate54-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`; in the
  diagnostics `ls -lZ` lines the logs appear as `-rw-r--r--` and `tail` prints the
  early/flags lines instead of an empty section.

## 20. Gate 55: one-button lifecycle, OTA validation, import bounds and BLE status reassembly

- **Why**: the second adversarial review (workflow `e86e8f36`, both reviewers hit the
  30-minute timeout; findings recovered from transcripts — no P0, three P1s in the
  AutoSetup/OTA lifecycle) found paths that could lose the automatic continuation, start
  setup without a foreground service when the Activity was backgrounded, drop the
  terminal setup result on rotation, leave downloader state stuck on `Throwable`, accept
  an unknown-length 200 response, copy an unbounded mispicked file, and log a false
  "ПРОПАЛ" for a split join-time wifiList.
- **Changes**:
  - `AutoSetupActivity`: download `onDone` resumes via `maybeResumePendingStart()`
    (requires ready mode and BLE permissions; `pendingStart` survives until it can
    start); `OWNER_OTA` stays held until the UI callback runs and `doStart()` takes
    `OWNER_SETUP` before OTA is released; terminal result stored in static pending
    fields (`pendingResult*`, `discardPendingResult`) and rendered by
    `consumeFinishedResult()` on the live or next Activity; cancelled downloader on
    finish is polled, its slot cleared and reopened Activity refreshed; `doCancel`
    cleans stale slot and refreshes; import worker catches `Throwable` and resets
    `importing`/owner.
  - `OtaDownloader`: whole worker catches `Throwable` so `running` is always cleared and
    `onError` fires; thread start failure notifies `onError`; `isCancelled()` added;
    HTTP 200 requires `Content-Length == 883745882` (unknown length is rejected and
    `.part` deleted).
  - `OtaRepository.importFrom`: copy aborts once more than `EXPECTED_SIZE` bytes were
    read; provider `RuntimeException` is wrapped and `.part` deleted; `verifyFile`
    failure deletes `.part`; free-space precheck counts the existing `.part` blocks.
  - `BleProvisioner`: join-time status wifiList uses a separate `WifiListAssembler` and
    only evaluates `StationWifiList.mentions()` on a complete array (fragment logged),
    so the hardware 512+tail split does not produce a false disappearance message.
- **Verification**: Gradle `BUILD SUCCESSFUL in 21s` (`work/gate55-build.log`); APK
  99 495 852 B SHA-256
  `4927c31f5fc5173604a42a095658911345608f2851e13be760d155d8924f2098`
  (`Desktop\OpenStationInstaller-1.0.0-gate55.apk`); assets from gate 54 (`os-boot`
  `47b440ad…`, `phase1.sh` `1549ae03…`, `phase2.sh` `021e4e6b…`); emulator-5556
  selftest **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate55-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`; BLE may
  log `wifiList: получен фрагмент списка (...)` and only logs «видит»/«ПРОПАЛ» after the
  array closes.

## 21. Gate 56: reference-counted Shizuku stop guard

- **Why**: a process-wide boolean cleared by any finishing stop let a quick second
  ShizukuNetwork stop clear `GLOBAL_STOPPING` while an earlier stop was still running,
  allowing a new start to overlap teardown.
- **Changes**: `ShizukuNetwork` now increments `ACTIVE_STOPS` when it queues a stop and
  clears `GLOBAL_STOPPING` only when the last stop finishes; a rejected lifecycle task
  decrements the counter, completes `stopDone` and logs the reason.
- **Verification**: Gradle `BUILD SUCCESSFUL in 24s` (`work/gate56-build.log`); APK
  99 495 852 B SHA-256
  `0ca6132f5d55e1b2f40132f49efb33059e1b80aa8bb253b34c68294b85ef3cbb`
  (`Desktop\OpenStationInstaller-1.0.0-gate56.apk`); emulator-5556 selftest **99 PASS /
  0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate56-selftest.log`).
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`.

## 22. Gate 57: atomic Shizuku stop guard and saturating import free-space check

- **Why**: two residual P2 races from an adversarial review of gates 54–56. First,
  `ShizukuNetwork.stop()` incremented `ACTIVE_STOPS` and set `GLOBAL_STOPPING`, while a
  finishing stop decremented and cleared the flag; a new stop arriving between a last
  finisher's decrement and its clear could have its flag cleared by the old stop,
  allowing `start()` while the new teardown was still running. Second,
  `OtaRepository.importFrom` added the existing `.part` length to `availableBytes()`;
  when `StatFs` fails `availableBytes()` returns `Long.MAX_VALUE`, so the addition
  overflowed negative and a resumable import was refused with «Недостаточно места».
- **Changes**: both transitions of `ACTIVE_STOPS`/`GLOBAL_STOPPING` are now performed
  under one static `STOP_LOCK` in `ShizukuNetwork`; the `.part` size addition in
  `OtaRepository.importFrom` saturates at `Long.MAX_VALUE`.
- **Verification**: Gradle `BUILD SUCCESSFUL in 25s` (`work/gate57-build.log`); APK
  99 495 852 B SHA-256
  `7996bf394bdbebdf2b999d0fcf30f0def9f7b6ea2406c3c71bb6eaa1fb09c524`
  (`Desktop\OpenStationInstaller-1.0.0-gate57.apk`); assets match sources (`os-boot`
  `47b440ad…`, `phase1.sh` `1549ae03…`, `phase2.sh` `021e4e6b…`, `rc_block.sh`
  `828fabe6…`); emulator-5556 selftest **99 PASS / 0 FAIL**, `SELFTEST RESULT: PASS`
  (`work/gate57-selftest.log`); `checks/phase2_apps.sh` RC=0, 35 PASS +
  `Phase2Result: 22 checks passed` (`work/gate57-phase2.log`); `SetupResultText` 7
  checks passed.
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`.

## 23. Gate 58: ARM64 Bionic PT_TLS alignment for static os-boot (hardware log 22:13)

- **Hardware evidence**: `OpenStation-20261217-221302.txt` (run 22:13, 1892 lines) —
  OTA 0921, ADB, `RESULT: FLIP OK pa=0x291352c old=1 new=0 readback=0 enforce=0`,
  full payload push and `AB_PHASE1_STARTED` at 22:12:49; phase 1 installed
  `/odm/bin/os-boot`, `permissive` and the three rc files, then `os-boot --check`
  failed at 22:12:55:
  `error: "/odm/bin/os-boot": executable's TLS segment is underaligned: alignment is 8,
  needs to be at least 64 for ARM64 Bionic` -> `[phase1][ERROR] os-boot --check не
  выполнился` -> phase 1 exit code 1, no reboot, no phase 2, OpenStation launcher never
  installed. The `/vendor` write warnings (`hardvol_ti.xml` I/O error) are the known
  best-effort non-fatal path and did not stop phase 1.
- **Root cause**: NDK r26 clang lowered `__thread` to emulated TLS by default and the
  static libc's native TLS segment had `p_align=8`; Android 9's Bionic static startup
  (`bionic_elf_tls.cpp`) computes `exe_tpoff = align(2*sizeof(void*), p_align)` and
  aborts when it is below 64 on ARM64 (`MAX_TLS_SLOT` TCB slots).
- **Changes**: `tools/os_boot.c` adds a 64-byte aligned TLS anchor
  (`g_tls_alignment_anchor`, `initial-exec`); `tools/build_os_boot.ps1` builds with
  `-fno-emulated-tls` and fails if `llvm-readelf -l` shows `PT_TLS p_align < 64`;
  `os-boot` 698 952 B SHA-256
  `e8a46958020029af13c506399b7ac3e4302beb2c7d1b380b8783e1ebb229580c` (asset and
  `HASH_OS_BOOT` updated, `PT_TLS p_align=0x40`, no `__emutls` symbols);
  `DeviceSelfTestActivity` parses the ELF program headers and checks `PT_TLS p_align >=
  64`.
- **Verification**: build script prints `PT_TLS p_align=64 (OK)`; Gradle `BUILD
  SUCCESSFUL in 58s` (`work/gate58-build.log`); APK 99 341 550 B SHA-256
  `7748942fe104c8e63661c83893c36659c1fb2fd540fac273a293043d32e33363`
  (`Desktop\OpenStationInstaller-1.0.0-gate58.apk`); emulator-5556 selftest **100 PASS /
  0 FAIL**, `SELFTEST RESULT: PASS` (`work/gate58-selftest.log`, incl. `boot/os-boot:
  PT_TLS p_align >= 64`); `checks/phase2_apps.sh` RC=0, 35 PASS + `Phase2Result: 22
  checks passed` (`work/gate58-phase2.log`); `SetupResultText` 7 checks passed.
- **Expected hardware proof**: unchanged from sections 12–14 plus `AB_PANEL=1`; the
  phase-1 journal must now contain `os-boot --check: бинарник запускается` and omit the
  Bionic TLS abort, followed by reboot and phase 2.
