#!/system/bin/sh
# OpenStation Installer — phase 1 (runs as root on the station, before reboot)
set -e

DATA=/data/local/openstation
TMP=/data/local/tmp
YM_TGZ_HASH="__YM_APP_SHA__"
OS_BOOT_SHA="__OS_BOOT_SHA__"
PERM_SHA="__PERM_SHA__"
VENDOR_RW=0
ODM_MOUNTED_RW=0

say() { echo "[phase1] $*"; }
die() { echo "[phase1][ERROR] $*" >&2; exit 1; }

# setprop может быть отклонён property_service-ом: в прогоне 05:38 голый
# `setprop persist.adb.tcp.port 5555` вернул ошибку и под set -e убил фазу 1 на
# строке 623. Свойства adb — не повод падать: best-effort пишем legacy-файл
# /data/property/<name> (Android 9 читает такие файлы только если не загрузился
# консолидированный /data/property/persistent_properties, поэтому это подстраховка,
# а основной механизм — setprop service.adb.tcp.port в /odm/etc/init/openstation_adb.rc на boot_completed).
set_prop_soft() {
    _sp_name="$1"
    _sp_val="$2"
    if setprop "$_sp_name" "$_sp_val" 2>/dev/null; then
        return 0
    fi
    say "[WARN] setprop $_sp_name=$_sp_val отклонён — продолжаю"
    case "$_sp_name" in
        persist.*)
            # Legacy per-name файл; на обычной загрузке Android 9 он инертен,
            # но переживёт сбой чтения persistent_properties.
            mkdir -p /data/property 2>/dev/null || true
            printf '%s' "$_sp_val" > "/data/property/$_sp_name" 2>/dev/null || true
            chmod 0600 "/data/property/$_sp_name" 2>/dev/null || true
            chown 0:0 "/data/property/$_sp_name" 2>/dev/null || true
            ;;
    esac
    return 0
}

cleanup_ro_mounts() {
    if [ "${ODM_MOUNTED_RW:-0}" = "1" ]; then
        sync 2>/dev/null || true
        mount -o ro,remount /odm 2>/dev/null || mount -o remount,ro /odm 2>/dev/null || true
        ODM_MOUNTED_RW=0
    fi
}
trap cleanup_ro_mounts EXIT

probe_vendor_rw() {
    mount -o rw,remount /vendor 2>/dev/null || mount -o remount,rw /vendor 2>/dev/null || true
    _probe="/vendor/.openstation_rw_$$"
    if ( printf 'rw\n' > "$_probe" ) >/dev/null 2>&1; then
        rm -f "$_probe" 2>/dev/null || true
        mount -o ro,remount /vendor 2>/dev/null || mount -o remount,ro /vendor 2>/dev/null || true
        return 0
    fi
    mount -o ro,remount /vendor 2>/dev/null || mount -o remount,ro /vendor 2>/dev/null || true
    return 1
}

# В AOSP 9 adbd перечитывает /data/misc/adb/adb_keys при каждой проверке подписи
# (adbd_auth.cpp: adbd_auth_verify), а не только на старте сервиса; но файл должен
# существовать и быть читаемым. phase1 перезапускает system_server и USB-конфигурацию,
# а прогон 01:25 показал запрос авторизации на новом соединении — поэтому ключ
# установщика из $TMP/os_adb_key.txt возвращаем перед stop, после boot и перед
# PHASE1_DONE: это дешёвая страховка, не завязанная на момент чтения файла.
reassert_adb_key() {
    _key_src="$TMP/os_adb_key.txt"
    [ -s "$_key_src" ] || { say "[WARN] нет $_key_src — ключ ADB не переустановлен"; return 0; }
    _key=$(head -n 1 "$_key_src" 2>/dev/null | tr -d '\r')
    [ -n "$_key" ] || { say "[WARN] $_key_src пуст — ключ ADB не переустановлен"; return 0; }
    mkdir -p /data/misc/adb 2>/dev/null || true
    if ! grep -qxF "$_key" /data/misc/adb/adb_keys 2>/dev/null; then
        printf '%s\n' "$_key" >> /data/misc/adb/adb_keys 2>/dev/null || {
            say "[WARN] не удалось дописать /data/misc/adb/adb_keys"
            return 0
        }
    fi
    chmod 640 /data/misc/adb/adb_keys 2>/dev/null || true
    chown system:shell /data/misc/adb/adb_keys 2>/dev/null || true
    restorecon /data/misc/adb/adb_keys 2>/dev/null || true
    mkdir -p "$DATA" 2>/dev/null || true
    cp -f "$_key_src" "$DATA/os_adb_key.txt" 2>/dev/null || true
    _key_n=$(grep -cF "$_key" /data/misc/adb/adb_keys 2>/dev/null || true)
    say "Ключ ADB в /data/misc/adb/adb_keys (вхождений: ${_key_n:-0})"
}

odm_mount_opts() {
    while read -r _dev _mp _fs _opts _rest; do
        if [ "$_mp" = "/odm" ]; then
            printf '%s\n' "$_opts"
            return 0
        fi
    done < /proc/mounts
    return 1
}

odm_remount_rw() {
    [ -d /odm ] && [ ! -L /odm ] || die "/odm отсутствует или является symlink"
    _opts=$(odm_mount_opts) || die "/odm не смонтирован"
    mount -o rw,remount /odm 2>/dev/null || mount -o remount,rw /odm 2>/dev/null || die "не удалось перемонтировать /odm в rw"
    ODM_MOUNTED_RW=1
    _opts=$(odm_mount_opts) || die "/odm пропал после remount rw"
    case ",$_opts," in
        *,rw,*) ;;
        *) die "/odm остался read-only ($_opts)" ;;
    esac
}

odm_remount_ro() {
    sync 2>/dev/null || true
    if ! (mount -o ro,remount /odm 2>/dev/null || mount -o remount,ro /odm 2>/dev/null); then
        sleep 1
        sync 2>/dev/null || true
        mount -o ro,remount /odm 2>/dev/null || mount -o remount,ro /odm 2>/dev/null || die "не удалось вернуть /odm в ro"
    fi
    _opts=$(odm_mount_opts) || die "/odm не найден в /proc/mounts"
    case ",$_opts," in
        *,ro,*) ;;
        *) die "/odm не перешёл в read-only ($_opts)" ;;
    esac
    # Disarm the EXIT trap only after ro is proven; otherwise a die above could
    # leave /odm rw for the next boot.
    ODM_MOUNTED_RW=0
}

install_odm_file() {
    _src="$1"
    _dst="$2"
    _mode="$3"
    _label="$4"
    _want_sha="$5"
    [ -f "$_src" ] || die "отсутствует исходный файл $_src"
    [ ! -L "$_dst" ] && [ ! -d "$_dst" ] || die "некорректное назначение $_dst"
    if [ -f "$_dst" ]; then
        _cur_sha=$(sha256sum "$_dst" 2>/dev/null | cut -d' ' -f1)
        _cur_ctx=$(ls -lZ "$_dst" 2>/dev/null || true)
        _exec_ok=1
        if [ "$_mode" = "0755" ] || [ "$_mode" = "755" ]; then
            [ -x "$_dst" ] || _exec_ok=0
        fi
        case "$_cur_ctx" in
            *"$_label"*) _ctx_ok=1 ;;
            *) _ctx_ok=0 ;;
        esac
        if [ "$_cur_sha" = "$_want_sha" ] && [ "$_ctx_ok" = "1" ] && [ "$_exec_ok" = "1" ]; then
            say "unchanged $_dst"
            return 0
        fi
    fi
    _tmp="${_dst}.tmp.$$"
    rm -f "$_tmp" 2>/dev/null || true
    cp -f "$_src" "$_tmp" || die "ошибка копирования в $_tmp"
    chown 0:0 "$_tmp" || die "ошибка chown $_tmp"
    chmod "$_mode" "$_tmp" || die "ошибка chmod $_tmp"
    chcon "$_label" "$_tmp" || die "ошибка chcon $_tmp"
    _tmp_sha=$(sha256sum "$_tmp" 2>/dev/null | cut -d' ' -f1)
    if [ "$_tmp_sha" != "$_want_sha" ]; then
        rm -f "$_tmp" 2>/dev/null || true
        die "не совпал SHA-256 $_tmp ($_tmp_sha != $_want_sha)"
    fi
    sync
    mv -f "$_tmp" "$_dst" || die "ошибка замены $_dst"
    sync
    _new_sha=$(sha256sum "$_dst" 2>/dev/null | cut -d' ' -f1)
    [ "$_new_sha" = "$_want_sha" ] || die "не совпал SHA-256 $_dst ($_new_sha != $_want_sha)"
}

find_permissive_src() {
    for _cand in "$TMP/os_permissive" "$TMP/alicebridge-max/permissive" "/odm/bin/permissive"; do
        [ -f "$_cand" ] || continue
        _h=$(sha256sum "$_cand" 2>/dev/null | cut -d' ' -f1)
        if [ "$_h" = "$PERM_SHA" ]; then
            printf '%s\n' "$_cand"
            return 0
        fi
    done
    return 1
}

pkg_is_inactive() {
    _p="$1"
    _all=$(pm list packages 2>/dev/null) || return 1
    [ -n "$_all" ] || return 1
    printf '%s\n' "$_all" | grep -q '^package:android$' || return 1
    _dis=$(pm list packages -d 2>/dev/null) || return 1
    if printf '%s\n' "$_dis" | grep -qx "package:$_p"; then
        return 0
    fi
    if ! printf '%s\n' "$_all" | grep -qx "package:$_p"; then
        return 0
    fi
    return 1
}

disable_pkg_user0() {
    _p="$1"
    pm disable-user --user 0 "$_p" >/dev/null 2>&1 || true
    if ! pm list packages -d 2>/dev/null | grep -qx "package:$_p"; then
        pm disable "$_p" >/dev/null 2>&1 || true
    fi
    if ! pkg_is_inactive "$_p"; then
        pm hide "$_p" >/dev/null 2>&1 || true
    fi
    if ! pkg_is_inactive "$_p"; then
        cmd package uninstall -k --user 0 "$_p" >/dev/null 2>&1 || true
    fi
    am force-stop "$_p" 2>/dev/null || true
}

[ "$(id -u)" = "0" ] || die "phase1 must be executed as root (uid=$(id -u))"
echo 0 > /sys/fs/selinux/enforce 2>/dev/null || setenforce 0 2>/dev/null || true

say "Сохранение резервных копий системных файлов Яндекса"
mkdir -p "$DATA/backup" "$DATA/lib" "$DATA/models/ru-vosk-small"

strip_openstation_block() {
    src="$1"
    dst="$2"
    skip=0
    : > "$dst"
    while IFS= read -r line || [ -n "$line" ]; do
        line_clean=$(printf '%s' "$line" | tr -d '\r')
        case "$line_clean" in
            *"# --- OPENSTATION JTAG FIX ---"*)
                continue
                ;;
            *"# --- OPENSTATION DAEMON START ---"*)
                skip=1
                continue
                ;;
            *"# --- OPENSTATION DAEMON END ---"*)
                skip=0
                continue
                ;;
        esac
        [ "$skip" -eq 1 ] && continue
        printf '%s\n' "$line_clean" >> "$dst"
    done < "$src"
}

if [ -f "$DATA/backup/rc_local.sh" ]; then
    if grep -q "OPENSTATION DAEMON START" "$DATA/backup/rc_local.sh" 2>/dev/null; then
        strip_openstation_block "$DATA/backup/rc_local.sh" "$DATA/backup/rc_local.sh.clean"
        if [ -s "$DATA/backup/rc_local.sh.clean" ] && sh -n "$DATA/backup/rc_local.sh.clean" 2>/dev/null; then
            mv "$DATA/backup/rc_local.sh.clean" "$DATA/backup/rc_local.sh"
        else
            die "Invalid rc_local backup. Original retained for manual inspection."
        fi
    fi
fi
if [ ! -f "$DATA/backup/rc_local.sh" ] && [ -f /vendor/bin/rc_local.sh ]; then
    if grep -q "OPENSTATION DAEMON START" /vendor/bin/rc_local.sh 2>/dev/null; then
        strip_openstation_block /vendor/bin/rc_local.sh "$DATA/backup/rc_local.sh.clean"
        if [ -s "$DATA/backup/rc_local.sh.clean" ] && sh -n "$DATA/backup/rc_local.sh.clean" 2>/dev/null; then
            mv "$DATA/backup/rc_local.sh.clean" "$DATA/backup/rc_local.sh"
        else
            rm -f "$DATA/backup/rc_local.sh.clean"
        fi
    else
        tr -d '\r' < /vendor/bin/rc_local.sh > "$DATA/backup/rc_local.sh"
    fi
fi

if [ ! -f "$DATA/backup/device_owner_2.xml" ] && [ -f /data/system/device_owner_2.xml ]; then
    cp /data/system/device_owner_2.xml "$DATA/backup/device_owner_2.xml"
fi
if [ ! -f "$DATA/backup/device_owner.xml" ] && [ -f /data/system/device_owner.xml ]; then
    cp /data/system/device_owner.xml "$DATA/backup/device_owner.xml"
fi
if [ ! -f "$DATA/backup/device_policies.xml" ] && [ -f /data/system/device_policies.xml ]; then
    cp /data/system/device_policies.xml "$DATA/backup/device_policies.xml"
fi
if [ ! -f "$DATA/backup/users_0.xml" ] && [ -f /data/system/users/0.xml ]; then
    cp /data/system/users/0.xml "$DATA/backup/users_0.xml"
fi
if [ ! -f "$DATA/backup/orig_ime.txt" ]; then
    settings get secure default_input_method > "$DATA/backup/orig_ime.txt" 2>/dev/null || true
fi
if [ ! -f "$DATA/backup/orig_setup.txt" ]; then
    {
        echo "device_provisioned=$(settings get global device_provisioned | tr -d '\r')"
        echo "user_setup_complete=$(settings get secure user_setup_complete | tr -d '\r')"
    } > "$DATA/backup/orig_setup.txt" 2>/dev/null || true
fi
for hv in hardvol_sy.xml hardvol_ti.xml device_volume_tables.xml; do
    if [ ! -f "$DATA/backup/$hv" ] && [ -f "/vendor/etc/$hv" ] && ! grep -q "OPENSTATION_" "/vendor/etc/$hv" 2>/dev/null; then
        cp -f "/vendor/etc/$hv" "$DATA/backup/$hv" 2>/dev/null || true
        chmod 644 "$DATA/backup/$hv" 2>/dev/null || true
    fi
done
chmod 755 "$DATA" "$DATA/backup"

say "Остановка старого openstationd"
if pidof openstationd >/dev/null 2>&1; then
    killall openstationd 2>/dev/null || true
    i=0
    while [ $i -lt 5 ]; do
        pidof openstationd >/dev/null 2>&1 || break
        i=$((i+1))
        sleep 1
    done
    killall -9 openstationd 2>/dev/null || true
fi

say "Права на установленные компоненты"
chmod 755 "$DATA/openstationd" 2>/dev/null || die "нет $DATA/openstationd — payload не доставлен"
chmod 755 "$DATA/lib/libonnxruntime.so" "$DATA/lib/libsherpa-onnx-c-api.so" 2>/dev/null || true
chmod 644 "$DATA/models/silero_vad.int8.onnx" 2>/dev/null || true
chmod 644 "$DATA/models/ru-vosk-small/"*.onnx "$DATA/models/ru-vosk-small/tokens.txt" 2>/dev/null || true
chmod 644 "$DATA/ym_app.tar.gz" "$DATA/cacert.pem" "$DATA/config.json" 2>/dev/null || true

say "Распаковка плеера Яндекс Музыки"
if [ -f "$DATA/ym_app.tar.gz" ]; then
    stamp=""
    if [ -f "$DATA/ym_app/.ym_stamp" ] && [ -f "$DATA/ym_app/index.html" ]; then
        stamp=$(cat "$DATA/ym_app/.ym_stamp" | tr -d ' \r\n')
    fi
    if [ "$stamp" != "$YM_TGZ_HASH" ]; then
        rm -rf "$DATA/ym_app.new"
        mkdir -p "$DATA/ym_app.new"
        if ! tar -xzf "$DATA/ym_app.tar.gz" -C "$DATA/ym_app.new" 2>/dev/null; then
            gzip -dc "$DATA/ym_app.tar.gz" | tar -xf - -C "$DATA/ym_app.new"
        fi
        echo "$YM_TGZ_HASH" > "$DATA/ym_app.new/.ym_stamp"
        chmod -R a+rX "$DATA/ym_app.new"
        rm -rf "$DATA/ym_app.prev"
        if [ -d "$DATA/ym_app" ]; then
            mv "$DATA/ym_app" "$DATA/ym_app.prev"
        fi
        if ! mv "$DATA/ym_app.new" "$DATA/ym_app"; then
            if [ -d "$DATA/ym_app.prev" ]; then
                mv "$DATA/ym_app.prev" "$DATA/ym_app"
            fi
            die "не удалось подменить ym_app"
        fi
        rm -rf "$DATA/ym_app.prev"
    fi
fi

say "Начальная конфигурация"
if [ ! -s "$DATA/config.json" ]; then
    cat > "$DATA/config.json" <<'EOF'
{"setupCompleted":false,"audio":{"captureMode":"aaudio","kwsThreads":1},"assistant":{"enabled":true,"mode":"gemini","geminiApiKey":"","geminiModel":"gemini-3.8-live","geminiProxyHost":"smart-auto"}}
EOF
    chmod 644 "$DATA/config.json"
fi

say "Проверка доступности записи в /vendor"
if probe_vendor_rw; then
    VENDOR_RW=1
    say "/vendor поддерживает запись (VENDOR_RW=1)"
else
    VENDOR_RW=0
    say "/vendor read-only / dm-verity (VENDOR_RW=0 — используем /odm и bind-mount)"
fi

say "Аудио: passthrough на усилители SY6045S / ES8156"
cat <<'EOF' > "$DATA/hardvol_passthrough.xml"
<?xml version="1.0" encoding="UTF-8"?>
<!-- OPENSTATION_PASSTHROUGH: OpenStation Max daemon drives SY6045S/TAS5825M/ES8156 curve + trims -->
<hardvol>
</hardvol>
EOF
chmod 644 "$DATA/hardvol_passthrough.xml"

if [ "$VENDOR_RW" = "1" ]; then
    # Правка /vendor — необязательное улучшение звука. Прогон 01:25 умер здесь,
    # на `cp: No such file or directory` под set -e, и установка не дошла даже
    # до перезапуска system_server. Ни одна ошибка ниже не имеет права встать
    # на пути установки: максимум — запись в audio_patch.failed и bind-mount
    # fallback в openstationd.
    vendor_patch_failed=""
    for hv in hardvol_sy.xml hardvol_ti.xml; do
        if [ -f "/vendor/etc/$hv" ] && ! grep -q "OPENSTATION_PASSTHROUGH" "/vendor/etc/$hv" 2>/dev/null; then
            mkdir -p "$DATA/backup"
            if ! grep -q "OPENSTATION_" "/vendor/etc/$hv" 2>/dev/null; then
                if [ ! -f "$DATA/backup/$hv" ] || grep -q "OPENSTATION_" "$DATA/backup/$hv" 2>/dev/null; then
                    cp -f "/vendor/etc/$hv" "$DATA/backup/$hv" || say "[WARN] резервная копия $hv не создана"
                    chmod 644 "$DATA/backup/$hv" 2>/dev/null || true
                fi
            fi
            mount -o rw,remount /vendor 2>/dev/null || mount -o remount,rw /vendor 2>/dev/null || true
            if cp -f "$DATA/hardvol_passthrough.xml" "/vendor/etc/${hv}.tmp"; then
                chown 0:0 "/vendor/etc/${hv}.tmp" 2>/dev/null || true
                chmod 644 "/vendor/etc/${hv}.tmp" 2>/dev/null || true
                if mv -f "/vendor/etc/${hv}.tmp" "/vendor/etc/$hv"; then
                    chcon u:object_r:vendor_configs_file:s0 "/vendor/etc/$hv" 2>/dev/null || true
                    restorecon "/vendor/etc/$hv" 2>/dev/null || true
                    say "Аудио XML обновлён: $hv"
                else
                    audio_rc=$?
                    vendor_patch_failed="${vendor_patch_failed}mv:$hv($audio_rc) "
                    rm -f "/vendor/etc/${hv}.tmp" 2>/dev/null || true
                    say "[WARN] не удалось подменить /vendor/etc/$hv (rc=$audio_rc)"
                fi
            else
                audio_rc=$?
                vendor_patch_failed="${vendor_patch_failed}cp:$hv($audio_rc) "
                say "[WARN] копирование /vendor/etc/$hv не удалось (rc=$audio_rc) — только диагностика"
                for inspect_path in /vendor /vendor/etc "/vendor/etc/$hv" "/vendor/etc/$hv.tmp" "$DATA/hardvol_passthrough.xml"; do
                    ls -ldZ "$inspect_path" 2>&1 || :
                    if [ -L "$inspect_path" ]; then readlink "$inspect_path" || :; fi
                done
                mount | grep vendor || :
            fi
            sync 2>/dev/null || true
            mount -o ro,remount /vendor 2>/dev/null || mount -o remount,ro /vendor 2>/dev/null || true
        fi
    done
    if [ -f "/vendor/etc/device_volume_tables.xml" ] && ! grep -q "OPENSTATION_FLAT_VOLUME_CURVE" "/vendor/etc/device_volume_tables.xml" 2>/dev/null; then
        mkdir -p "$DATA/backup"
        if ! grep -q "OPENSTATION_" "/vendor/etc/device_volume_tables.xml" 2>/dev/null; then
            if [ ! -f "$DATA/backup/device_volume_tables.xml" ] || grep -q "OPENSTATION_" "$DATA/backup/device_volume_tables.xml" 2>/dev/null; then
                cp -f "/vendor/etc/device_volume_tables.xml" "$DATA/backup/device_volume_tables.xml" || say "[WARN] резервная копия device_volume_tables.xml не создана"
                chmod 644 "$DATA/backup/device_volume_tables.xml" 2>/dev/null || true
            fi
        fi
        mount -o rw,remount /vendor 2>/dev/null || mount -o remount,rw /vendor 2>/dev/null || true
        if cat > "/vendor/etc/device_volume_tables.xml.tmp" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!-- OPENSTATION_FLAT_VOLUME_CURVE: prevent Android AudioFlinger double-attenuation on top of hardware amp curve -->
<volumes>
    <reference name="SPEAKER_VOLUME_CURVE_WITH_EQ_HEADROOM">
        <point>1,0</point>
        <point>100,0</point>
    </reference>
    <reference name="SPEAKER_VOLUME_CURVE_DEFAULT">
        <point>1,0</point>
        <point>100,0</point>
    </reference>
    <reference name="HEADSET_VOLUME_CURVE_WITH_EQ_HEADROOM">
        <point>1,0</point>
        <point>100,0</point>
    </reference>
    <reference name="HEADSET_VOLUME_CURVE_DEFAULT">
        <point>1,0</point>
        <point>100,0</point>
    </reference>
</volumes>
EOF
        then
            chown 0:0 "/vendor/etc/device_volume_tables.xml.tmp" 2>/dev/null || true
            chmod 644 "/vendor/etc/device_volume_tables.xml.tmp" 2>/dev/null || true
            if mv -f "/vendor/etc/device_volume_tables.xml.tmp" "/vendor/etc/device_volume_tables.xml"; then
                chcon u:object_r:vendor_configs_file:s0 "/vendor/etc/device_volume_tables.xml" 2>/dev/null || true
                restorecon "/vendor/etc/device_volume_tables.xml" 2>/dev/null || true
                say "Кривые громкости Android: плоские"
            else
                audio_rc=$?
                vendor_patch_failed="${vendor_patch_failed}mv:device_volume_tables($audio_rc) "
                rm -f "/vendor/etc/device_volume_tables.xml.tmp" 2>/dev/null || true
                say "[WARN] не удалось подменить device_volume_tables.xml (rc=$audio_rc)"
            fi
        else
            audio_rc=$?
            vendor_patch_failed="${vendor_patch_failed}write:device_volume_tables($audio_rc) "
            say "[WARN] запись device_volume_tables.xml не удалась (rc=$audio_rc)"
            rm -f "/vendor/etc/device_volume_tables.xml.tmp" 2>/dev/null || true
        fi
        sync 2>/dev/null || true
        mount -o ro,remount /vendor 2>/dev/null || mount -o remount,ro /vendor 2>/dev/null || true
    fi
    if [ -n "$vendor_patch_failed" ]; then
        say "[WARN] правка /vendor неполная ($vendor_patch_failed) — openstationd применит $DATA/hardvol_passthrough.xml через bind-mount"
        printf '%s\n' "$vendor_patch_failed" > "$DATA/audio_patch.failed" 2>/dev/null || true
    else
        rm -f "$DATA/audio_patch.failed" 2>/dev/null || true
        say "Аудио: правки /vendor применены (VENDOR_RW=1)"
    fi
else
    say "/vendor read-only: openstationd применит $DATA/hardvol_passthrough.xml через bind-mount при запуске"
fi

[ -s "$TMP/os_rc_block.sh" ] || die "отсутствует $TMP/os_rc_block.sh"
tr -d '\r' < "$TMP/os_rc_block.sh" > "$DATA/rc_block.sh"
[ -s "$DATA/rc_block.sh" ] || die "пустой $DATA/rc_block.sh"
sh -n "$DATA/rc_block.sh" || die "синтаксис rc_block.sh не прошёл проверку"
chmod 644 "$DATA/rc_block.sh"

cat <<'BOOTSH' > "$DATA/os_boot.sh"
#!/system/bin/sh
# OpenStation cold-boot entrypoint (invoked by /odm/bin/os-boot after Permissive)
[ -e /sys/bus/platform/drivers/jtag/jtag ] && printf jtag > /sys/bus/platform/drivers/jtag/unbind 2>/dev/null || true
if [ -r /data/local/openstation/rc_block.sh ]; then
    . /data/local/openstation/rc_block.sh
    wait
fi
BOOTSH
chmod 755 "$DATA/os_boot.sh"
chown 0:0 "$DATA/os_boot.sh" 2>/dev/null || true
sh -n "$DATA/os_boot.sh" || die "синтаксис os_boot.sh не прошёл проверку"

# Персистентность — всегда /odm, а не /vendor. На 0921 /vendor защищён
# dm-verity: правка rc_local.sh «не работает на 0921 — read-only + dm-verity»
# (work/recon/from_flasher/README.md:152, НОВЫЕ-МЕТОДЫ.md:387), а проба записи
# выше может «успевать» из page cache — прогон 05:38 именно так выбрал /vendor,
# хотя рядом записи в /vendor уже падали. Схема холодного автозапуска взята из
# кита (rootd.rc -> /odm/bin/rootd в adbd-домене; permissive он запускает через
# /system/bin/sh, чтобы попасть в shell-домен, где эксплойт проверен). Наш
# os-boot с gate 46 делает то же самое: открывает ранний лог
# /data/local/tmp/os-boot.log (shell_data_file доступен adbd и при Enforcing)
# и запускает permissive через /system/bin/sh; VENDOR_RW остаётся только для
# best-effort правки аудио выше.
say "Персистентность: /odm (rc_local на 0921 не сохраняется)"
VENDOR_RC_PERSIST=0
if [ "$VENDOR_RC_PERSIST" = "1" ] && [ "$VENDOR_RW" = "1" ]; then
    say "Внедрение автозапуска openstationd в /vendor/bin/rc_local.sh"
    if ! (mount -o rw,remount /vendor 2>/dev/null || mount -o remount,rw /vendor 2>/dev/null); then
        die "не удалось перемонтировать /vendor в rw"
    fi
    TARGET=/vendor/bin/rc_local.sh
    if [ ! -f "$TARGET" ]; then
        say "ВНИМАНИЕ: $TARGET отсутствует, создаю новый файл (автозапуск может не сработать)"
        printf '#!/system/bin/sh\n' > "$TARGET"
    fi
    ORIG="$DATA/backup/rc_local.sh"
    if [ -f "$ORIG" ] && ! grep -q "OPENSTATION DAEMON START" "$ORIG" 2>/dev/null; then
        tr -d '\r' < "$ORIG" > "$DATA/rc_local_new.sh"
    else
        tr -d '\r' < "$TARGET" > "$DATA/rc_local_new.sh"
    fi

    skip=0
    inserted=0
    : > "$DATA/rc_local_out.sh"
    while IFS= read -r line || [ -n "$line" ]; do
        line_clean=$(printf '%s' "$line" | tr -d '\r')
        case "$line_clean" in
            *"# --- OPENSTATION DAEMON START ---"*)
                skip=1
                continue
                ;;
            *"# --- OPENSTATION DAEMON END ---"*)
                skip=0
                continue
                ;;
        esac
        [ "$skip" -eq 1 ] && continue
        case "$line_clean" in
            *"setprop vendor.load_i2c_modules"*)
                printf '[ -e /sys/bus/platform/drivers/jtag/jtag ] && printf jtag > /sys/bus/platform/drivers/jtag/unbind 2>/dev/null || true # --- OPENSTATION JTAG FIX ---\n' >> "$DATA/rc_local_out.sh"
                ;;
        esac
        if [ "$inserted" -eq 0 ]; then
            case "$line_clean" in
                *"while true; do sleep"*|"exit 0"*)
                    cat "$DATA/rc_block.sh" >> "$DATA/rc_local_out.sh"
                    inserted=1
                    ;;
            esac
        fi
        printf '%s\n' "$line_clean" >> "$DATA/rc_local_out.sh"
    done < "$DATA/rc_local_new.sh"

    if [ "$inserted" -eq 0 ]; then
        cat "$DATA/rc_block.sh" >> "$DATA/rc_local_out.sh"
    fi

    [ -s "$DATA/rc_local_out.sh" ] || die "сгенерирован пустой rc_local.sh"
    sh -n "$DATA/rc_local_out.sh" || die "синтаксис rc_local.sh не прошёл проверку"
    cp "$DATA/rc_local_out.sh" "$TARGET"
    chown root:shell "$TARGET" 2>/dev/null || true
    chmod 755 "$TARGET"
    restorecon "$TARGET" 2>/dev/null || true
    rm -f "$DATA/rc_local_new.sh" "$DATA/rc_local_clean.sh" "$DATA/rc_local_out.sh"
    sync
    mount -o ro,remount /vendor 2>/dev/null || mount -o remount,ro /vendor || true
else
    say "Установка автозапуска холодной загрузки в /odm (openstation.rc + os-boot + permissive)"
    [ -f "$TMP/os_boot" ] || die "отсутствует $TMP/os_boot"
    _got_boot_sha=$(sha256sum "$TMP/os_boot" 2>/dev/null | cut -d' ' -f1)
    [ "$_got_boot_sha" = "$OS_BOOT_SHA" ] || die "SHA-256 os_boot не совпал ($_got_boot_sha != $OS_BOOT_SHA)"
    PERM_SRC=$(find_permissive_src) || die "не найден permissive с ожидаемым SHA-256 ($PERM_SHA)"

    _odm_df=$(df -k /odm 2>/dev/null | tail -n 1)
    set -- $_odm_df
    _avail_odm="${4:-0}"
    case "$_avail_odm" in
        ''|*[!0-9]*) die "df -k /odm не вернул свободное место: $_odm_df" ;;
    esac
    [ "$_avail_odm" -ge 4096 ] || die "недостаточно места на /odm (${_avail_odm} КБ < 4096 КБ)"

    # Mirror the kit's hardware-proven layout exactly: rootd.rc has only the
    # service plus `start rootd`; ADB belongs to a separate rc file (adbd_tcp.rc).
    # Gate 46 put restart adbd before start os-boot in one action and used a
    # hyphenated service name; run 10:23 showed neither a running service nor an
    # early log, so split the triggers and use a plain service name.
    cat <<'OSRC' > "$DATA/openstation.rc.new"
service openstation_boot /odm/bin/os-boot
    class main
    user root
    group root shell
    oneshot
    disabled

on property:sys.boot_completed=1
    start openstation_boot
OSRC
    RC_SHA=$(sha256sum "$DATA/openstation.rc.new" 2>/dev/null | cut -d' ' -f1)
    [ -n "$RC_SHA" ] || die "не удалось вычислить SHA-256 openstation.rc"
    cat <<'ADBRC' > "$DATA/openstation_adb.rc.new"
on property:sys.boot_completed=1
    setprop service.adb.tcp.port 5555
    restart adbd
ADBRC
    RC_ADB_SHA=$(sha256sum "$DATA/openstation_adb.rc.new" 2>/dev/null | cut -d' ' -f1)
    [ -n "$RC_ADB_SHA" ] || die "не удалось вычислить SHA-256 openstation_adb.rc"

    # Independent init probe: run /system/bin/sh with the kit's codex_max.rc
    # seclabel pattern and leave a marker. If os-boot never logs, this marker
    # distinguishes an init-parse/trigger failure from an os-boot exec failure.
    # The script lives in root-owned $DATA, not in shell-writable /data/local/tmp.
    cat <<'PROBE' > "$DATA/os_probe.sh"
#!/system/bin/sh
{
    echo "probe pid=$$ uid=$(id -u 2>/dev/null) ctx=$(cat /proc/self/attr/current 2>/dev/null) enforce=$(getenforce 2>/dev/null)"
    date 2>/dev/null
} > /data/local/tmp/os_probe.log 2>&1
chmod 644 /data/local/tmp/os_probe.log 2>/dev/null || true
PROBE
    chmod 755 "$DATA/os_probe.sh"
    chown 0:0 "$DATA/os_probe.sh" 2>/dev/null || true
    chcon u:object_r:shell_data_file:s0 "$DATA/os_probe.sh" || die "chcon os_probe.sh не выполнен"
    cat <<'PRBRC' > "$DATA/openstation_probe.rc.new"
service openstation_probe /system/bin/sh /data/local/openstation/os_probe.sh
    class late_start
    user root
    group root shell
    seclabel u:r:shell:s0
    oneshot
    disabled

on property:sys.boot_completed=1
    start openstation_probe
PRBRC
    RC_PROBE_SHA=$(sha256sum "$DATA/openstation_probe.rc.new" 2>/dev/null | cut -d' ' -f1)
    [ -n "$RC_PROBE_SHA" ] || die "не удалось вычислить SHA-256 openstation_probe.rc"

    _need_stop_osboot=0
    if [ -f /odm/bin/os-boot ]; then
        _cur_boot_sha=$(sha256sum /odm/bin/os-boot 2>/dev/null | cut -d' ' -f1)
        [ "$_cur_boot_sha" = "$OS_BOOT_SHA" ] || _need_stop_osboot=1
    fi
    if [ "$_need_stop_osboot" = "1" ] && [ -n "$(pidof os-boot 2>/dev/null)" ]; then
        stop openstation_boot 2>/dev/null || true
        sleep 1
        killall -9 os-boot 2>/dev/null || true
    fi

    odm_remount_rw
    for _dir in /odm/bin /odm/etc /odm/etc/init; do
        [ ! -L "$_dir" ] || die "refusing symlink: $_dir"
        if [ ! -d "$_dir" ]; then
            mkdir -p "$_dir" || die "не удалось создать $_dir"
        fi
    done
    chmod 755 /odm/bin /odm/etc /odm/etc/init 2>/dev/null || true
    install_odm_file "$TMP/os_boot" /odm/bin/os-boot 0755 u:object_r:adbd_exec:s0 "$OS_BOOT_SHA"
    install_odm_file "$PERM_SRC" /odm/bin/permissive 0755 u:object_r:system_file:s0 "$PERM_SHA"
    install_odm_file "$DATA/openstation.rc.new" /odm/etc/init/openstation.rc 0644 u:object_r:vendor_configs_file:s0 "$RC_SHA"
    install_odm_file "$DATA/openstation_adb.rc.new" /odm/etc/init/openstation_adb.rc 0644 u:object_r:vendor_configs_file:s0 "$RC_ADB_SHA"
    install_odm_file "$DATA/openstation_probe.rc.new" /odm/etc/init/openstation_probe.rc 0644 u:object_r:vendor_configs_file:s0 "$RC_PROBE_SHA"
    rm -f "$DATA/openstation.rc.new" "$DATA/openstation_adb.rc.new" "$DATA/openstation_probe.rc.new"
    # Prove the freshly installed binary execs on this kernel before reboot; if
    # it cannot, phase 1 fails loud instead of leaving a silent dead boot hook.
    _boot_check=$(/odm/bin/os-boot --check 2>&1) || die "os-boot --check не выполнился: $_boot_check"
    case "$_boot_check" in
        *"os-boot-check ok"*) ;;
        *) die "os-boot --check вернул неожиданный ответ: $_boot_check" ;;
    esac
    say "os-boot --check: бинарник запускается"
    odm_remount_ro
    say "Автозапуск установлен в /odm (ro подтверждён)"
fi

say "Подготовка persistent adb, hosts и system-media"
# Legacy per-name файл: на Android 9 init читает его только при сбое загрузки
# /data/property/persistent_properties. Штатный путь — setprop в openstation.rc.
mkdir -p /data/property
printf '5555' > /data/property/persist.adb.tcp.port 2>/dev/null || true
chmod 0600 /data/property/persist.adb.tcp.port 2>/dev/null || true
chown 0:0 /data/property/persist.adb.tcp.port 2>/dev/null || true

settings put global ota_disable_automatic_update 1 2>/dev/null || true
rm -rf /data/ota_package 2>/dev/null || true

mkdir -p "$DATA/etc"
if [ ! -s "$DATA/etc/hosts" ]; then
    if [ -f /system/etc/hosts ]; then
        tr -d '\r' < /system/etc/hosts > "$DATA/etc/hosts" 2>/dev/null || printf '127.0.0.1 localhost\n::1 ip6-localhost\n' > "$DATA/etc/hosts"
    else
        printf '127.0.0.1 localhost\n::1 ip6-localhost\n' > "$DATA/etc/hosts"
    fi
fi
for _h in updater.mobile.yandex.net quasar.s3.yandex.net cdnragrcyui4owdlxwfs.svc.cdn.yandex.net; do
    if ! grep -F -q "$_h" "$DATA/etc/hosts" 2>/dev/null; then
        printf '127.0.0.1 %s\n' "$_h" >> "$DATA/etc/hosts"
    fi
done
chmod 644 "$DATA/etc/hosts" 2>/dev/null || true
chcon u:object_r:system_file:s0 "$DATA/etc/hosts" 2>/dev/null || true
if [ -f /system/etc/hosts ] && ! grep -q " /system/etc/hosts " /proc/mounts 2>/dev/null; then
    mount -o bind "$DATA/etc/hosts" /system/etc/hosts 2>/dev/null || true
fi

if [ -d /system/media ]; then
    mkdir -p "$DATA/system-media"
    if [ ! -f "$DATA/system-media/.seeded" ]; then
        if cp -a /system/media/. "$DATA/system-media/" 2>/dev/null || cp -rf /system/media/. "$DATA/system-media/" 2>/dev/null; then
            touch "$DATA/system-media/.seeded"
        else
            say "[WARN] не удалось скопировать /system/media — bind не выполняю"
        fi
    fi
    chmod 755 "$DATA/system-media" 2>/dev/null || true
    chcon -R u:object_r:system_file:s0 "$DATA/system-media" 2>/dev/null || true
    if [ -f "$DATA/system-media/.seeded" ] && ! grep -q " /system/media " /proc/mounts 2>/dev/null; then
        mount -o bind "$DATA/system-media" /system/media 2>/dev/null || true
    fi
fi

say "Отключение сервисов Яндекса"
# The app's adbd guard stays alive through pass 1; it is stopped right before
# `stop` below, when phase 1's own short tmp_guard takes over.
rm -f "$DATA/pause_usb_guard"
touch "$DATA/pause_usb_guard"

if [ "$(getprop persist.adb.tcp.port | tr -d '\r\n')" != "5555" ]; then
    set_prop_soft persist.adb.tcp.port 5555
fi
if [ "$(getprop service.adb.tcp.port | tr -d '\r\n')" != "5555" ]; then
    set_prop_soft service.adb.tcp.port 5555
fi
if [ "$(getprop persist.sys.usb.config | tr -d '\r\n')" != "adb" ]; then
    set_prop_soft persist.sys.usb.config adb
fi

# com.yandex.tv.services.platform намеренно оставляем включённым: на прошивке 0921 его отключение ломает ADB/приводит к бутлупу
PKGS_DISABLE="
com.yandex.tv.remotechecker
com.yandex.tv.setupwizard
com.yandex.tv.home
com.yandex.tv.alice
com.yandex.launcher.updaterapp
com.yandex.tv.services
com.yandex.tv.bugreportsender
com.yandex.android.advid
com.yandex.io.sdk
ru.yandex.androidkeyboard.tv
com.yandex.tv.daydream
com.yandex.tv.live
com.yandex.tv.music
com.yandex.tv.videoplayer
com.yandex.tv.webplayer
com.yandex.tv.ytplayer
com.yandex.tv.input.efir
com.yandex.prebuiltstub
ru.kinopoisk.yandex.tv
"

say "Отключение сервисов Яндекса (проход 1 — до снятия Device Owner)"
for p in $PKGS_DISABLE; do
    apk_path=$(pm path "$p" 2>/dev/null | head -n 1 | sed 's/^package://;s/\r//g')
    [ -z "$apk_path" ] && continue

    disable_pkg_user0 "$p"
    if pkg_is_inactive "$p"; then
        echo "[phase1] disabled pass1: $p"
    else
        echo "[phase1] deferred (protected до перезапуска without device_owner): $p"
    fi
done

say "Снятие Device Owner / ограничений"
am task lock stop 2>/dev/null || true
dpm remove-active-admin com.yandex.tv.services.platform/.brick.BrickDeviceAdminReceiver 2>/dev/null || true
rm -f "$DATA/pause_usb_guard" "$DATA/tmp_guard.pid"
reassert_adb_key
setprop ctl.stop zygote 2>/dev/null || true
stop || true
i=0
while [ $i -lt 20 ]; do
    [ -z "$(pidof system_server 2>/dev/null)" ] && break
    i=$((i+1))
    sleep 1
done
SS_FALLBACK=0
OLD_SS_PID=$(pidof system_server 2>/dev/null || true)
OLD_SS_PID=${OLD_SS_PID%% *}
if [ -n "$OLD_SS_PID" ]; then
    say "[WARN] stop не остановил system_server (pid=$OLD_SS_PID) за 20 с — применяю SIGSTOP/SIGKILL для перезапуска без device_owner"
    SS_FALLBACK=1
    kill -STOP "$OLD_SS_PID" 2>/dev/null || true
fi

rm -f /data/system/device_owner_2.xml /data/system/device_owner.xml /data/system/device_policies.xml

if [ -f /data/system/users/0.xml ]; then
    in_dpr=0
    : > /data/system/users/0.xml.openstation_tmp
    while IFS= read -r line || [ -n "$line" ]; do
        if [ "$in_dpr" -eq 1 ]; then
            case "$line" in
                *"</device_policy_restrictions>"*)
                    in_dpr=0
                    ;;
            esac
            continue
        fi
        case "$line" in
            *"<device_policy_restrictions "*|*"<device_policy_restrictions>"*|*"<device_policy_restrictions/>"*|*"<device_policy_restrictions")
                case "$line" in
                    *"/>"*|*"</device_policy_restrictions>"*) ;;
                    *) in_dpr=1 ;;
                esac
                continue
                ;;
        esac
        printf '%s\n' "$line" >> /data/system/users/0.xml.openstation_tmp
    done < /data/system/users/0.xml
    if [ "$in_dpr" -eq 1 ]; then
        rm -f /data/system/users/0.xml.openstation_tmp 2>/dev/null || true
        die "users/0.xml: блок device_policy_restrictions не закрыт — файл не изменён"
    fi
    [ -s /data/system/users/0.xml.openstation_tmp ] || die "отфильтрованный users/0.xml пуст"
    mv /data/system/users/0.xml.openstation_tmp /data/system/users/0.xml
    chmod 600 /data/system/users/0.xml 2>/dev/null || true
    chown system:system /data/system/users/0.xml 2>/dev/null || true
    restorecon /data/system/users/0.xml 2>/dev/null || true
fi

if [ -f /data/system/users/0/settings_global.xml ]; then
    dev_written=0
    max_id=0
    : > /data/system/users/0/settings_global.xml.openstation_tmp
    while IFS= read -r line || [ -n "$line" ]; do
        line_clean=$(printf '%s' "$line" | tr -d '\r')
        cur_id=""
        case "$line_clean" in
            *'<setting '*)
                cur_id=$(printf '%s' "$line_clean" | sed -n 's/^[[:space:]]*<setting id="\([0-9][0-9]*\)".*/\1/p')
                if [ -n "$cur_id" ] && [ "$cur_id" -gt "$max_id" ] 2>/dev/null; then
                    max_id="$cur_id"
                fi
                ;;
        esac
        case "$line_clean" in
            *'name="development_settings_enabled"'*)
                if [ -n "$cur_id" ]; then
                    dev_id="$cur_id"
                else
                    max_id=$((max_id + 1))
                    dev_id="$max_id"
                fi
                printf '  <setting id="%s" name="development_settings_enabled" value="1" package="android" defaultValue="1" defaultSysSet="true" />\n' "$dev_id" >> /data/system/users/0/settings_global.xml.openstation_tmp
                dev_written=1
                continue
                ;;
            *'</settings>'*)
                if [ "$dev_written" -eq 0 ]; then
                    dev_id=$((max_id + 1))
                    printf '  <setting id="%s" name="development_settings_enabled" value="1" package="android" defaultValue="1" defaultSysSet="true" />\n' "$dev_id" >> /data/system/users/0/settings_global.xml.openstation_tmp
                    dev_written=1
                fi
                ;;
        esac
        printf '%s\n' "$line_clean" >> /data/system/users/0/settings_global.xml.openstation_tmp
    done < /data/system/users/0/settings_global.xml
    [ ! -s /data/system/users/0/settings_global.xml ] || [ -s /data/system/users/0/settings_global.xml.openstation_tmp ] || die "отфильтрованный settings_global.xml пуст"
    mv /data/system/users/0/settings_global.xml.openstation_tmp /data/system/users/0/settings_global.xml
    chmod 600 /data/system/users/0/settings_global.xml 2>/dev/null || true
    chown system:system /data/system/users/0/settings_global.xml 2>/dev/null || true
    restorecon /data/system/users/0/settings_global.xml 2>/dev/null || true
fi

set_prop_soft persist.adb.tcp.port 5555
set_prop_soft service.adb.tcp.port 5555
set_prop_soft persist.sys.usb.config adb
sync

say "Короткий сторож USB на время перезапуска system_server"
touch "$DATA/tmp_guard.pid"
cat <<'GUARD' > "$DATA/tmp_guard.sh"
echo $$ > /acct/uid_0/cgroup.procs 2>/dev/null || echo $$ > /acct/cgroup.procs 2>/dev/null || true
tmp_usb_ok() {
    [ "$(getprop persist.sys.usb.config | tr -d '\r\n')" = "adb" ] || return 1
    [ "$(getprop sys.usb.config | tr -d '\r\n')" = "adb" ] || return 1
    [ "$(getprop sys.usb.state | tr -d '\r\n')" = "adb" ] || return 1
    [ "$(getprop init.svc.adbd | tr -d '\r\n')" = "running" ] || return 1
    [ "$(cat /config/usb_gadget/g1/idProduct 2>/dev/null | tr -d '\r\n ')" = "0x4e40" ] || return 1
    f1=$(readlink /config/usb_gadget/g1/configs/b.1/f1 2>/dev/null | tr -d '\r\n')
    case "$f1" in
        *ffs.adb) ;;
        *) return 1 ;;
    esac
    f2=$(readlink /config/usb_gadget/g1/configs/b.1/f2 2>/dev/null | tr -d '\r\n')
    [ -z "$f2" ] || return 1
    return 0
}
j=0
while [ $j -lt 90 ] && [ -f /data/local/openstation/tmp_guard.pid ]; do
    [ "$(getprop persist.sys.usb.config | tr -d '\r\n')" = "adb" ] || setprop service.adb.tcp.port 5555 2>/dev/null || true
    [ "$(getprop persist.sys.usb.config | tr -d '\r\n')" = "adb" ] || setprop persist.sys.usb.config adb 2>/dev/null || true
    if ! tmp_usb_ok; then
        sleep 2
        [ -f /data/local/openstation/tmp_guard.pid ] || break
        if ! tmp_usb_ok; then
            setprop sys.usb.config none 2>/dev/null || true
            w=0
            while [ $w -lt 5 ]; do
                [ "$(getprop init.svc.adbd | tr -d '\r\n')" = "stopped" ] && [ "$(getprop sys.usb.state | tr -d '\r\n')" = "none" ] && break
                w=$((w+1))
                sleep 1
            done
            setprop persist.adb.tcp.port 5555 2>/dev/null || true
            setprop service.adb.tcp.port 5555 2>/dev/null || true
            setprop persist.sys.usb.config adb 2>/dev/null || true
            setprop sys.usb.config adb 2>/dev/null || true
            start adbd 2>/dev/null || true
        fi
    fi
    j=$((j+1))
    sleep 1
done
rm -f /data/local/openstation/tmp_guard.sh
GUARD
sh "$DATA/tmp_guard.sh" </dev/null >/dev/null 2>&1 &

if [ "${SS_FALLBACK:-0}" = "1" ] && [ -n "${OLD_SS_PID:-}" ]; then
    say "Принудительный перезапуск system_server (SIGKILL pid=$OLD_SS_PID)"
    kill -9 "$OLD_SS_PID" 2>/dev/null || true
    i=0
    while [ $i -lt 15 ]; do
        cur_ss=$(pidof system_server 2>/dev/null || true)
        [ -z "$cur_ss" ] || [ "${cur_ss%% *}" != "$OLD_SS_PID" ] && break
        i=$((i+1))
        sleep 1
    done
fi
start || true

say "Ожидание загрузки Android"
booted=0
i=0
while [ $i -lt 90 ]; do
    if [ "$(getprop sys.boot_completed | tr -d '\r\n')" = "1" ]; then
        booted=1
        break
    fi
    i=$((i+1))
    sleep 2
done
[ "$booted" -eq 1 ] || die "Android не загрузился за 180 с (sys.boot_completed != 1)"
rm -f "$DATA/tmp_guard.pid"
reassert_adb_key

say "Ожидание готовности system_server и package manager"
ready=0
i=0
while [ $i -lt 60 ]; do
    cur_ss=$(pidof system_server 2>/dev/null || true)
    if [ -n "$cur_ss" ] && { [ "${SS_FALLBACK:-0}" != "1" ] || [ "${cur_ss%% *}" != "${OLD_SS_PID:-}" ]; }; then
        sc=$(service check settings 2>/dev/null | tr -d '\r\n')
        pc=$(service check package 2>/dev/null | tr -d '\r\n')
        case "$sc:$pc" in
            *": found"*:*": found"*)
                if pm path android >/dev/null 2>&1; then
                    ready=1
                    break
                fi
                ;;
        esac
    fi
    i=$((i+1))
    sleep 2
done
[ "$ready" -eq 1 ] || die "system_server/PackageManager не готовы за 120 с"

all_u=$(pm list packages -u 2>/dev/null) || true
if ! printf '%s\n' "$all_u" | grep -q '^package:android$'; then
    die "PackageManager не вернул список пакетов"
fi

if [ -f /data/system/device_owner_2.xml ] || [ -f /data/system/device_owner.xml ]; then
    die "device_owner появился повторно после перезапуска system_server!"
fi

say "Отключение сервисов Яндекса (проход 2 — после снятия Device Owner)"
am task lock stop 2>/dev/null || true
dpm remove-active-admin com.yandex.tv.services.platform/.brick.BrickDeviceAdminReceiver 2>/dev/null || true
for p in $PKGS_DISABLE; do
    printf '%s\n' "$all_u" | grep -qx "package:$p" || continue
    if pkg_is_inactive "$p"; then
        continue
    fi
    disable_pkg_user0 "$p"
    if pkg_is_inactive "$p"; then
        echo "[phase1] disabled pass2: $p"
    elif [ "$VENDOR_RW" = "1" ]; then
        apk_path=$(pm path "$p" 2>/dev/null | head -n 1 | sed 's/^package://;s/\r//g')
        if [ -n "$apk_path" ] && [ -f "$apk_path" ]; then
            echo "[phase1] fallback rename APK: $apk_path -> ${apk_path}.yandex_disabled"
            touch "$DATA/backup/disabled_apks.list"
            mount -o rw,remount / 2>/dev/null || mount -o remount,rw / || true
            mount -o rw,remount /vendor 2>/dev/null || mount -o remount,rw /vendor || true
            if ! grep -qx "$apk_path" "$DATA/backup/disabled_apks.list"; then
                printf '%s\n' "$apk_path" >> "$DATA/backup/disabled_apks.list"
            fi
            sync
            mv "$apk_path" "${apk_path}.yandex_disabled" || true
            sync
            mount -o ro,remount /vendor 2>/dev/null || mount -o remount,ro /vendor || true
            mount -o ro,remount / 2>/dev/null || mount -o remount,ro / || true
        fi
    else
        echo "[phase1] WARN: не удалось отключить $p (pm list: still active)"
    fi
done

for crit in com.yandex.tv.services com.yandex.tv.setupwizard com.yandex.tv.home com.yandex.launcher.updaterapp com.yandex.io.sdk; do
    if printf '%s\n' "$all_u" | grep -qx "package:$crit"; then
        if ! pkg_is_inactive "$crit"; then
            crit_apk=$(pm path "$crit" 2>/dev/null | head -n 1 | sed 's/^package://;s/\r//g')
            if [ -z "$crit_apk" ] || [ -f "$crit_apk" ]; then
                die "критический пакет $crit всё ещё включён (${crit_apk:-no_apk_path})"
            fi
        fi
    fi
done

put_if_diff() {
    ns="$1"
    key="$2"
    want="$3"
    cur=$(settings get "$ns" "$key" 2>/dev/null | tr -d '\r\n')
    if [ "$cur" != "$want" ]; then
        settings put "$ns" "$key" "$want" 2>/dev/null || true
    fi
}

dev_cur=$(settings get global development_settings_enabled 2>/dev/null | tr -d '\r\n')
if [ "$dev_cur" != "1" ]; then
    say "ВНИМАНИЕ: development_settings_enabled=$dev_cur (ожидалось 1)"
fi
put_if_diff global adb_enabled 1
put_if_diff global device_provisioned 1
put_if_diff secure user_setup_complete 1
put_if_diff secure install_non_market_apps 1
put_if_diff global install_non_market_apps 1
put_if_diff global stay_on_while_plugged_in 7
put_if_diff global wifi_sleep_policy 2
put_if_diff global hdmi_control_enabled 1

say "Private DNS dns.comss.one"
settings put global private_dns_mode hostname 2>/dev/null || true
settings put global private_dns_specifier dns.comss.one 2>/dev/null || true

set_prop_soft persist.adb.tcp.port 5555
set_prop_soft service.adb.tcp.port 5555
set_prop_soft persist.sys.usb.config adb
rm -f "$DATA/pause_usb_guard" "$DATA/tmp_guard.pid"
reassert_adb_key

if [ -f "$TMP/firmware_manifest.json" ]; then
    cp -f "$TMP/firmware_manifest.json" "$DATA/firmware_manifest.json" 2>/dev/null || true
    chmod 644 "$DATA/firmware_manifest.json" 2>/dev/null || true
fi

chown -R 0:0 "$DATA" 2>/dev/null || true
chmod -R go-w "$DATA" 2>/dev/null || true
chmod 755 "$DATA" 2>/dev/null || true
chmod 644 "$DATA/install-phase1.log" 2>/dev/null || true
# Drop boot-chain logs from the previous boot so gate-46 diagnostics can never
# mistake a stale os-boot.log for output of the boot that phase 2 is checking.
rm -f /data/local/tmp/os-boot.log /data/local/tmp/os_probe.log "$DATA/os-boot.log" "$DATA/boot.log" 2>/dev/null || true
# Durable success marker: the wrapper's exit file is written just before reboot;
# on run 05:40 it vanished during the reboot while phase 1 had already succeeded.
printf 'PHASE1_DONE=1\n' > "$DATA/phase1.state" 2>/dev/null || true
chmod 644 "$DATA/phase1.state" 2>/dev/null || true
sync
say "PHASE1_DONE"
