#!/usr/bin/env bash
# Checks the guards in flash/*.sh against a fake fastboot. Touches no device.
# Without R1_FIRMWARE_DIR it makes small fake stock images in a temp folder, so it needs no firmware and
# writes nothing into the repo. With R1_FIRMWARE_DIR set it uses your real stock images (and their out/ folder).
cd "$(dirname "$0")/.."; export FASTBOOT="$PWD/tests/fake_fastboot" SETTLE_S=0 WAIT_S=1
pass=0; fail=0; WRITES='^(flash |erase|flashing unlock|delete-logical|snapshot)'
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT; head -c 4096 /dev/zero | gzip > "$T/sys.img.gz"
if [ -z "${R1_FIRMWARE_DIR:-}" ]; then
  export R1_FIRMWARE_DIR="$T/fw"; S="$R1_FIRMWARE_DIR/stock"; mkdir -p "$S"
  for f in boot dtbo super userdata; do head -c 4096 /dev/zero > "$S/$f.img"; done
  for v in vbmeta vbmeta_system vbmeta_vendor; do { printf AVB0; head -c 252 /dev/zero; } > "$S/$v.img"; done
  # the bootloader version fake_fastboot reports by default, as it appears in the stock lk.img
  printf 'k65v1_64_bsp-426327e50-20240820220524-20250319221140\n' > "$S/lk.img"
fi
t() { # name, want_exit(0|1), want_writes(0|1), phrase, "file=value ..." , command...
  local name=$1 we=$2 ww=$3 phrase=$4 st=$5; shift 5; export FAKE; FAKE=$(mktemp -d "$T/f.XXXX"); local kv
  for kv in $st; do echo "${kv#*=}" > "$FAKE/${kv%%=*}"; done
  R1_ERASE_OK="$phrase" "$@" > "$FAKE/out" 2>&1 < /dev/null; local e=$?; [ $e -ne 0 ] && e=1
  local w=0; grep -qE "$WRITES" "$FAKE/log" 2>/dev/null && w=1
  if [ $e = "$we" ] && [ $w = "$ww" ]; then pass=$((pass+1)); echo "ok    $name"; else fail=$((fail+1)); echo "FAIL  $name (exit $e, writes $w)"; cat "$FAKE/out"; fi
}
OK="ERASE R1"
t "unlock: wrong device"          1 0 "$OK" "product=pixel" ./unlock.sh
t "unlock: two devices"           1 0 "$OK" "count=2" ./unlock.sh
t "unlock: no device"             1 0 "$OK" "count=0" ./unlock.sh
t "unlock: permission off"        1 0 "$OK" "ability=0" ./unlock.sh
t "unlock: no phrase"             1 0 "" "" ./unlock.sh
t "unlock: wrong phrase"          1 0 yes "" ./unlock.sh
t "unlock: already unlocked"      0 0 "" "unlocked=yes" ./unlock.sh
t "unlock: confirmed"             0 1 "$OK" "" ./unlock.sh
t "flash: still locked"           1 0 "$OK" "" ./flash-gsi.sh "$T/sys.img.gz"
t "flash: wrong device"           1 0 "$OK" "unlocked=yes product=pixel" ./flash-gsi.sh "$T/sys.img.gz"
t "flash: wrong phrase"           1 0 no "unlocked=yes" ./flash-gsi.sh "$T/sys.img.gz"
t "flash: bad slot"               1 0 "$OK" "unlocked=yes slot=c" ./flash-gsi.sh "$T/sys.img.gz"
t "flash: fastbootd not reached"  1 1 "$OK" "unlocked=yes fastbootd=no" ./flash-gsi.sh "$T/sys.img.gz"
grep -q 'flash system_' "$FAKE/log" && { fail=$((fail+1)); echo "FAIL  system written outside fastbootd"; }
t "flash: confirmed, slot b"      0 1 "$OK" "unlocked=yes" ./flash-gsi.sh "$T/sys.img.gz"
grep -E "$WRITES|^reboot" "$FAKE/log" | sed -E 's#/[^ ]*/##' > "$T/seq"; echo "      order: $(tr '\n' ';' < "$T/seq")"
grep -qE 'boot_|lk|preloader|nvram|nvdata|md1img|seccfg|frp' "$T/seq" && { fail=$((fail+1)); echo "FAIL  touched a protected partition"; }
[ "$(xxd -s 120 -l 4 -p "$R1_FIRMWARE_DIR/out/vbmeta-noverify.img")" = 00000003 ] || { fail=$((fail+1)); echo "FAIL  vbmeta flags"; }
t "flash: slot changed in fastbootd" 1 1 "$OK" "unlocked=yes slot_fbd=a" ./flash-gsi.sh "$T/sys.img.gz"
grep -qE 'delete-logical|snapshot|flash system_' "$FAKE/log" && { fail=$((fail+1)); echo "FAIL  partition table touched on the wrong slot"; }
t "flash: system partition missing" 1 1 "$OK" "unlocked=yes logical=no" ./flash-gsi.sh "$T/sys.img.gz"
grep -qE 'delete-logical|snapshot|flash system_' "$FAKE/log" && { fail=$((fail+1)); echo "FAIL  partition table touched without a system partition"; }
t "base: still locked"            1 0 "$OK" "slot=a" ./flash-baseline.sh
t "base: on slot b"               1 0 "$OK" "unlocked=yes slot=b" ./flash-baseline.sh
t "base: other bootloader"        1 0 "$OK" "unlocked=yes slot=a lk=k65v1_64_bsp-8930a2237-20250905131124-2" ./flash-baseline.sh
t "base: no phrase"               1 0 "" "unlocked=yes slot=a" ./flash-baseline.sh
t "base: slot changed in fastbootd" 1 1 "$OK" "unlocked=yes slot=a slot_fbd=b" ./flash-baseline.sh
grep -q 'flash super' "$FAKE/log" && { fail=$((fail+1)); echo "FAIL  super written on the wrong slot"; }
t "base: confirmed"               0 1 "$OK" "unlocked=yes slot=a" ./flash-baseline.sh
grep -E "$WRITES|^reboot" "$FAKE/log" | sed -E 's#/[^ ]*/##' > "$T/seq"; echo "      order: $(tr '\n' ';' < "$T/seq")"
grep -qE '_b |flash (lk|preloader|nvram|nvdata|md1img|seccfg|frp|tee)' "$T/seq" && { fail=$((fail+1)); echo "FAIL  touched a protected partition"; }
rm -f "$R1_FIRMWARE_DIR/out/sys.img"; echo "$pass passed, $fail failed"; [ $fail = 0 ]
