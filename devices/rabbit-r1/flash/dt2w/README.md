# r1_dt2w: double tap to wake for the Rabbit R1

A small Linux kernel module. When the R1's screen is off, two quick taps on it turn it on.

It works only with the kernel the R1 ships with (`uname -r` is `4.19.191-g6d50255ed13e`) and its
Hynitron touch driver. The Magisk module in `devices/rabbit-r1/app/magisk/` carries the built file
(`r1_dt2w.ko`) and loads it at every boot.

## What it does

Normally, when the screen goes off, the touch driver (`hyn_suspend`) switches off the touch
interrupt and puts the touch chip into deep sleep. The chip then sees nothing.

The module changes two steps of `hyn_suspend` with kprobes:

| Place | Normal | With the module |
|---|---|---|
| `hyn_suspend+0x3c`, `disable_irq(touch IRQ)` | interrupt off | interrupt stays on and may wake the system |
| `hyn_suspend+0x4c`, `hyn_enter_deep_sleep()` | chip sleeps | chip stays awake |
| `hyn_resume`, at the start | - | the skipped `disable_irq` is done now, so the driver's own `enable_irq` stays balanced |

While the screen is off, the module reads the touch events (`mtk-tpd`) and looks for a double tap:

- each touch lasts at most `tap_ms` (250 ms) and moves at most `move_pct` (8%) of the screen width;
- the second touch starts at most `gap_ms` (350 ms) after the first lift, at most `dist_pct` (20%)
  of the screen width away;
- only one finger.

On the second lift it sends `KEY_WAKEUP` from its own input device `r1-dt2w`. Android turns the
screen on. Single taps, long presses, swipes and two-finger touches do nothing. The taps never
reach the app, so they cannot start or change a recording.

Before it changes anything, the module compares every instruction of `hyn_suspend` and
`hyn_resume` with a copy taken from Rabbit's kernel. If one differs, it does not load.

## Switch it off

| What | How (as root) |
|---|---|
| Off now, back to the original behaviour | `echo 0 > /sys/module/r1_dt2w/parameters/enabled` |
| On again | `echo 1 > /sys/module/r1_dt2w/parameters/enabled` |
| Unload now | `rmmod r1_dt2w` |
| Never load at boot | `touch /data/adb/modules/r1_agent0/dt2w.disable` |

With `enabled=0` or after `rmmod`, the next screen-off works exactly as without the module. If the
screen is off at that moment, the touch chip stays awake until the next screen-on; nothing else
changes.

## Settings and state

All in `/sys/module/r1_dt2w/parameters/`:

| File | Meaning |
|---|---|
| `enabled` | 1 = on (default), 0 = off |
| `tap_ms`, `gap_ms`, `move_pct`, `dist_pct` | the limits above |
| `loose_first` | 1 (default): a lift whose touch-down was lost while the system woke up counts as the first tap, if the screen was quiet for 1 s before |
| `debug` | 1 = log every tap decision |
| `status` | read only: `ready`, `alive` (watching for taps now), `owed` (one `disable_irq` to repay), counters `kept`, `sleeps_skipped`, `taps`, `doubles`, `lost_downs`, `bad_irq` |

Log lines start with `r1_dt2w:` (`dmesg | grep r1_dt2w`). `ready: touch IRQ …` after loading and
`double tap: KEY_WAKEUP sent` on every wake. The Magisk module writes its own lines, starting with
`dt2w:`, to `/data/adb/modules/r1_agent0/service.log`.

## Loading at boot

`devices/rabbit-r1/app/magisk/module/service.sh` loads the module after Android has started, and only when
`uname -r` matches. Before `insmod` it writes `dt2w.trying` next to itself (with `sync`) and
deletes it after 60 s of running. If the R1 crashed or was restarted in those 60 s, the file is
still there at the next boot: the module is not loaded, and `service.log` says why. Delete the
file to try again.

## Build

Needs Docker, nothing else on the Mac. From the repository root:

```bash
devices/rabbit-r1/flash/dt2w/build.sh            # about 2 min the first time
devices/rabbit-r1/flash/dt2w/build.sh --test     # also the QEMU test below; builds a second kernel the first time
```

It writes `devices/rabbit-r1/app/magisk/module/r1_dt2w.ko`. Then `cd devices/rabbit-r1/app && sh magisk/pack.sh`
makes the Magisk zip.

In the container (`Dockerfile`: Debian 11 with clang 11.0.1, the compiler of Rabbit's kernel),
`build.sh`:

1. fetches Rabbit's kernel source (`rabbit-hmi-oss/android_kernel_rabbit_mt6765`, a fixed
   commit) into the Docker volume `r1-dt2w-work`. `docker volume rm r1-dt2w-work` frees the space;
2. prepares it with `kernel/config`, the R1's own `/proc/config.gz`, and stops if `olddefconfig`
   changes any option;
3. builds the module, removes the debug information;
4. checks the result (below).

## Where the symbol versions (CRCs) come from

The R1's kernel checks a CRC for each kernel function a module uses. Rabbit did not publish the
exact commit of the R1's kernel (`6d50255ed13e`), so the CRCs are read from the kernel itself:

- `kcheck.py symvers boot.img` reads the export table and CRC table out of the kernel in Rabbit's
  `boot.img` (`devices/rabbit-r1/firmware/stock/boot.img`, see `docs/hardware/rabbit-r1.md`).
  `kernel/Module.symvers` is the part of it this module needs.
- Checked against all ten vendor modules of the R1 (938 CRCs, all equal) and against a full build
  of the public source with `kernel/config` (12168 CRCs, all equal). So the structures the module
  uses have the same layout as in the R1's kernel.

`build.sh` runs, when `firmware/stock/boot.img` is present (`R1_FIRMWARE_DIR` moves the firmware folder):

- `kcheck.py code`: the code tables in `r1_dt2w.c` are the bytes of `hyn_suspend` and
  `hyn_resume` in the kernel, and the probed instructions call `disable_irq` and
  `hyn_enter_deep_sleep`;
- `kcheck.py ko`: version string, `struct module` size, each imported symbol's CRC against the
  kernel, no unknown section, only relocation types the arm64 loader handles.

## Test

`test/` builds a kernel from the same source and configuration (plus a QEMU serial console and lock
debugging), a fake touch driver (`fake_hyn`: `hyn_suspend` and `hyn_resume` instruction for
instruction like the R1's, a fake `mtk-tpd` and a fake touch interrupt) and plays screen-offs,
taps, swipes, `enabled` changes and unloads in QEMU (`test/qemu-init.sh`). It does not test the
real touch chip, the real interrupt controller or system suspend.
