#!/bin/sh
# Packs magisk/module into magisk/out/r1-agent0-magisk-<version>.zip for the Magisk app.
# Usage: sh magisk/pack.sh      (from the app folder, or from anywhere)
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
SRC=$HERE/module
OUT=$HERE/out
VER=$(sed -n 's/^version=//p' "$SRC/module.prop")
ZIP=$OUT/r1-agent0-magisk-$VER.zip
mkdir -p "$OUT"
rm -f "$ZIP"
# Shell scripts must keep LF line endings and be executable.
for f in "$SRC"/*.sh "$SRC/META-INF/com/google/android/update-binary"; do
  if grep -q "$(printf '\r')" "$f"; then echo "CRLF in $f" >&2; exit 1; fi
  chmod 755 "$f"
done
# r1_dt2w.ko is built by ../flash/dt2w/build.sh (devices/rabbit-r1/flash/dt2w/build.sh).
[ -f "$SRC/r1_dt2w.ko" ] || { echo "missing $SRC/r1_dt2w.ko (devices/rabbit-r1/flash/dt2w/build.sh)" >&2; exit 1; }
(cd "$SRC" && zip -q -X -r "$ZIP" module.prop system.prop customize.sh service.sh uninstall.sh r1_dt2w.ko META-INF system)
echo "$ZIP"
unzip -l "$ZIP"
