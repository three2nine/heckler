#!/usr/bin/env bash
# heckler — run adb on the build host where the phone is attached.
# Usage: ./scripts/adb.sh shell "pm list packages | grep heckler"
#        ./scripts/adb.sh install          (installs dist/heckler-debug.apk)
#        ./scripts/adb.sh logcat-clear
#        ./scripts/adb.sh logcat [lines]
set -euo pipefail
HOST="${HECKLER_HOST:-stefan@10.0.1.9}"
LOCAL_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APK="${HECKLER_APK:-$LOCAL_DIR/dist/heckler-debug.apk}"
PKG="dev.stefan.heckler"

remote() { ssh "$HOST" "source ~/dev/toolchain/env.sh >/dev/null 2>&1; $*"; }

case "${1:-}" in
  install)
    scp -q "$APK" "$HOST:~/dev/build/heckler-debug.apk"
    remote "adb install -r ~/dev/build/heckler-debug.apk"
    ;;
  install-clean)
    scp -q "$APK" "$HOST:~/dev/build/heckler-debug.apk"
    remote "adb uninstall $PKG >/dev/null 2>&1 || true; adb install ~/dev/build/heckler-debug.apk"
    ;;
  launch)
    remote "adb shell am force-stop $PKG; adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 1; adb shell pidof $PKG"
    ;;
  logcat)
    remote "adb logcat -d -v time | grep -E 'heckler|AndroidRuntime|FATAL' | tail -n ${2:-80}"
    ;;
  logcat-clear)
    remote "adb logcat -c"
    ;;
  pull-files)
    mkdir -p "$LOCAL_DIR/dist/device-files"
    remote "adb pull /sdcard/Android/data/$PKG/files/ $LOCAL_DIR/dist/device-files/ 2>/dev/null || true" 2>/dev/null || true
    # adb pull runs on the build host: stage into a tarball and fetch it
    ssh "$HOST" "tar -C /tmp -czf /tmp/heckler-files.tgz -C /sdcard/Android/data/$PKG files 2>/dev/null || true" 2>/dev/null || true
    ;;
  *)
    if [ "${1:-}" = "shell" ]; then shift; remote "adb shell $(printf '%q ' "$@")"; else remote "adb $*"; fi
    ;;
esac
