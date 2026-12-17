#!/system/bin/sh
# Read-only metadata. Do not copy XML files or alter mounts.
for path in /vendor /vendor/etc /vendor/etc/hardvol_sy.xml /vendor/etc/hardvol_ti.xml /vendor/etc/device_volume_tables.xml; do
    ls -ldZ "$path" 2>&1 || :
    if [ -L "$path" ]; then readlink "$path" || :; fi
    case "$path" in
      *.xml) ls -ldZ "$path.tmp" 2>&1 || :
             if [ -L "$path.tmp" ]; then readlink "$path.tmp" || :; fi ;;
    esac
done
mount | grep vendor || :
