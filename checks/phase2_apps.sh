#!/bin/sh
# Host-only: fake Android services, exercise the actual phase2.sh and its Java reader.
set -eu
project=$(cd "$(dirname "$0")/.." && pwd)
asset=$project/app/src/main/assets/scripts/phase2.sh
sh -n "$asset"
box=$(mktemp -d) || exit 1
trap 'rm -rf -- "$box"' EXIT

# Device directories are not accessible to the test. The only permitted deletion is
# the pair of staged APKs, and only after both installs have succeeded.
while IFS= read -r line || [ -n "$line" ]; do
    case $line in TMP=*) line='TMP=$state' ;; esac
    printf '%s\n' "$line"
done < "$asset" > "$box/phase2.sh"
if grep -Eq 'pause_usb_guard|tmp_guard\.pid|(^|[;[:space:]])(setprop|stop|start|restart|reboot)[[:space:]]+adbd|adb_enabled|sys\.usb\.' "$asset"; then
    printf 'FAIL: phase 2 must not manage ADB or USB\n' >&2
    exit 1
fi

run_case() (
    set +e
    scenario=$1
    profile=0
    [ "$scenario" != full ] || profile=11
    expected_ime=com.openstation.ime/.OpenStationImeService
    expected_home=com.openstation.launcher/.MainActivity
    if [ "$scenario" = full ]; then
        expected_ime=com.openstation.ime/com.openstation.ime.OpenStationImeService
        expected_home=com.openstation.launcher/com.openstation.launcher.MainActivity
    fi
    unexpected() { printf 'unexpected: %s\n' "$*" >> "$state/bad"; exit 99; }
    once() {
        [ ! -f "$state/$1" ] || unexpected "repeated $1"
        : > "$state/$1"
    }
    sleep() { printf '%s\n' "$*" >> "$state/sleeps"; }
    rm() {
        [ "$*" = "-f $state/OpenStationIME.apk $state/OpenStationLauncher.apk" ] &&
            [ -f "$state/installed-OpenStationLauncher.apk" ] || unexpected "rm $*"
    }
    grep() {
        if [ "${3:-}" = /proc/net/tcp ]; then
            if [ "$scenario" = panel_gone ]; then
                if [ -f "$state/panel_seen" ]; then return 1; fi
                : > "$state/panel_seen"
            fi
            command grep "$1" "$2" "$state/tcp" "$state/tcp6"
        else
            command grep "$@"
        fi
    }
    pidof() {
        [ "$1" = openstationd ] || unexpected "pidof $*"
        if [ "$scenario" = daemon_never ]; then return 1; fi
        if [ "$scenario" = daemon_late ]; then
            tries=0
            [ -f "$state/pid_tries" ] && tries=$(wc -l < "$state/pid_tries")
            if [ "$tries" -lt 200 ]; then
                printf 'x\n' >> "$state/pid_tries"
                return 1
            fi
        fi
        if [ "$scenario" = daemon_gone ] && [ -f "$state/seen_pid" ]; then return 1; fi
        : > "$state/seen_pid"
        printf '123 456\n'
    }
    am() {
        case "$1" in
            get-current-user)
                if [ "$scenario" = switch ] && [ -f "$state/installed-OpenStationLauncher.apk" ]; then
                    echo 12
                else
                    echo "$profile"
                fi ;;
            start)
                [ "$*" = "start -W --user $profile -a android.intent.action.MAIN -c android.intent.category.HOME -n com.openstation.launcher/.MainActivity" ] || unexpected "am $*"
                once opened
                case $scenario in
                    launch_error) echo 'Error: activity not found' ;;
                    launch_timeout) echo 'Status: timeout' ;;
                    launch_bad_rc) echo 'Status: ok'; return 1 ;;
                    *) printf 'Warning: task brought to front\nStatus: ok\nComplete\n' ;;
                esac ;;
            *) unexpected "am $*" ;;
        esac
    }
    pm() {
        [ "$2" = --user ] && [ "$3" = "$profile" ] || unexpected "pm $*"
        case $1 in
            path)
                case $4 in
                    android)
                        if [ "$scenario" = pm_delayed ] && [ ! -f "$state/waited_pm" ]; then
                            : > "$state/waited_pm"; echo 'Error: service unavailable'; return 0
                        fi
                        : > "$state/ready"
                        echo 'package:/system/framework/framework-res.apk'; return ;;
                    com.openstation.ime|com.openstation.launcher) : ;;
                    *) unexpected "pm $*" ;;
                esac
                [ "$scenario" != missing ] || return 1
                if [ "$scenario" = path_delayed ] && [ ! -f "$state/waited_path" ]; then
                    : > "$state/waited_path"; return 1
                fi
                if [ "$scenario" = vanished ] && [ -f "$state/opened" ]; then return 1; fi
                printf 'package:/apps/%s/base.apk\npackage:/apps/%s/split.apk\n' "$4" "$4"
                [ "$scenario" != path_bad_rc ] ;;
            install)
                [ "$4" = -r ] && [ "$5" = -g ] && [ "$#" = 6 ] && [ -f "$state/ready" ] || unexpected "pm $*"
                once "installed-${6##*/}"
                case $scenario in
                    bad_rc) echo Success; return 1 ;;
                    misleading) echo NotSuccess ;;
                    mixed) printf 'Failure [INSTALL_FAILED_INVALID_APK]\nSuccess\n' ;;
                    downgrade) echo 'Failure [INSTALL_FAILED_VERSION_DOWNGRADE]'; return 1 ;;
                    conflict) echo 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]'; return 1 ;;
                    *) printf 'Performing Streamed Install\nSuccess\n' ;;
                esac ;;
            grant)
                [ "$4" = com.openstation.launcher ] && [ "$#" = 5 ] || unexpected "pm $*"
                return 0 ;;
            *) unexpected "pm $*" ;;
        esac
    }
    appops() {
        [ "$1" = set ] && [ "$2" = --user ] && [ "$3" = "$profile" ] && [ "$4" = com.openstation.launcher ] && [ "$6" = allow ] || unexpected "appops $*"
        return 0
    }
    ime() {
        case "$*" in
            'list -a -s')
                if [ "$scenario" = delayed ] && [ ! -f "$state/waited_ime" ]; then
                    : > "$state/waited_ime"; echo 'other/.Service'; return 0
                fi
                : > "$state/registered"
                echo "$expected_ime" ;;
            'list -s')
                [ "$scenario" != list_error ] || return 1
                if [ "$scenario" = list_text_error ]; then echo 'Error: service unavailable'; return; fi
                echo 'other/.Service'
                if [ -f "$state/enabled" ] && [ "$scenario" != not_enabled ]; then echo "$expected_ime"; fi ;;
            "enable $expected_ime")
                [ -f "$state/registered" ] || unexpected 'enable before registration'
                once enabled ;;
            "set $expected_ime")
                [ -f "$state/enabled" ] || unexpected 'selection before enable'
                once selected ;;
            *) unexpected "ime $*" ;;
        esac
    }
    settings() {
        case "$*" in
            "--user $profile put secure show_ime_with_hard_keyboard 1") once display ;;
            "--user $profile get secure default_input_method")
                case $scenario in
                    settings_error) return 1 ;;
                    settings_text_error) echo 'Error: service unavailable'; return ;;
                    settings_transient)
                        if [ ! -f "$state/read_once" ]; then : > "$state/read_once"; return 1; fi ;;
                esac
                if [ ! -f "$state/selected" ]; then echo null; return; fi
                if [ "$scenario" = delayed ] && [ ! -f "$state/waited_selection" ]; then
                    : > "$state/waited_selection"; echo null; return
                fi
                if [ "$scenario" = foreign ]; then echo com.openstation.ime.other/.OpenStationImeService; return; fi
                echo "$expected_ime" ;;
            *) unexpected "settings $*" ;;
        esac
    }
    cmd() {
        case "$*" in
            "package set-home-activity --user $profile com.openstation.launcher/.MainActivity") once home ;;
            "package resolve-activity --components --user $profile -a android.intent.action.MAIN -c android.intent.category.HOME")
                case $scenario in
                    home_error) return 1 ;;
                    home_text_error) echo 'Error: service unavailable'; return ;;
                esac
                if [ ! -f "$state/home" ] || [ "$scenario" = other_home ]; then echo 'No activity found'; return; fi
                if [ "$scenario" = changed ] && [ -f "$state/opened" ]; then echo other/.Home; return; fi
                if [ "$scenario" = delayed ] && [ ! -f "$state/waited_home" ]; then
                    : > "$state/waited_home"; echo other/.Home; return
                fi
                echo "$expected_home" ;;
            *) unexpected "cmd $*" ;;
        esac
    }
    . "$box/phase2.sh"
)

check() {
    state=$box/$1
    mkdir "$state"
    printf 'fixture' > "$state/OpenStationIME.apk"
    printf 'fixture' > "$state/OpenStationLauncher.apk"
    : > "$state/tcp6"
    printf '  0: 00000000:1F90 00000000:0000 0A 00000000:00000000\n' > "$state/tcp"
    case $1 in
        empty_apk) : > "$state/OpenStationLauncher.apk" ;;
        already_selected|settings_transient) : > "$state/enabled"; : > "$state/selected"; : > "$state/home" ;;
        remote_only) printf '  1: 00000000:1F90 00000000:2345 01\n  2: 00000000:2345 00000000:1F90 01\n' > "$state/tcp" ;;
        full) : > "$state/tcp"; printf '  3: 00000000000000000000000000000000:1f90 00000000000000000000000000000000:0000 0A\n' > "$state/tcp6" ;;
    esac
    status=0
    run_case "$1" > "$state/out" 2>&1 || status=$?
    case $1 in
        list_error|list_text_error) forbidden=enabled ;;
        settings_error|settings_text_error) forbidden=selected ;;
        home_error|home_text_error) forbidden=home ;;
        *) forbidden=bad ;;
    esac
    if [ -f "$state/bad" ] || [ -f "$state/$forbidden" ] || [ "$status" != "$2" ] || ! grep -Fq "$3" "$state/out" ||
            { [ "$status" != 0 ] && grep -Fq PHASE2_DONE "$state/out"; } ||
            { [ "$status" = 0 ] && ! grep -Fxq '[phase2] PHASE2_DONE' "$state/out"; } ||
            { [ "$1" = empty_apk ] && [ -f "$state/installed-OpenStationIME.apk" ]; } ||
            { [ "$1" = switch ] && [ -f "$state/display" ]; }; then
        printf 'FAIL %s: exit=%s expected=%s\n' "$1" "$status" "$2"
        command tail -n 8 "$state/out"
        if [ -f "$state/bad" ]; then command tail -n 3 "$state/bad"; fi
        exit 1
    fi
    printf 'PASS %s\n' "$1"
    if [ "$1" = daemon_never ] || [ "$1" = daemon_late ]; then
        twos=$(command grep -cx 2 "$state/sleeps" 2>/dev/null || true)
        if [ "$1" = daemon_never ] && [ "$twos" != 209 ]; then
            printf 'FAIL %s: sleep 2 count %s != 209\n' "$1" "$twos"
            exit 1
        fi
        if [ "$1" = daemon_late ] && [ "$twos" != 200 ]; then
            printf 'FAIL %s: sleep 2 count %s != 200\n' "$1" "$twos"
            exit 1
        fi
    fi
}

check normal 0 'Порт :8080 слушает'
check full 0 'Порт :8080 слушает'
check delayed 0 PHASE2_DONE
check already_selected 0 PHASE2_DONE
check pm_delayed 0 PHASE2_DONE
check path_delayed 0 PHASE2_DONE
check empty_apk 1 'непустого APK'
check bad_rc 1 'pm: 1'
check misleading 1 'pm: 0'
check mixed 1 'Ошибка установки'
check downgrade 1 'Откат не выполнялся'
check conflict 1 'Подпись'
check missing 1 'не найден пакет'
check path_bad_rc 1 'не найден пакет'
check switch 1 'профиль Android'
check list_error 1 'прочитать список включённых клавиатур'
check list_text_error 1 'прочитать список включённых клавиатур'
check settings_error 1 'прочитать выбранную клавиатуру'
check settings_text_error 1 'прочитать выбранную клавиатуру'
check settings_transient 0 PHASE2_DONE
check home_error 1 'определить домашний экран'
check home_text_error 1 'определить домашний экран'
check not_enabled 1 'списке включённых'
check foreign 1 'Не выбрана клавиатура'
check other_home 1 'не выбран домашним экраном'
check launch_error 1 'не подтвердил запуск'
check launch_timeout 1 'не подтвердил запуск'
check launch_bad_rc 1 'не подтвердил запуск'
check changed 1 'При завершении OpenStation'
check vanished 1 'При завершении не найден пакет'
check daemon_gone 1 'При завершении openstationd'
check daemon_late 0 PHASE2_DONE
check daemon_never 1 'openstationd не запущен'
check panel_gone 1 'При завершении openstationd не слушает'
check remote_only 1 'не слушает'

# Pass the script's real output across the shell/Java boundary, not a second mock.
javac -proc:none -encoding UTF-8 -d "$box" \
    "$project/app/src/main/java/dev/openstation/installer/Phase2Result.java" \
    "$project/checks/Phase2ResultCheck.java"
java -cp "$box" dev.openstation.installer.Phase2ResultCheck "$box/normal/out" "$box/full/out" "$box/conflict/out"
