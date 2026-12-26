# Shared helpers for flash/*.sh. Source, don't run.
# Parts adapted from robotOS (https://github.com/windoze95/robotOS), MIT, (c) 2026 Julian Dice. See NOTICE.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"   # devices/rabbit-r1
# Firmware images you download yourself (docs/hardware/rabbit-r1.md). Never shipped, git-ignored.
# Default devices/rabbit-r1/firmware/; set R1_FIRMWARE_DIR to keep them somewhere else.
FW="${R1_FIRMWARE_DIR:-$ROOT/firmware}"; OUT="$FW/out"; STOCK="$FW/stock"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
FASTBOOT="${FASTBOOT:-$SDK/platform-tools/fastboot}"
ADB="${ADB:-$SDK/platform-tools/adb}"
R1_PRODUCT=k65v1_64_bsp

say()  { printf '==> %s\n' "$*"; }
die()  { printf 'xx  %s\n' "$*" >&2; exit 1; }
fb()   { "$FASTBOOT" "$@"; }
# -d: only a USB device, never an emulator.
adbd() { "$ADB" -d "$@"; }
getvar() { { fb getvar "$1" 2>&1 || true; } | sed -n "s/^$1: *//p" | head -1 | tr -d '\r'; }
in_fastbootd() { [ "$(getvar is-userspace)" = yes ]; }

wait_fastboot() {
  local n
  for _ in $(seq 1 "${WAIT_S:-90}"); do
    n=$(fb devices 2>/dev/null | grep -c . || true)
    [ "$n" = 1 ] && return 0
    [ "$n" -gt 1 ] && die "More than one fastboot device is connected. Leave only the R1."
    sleep 1
  done
  die "No fastboot device showed up. Run flash/r1_usb.py --fastboot first, then plug in the powered-off R1."
}

# Bootloader fastboot of an R1, nothing else.
need_r1_bootloader() {
  wait_fastboot
  if in_fastbootd; then fb reboot bootloader; sleep "${SETTLE_S:-5}"; wait_fastboot; fi
  local p; p=$(getvar product)
  [ "$p" = "$R1_PRODUCT" ] || die "This device is \"$p\", not an R1. Stopped."
}

# The R1 can come up on the other slot after a reboot (seen right after unlocking).
# fastbootd's partition commands rewrite the table of BOTH slots, so check before every one of them.
need_slot() {
  local now; now=$(getvar current-slot)
  [ "$now" = "$1" ] || die "The R1 is on slot \"$now\", not \"$1\". Stopped; the partition table was not changed."
}

# Erasing needs the exact phrase, typed or passed on purpose. There is no blanket --yes.
confirm_erase() {
  say "$1"
  local a="${R1_ERASE_OK:-}"
  [ -n "$a" ] || read -r -p "This erases the R1 and cannot be undone. Type \"ERASE R1\" to go on: " a
  [ "$a" = "ERASE R1" ] || die "Cancelled. Nothing was changed."
}

# Copies a vbmeta image with AVB flags (big-endian u32 at byte 120) set to 3: verification off.
vbmeta_disabled() {
  local dst; dst="$OUT/$(basename "$1" .img)-noverify.img"; mkdir -p "$OUT"
  [ "$(head -c 4 "$1")" = AVB0 ] || die "$1 is not a vbmeta image"
  cp "$1" "$dst"; printf '\000\000\000\003' | dd of="$dst" bs=1 seek=120 count=4 conv=notrunc 2>/dev/null
  echo "$dst"
}
