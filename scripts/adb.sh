#!/usr/bin/env bash
# heckler — run adb on the build host where the phone is attached (adb lives on the imac, not on the pi5).
#
# Usage:
#   ./scripts/adb.sh install              install dist/heckler-debug.apk (keeps data)
#   ./scripts/adb.sh install-clean        uninstall + fresh install
#   ./scripts/adb.sh launch               force-stop + launcher intent, prints pid
#   ./scripts/adb.sh logcat [lines]       heckler / crash lines
#   ./scripts/adb.sh logcat-clear
#   ./scripts/adb.sh shot [file.png]      screenshot from the phone to the pi5
#   ./scripts/adb.sh pull [runId] [dest]  pull the app's files dir (or one run) from the phone to the pi5
#   ./scripts/adb.sh shell "cmd"          adb shell command
#   ./scripts/adb.sh <anything else>      passed to adb (e.g. devices -l)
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
  shot)
    OUT="${2:-$LOCAL_DIR/dist/heckler-shot.png}"
    ssh "$HOST" "source ~/dev/toolchain/env.sh >/dev/null 2>&1; adb exec-out screencap -p" > "$OUT"
    echo "screenshot: $OUT"
    ;;
  pull)
    RUN="${2:-}"
    if [ -n "$RUN" ]; then
      DEST="${3:-$LOCAL_DIR/dist/run-$RUN}"
      remote "rm -rf /tmp/heckler-pull && adb pull /sdcard/Android/data/$PKG/files/runs/$RUN /tmp/heckler-pull >/dev/null"
    else
      DEST="${2:-$LOCAL_DIR/dist/device-files}"
      remote "rm -rf /tmp/heckler-pull && adb pull /sdcard/Android/data/$PKG/files /tmp/heckler-pull >/dev/null"
    fi
    rm -rf "$DEST"
    scp -qr "$HOST:/tmp/heckler-pull" "$DEST"
    echo "pulled to $DEST"
    ;;
  shell)
    shift
    remote "adb shell $(printf '%q ' "$@")"
    ;;
  *)
    remote "adb $*"
    ;;
esac
