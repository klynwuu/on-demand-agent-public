#!/bin/sh
# SPDX-License-Identifier: GPL-2.0
# QEMU test of r1_dt2w, run by "build.sh --test" inside the build container.
# Kernel: the same Rabbit source and R1 configuration, plus a serial console for QEMU's "virt"
# board and lock and atomic-sleep debugging. Touch driver: test/fake_hyn (see fake_hyn_main.c).
set -eu
KMAKE="make ARCH=arm64 LLVM=1 LLVM_IAS=1 CROSS_COMPILE=aarch64-linux-gnu- HOSTCC=clang HOSTCXX=clang++"
J=$(nproc)

echo "== test kernel"
# The R1's configuration plus a serial console for QEMU's board and lock debugging, minus the
# real Hynitron driver: fake_hyn stands in for it, and r1_dt2w must find only one hyn_suspend.
OPTS="-e SERIAL_AMBA_PL011 -e SERIAL_AMBA_PL011_CONSOLE -e DEVTMPFS -e DEBUG_FS -e DEBUG_KERNEL
	-e DEBUG_ATOMIC_SLEEP -e PROVE_LOCKING -e DEBUG_SPINLOCK -d CONFIG_CONFIG_TOUCHSCREEN_HYNITRON_TS"
mkdir -p /work/qemu
{ cat /src/kernel/config; echo "$OPTS"; } > /work/qemu/config.want
if ! cmp -s /work/qemu/config.want /work/qemu/config.base; then
	cp /src/kernel/config /work/qemu/.config
	# shellcheck disable=SC2086
	/work/ksrc/scripts/config --file /work/qemu/.config $OPTS
	$KMAKE -s -C /work/ksrc O=/work/qemu olddefconfig 2>/work/qemu/olddefconfig.log
	grep -q '^CONFIG_CONFIG_TOUCHSCREEN_HYNITRON_TS=y' /work/qemu/.config && { echo "Hynitron driver still on" >&2; exit 1; }
	cp /work/qemu/config.want /work/qemu/config.base
fi
# One Rabbit file trips a warning that Debian's clang treats as an error.
$KMAKE -s -C /work/ksrc O=/work/qemu -j"$J" KCFLAGS=-Wno-error=pointer-to-int-cast Image modules_prepare \
	>/work/qemu/build.log 2>&1 || { grep -E 'error|Error' /work/qemu/build.log | head -20; exit 1; }

echo "== test modules"
rm -rf /work/qtest && mkdir /work/qtest
cp /src/test/Kbuild /src/test/*.c /src/test/*.S /src/r1_dt2w.c /work/qtest/
$KMAKE -s -C /work/qemu M=/work/qtest -j"$J" modules

echo "== initramfs"
R=/work/qroot
rm -rf $R && mkdir -p $R/bin $R/proc $R/sys $R/dev $R/tmp
cp /bin/busybox $R/bin/
for a in sh mount cat echo grep sed sleep insmod rmmod ls hexdump dmesg kill poweroff head; do
	ln -s busybox $R/bin/$a
done
cp /src/test/qemu-init.sh $R/init
chmod 755 $R/init
cp /work/qtest/fake_hyn.ko /work/qtest/fake_hyn_bad.ko /work/qtest/r1_dt2w.ko $R/
(cd $R && find . | cpio -o -H newc --quiet | gzip -1) > /work/qemu/initramfs.gz

echo "== boot"
# These MTK drivers reach for R1 hardware when the kernel starts and crash on QEMU's board.
SKIP=dram_test_init,picachu_init,dvfsrc_opp_init,spmfw_init,BTIF_init,scp_init,mtk_sleep_init
SKIP=$SKIP,_mt_cpufreq_pdrv_init,upower_init,hotplug_cb_init,mcdi_init,log_store_late_init
timeout 1200 qemu-system-aarch64 -M virt,gic-version=3 -cpu cortex-a53 -smp 4 -m 2048 \
	-nographic -no-reboot -nic none -kernel /work/qemu/arch/arm64/boot/Image -initrd /work/qemu/initramfs.gz \
	-append "console=ttyAMA0 rdinit=/init panic=-1 nokaslr initcall_blacklist=$SKIP" > /work/qemu/console.log 2>&1 || true
grep -E '^(PASS|FAIL|RESULT|==)' /work/qemu/console.log || tail -40 /work/qemu/console.log
grep -q '^RESULT ok' /work/qemu/console.log
