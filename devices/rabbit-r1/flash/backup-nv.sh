#!/usr/bin/env bash
# Copies the partitions with the IMEI and radio calibration to firmware/backup/. Reads only.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
adbd wait-for-device; adbd root >/dev/null 2>&1 || true; sleep 2; adbd wait-for-device
[ "$(adbd shell id -u | tr -d '\r')" = 0 ] || die "No adb root. Turn on Rooted debugging in Developer options."
B="$FW/backup/$(date +%Y%m%d-%H%M%S)"; mkdir -p "$B"; chmod 700 "$FW/backup" "$B"
for p in nvram nvdata nvcfg protect1 protect2 proinfo; do
  adbd shell "test -e /dev/block/by-name/$p" || { say "No $p, skipped"; continue; }
  want=$(adbd shell "blockdev --getsize64 /dev/block/by-name/$p" | tr -d '\r')
  adbd exec-out "cat /dev/block/by-name/$p" > "$B/$p.img"
  [ "$(stat -f %z "$B/$p.img")" = "$want" ] || die "The backup of $p is incomplete"
  say "$p $want bytes"
done
chmod 600 "$B"/*.img
say "Backup in $B. It holds this device's identifiers: do not share it."
