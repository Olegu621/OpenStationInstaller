# A pause_usb_guard flag exists only for the window in the same boot where
# phase1.sh disables packages: phase 1 removes it before its own stop/start
# (phase1.sh). Any flag present when this file is sourced at boot is stale —
# phase 1 crashed or the station was power-cycled mid-run. Honoring it here
# would pause the ADB recovery loop on every boot, so a station whose adbd came
# up USB-only could never get its TCP port back without a USB connection.
# (The 05:38 run died at the first setprop, exactly between touch and rm.)
rm -f /data/local/openstation/pause_usb_guard

# --- OPENSTATION DAEMON START ---
(
  ensure_bind_mounts() {
    if [ -s /data/local/openstation/etc/hosts ] && [ -f /system/etc/hosts ]; then
      if ! grep -q " /system/etc/hosts " /proc/mounts 2>/dev/null; then
        mount -o bind /data/local/openstation/etc/hosts /system/etc/hosts 2>/dev/null || true
      fi
    fi
    if [ -d /data/local/openstation/system-media ] && [ -d /system/media ]; then
      if ! grep -q " /system/media " /proc/mounts 2>/dev/null; then
        mount -o bind /data/local/openstation/system-media /system/media 2>/dev/null || true
      fi
    fi
  }
  ensure_bind_mounts
  i=0
  while [ $i -lt 30 ]; do
    [ -x /data/local/openstation/openstationd ] && break
    i=$((i+1))
    sleep 1
  done
  if [ -x /data/local/openstation/openstationd ] && [ -z "$(pidof openstationd 2>/dev/null)" ]; then
    export LD_LIBRARY_PATH=/data/local/openstation/lib:/vendor/lib64:/system/lib64
    /data/local/openstation/openstationd </dev/null >>/data/local/openstation/boot.log 2>&1 &
  fi
) </dev/null >/dev/null 2>&1 &
(
  is_usb_adb_ok() {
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
    udc=$(cat /config/usb_gadget/g1/UDC 2>/dev/null | tr -d '\r\n ')
    [ -n "$udc" ] && [ "$udc" != "none" ] || return 1
    return 0
  }

  is_tcp_adb_listening() {
    for pfile in /proc/net/tcp6 /proc/net/tcp; do
      [ -r "$pfile" ] || continue
      while read -r _sl local_addr _rem_addr st _rest; do
        case "$local_addr:$st" in
          *:15B3:0A|*:15b3:0A) return 0 ;;
        esac
      done < "$pfile"
    done
    return 1
  }

  disable_wifi_power_save() {
    [ -x /system/bin/iw ] || return 0
    ps_out=$(/system/bin/iw dev wlan0 get power_save 2>/dev/null)
    case "$ps_out" in
      *": on"*) /system/bin/iw dev wlan0 set power_save off 2>/dev/null || true ;;
    esac
  }

  ensure_adb_props_and_gadget() {
    if [ -f /data/local/openstation/wifi_adb_disabled ]; then
      [ -f /data/local/openstation/pause_usb_guard ] && return 0
      if ! is_usb_adb_ok; then
        sleep 2
        [ -f /data/local/openstation/pause_usb_guard ] && return 0
        if ! is_usb_adb_ok; then
          setprop persist.sys.usb.config adb 2>/dev/null || true
          setprop sys.usb.config none 2>/dev/null || true
          w=0
          while [ $w -lt 5 ]; do
            adbd_st=$(getprop init.svc.adbd | tr -d '\r\n')
            usb_st=$(getprop sys.usb.state | tr -d '\r\n')
            [ "$adbd_st" = "stopped" ] && [ "$usb_st" = "none" ] && break
            w=$((w+1))
            sleep 1
          done
          setprop persist.sys.usb.config adb 2>/dev/null || true
          setprop sys.usb.config adb 2>/dev/null || true
          start adbd 2>/dev/null || true
        fi
      fi
      return 0
    fi

    if [ "$(getprop persist.adb.tcp.port | tr -d '\r\n')" != "5555" ]; then
      setprop persist.adb.tcp.port 5555 2>/dev/null || true
    fi
    if [ "$(getprop service.adb.tcp.port | tr -d '\r\n')" != "5555" ]; then
      setprop service.adb.tcp.port 5555 2>/dev/null || true
    fi
    # /system/bin/usbd проверяет точное совпадение persist.sys.usb.config == "adb"
    if [ "$(getprop persist.sys.usb.config | tr -d '\r\n')" != "adb" ]; then
      setprop persist.sys.usb.config adb 2>/dev/null || true
    fi
    [ -f /data/local/openstation/pause_usb_guard ] && return 0
    if ! is_usb_adb_ok || ! is_tcp_adb_listening; then
      sleep 2
      [ -f /data/local/openstation/pause_usb_guard ] && return 0
      if ! is_usb_adb_ok || ! is_tcp_adb_listening; then
        if is_usb_adb_ok && ! is_tcp_adb_listening; then
          stop adbd 2>/dev/null || true
          w=0
          while [ $w -lt 15 ]; do
            [ "$(getprop init.svc.adbd | tr -d '\r\n')" = "stopped" ] && break
            w=$((w+1))
            sleep 0.1
          done
          sleep 0.15
          setprop persist.adb.tcp.port 5555 2>/dev/null || true
          setprop service.adb.tcp.port 5555 2>/dev/null || true
          setprop persist.sys.usb.config adb 2>/dev/null || true
          start adbd 2>/dev/null || true
          sleep 0.8
        fi
        if ! is_usb_adb_ok || ! is_tcp_adb_listening; then
          setprop sys.usb.config none 2>/dev/null || true
          w=0
          while [ $w -lt 5 ]; do
            adbd_st=$(getprop init.svc.adbd | tr -d '\r\n')
            usb_st=$(getprop sys.usb.state | tr -d '\r\n')
            [ "$adbd_st" = "stopped" ] && [ "$usb_st" = "none" ] && break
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
    fi
  }

  apply_setting_if_needed() {
    ns="$1"
    key="$2"
    want="$3"
    cur=$(settings get "$ns" "$key" 2>/dev/null | tr -d '\r\n')
    if [ "$cur" != "$want" ]; then
      settings put "$ns" "$key" "$want" 2>/dev/null || true
    fi
  }

  # Фаза A: быстрый контроль каждые 2с до завершения boot_completed (перехват usbd и UsbHandlerLegacy)
  i=0
  while [ $i -lt 60 ]; do
    ensure_adb_props_and_gadget
    bc=$(getprop sys.boot_completed | tr -d '\r\n')
    if [ "$bc" = "1" ]; then
      if [ ! -f /data/local/openstation/wifi_adb_disabled ]; then
        apply_setting_if_needed global adb_enabled 1
      fi
      apply_setting_if_needed global development_settings_enabled 1
      apply_setting_if_needed global device_provisioned 1
      apply_setting_if_needed secure user_setup_complete 1
      apply_setting_if_needed secure install_non_market_apps 1
      apply_setting_if_needed global install_non_market_apps 1
      apply_setting_if_needed global stay_on_while_plugged_in 7
      apply_setting_if_needed global wifi_sleep_policy 2
      disable_wifi_power_save
      am task lock stop 2>/dev/null || true
      sleep 2
      ensure_adb_props_and_gadget
      break
    fi
    i=$((i+1))
    sleep 2
  done

  ensure_openstationd() {
    [ -f /data/local/openstation/pause_usb_guard ] && return 0
    if [ -x /data/local/openstation/openstationd ] && [ -z "$(pidof openstationd 2>/dev/null)" ]; then
      export LD_LIBRARY_PATH=/data/local/openstation/lib:/vendor/lib64:/system/lib64
      /data/local/openstation/openstationd </dev/null >>/data/local/openstation/boot.log 2>&1 &
    fi
  }

  # Фаза B: сторож USB ConfigFS + TCP 5555 + pause-aware watchdog openstationd
  while true; do
    ensure_adb_props_and_gadget
    ensure_openstationd
    sleep 10
  done
) </dev/null >/dev/null 2>&1 &
# --- OPENSTATION DAEMON END ---
