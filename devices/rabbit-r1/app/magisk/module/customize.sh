# Android looks for keylayouts in /product, /system_ext, /odm and /vendor before /system.
# If one of those already has its own mtk-kpd.kl, overlay that copy as well, or ours is not used.
# (Idea from robotOS, MIT; see NOTICE.)
for part in product system_ext vendor odm; do
  if [ -f "/$part/usr/keylayout/mtk-kpd.kl" ]; then
    mkdir -p "$MODPATH/system/$part/usr/keylayout"
    cp "$MODPATH/system/usr/keylayout/mtk-kpd.kl" "$MODPATH/system/$part/usr/keylayout/"
    ui_print "- also overriding /$part/usr/keylayout/mtk-kpd.kl"
  fi
done
set_perm_recursive "$MODPATH/system/usr/keylayout" 0 0 0755 0644
set_perm_recursive "$MODPATH/system/etc/permissions" 0 0 0755 0644
