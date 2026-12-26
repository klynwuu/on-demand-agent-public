#!/usr/bin/env bash
# Puts a complete, matching stock base on slot a: rabbitOS v0.8.293's boot, dtbo and super, with
# verified boot off. ERASES the R1. Needed only when the partition table or a slot is broken.
# Adapted from robotOS's tools/flash-baseline.sh (MIT), but writes slot a only, and only when the
# bootloader on slot a is the one that shipped with this firmware.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
for f in boot dtbo super userdata vbmeta vbmeta_system vbmeta_vendor lk; do [ -f "$STOCK/$f.img" ] || die "Missing $STOCK/$f.img"; done
need_r1_bootloader
[ "$(getvar unlocked)" = yes ] || die "The bootloader is still locked"
need_slot a
LK=$(getvar version-bootloader)
[ -n "$LK" ] && [ "$(strings -n 8 "$STOCK/lk.img" | grep -cxF "$LK" || true)" -gt 0 ] || die "The bootloader on slot a ($LK) does not match this firmware. Use the official flashing tool instead."
bat=$(getvar battery-soc-ok); [ "$bat" = no ] && die "The R1's battery is too low. Charge it first."
confirm_erase "Write the official v0.8.293 kernel, dtbo and system partitions to slot a"
say "Kernel and dtbo (slot a)"
fb flash boot_a "$STOCK/boot.img"
fb flash dtbo_a "$STOCK/dtbo.img"
say "Turning verified boot off"
for v in vbmeta vbmeta_system vbmeta_vendor; do fb flash "${v}_a" "$(vbmeta_disabled "$STOCK/$v.img")"; done
say "Erasing data"
fb erase userdata
fb flash userdata "$STOCK/userdata.img"
say "Entering fastbootd"
fb reboot fastboot; sleep "${SETTLE_S:-5}"; wait_fastboot
in_fastbootd || die "fastbootd was not reached; the system partitions were not written."
need_slot a
fb snapshot-update cancel 2>/dev/null || true
say "Writing the official system partitions, about two minutes"
fb flash super "$STOCK/super.img"
[ "$(getvar is-logical:system_a)" = yes ] && [ "$(getvar is-logical:vendor_a)" = yes ] || die "system_a or vendor_a cannot be read after writing."
say "The base is in place. The R1 stays in fastbootd. Next: flash/flash-gsi.sh"
