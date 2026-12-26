#!/usr/bin/env bash
# Grows /data to the whole userdata partition. The stock empty userdata image is only 3 GB and the
# LineageOS GSI does not grow it by itself. Online and non-destructive; run once after flashing.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
adbd wait-for-device; adbd root >/dev/null 2>&1 || true; sleep 2; adbd wait-for-device
DEV=$(adbd shell "grep ' /data ' /proc/mounts" | cut -d' ' -f1 | head -1); [[ "$DEV" == /dev/block/dm-* ]] || die "Cannot find the device behind /data: $DEV"
adbd shell "resize2fs $DEV" 2>&1 | tail -1; adbd shell sync
say "Free space: $(adbd shell 'stat -f -c "%a %S" /data' | awk '{printf "%.0f GB", $1*$2/1e9}')"
