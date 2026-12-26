#!/usr/bin/env bash
# heckler — remote build on the build host (iMac) and copy the APK back to pi5 dist/.
# Usage: ./scripts/build.sh [assembleDebug|assembleRelease|clean]
set -euo pipefail
HOST="${HECKLER_HOST:-stefan@10.0.1.9}"
REMOTE_DIR="${HECKLER_REMOTE_DIR:-dev/build/heckler}"
TASK="${1:-assembleDebug}"
LOCAL_DIR="$(cd "$(dirname "$0")/.." && pwd)"

rsync -az --delete \
  --exclude '.git' --exclude 'build' --exclude 'app/build' --exclude '.gradle' --exclude 'dist' --exclude '.kotlin' \
  "$LOCAL_DIR/" "$HOST:~/$REMOTE_DIR/"

ssh "$HOST" "source ~/dev/toolchain/env.sh && cd ~/$REMOTE_DIR && ~/dev/toolchain/gradle-8.9/bin/gradle --console=plain $TASK"

APK=$(ssh "$HOST" "ls -t ~/$REMOTE_DIR/app/build/outputs/apk/debug/*.apk 2>/dev/null | head -1" || true)
if [ -n "$APK" ]; then
  mkdir -p "$LOCAL_DIR/dist"
  scp -q "$HOST:$APK" "$LOCAL_DIR/dist/heckler-debug.apk"
  echo "APK: $LOCAL_DIR/dist/heckler-debug.apk"
fi
