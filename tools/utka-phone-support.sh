#!/system/bin/sh
set -eu
PATH=/system/bin
stock=/product/etc/sysconfig/google.xml
dir=/data/adb/utka-phone-support
lib=com.google.android.dialer.support
jar=/product/framework/$lib.jar
feature=com.google.android.apps.dialer.SUPPORTED
[ -s "$stock" ] && [ -s "$jar" ] && [ -d "$dir" ] || exit 0
case "$(getprop debug.utkagpatch.block)" in all|*p*) exit 0;; esac
[ ! -e "$dir/disable" ] || exit 0
grep -Fq "$lib" "$stock" && exit 0
grep -Fq "$feature" "$stock" && exit 0
[ "$(grep -Ec '^[[:space:]]*</(config|permissions)>[[:space:]]*$' "$stock")" = 1 ] || exit 0
tmp="$dir/google.new"
umask 077
sed -E '/^[[:space:]]*<\/(config|permissions)>[[:space:]]*$/i\
    <library name="com.google.android.dialer.support" file="/product/framework/com.google.android.dialer.support.jar" />\
    <feature name="com.google.android.apps.dialer.SUPPORTED" />' "$stock" > "$tmp"
grep -Fq "$jar" "$tmp" && grep -Fq "$feature" "$tmp" || exit 1
chmod 644 "$tmp"
chcon u:object_r:system_file:s0 "$tmp"
mv -f "$tmp" "$dir/google.xml"
[ "${1:-}" != check ] || exit 0
mount -o bind "$dir/google.xml" "$stock"
