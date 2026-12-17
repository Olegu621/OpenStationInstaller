#!/system/bin/sh
# Phase 2 owns the two APKs, not the USB or ADB configuration.
TMP=/data/local/tmp

say() { printf '[phase2] %s\n' "$*"; }
fail() { printf '[phase2][ERROR] %s\n' "$*" >&2; exit 1; }

# Retry observations only, never installation or a change to the user's defaults.
wait_for() {
    tries=$1
    interval=$2
    shift 2
    until "$@"; do
        tries=$((tries-1))
        [ "$tries" -gt 0 ] || return 1
        sleep "$interval"
    done
    return 0
}

package_path() {
    paths=$(pm path --user "$active_user" "$1" 2>/dev/null) || return 1
    # A split APK has one additional line per split, after the base APK.
    base=$(printf '%s\n' "$paths" | head -n 1)
    case "$base" in
        package:/?*.apk) printf '%s\n' "$base" ;;
        *) return 1 ;;
    esac
}

android_ready() {
    active_user=$(am get-current-user 2>/dev/null) || return 1
    case "$active_user" in ''|*[!0-9]*) return 1 ;; esac
    package_path android >/dev/null
}

same_user() {
    user_now=$(am get-current-user) && [ "$user_now" = "$active_user" ] ||
        fail "Не удалось подтвердить текущий профиль Android. Настройка остановлена."
}

install_apk_safe() {
    apk=$1
    pkg=$2
    rc=0
    out=$(pm install --user "$active_user" -r -g "$apk" 2>&1) || rc=$?
    printf '%s\n' "$out"
    case "$out" in
        *INSTALL_FAILED_UPDATE_INCOMPATIBLE*|*INCONSISTENT_CERTIFICATES*)
            fail "Подпись $pkg отличается. Установленный пакет и его данные сохранены." ;;
        *INSTALL_FAILED_VERSION_DOWNGRADE*)
            fail "На станции уже есть более новая версия $pkg. Откат не выполнялся." ;;
        *'Failure ['*|*INSTALL_FAILED_*) fail "Ошибка установки $pkg (pm: $rc)" ;;
    esac
    if [ "$rc" -ne 0 ] || [ "$(printf '%s\n' "$out" | tail -n 1)" != Success ]; then
        fail "Установка $pkg не подтверждена (pm: $rc)"
    fi
    wait_for 5 1 package_path "$pkg" >/dev/null || fail "После установки не найден пакет $pkg"
}

for apk in "$TMP/OpenStationIME.apk" "$TMP/OpenStationLauncher.apk"; do
    [ -f "$apk" ] && [ -r "$apk" ] && [ -s "$apk" ] || fail "Нет читаемого непустого APK: $apk"
done
say "Ожидание готовности Android"
wait_for 60 2 android_ready || fail "Android не готов: не получены профиль пользователя и путь системного пакета"

say "Установка OpenStationIME"
install_apk_safe "$TMP/OpenStationIME.apk" com.openstation.ime
say "Установка OpenStationLauncher"
install_apk_safe "$TMP/OpenStationLauncher.apk" com.openstation.launcher
rm -f "$TMP/OpenStationIME.apk" "$TMP/OpenStationLauncher.apk" || say "[WARN] Временные APK не удалены"

say "Разрешения лаунчера"
for perm in \
    android.permission.RECORD_AUDIO \
    android.permission.ACCESS_FINE_LOCATION \
    android.permission.ACCESS_COARSE_LOCATION \
    android.permission.READ_EXTERNAL_STORAGE \
    android.permission.WRITE_EXTERNAL_STORAGE
do
    pm grant --user "$active_user" com.openstation.launcher "$perm" 2>/dev/null ||
        say "[WARN] Не удалось выдать разрешение $perm"
done
for op in RECORD_AUDIO SYSTEM_ALERT_WINDOW REQUEST_INSTALL_PACKAGES READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE; do
    appops set --user "$active_user" com.openstation.launcher "$op" allow 2>/dev/null ||
        say "[WARN] Не удалось выставить appop $op"
done
say "Клавиатура и лаунчер по умолчанию"
keyboard=com.openstation.ime/.OpenStationImeService
keyboard_full=com.openstation.ime/com.openstation.ime.OpenStationImeService
launcher=com.openstation.launcher/.MainActivity
launcher_full=com.openstation.launcher/com.openstation.launcher.MainActivity

# A service error can arrive on stdout with exit code 0. Only a valid read
# can justify changing a setting. Android prints one flattened component per line.
component_id() {
    case "$1" in
        *[[:space:]]*|*/*/*) return 1 ;;
        ?*/?*) return 0 ;;
        *) return 1 ;;
    esac
}
read_keyboards() {
    methods=$(ime list "$@" -s) || return 1
    listed_id=
    [ -n "$methods" ] || return 0
    while IFS= read -r id; do
        component_id "$id" || return 1
        case "$id" in "$keyboard"|"$keyboard_full") listed_id=$id ;; esac
    done <<EOF
$methods
EOF
    return 0
}
keyboard_listed() { read_keyboards "$@" && [ -n "$listed_id" ]; }
read_ime() {
    current_ime=$(settings --user "$active_user" get secure default_input_method) || return 1
    [ "$current_ime" = null ] || component_id "$current_ime"
}
keyboard_selected() {
    [ "$current_ime" = "$keyboard" ] || [ "$current_ime" = "$keyboard_full" ]
}
read_home() {
    current_home=$(cmd package resolve-activity --components --user "$active_user" \
        -a android.intent.action.MAIN -c android.intent.category.HOME) || return 1
    [ "$current_home" = 'No activity found' ] || component_id "$current_home"
}
home_selected() {
    [ "$current_home" = "$launcher" ] || [ "$current_home" = "$launcher_full" ]
}
verify_ime() { read_ime && keyboard_selected; }
verify_home() { read_home && home_selected; }

# -a includes disabled keyboards. Keep the actual ID reported by the framework.
wait_for 10 1 keyboard_listed -a || fail "Android не зарегистрировал клавиатуру OpenStation"
keyboard_id=$listed_id
wait_for 3 1 read_keyboards || fail "Не удалось прочитать список включённых клавиатур"
wait_for 3 1 read_ime || fail "Не удалось прочитать выбранную клавиатуру"
wait_for 3 1 read_home || fail "Не удалось определить домашний экран"
same_user
settings --user "$active_user" put secure show_ime_with_hard_keyboard 1 || say "[WARN] Не удалось включить показ экранной клавиатуры"
if [ -z "$listed_id" ]; then
    ime enable "$keyboard_id" || fail "Не удалось включить клавиатуру OpenStation"
    wait_for 5 1 keyboard_listed || fail "OpenStation отсутствует в списке включённых клавиатур"
    wait_for 3 1 read_ime || fail "Не удалось прочитать выбранную клавиатуру"
fi
if ! keyboard_selected; then
    same_user
    ime set "$keyboard_id" || fail "Не удалось выбрать клавиатуру OpenStation"
    wait_for 10 1 verify_ime || fail "Не выбрана клавиатура OpenStation (текущая: ${current_ime:-нет})"
fi

if ! home_selected; then
    same_user
    cmd package set-home-activity --user "$active_user" "$launcher" || fail "Android отклонил выбор домашнего экрана OpenStation"
    wait_for 5 1 verify_home || fail "OpenStation не выбран домашним экраном (HOME: ${current_home:-нет})"
fi
# Android 9 can exit with status 0 on an Activity Manager error. -W reports the result.
same_user
rc=0
launch=$(am start -W --user "$active_user" -a android.intent.action.MAIN \
    -c android.intent.category.HOME -n "$launcher" 2>&1) || rc=$?
printf '%s\n' "$launch"
if [ "$rc" -ne 0 ] || ! printf '%s\n' "$launch" | grep -Fxq 'Status: ok'; then
    fail "Android не подтвердил запуск домашнего экрана OpenStation"
fi

daemon_running() {
    daemon_pids=$(pidof openstationd 2>/dev/null) || return 1
    printf '%s\n' "$daemon_pids" | grep -Eq '^[1-9][0-9]*( [1-9][0-9]*)*$'
}
panel_listening() {
    # Match local port 8080 and LISTEN, not a connection to a remote web server.
    grep -Eiq '^[[:space:]]*[0-9]+:[[:space:]]+[[:xdigit:]]+:1F90[[:space:]]+[^[:space:]]+[[:space:]]+0A([[:space:]]|$)' \
        /proc/net/tcp /proc/net/tcp6 2>/dev/null
}
say "Проверка openstationd"
# After the phase-1 reboot, openstation.rc starts the openstation_boot service at
# boot_completed; it must make SELinux permissive before rc_block.sh launches the
# daemon. Gate 46 bounds each permissive helper attempt to 10 s; the Mali flips
# can still take minutes, while phase 2 reaches this check within the first
# minute of boot (run 06:37 checked for only 30 s and failed with the daemon
# still starting).
say "Ожидание openstationd (до 7 минут после перезагрузки)"
wait_for 210 2 daemon_running || fail "openstationd не запущен"
wait_for 60 1 panel_listening || fail "openstationd не слушает порт :8080"
say "Порт :8080 слушает"

# Return a fresh snapshot in the same shell response, after the first launch.
same_user
ime_path=$(package_path com.openstation.ime) || fail "При завершении не найден пакет клавиатуры"
launcher_path=$(package_path com.openstation.launcher) || fail "При завершении не найден пакет лаунчера"
keyboard_listed && verify_ime || fail "При завершении не выбрана клавиатура OpenStation"
verify_home || fail "При завершении OpenStation не выбран домашним экраном"
daemon_running || fail "При завершении openstationd не запущен"
panel_listening || fail "При завершении openstationd не слушает порт :8080"
printf 'AB_IME=%s\nAB_LAUNCHER=%s\nAB_DEFAULT_IME=%s\nAB_HOME=%s\nAB_DAEMON=%s\nAB_PANEL=1\n' \
    "$ime_path" "$launcher_path" "$current_ime" "$current_home" "$daemon_pids"
say "PHASE2_DONE"
