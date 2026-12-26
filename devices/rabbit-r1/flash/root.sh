#!/usr/bin/env bash
# Roots the R1: patches its own current boot image with Magisk's script, on the R1, then flashes it.
# Adapted from robotOS's tools/root.sh and tools/flash-boot.sh (MIT).
set -euo pipefail
source "$(dirname "$0")/lib.sh"
APK="$FW/Magisk-v31.1.apk"; SHA=89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7a715b7f8d7c26ac6e7
[ "$(shasum -a 256 "$APK" | cut -d' ' -f1)" = "$SHA" ] || die "The Magisk APK does not match its checksum"
adbd wait-for-device; adbd root >/dev/null 2>&1 || true; sleep 2; adbd wait-for-device
[ "$(adbd shell id -u | tr -d '\r')" = 0 ] || die "No adb root. Turn on Rooted debugging in Developer options."
SLOT=$(adbd shell getprop ro.boot.slot_suffix | tr -d '\r'); case "$SLOT" in _a|_b) ;; *) die "Cannot read the current slot";; esac
say "Installing Magisk"; adbd install -r "$APK" >/dev/null
say "Patching boot$SLOT on the R1"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
unzip -q -j "$APK" 'assets/*.sh' 'lib/arm64-v8a/*' -d "$T"
for f in "$T"/lib*.so; do n=$(basename "$f" .so); mv "$f" "$T/${n#lib}"; done
for f in boot_patch.sh util_functions.sh magiskboot magiskinit magisk init-ld; do [ -s "$T/$f" ] || die "$f is missing from the Magisk APK. The R1 was not changed."; done
W=/data/local/tmp/magisk
adbd shell "rm -rf $W && mkdir -p $W"; adbd push "$T/." "$W/" >/dev/null
adbd shell "dd if=/dev/block/by-name/boot$SLOT of=$W/boot.img bs=1M 2>/dev/null && cd $W && chmod 755 * && KEEPVERITY=true KEEPFORCEENCRYPT=true sh ./boot_patch.sh boot.img && test -s new-boot.img" || die "Magisk could not patch the image. The R1 was not changed."
mkdir -p "$OUT"
adbd pull "$W/boot.img" "$OUT/boot$SLOT-unpatched.img" >/dev/null
adbd pull "$W/new-boot.img" "$OUT/boot$SLOT-magisk.img" >/dev/null
adbd shell "rm -rf $W"
a=$(stat -f %z "$OUT/boot$SLOT-unpatched.img"); b=$(stat -f %z "$OUT/boot$SLOT-magisk.img")
[ "$(head -c 8 "$OUT/boot$SLOT-magisk.img")" = 'ANDROID!' ] && [ "$b" -gt 8000000 ] && [ "$b" -le "$a" ] || die "The patched image looks wrong ($b / $a bytes). Nothing was written."
say "Writing the patched boot$SLOT"
adbd reboot bootloader; sleep "${SETTLE_S:-5}"; need_r1_bootloader
[ "_$(getvar current-slot)" = "$SLOT" ] || die "The slot changed. Stopped."
fb flash "boot$SLOT" "$OUT/boot$SLOT-magisk.img"; fb reboot
say "Done. The original boot image is in $OUT/boot$SLOT-unpatched.img; flash it back to remove root."
