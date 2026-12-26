#!/usr/bin/env bash
# Installs our Magisk module on the rooted R1. Magisk normally completes its own tool files in
# /data/adb/magisk from a dialog in its app; this does the same step (fix_env) from the same APK.
set -euo pipefail
source "$(dirname "$0")/lib.sh"   # sets ROOT (devices/rabbit-r1) and FW (the firmware folder)
APK="$FW/Magisk-v31.1.apk"
ZIP="${1:-$(ls -t "$ROOT"/app/magisk/out/*.zip | head -1)}"   # made by app/magisk/pack.sh
[ -f "$APK" ] && [ -f "$ZIP" ] || die "The Magisk APK or the module zip is missing."
adbd wait-for-device; adbd root >/dev/null 2>&1 || true; sleep 3; adbd wait-for-device
[ "$(adbd shell id -u | tr -d '\r')" = 0 ] || die "adb is not running as root."
adbd shell 'command -v magisk >/dev/null' || die "Magisk is not installed on the R1 yet. Run flash/root.sh first."

if ! adbd shell 'for f in busybox magiskboot magiskinit magiskpolicy util_functions.sh boot_patch.sh; do [ -f /data/adb/magisk/$f ] || exit 1; done'; then
  say "Completing Magisk's tool files"
  T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
  unzip -q -j "$APK" assets/util_functions.sh assets/boot_patch.sh assets/addon.d.sh 'lib/arm64-v8a/*' -d "$T"
  for f in "$T"/lib*.so; do b="$(basename "$f" .so)"; mv "$f" "$T/${b#lib}"; done
  adbd shell 'rm -rf /data/local/tmp/mgk && mkdir -p /data/local/tmp/mgk /data/adb/magisk'
  adbd push "$T"/* /data/local/tmp/mgk/ >/dev/null
  adbd shell 'cp /data/local/tmp/mgk/* /data/adb/magisk/ && rm -rf /data/local/tmp/mgk && chmod 700 /data/adb && chmod -R 755 /data/adb/magisk && chown -R 0:0 /data/adb/magisk && restorecon -R /data/adb/magisk'
fi
say "Installing the module $(basename "$ZIP")"
adbd push "$ZIP" /data/local/tmp/m.zip >/dev/null
adbd shell 'magisk --install-module /data/local/tmp/m.zip; r=$?; rm -f /data/local/tmp/m.zip; exit $r'
say "Installed. Restart the R1 for it to take effect."
