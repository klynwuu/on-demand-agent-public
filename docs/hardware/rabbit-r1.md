# Rabbit R1: flashing runbook

How to turn a Rabbit R1 into a device for this project: LineageOS 21 on top of Rabbit's own kernel and
drivers, root with Magisk, then Tailscale and the app.

Status: the procedure follows the steps robotOS used on real devices. The scripts' safety checks and the
order of their writes are tested against a fake fastboot (`devices/rabbit-r1/flash/tests/run.sh`).

Everything here **erases the R1** at least once. Read the whole page, including "When something goes
wrong", before you start.

## What you need

- A Mac. The scripts use macOS tools (`stat -f`, `md5`, `shasum`).
- [Android platform-tools](https://developer.android.com/tools/releases/platform-tools) (`fastboot`, `adb`).
  The scripts look in `$ANDROID_HOME/platform-tools` (default `~/Library/Android/sdk`); set `FASTBOOT` and
  `ADB` to use other copies.
- libusb for `flash/r1_usb.py`: `brew install libusb`, or set `R1_LIBUSB` to the library's path.
- Python 3 (standard library only).
- A USB cable straight from the Mac to the R1, not through a hub or dock.

## Before you start

- [ ] Recordings, photos and notes you want to keep are exported from the R1. Unlocking and flashing both erase it.
- [ ] The R1 is well charged.
- [ ] The Rabbithole page and any web flashing tool are closed in your browser (they hold the USB device).
- [ ] You agree, this time, to erase and unlock this R1.

## Firmware

Download these yourself and put them in `devices/rabbit-r1/firmware/` (git-ignored, never committed). To
keep them elsewhere, set `R1_FIRMWARE_DIR` to that folder; every script and `dt2w/build.sh` use it.

| File | Source | Check |
|---|---|---|
| `lineage-21.0-20261109-UNOFFICIAL-arm64_bvN.img.gz` | [SourceForge, andyyan-gsi](https://sourceforge.net/projects/andyyan-gsi/files/lineage-21-pre-qpr2-td/) | MD5 `4955f8dcb2e8cd11428c4f131902de71` (`flash-gsi.sh` checks it) |
| `rabbit_OS_v0.8.293.zip` | [rabbit-hmi-oss/firmware](https://github.com/rabbit-hmi-oss/firmware/releases/download/v0.8.293/rabbit_OS_v0.8.293.zip) | SHA-256 `f6c28b221a91055ec5e44ab0ac0ee59c7e6b52fac12ad08f2bb23c8f0551c6c0` (Rabbit publishes no checksum; this is of a complete download) |
| `Magisk-v31.1.apk` | [Magisk v31.1](https://github.com/topjohnwu/Magisk/releases/download/v31.1/Magisk-v31.1.apk) | SHA-256 `89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7a715b7f8d7c26ac6e7` (`root.sh` checks it) |
| `tailscale-android-universal-1.106.5.apk` | [Tailscale](https://pkgs.tailscale.com/stable/tailscale-android-universal-1.106.5.apk) | SHA-256 `ce73d191002a293c4587c6aaf54574f321b37728b6ce491bcee6bfaeb9f98dfe` |

Unpack the stock images the scripts need into `firmware/stock/`:

```bash
cd devices/rabbit-r1
unzip -j firmware/rabbit_OS_v0.8.293.zip '*/boot.img' '*/dtbo.img' '*/lk.img' '*/super.img' '*/userdata.img' '*/vbmeta*.img' -d firmware/stock
```

The scripts write their own files (unpacked system image, patched boot images, device information, the
NV backup) under `firmware/out/` and `firmware/backup/`. Some of them identify your device:
`firmware/out/getvar-before.txt` (the output of `fastboot getvar all`, with the serial number), the NV backup
in `firmware/backup/<date>/` (`nvram.img`, `nvdata.img`, `nvcfg.img`, `protect1.img`, `protect2.img`, `proinfo.img`: the IMEI
and the radio calibration), and the boot images in `firmware/out/`. Keep them private: **never commit them, and never attach
them, or paste their contents, to an issue or a chat**, even when asking for help. The repository's
`.gitignore` covers `firmware/`, `getvar-before.txt` and `*.img`; if you set `R1_FIRMWARE_DIR` to a folder
inside a repository of your own, ignore it there too.

## Steps

Every time you need fastboot it is the same: switch the R1 off, unplug it, run this, then plug it in.

```bash
python3 devices/rabbit-r1/flash/r1_usb.py --fastboot
```

Run the scripts from the repository root (paths below are under `devices/rabbit-r1/`).

| # | What | Command | Erases? |
|---|---|---|---|
| 1 | Unlock the bootloader | `flash/unlock.sh` | **yes** |
| 2 | Check that it is unlocked | `python3 flash/r1_usb.py --check` | no |
| 3 | Flash LineageOS 21, keeping Rabbit's kernel and drivers | `flash/flash-gsi.sh` | **yes** |
| 4 | Grow the data partition from 3 GB to the whole storage | `flash/grow-data.sh` | no |
| 4b | Join Wi-Fi (adb works out of the box after flashing) | on the R1 | no |
| 5 | Back up the IMEI and radio calibration partitions | `flash/backup-nv.sh` | no |
| 6 | Root with Magisk | `flash/root.sh` | no |
| 7 | Install Tailscale and sign in | on the R1 | no |
| 7b | Make Tailscale connect at boot: turn on "Always-on VPN" (do **not** tick "Block connections without VPN") and set its battery use to unrestricted | the R1's system settings | no |
| 8 | On the Mac, open a tailnet-only address for the bridge (this changes your Tailscale setup: decide first) | `tailscale serve`, see `bridge/README.md` | no |
| 9 | Install the release app (`app-release.apk`) and the side-button Magisk module (`flash/install-module.sh`), push the configuration | see `devices/rabbit-r1/app/README.md` | no |
| 10 | Check the hardware | the hardware checklist in `devices/rabbit-r1/app/README.md` | no |

Steps 1 and 3 start from fastboot; steps 4 to 6 need the R1 running with USB debugging.

`unlock.sh`, `flash-gsi.sh` and `flash-baseline.sh` only continue after you type `ERASE R1` (or pass it on
purpose as `R1_ERASE_OK="ERASE R1"`), and they refuse any device that is not an R1 (fastboot product
`k65v1_64_bsp`). There is no blanket `--yes`.

**Check after step 6:** `adb -d shell getprop ro.build.version.release` prints `14`, and Magisk opens on the R1.

## Known behaviour

- **The R1 can switch slots by itself.** After unlocking and rebooting, it may come up on the other slot
  (for example `b` → `a`). fastbootd's partition commands rewrite the partition table of **both** slots, so a
  command run for the wrong slot can break the other one. The scripts read the slot again before every
  partition-table change and stop when it moved; `unlock.sh` reboots once so the slot it reports is the real one.
- **Magisk 31 right after rooting:** `magisk --install-module` reports "Incomplete Magisk install".
  `flash/install-module.sh` completes Magisk's tool files from the same APK first, then installs the module.
- **Magisk 31 does not ask for root.** Open Magisk → Superuser and switch on Agent 0 yourself.
- **The stock launcher and music app crash** on LineageOS because Rabbit's drivers do not declare the app
  widgets feature. The side-button Magisk module (v0.2.0 and later) adds that declaration. Do not disable the
  stock launcher: the system UI depends on it.

## When something goes wrong

| Symptom | What to do |
|---|---|
| Plugged in, but it boots instead of entering fastboot | The window was missed. Switch off, unplug and try again |
| The partition table is broken, or `system_<slot>` cannot be found | If the R1 is on slot `a` and its bootloader matches v0.8.293, run `flash/flash-baseline.sh` (erases), then `flash/flash-gsi.sh` again. Otherwise use the official flashing tool (below) |
| fastbootd was not reached | Data is erased, the system is not replaced yet. Enter fastboot again and rerun `flash/flash-gsi.sh`; if that fails, go back to stock |
| It keeps rebooting | Switch off, enter fastboot again and rerun `flash/flash-gsi.sh`. The preloader was never touched, so the fastboot entry is still there |
| It does not boot after rooting | Enter fastboot and flash `firmware/out/boot_<slot>-unpatched.img` back to that boot partition |
| The camera is not found at all | Kernel and driver versions do not match. Go back to stock and start again |

`flash-baseline.sh` writes rabbitOS v0.8.293's boot, dtbo and super to slot `a` only, and only when the
bootloader on slot `a` is the one that shipped with that firmware.

## Back to rabbitOS

Use the official tool at https://rabbit-hmi-oss.github.io/flashing and choose "Flash Stock ROM". It writes
the whole stock system and locks the bootloader again. It also erases the R1. The warranty is not restored.

## Partitions that are never touched

preloader, lk, nvram, nvdata, nvcfg, protect1/2, proinfo, seccfg, frp, md1img. The tests check this.

## Credits

The flashing order, partition choices and parts of the scripts are adapted from
[robotOS](https://github.com/windoze95/robotOS) (MIT). See `devices/rabbit-r1/flash/NOTICE`.
