#!/usr/bin/env bash
# Unlocks the R1's bootloader. ERASES the R1.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
need_r1_bootloader
[ "$(getvar unlocked)" = yes ] && { say "Already unlocked; nothing to do."; exit 0; }
ab=$({ fb flashing get_unlock_ability 2>&1 || true; } | sed -n 's/.*unlock_ability = *//p' | head -1 | tr -d '\r')
[ -n "$ab" ] && [ "$ab" != 0 ] || die "Unlocking is not allowed yet (unlock_ability=${ab:-none}). Turn bootloader unlock on again in the Rabbithole."
confirm_erase "Unlock the bootloader"
say "If the R1's screen asks for confirmation, confirm with the side button."
fb flashing unlock
wait_fastboot
[ "$(getvar unlocked)" = yes ] || die "It does not show as unlocked yet. Look at the R1's screen."
say "Rebooting once: the R1 may switch slots after unlocking, and only a reading after the reboot is reliable"
fb reboot bootloader; sleep "${SETTLE_S:-5}"; need_r1_bootloader
say "Unlocked; the current slot is $(getvar current-slot). Next: flash/flash-gsi.sh"
