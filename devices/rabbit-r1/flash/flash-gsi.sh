#!/usr/bin/env bash
# Puts LineageOS 21 on the active slot and keeps Rabbit's own kernel and vendor. ERASES the R1.
# Order and partition choices follow robotOS's tools/flash-gsi.sh, which ran on a real R1.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
GZ="${1:-$FW/lineage-21.0-20261109-UNOFFICIAL-arm64_bvN.img.gz}"
GSI_MD5=4955f8dcb2e8cd11428c4f131902de71
[ -f "$GZ" ] || die "Cannot find $GZ"
for f in vbmeta vbmeta_system vbmeta_vendor userdata; do [ -f "$STOCK/$f.img" ] || die "Missing $STOCK/$f.img"; done
if [ $# -eq 0 ]; then say "Checking the system image"; [ "$(md5 -q "$GZ")" = "$GSI_MD5" ] || die "The system image does not match its checksum. Download it again."; fi
mkdir -p "$OUT"; IMG="$OUT/$(basename "$GZ" .gz)"
[ -f "$IMG" ] || { say "Unpacking the system image"; gunzip -c "$GZ" > "$IMG.part"; mv "$IMG.part" "$IMG"; }

need_r1_bootloader
[ "$(getvar unlocked)" = yes ] || die "The bootloader is still locked. Run flash/unlock.sh first"
SLOT=$(getvar current-slot); case "$SLOT" in a|b) ;; *) die "Cannot read the current slot";; esac
bat=$(getvar battery-soc-ok); [ "$bat" = no ] && die "The R1's battery is too low. Charge it first."
say "Saving the device information from before flashing"; fb getvar all > "$OUT/getvar-before.txt" 2>&1 || true; chmod 600 "$OUT/getvar-before.txt"
confirm_erase "Flash LineageOS to slot $SLOT, keeping the original kernel and drivers"

say "Turning verified boot off"
for v in vbmeta vbmeta_system vbmeta_vendor; do
  p=$(vbmeta_disabled "$STOCK/$v.img")
  for s in a b; do fb flash "${v}_$s" "$p"; done
done
say "Erasing data"
fb erase userdata
fb flash userdata "$STOCK/userdata.img"
say "Entering fastbootd"
fb reboot fastboot; sleep "${SETTLE_S:-5}"; wait_fastboot
in_fastbootd || die "fastbootd was not reached. Data is erased and the system is not replaced yet: see \"When something goes wrong\" in docs/hardware/rabbit-r1.md."
need_slot "$SLOT"
[ "$(getvar "is-logical:system_$SLOT")" = yes ] || die "Cannot find system_$SLOT. Stopped; the partition table was not changed."
fb snapshot-update cancel 2>/dev/null || true
say "Removing Rabbit's product partition"
fb delete-logical-partition "product_$SLOT" 2>/dev/null || say "product_$SLOT was not removed; it may not have existed"
say "Writing the system, a few minutes"
fb flash "system_$SLOT" "$IMG"
fb reboot
say "Done. The first boot takes a few minutes. Next: flash/grow-data.sh, flash/backup-nv.sh, then flash/root.sh"
