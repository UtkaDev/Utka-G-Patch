#!/system/bin/sh
# Only a compact feature mask and time of an explicit toggle survive the process.
set -u
umask 077
D=/data/adb/utka-guard
P=/data/adb/utka-pixel-audio
B=/data/adb/post-fs-data.d/utka-guard.sh
W=/data/adb/service.d/utka-guard.sh
KEY=debug.utkagpatch.block

features() {
    case "$1" in
      com.android.systemui) echo cif;;
      com.android.launcher|com.oplus.launcher|net.oneplus.launcher) echo dwsf;;
      com.google.android.googlequicksearchbox|com.google.android.googlequicksearchbox:googleapp) echo ctf;;
      com.google.android.dialer) echo pf;;
      com.android.settings|com.oplus.camera|com.android.nfc|com.oplus.screenshot) echo af;;
      system_server) echo p;;
      com.google.android.gms|com.google.android.gms.persistent|com.google.android.gms.ui) echo q;;
      dev.utkats) echo all;;
      *) return 1;;
    esac
}
decide() {
    group=$(features "$1") || return 1
    case "$2" in
      [cidwsftpaq]) case "$group" in *"$2"*) echo "$2"; return;; esac;;
    esac
    echo "$group"
}
# The test branch runs no privileged commands and never reads the live state.
if [ "${1:-}" = test ]; then
    decide "$2" "$3"
    exit $?
fi
cd "$D" || exit 1
publish() {
    printf '%s\n' "$1" > mask.new && mv mask.new mask && setprop "$KEY" "$1"
}
restore_font() {
    file=/data/format_unclear/font/Customized-Regular.ttf
    [ -f "$file" ] && [ ! -L "$file" ] || return 0
    case "$(sha256sum "$file" | cut -d' ' -f1)" in
      24e68f58435f485ca9ca5b22a84c5cd623007d982126b8f47dfa4504e779bcd2|d0a87d835a944b8b40d0e82a5651bb59ab97b936a2aeed5946eb57e7b2a3a90a)
        rm -f "$file";;
    esac
}
rollback() {
    old=$(cat mask 2>/dev/null)
    case "$old" in all) return;; esac
    if [ "$1" = all ];then next=all
    else
        next=
        for k in c i d w s f t p a q; do case "$old$1" in *"$k"*) next=$next$k;;esac;done
    fi
    publish "$next" || exit 1
    case "$next" in all|*q*) [ ! -f quick-share/restore ] || sh quick-share/restore;;esac
    case "$next" in all|*f*) restore_font;;esac
    case "$next" in all|*a*) if [ -f "$P/active" ];then sh "$P/control.sh" off;fi;;esac
}
watch() {
    touch watch.lock
    exec <watch.lock
    flock -n 0 || exit 0
    # No crash messages or stack traces are retained.
    (logcat -b events -v brief -T 1 -s am_crash:I am_anr:I </dev/null |
      awk -F, '/am_crash|am_anr/ {print $3;fflush()}' |
      while read -r proc;do
        features "$proc" >/dev/null || continue
        now=$(cut -d. -f1 /proc/uptime)
        first=0; count=0
        if [ -f "count.$proc" ];then read -r first count < "count.$proc";fi
        if [ "$now" -lt "$first" ] || [ $((now-first)) -gt 90 ];then first=$now;count=0;fi
        count=$((count+1))
        if [ "$count" -ge 3 ];then
            last=none
            if [ -s last ];then
                read -r stamp candidate < last
                if [ "$now" -ge "$stamp" ] && [ $((now-stamp)) -lt 180 ];then last=$candidate;fi
            fi
            rollback "$(decide "$proc" "$last")"
            rm -f last
            count=0
        fi
        echo "$first $count" > "count.$proc"
      done) &
    reader=$!
    until [ "$(getprop sys.boot_completed)" = 1 ];do sleep 6;done
    rm -f booting
    if [ -f quick-share/restore ];then
        case "$(cat mask 2>/dev/null)" in
            all|*q*) sh quick-share/restore;;
            *) [ -f quick-share/applied ] || sh quick-share/restore;;
        esac
    fi
    if [ "$(cat mask 2>/dev/null)" = all ] && [ -f "$P/active" ];then sh "$P/control.sh" off;fi
    if [ -f "$P/pending" ] && [ ! -f /data/adb/service.d/utka-pixel-audio.sh ];then
        /system/bin/sh "$P/control.sh" recover
    fi
    while [ -f "$W" ];do
        sleep 60
        if ! pm path dev.utkats </dev/null | grep -q '^package:';then
            sleep 15
            if pm path android </dev/null | grep -q '^package:' && ! pm path dev.utkats </dev/null | grep -q '^package:';then
                rollback all
                rm -f "$B" "$W"
                setprop "$KEY" ""
                break
            fi
        fi
    done
    kill "$reader" 2>/dev/null || :
}
case "$1" in
  boot)
    rm -f count.* last
    failures=$(cat booting 2>/dev/null)
    case "$failures" in 1) echo 2 > booting;; 2) publish all;restore_font;; *) echo 1 > booting;;esac
    setprop "$KEY" "$(cat mask 2>/dev/null)";;
  install)
    mkdir -p /data/adb/post-fs-data.d /data/adb/service.d || exit 1
    printf '#!/system/bin/sh\n/system/bin/sh %s/guard.sh boot\n' "$D" > "$B.new"
    printf '#!/system/bin/sh\n/system/bin/sh %s/guard.sh watch </dev/null >/dev/null 2>&1 &\n' "$D" > "$W.new"
    chmod 755 "$B.new" "$W.new" && mv "$W.new" "$W" && mv "$B.new" "$B" || exit 1
    if [ "$(getprop sys.boot_completed)" = 1 ];then rm -f booting;fi
    /system/bin/sh "$W"
    sleep 1
    test -f watch.lock && ! flock -n 0 <watch.lock;;
  watch) watch;;
  arm) case "$2" in [cidwsftpaq]) echo "$(cut -d. -f1 /proc/uptime) $2" > last;;*) exit 1;;esac;;
  safe) rollback all;;
  clear) rm -f last count.*;publish "";;
  status) cat mask 2>/dev/null || :;;
  *) exit 2;;
esac
