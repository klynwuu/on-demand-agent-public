#!/bin/sh
# SPDX-License-Identifier: GPL-2.0
# Builds r1_dt2w.ko for the Rabbit R1, inside Docker. Nothing is installed on the Mac.
#
#   devices/rabbit-r1/flash/dt2w/build.sh          build, check, and copy to devices/rabbit-r1/app/magisk/module/r1_dt2w.ko
#   devices/rabbit-r1/flash/dt2w/build.sh --test   the same, then the QEMU test (builds a test kernel: 10+ min once)
#
# Kernel source and build trees stay in the Docker volume r1-dt2w-work (about 4 GB with the test kernel).
# "docker volume rm r1-dt2w-work" frees the space; the next build fetches the source again.
set -eu

IMAGE=r1-dt2w-build:local
VOLUME=r1-dt2w-work
KSRC_URL=https://github.com/rabbit-hmi-oss/android_kernel_rabbit_mt6765
KSRC_REV=8167c8c1087f057d2ef302fc93b47554291687ec    # branch r1
RELEASE=4.19.191-g6d50255ed13e                       # uname -r on the R1
KMAKE="make ARCH=arm64 LLVM=1 LLVM_IAS=1 CROSS_COMPILE=aarch64-linux-gnu- HOSTCC=clang HOSTCXX=clang++"

if [ "${1:-}" != --inside ]; then
	HERE=$(cd "$(dirname "$0")" && pwd)
	DEV=$(cd "$HERE/../.." && pwd)                 # devices/rabbit-r1
	FW=${R1_FIRMWARE_DIR:-$DEV/firmware}          # as in flash/lib.sh
	docker build -q -t "$IMAGE" "$HERE" >/dev/null
	# Rabbit's boot.img (firmware/stock/, docs/hardware/rabbit-r1.md), when present, is the reference for CRCs and code.
	if [ -f "$FW/stock/boot.img" ]; then
		exec docker run --rm -v "$VOLUME:/work" -v "$HERE:/src:ro" -v "$DEV/app/magisk/module:/out" \
			-v "$FW/stock/boot.img:/boot.img:ro" "$IMAGE" sh /src/build.sh --inside "$@"
	fi
	exec docker run --rm -v "$VOLUME:/work" -v "$HERE:/src:ro" -v "$DEV/app/magisk/module:/out" \
		"$IMAGE" sh /src/build.sh --inside "$@"
fi
shift
J=$(nproc)

echo "== kernel source"
if [ ! -d /work/ksrc/.git ]; then
	git init -q /work/ksrc
	git -C /work/ksrc fetch -q --depth 1 "$KSRC_URL" "$KSRC_REV"
	git -C /work/ksrc checkout -q FETCH_HEAD
fi
[ "$(git -C /work/ksrc rev-parse HEAD)" = "$KSRC_REV" ] || { echo "wrong kernel source revision" >&2; exit 1; }
# The R1's kernel was built from commit 6d50255ed13e, which is not public; .scmversion gives the
# release string the same suffix. Rabbit's tree also ships an x86 cpio, which the kernel headers
# archive needs: use the container's.
printf '%s' "${RELEASE#4.19.191}" > /work/ksrc/.scmversion
if file /work/ksrc/tools/build/cpio | grep -q x86-64; then
	printf '#!/bin/sh\nexec /bin/cpio "$@"\n' > /work/ksrc/tools/build/cpio
fi

echo "== kernel tree with the R1's configuration"
mkdir -p /work/out
cp /src/kernel/config /work/out/.config
$KMAKE -s -C /work/ksrc O=/work/out olddefconfig 2>/work/olddefconfig.log || { cat /work/olddefconfig.log; exit 1; }
python3 -I - /src/kernel/config /work/out/.config <<'PY'
import re, sys
def opts(p):
    return {m[1]: m[2] for m in re.finditer(r'(?m)^(CONFIG_\w+)=(.*)$', open(p).read())}
a, b = opts(sys.argv[1]), opts(sys.argv[2])
diff = sorted(k for k in set(a) | set(b) if a.get(k) != b.get(k))
if diff:
    sys.exit('the configuration changed in olddefconfig: %s' % diff)
PY
$KMAKE -s -C /work/ksrc O=/work/out -j"$J" modules_prepare
[ "$(cat /work/out/include/config/kernel.release)" = "$RELEASE" ] || { echo "wrong kernel release" >&2; exit 1; }
cp /src/kernel/Module.symvers /work/out/Module.symvers

echo "== module"
rm -rf /work/mod && mkdir /work/mod
cp /src/r1_dt2w.c /src/Makefile /work/mod/
make -s -C /work/mod KDIR=/work/out
llvm-strip --strip-debug /work/mod/r1_dt2w.ko

echo "== checks"
if [ -f /boot.img ]; then
	python3 -I /src/kcheck.py code /boot.img /src/r1_dt2w.c
	python3 -I /src/kcheck.py ko /work/mod/r1_dt2w.ko /src/kernel/Module.symvers /boot.img
else
	echo "(no firmware/stock/boot.img: CRCs come from kernel/Module.symvers only)"
	python3 -I /src/kcheck.py ko /work/mod/r1_dt2w.ko /src/kernel/Module.symvers
fi
modinfo /work/mod/r1_dt2w.ko | grep -E '^(vermagic|license|parm):'
cp /work/mod/r1_dt2w.ko /out/r1_dt2w.ko
echo "wrote devices/rabbit-r1/app/magisk/module/r1_dt2w.ko ($(wc -c < /work/mod/r1_dt2w.ko) bytes, sha256 $(sha256sum /work/mod/r1_dt2w.ko | cut -c1-16))"

if [ "${1:-}" = --test ]; then
	sh /src/test/run.sh
fi
