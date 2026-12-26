#!/system/bin/sh
# Undo service.sh. Output goes to /dev/null for the same reason as there.
PKG=dev.r1reborn.agent0
q() { "$@" </dev/null >/dev/null 2>&1; }
q dumpsys deviceidle whitelist -$PKG
q cmd appops set $PKG RUN_ANY_IN_BACKGROUND default
