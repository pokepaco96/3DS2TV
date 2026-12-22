#!/bin/sh
# usage: wait-for-boot.sh BOOTS [SECONDS]
# Waits until Android has booted BOOTS times. The Android 14 TV image always reboots about a minute after
# its first "boot completed"; tests launched before that lose the device halfway.
want=$1
left=${2:-120}
sh_() { timeout 10 adb shell "$@" 2>/dev/null | tr -d '\r\n'; }
while [ "$left" -gt 0 ]; do
  boots=$(sh_ settings get global boot_count)
  case $boots in ''|*[!0-9]*) boots=0 ;; esac
  if [ "$boots" -ge "$want" ] && [ "$(sh_ getprop sys.boot_completed)" = 1 ]; then
    echo "Android ready: boot number $boots, up $(sh_ cut -d. -f1 /proc/uptime) s"
    exit 0
  fi
  sleep 2
  left=$((left - 2))
done
echo "::warning::Android booted $boots time(s), expected $want (up $(sh_ cut -d. -f1 /proc/uptime) s); continuing"
exit 0
