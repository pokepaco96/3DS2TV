#!/bin/sh
# usage: wait-for-boot.sh STARTS [SECONDS]
# Waits until Android has booted STARTS times. The Android 14 TV image always restarts its system about a
# minute after the first "boot completed"; tests launched before that lose the device halfway.
want=$1
left=${2:-180}
prop() { timeout 10 adb shell getprop "$1" 2>/dev/null | tr -d '\r\n'; }
while [ "$left" -gt 0 ]; do
  starts=$(prop sys.system_server.start_count)
  if [ "${starts:-0}" -ge "$want" ] && [ "$(prop sys.boot_completed)" = 1 ]; then
    echo "Android ready: system started $starts time(s)"
    exit 0
  fi
  sleep 2
  left=$((left - 2))
done
echo "::warning::Android started ${starts:-0} time(s), expected $want; continuing"
exit 0
