#!/system/bin/sh
# R1 Agent 0: after every boot, keep the app out of Doze and background restrictions so uploads
# and the reply poll keep going with the screen off, switch off the delayed lock that wakes the
# screen, and load the double-tap-to-wake kernel module. service.log next to this file has the
# results.
MODDIR=${0%/*}
LOG=$MODDIR/service.log
PKG=dev.r1reborn.agent0
A11Y=$PKG/$PKG.hw.SideKeyAccessibilityService
DT2W_KO=$MODDIR/r1_dt2w.ko
DT2W_KERNEL=4.19.191-g6d50255ed13e
DT2W_TRYING=$MODDIR/dt2w.trying    # written before loading, removed after 60 s of stable running
DT2W_OFF=$MODDIR/dt2w.disable      # create this file to stop loading the module

# system services refuse file descriptors under /data/adb, so command output goes to /dev/null.
run() {
  "$@" </dev/null >/dev/null 2>&1
  echo "$? $*" >>"$LOG"
}

# Double tap to wake (devices/rabbit-r1/flash/dt2w). If the R1 crashed or hung within 60 s of the last load, the
# "trying" file is still there: do not load again until someone deletes it.
dt2w_load() {
  if [ ! -f "$DT2W_KO" ]; then echo "dt2w: no r1_dt2w.ko" >>"$LOG"; return; fi
  if [ -e "$DT2W_OFF" ]; then echo "dt2w: off ($DT2W_OFF)" >>"$LOG"; return; fi
  if [ -e "$DT2W_TRYING" ]; then
    echo "dt2w: NOT loaded: the last load ($(cat "$DT2W_TRYING")) did not run 60 s; delete $DT2W_TRYING to try again" >>"$LOG"
    return
  fi
  if [ "$(uname -r)" != "$DT2W_KERNEL" ]; then echo "dt2w: NOT loaded: kernel $(uname -r)" >>"$LOG"; return; fi
  if grep -q '^r1_dt2w ' /proc/modules; then echo "dt2w: already loaded" >>"$LOG"; return; fi
  date > "$DT2W_TRYING"
  sync
  if insmod "$DT2W_KO" </dev/null >>"$LOG" 2>&1; then
    echo "dt2w: loaded; $(dmesg | grep 'r1_dt2w: ready' | tail -1)" >>"$LOG"
    (
      sleep 60
      if grep -q '^r1_dt2w ' /proc/modules; then
        rm -f "$DT2W_TRYING"
        sync
        echo "dt2w: stable for 60 s" >>"$LOG"
      fi
    ) &
  else
    echo "dt2w: insmod failed: $(dmesg | grep 'r1_dt2w:' | tail -2 | tr '\n' ' ')" >>"$LOG"
    rm -f "$DT2W_TRYING"
    sync
  fi
}

(
  until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
  sleep 5
  echo "== boot $(date)" >"$LOG"
  # With no lock screen, LineageOS still runs its delayed lock 5 s after a screen timeout, and that
  # turns the screen back on by itself (SystemUI "BOUNCER_DOZING"), again and again. No delay = no
  # delayed lock. Needed with or without the app.
  run settings put secure lock_screen_lock_after_timeout 0
  if pm path "$PKG" >/dev/null 2>&1; then
    run dumpsys deviceidle whitelist +$PKG
    run cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow
    run cmd appops set $PKG RUN_IN_BACKGROUND allow
    # The side-button accessibility service, switched on if it is not yet.
    cur=$(settings get secure enabled_accessibility_services 2>/dev/null)
    case ":$cur:" in
      *":$A11Y:"*) ;;
      *)
        if [ -z "$cur" ] || [ "$cur" = "null" ]; then new=$A11Y; else new=$cur:$A11Y; fi
        run settings put secure enabled_accessibility_services "$new"
        run settings put secure accessibility_enabled 1
        ;;
    esac
  else
    echo "app not installed" >>"$LOG"
  fi
  # Which keylayout won, for debugging the side button.
  dumpsys input | grep -E 'KeyLayoutFile: .*mtk-kpd' >>"$LOG"
  dt2w_load
) &
