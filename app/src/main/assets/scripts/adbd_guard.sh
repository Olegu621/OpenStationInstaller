#!/system/bin/sh
# OpenStation Installer — сторож adbd на время установки.
#
# Почему он нужен. На 0921 adbd — это init-сервис с флагом `disabled`:
#   service adbd /system/bin/adbd --root_seclabel=u:r:su:s0
#       class core
#       disabled
# Его поднимают только USB-триггеры init.usb.rc, а там же есть правило
#   on property:sys.usb.config=none && property:sys.usb.configfs=0
#       stop adbd
# Любая переустановка USB-конфигурации (UsbDeviceManager после перезапуска
# system_server, смена режима USB) останавливает adbd, и сам он уже не
# поднимается: `disabled` запрещает init-у автозапуск. Установщик продолжает
# работать (станция жива, HTTP/DNS отвечают), но все ADB-операции получают
# ECONNREFUSED. Именно так прогон 2026-12-15 00:09:09 умер на 56-м мегабайте
# передачи: adbd остановился, и переподключение уже не могло спасти.
#
# Что делает сторож. Живёт в отдельной сессии (setsid), его stdio — /dev/null,
# поэтому он не зависит от сокета adbd и переживает `stop adbd`. Раз в 2 с
# смотрит ТОЛЬКО `init.svc.adbd`. Если сервис не running — выставляет
# service.adb.tcp.port=5555 (adbd читает его при старте и поднимает TCP-порт)
# и явно стартует сервис. Работающий adbd он не трогает: никаких
# `stop adbd` и `setprop sys.usb.config none` здесь нет — такие действия
# делает только phase1.sh со своим коротким сторожем.
#
# Контракт с phase1.sh. Файл $DATA/tmp_guard.pid — тот же pid-файл, который
# phase1.sh снимает перед `stop` и создаёт заново для своего сторожа. Пока
# файла нет, сторож завершается. Ограничение сверху — ~10 минут (300 циклов).

DATA=/data/local/openstation
PIDFILE="$DATA/tmp_guard.pid"
LOG="$DATA/adbd-guard.log"

say() { echo "[guard $(date +%H:%M:%S)] $*" >> "$LOG" 2>/dev/null || true; }

: > "$LOG" 2>/dev/null || true
say "start pid=$$"

KEYSRC="$DATA/os_adb_key.txt"

# adbd читает adb_keys один раз, при старте сервиса. Каждый раз, когда сторож
# поднимает adbd заново, он сначала возвращает ключ установщика в список —
# иначе станция показывает запрос авторизации ADB (прогон 01:25, 01:40:40).
reassert_key() {
    [ -s "$KEYSRC" ] || return 0
    k=$(head -n 1 "$KEYSRC" 2>/dev/null | tr -d '\r')
    [ -n "$k" ] || return 0
    if ! grep -qxF "$k" /data/misc/adb/adb_keys 2>/dev/null; then
        printf '%s\n' "$k" >> /data/misc/adb/adb_keys 2>/dev/null || return 0
        chmod 640 /data/misc/adb/adb_keys 2>/dev/null || true
        chown system:shell /data/misc/adb/adb_keys 2>/dev/null || true
        restorecon /data/misc/adb/adb_keys 2>/dev/null || true
        say "ключ ADB возвращён в adb_keys"
    fi
}

# adbd can be "running" and still not listen on 5555: Android restarts the service
# on USB property changes and a restart started without service.adb.tcp.port=5555
# comes up USB-only. init.svc.adbd alone therefore cannot decide whether the TCP
# channel is usable — check the actual listener in /proc/net/tcp (5555 = 0x15B3).
tcp_up() {
    grep -qi ':15B3 ' /proc/net/tcp /proc/net/tcp6 2>/dev/null
}

bad=0
i=0
while [ "$i" -lt 300 ]; do
    [ -f "$PIDFILE" ] || break
    reassert_key
    svc=$(getprop init.svc.adbd 2>/dev/null | tr -d '\r\n')
    port=$(getprop service.adb.tcp.port 2>/dev/null | tr -d '\r\n')
    if [ "$svc" = "running" ] && [ "$port" = "5555" ] && tcp_up; then
        bad=0
    else
        say "adbd=$svc port=$port tcp=$(tcp_up && echo up || echo down) — восстанавливаю"
        setprop persist.adb.tcp.port 5555 2>/dev/null || true
        setprop service.adb.tcp.port 5555 2>/dev/null || true
        setprop sys.usb.config adb 2>/dev/null || true
        if [ "$svc" = "running" ]; then
            bad=$((bad+1))
            if [ "$bad" -ge 2 ]; then
                say "adbd running без TCP-порта — restart adbd"
                restart adbd 2>/dev/null || setprop ctl.restart adbd 2>/dev/null || true
                bad=0
            fi
        else
            start adbd 2>/dev/null || setprop ctl.start adbd 2>/dev/null || true
            bad=0
        fi
        sleep 1
    fi
    i=$((i+1))
    sleep 2
done
say "exit after $i"
