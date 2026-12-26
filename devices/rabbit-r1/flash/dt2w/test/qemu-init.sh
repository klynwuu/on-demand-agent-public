#!/bin/sh
# SPDX-License-Identifier: GPL-2.0
# /init of the QEMU test system: loads fake_hyn and r1_dt2w and plays screen-offs and touches.
# Every check prints PASS or FAIL; the last line is "RESULT ok" or "RESULT failed".
mount -t proc p /proc
mount -t sysfs s /sys
mount -t devtmpfs d /dev 2>/dev/null
mount -t debugfs d /sys/kernel/debug
echo 4 > /proc/sys/kernel/printk
dmesg -c > /dev/null    # the kernel log check at the end looks only at what the test caused

F=/sys/module/fake_hyn/parameters
D=/sys/module/r1_dt2w/parameters
FAILS=0
ok() { echo "PASS $*"; }
bad() { echo "FAIL $*"; FAILS=$((FAILS + 1)); }
# has <file> <text>...: every text must be in the file's content
has() {
	f=$1; shift; s=$(cat "$f")
	for want in "$@"; do
		case " $s " in *" $want "*) ;; *) bad "$f: want '$want' in: $s"; return 1;; esac
	done
	return 0
}
check() { name=$1; shift; has "$@" && ok "$name"; }
cmd() { echo "$1" > $F/cmd; }
tap() { cmd "d $1 $2; w 60; u"; }
doubles() { sed -n 's/.*doubles=\([0-9]*\).*/\1/p' $D/status; }
# wakeups seen on r1-dt2w's evdev node (KEY_WAKEUP = 0x8f, value 1)
wakeups() { hexdump -v -e '24/1 "%02x" "\n"' /tmp/ev 2>/dev/null | grep -c '01008f0001000000$'; }

insmod /fake_hyn.ko || bad "insmod fake_hyn"
insmod /r1_dt2w.ko && ok "r1_dt2w loads" || bad "insmod r1_dt2w"
check "status after load" $D/status ready=1 enabled=1 alive=0 owed=0 wake=0
grep -q 'hyn_suspend+0x3c' /sys/kernel/debug/kprobes/list && grep -q 'hyn_suspend+0x4c' /sys/kernel/debug/kprobes/list \
	&& grep -q 'hyn_resume+0x0' /sys/kernel/debug/kprobes/list && ok "3 kprobes listed" || bad "kprobes: $(cat /sys/kernel/debug/kprobes/list)"

EV=
for i in /sys/class/input/input*; do [ "$(cat $i/name)" = r1-dt2w ] && EV=/dev/input/$(ls $i | grep '^event'); done
[ -n "$EV" ] && ok "r1-dt2w input device $EV" || bad "no r1-dt2w input device"
cat "$EV" > /tmp/ev &
CATPID=$!

echo "== screen off keeps the touch IRQ on"
echo off > $F/screen
check "suspend skipped disable_irq and deep sleep" $F/state depth=0 wake_depth=1 flag=1 deep_sleeps=0 och_s=1 esd_s=1
check "dt2w state while off" $D/status alive=1 owed=1 wake=1 kept=1 sleeps_skipped=1
cmd irq
check "touch IRQ is handled while off" $F/state irqs=1

echo "== double tap"
tap 100 100; cmd "w 150"; tap 104 98; cmd "w 50"
[ "$(doubles)" = 1 ] && ok "double tap recognised" || bad "doubles=$(doubles)"
[ "$(wakeups)" = 1 ] && ok "KEY_WAKEUP reached evdev" || bad "wakeups=$(wakeups)"
dmesg | grep -q 'double tap: KEY_WAKEUP sent' && ok "log line" || bad "no log line"

echo "== screen on pays the disable back"
echo on > $F/screen
check "resume balanced" $F/state depth=0 wake_depth=0 flag=0 resets=1
check "dt2w state while on" $D/status alive=0 owed=0 wake=0
tap 100 100; cmd "w 150"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = 1 ] && ok "no wake while the screen is on" || bad "doubles=$(doubles) with screen on"

echo "== gestures that must not wake"
echo off > $F/screen
n=$(doubles)
cmd "w 1100"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "single tap" || bad "single tap woke"
cmd "d 100 100; w 400; u; w 100"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "long press + tap" || bad "long press woke"
cmd "d 100 100; w 20; d 140 100; w 20; d 200 100; u; w 100"; tap 200 100; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "swipe + tap" || bad "swipe woke"
cmd "d2 100 100 200 200; w 60; u; w 100"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "two-finger tap + tap" || bad "two fingers woke"
tap 100 100; cmd "w 600"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "taps 600 ms apart" || bad "slow taps woke"
tap 50 50; cmd "w 100"; tap 300 500; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "taps far apart" || bad "distant taps woke"
cmd "d 100 100; w 60; d 160 100; u; w 100"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $n ] && ok "moving tap + tap" || bad "moving tap woke"

echo "== a lift whose touch was missed counts as tap 1"
cmd "u; w 150"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $((n + 1)) ] && ok "lost touch + tap" || bad "lost touch: doubles=$(doubles)"
echo 0 > $D/loose_first
cmd "u; w 150"; tap 100 100; cmd "w 1100"
[ "$(doubles)" = $((n + 1)) ] && ok "loose_first=0 ignores it" || bad "loose_first=0 woke"
echo 1 > $D/loose_first
echo on > $F/screen
check "balanced after gestures" $F/state depth=0 wake_depth=0 flag=0

echo "== enabled=0 while the screen is off"
echo off > $F/screen
echo 0 > $D/enabled
check "IRQ disabled again, no wake" $F/state depth=1 wake_depth=0 flag=1
check "dt2w idle" $D/status enabled=0 alive=0 owed=0 wake=0
n=$(doubles); tap 100 100; cmd "w 150"; tap 100 100; cmd "w 300"
[ "$(doubles)" = $n ] && ok "no wake after enabled=0" || bad "woke after enabled=0"
echo on > $F/screen
check "resume after enabled=0" $F/state depth=0 wake_depth=0 flag=0

echo "== enabled=0: driver behaves as before"
sleeps=$(sed -n 's/.*deep_sleeps=\([0-9]*\).*/\1/p' $F/state)
echo off > $F/screen
check "plain suspend" $F/state depth=1 wake_depth=0 flag=1 deep_sleeps=$((sleeps + 1))
cmd irq
check "IRQ really off" $F/state irqs=1
echo on > $F/screen
check "plain resume" $F/state depth=0 flag=0
echo 1 > $D/enabled

echo "== rmmod while the screen is off"
echo off > $F/screen
rmmod r1_dt2w && ok "rmmod" || bad "rmmod"
check "IRQ disabled at unload" $F/state depth=1 wake_depth=0 flag=1
echo on > $F/screen
check "resume after unload" $F/state depth=0 wake_depth=0 flag=0
insmod /r1_dt2w.ko enabled=0 && check "load with enabled=0" $D/status ready=1 enabled=0 || bad "reload"
echo 1 > $D/enabled
kill $CATPID 2>/dev/null

echo "== stress: screen, enabled and taps at the same time"
( i=0; while [ $i -lt 150 ]; do echo off > $F/screen; echo on > $F/screen; i=$((i + 1)); done ) &
P1=$!
( i=0; while [ $i -lt 300 ]; do echo 0 > $D/enabled; echo 1 > $D/enabled; i=$((i + 1)); done ) &
P2=$!
( i=0; while [ $i -lt 200 ]; do echo "d 10 10; u; irq" > $F/cmd; i=$((i + 1)); done ) &
P3=$!
wait $P1 $P2 $P3
check "balanced after stress" $F/state depth=0 wake_depth=0 flag=0
check "dt2w idle after stress" $D/status alive=0 owed=0 wake=0
( i=0; while [ $i -lt 100 ]; do echo off > $F/screen; echo on > $F/screen; i=$((i + 1)); done ) &
P1=$!
( i=0; while [ $i -lt 20 ]; do rmmod r1_dt2w; insmod /r1_dt2w.ko; i=$((i + 1)); done ) &
P2=$!
wait $P1 $P2
check "balanced after load/unload stress" $F/state depth=0 wake_depth=0 flag=0

echo "== a kernel with other code is refused"
rmmod r1_dt2w; rmmod fake_hyn
insmod /fake_hyn_bad.ko || bad "insmod fake_hyn_bad"
insmod /r1_dt2w.ko 2>/dev/null && bad "loaded on other code" || ok "refused other code"
dmesg | grep -q 'hyn_suspend+0x64 is' && ok "refusal names the instruction" || bad "no refusal message"
rmmod fake_hyn_bad
insmod /r1_dt2w.ko 2>/dev/null && bad "loaded without a touch driver" || ok "refused without touch driver"

echo "== kernel log"
# lockdep switches itself off after its first report; then "no warnings" would prove little
grep -qE 'debug_locks: +1' /proc/lockdep_stats && ok "lock checking still on" || bad "lock checking is off"
if dmesg | grep -E 'WARNING|BUG|Unbalanced|lockdep|sleeping function|KASAN|Oops|INFO: '; then
	bad "kernel complained (above)"
else
	ok "no warnings in the kernel log"
fi
dmesg | grep -E 'r1_dt2w|fake_hyn' | head -20

[ $FAILS = 0 ] && echo "RESULT ok" || echo "RESULT failed ($FAILS)"
echo o > /proc/sysrq-trigger
poweroff -f
