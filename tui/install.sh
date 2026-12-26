#!/usr/bin/env bash
# heckler-tui installer: installs ~/.local/bin/heckler-tui and ~/.config/heckler/config.json
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
BIN="$HOME/.local/bin"
CFG="$HOME/.config/heckler"
mkdir -p "$BIN" "$CFG"
install -m 755 "$DIR/heckler_tui.py" "$BIN/heckler-tui"
if [ ! -f "$CFG/config.json" ]; then
  install -m 644 "$DIR/config.default.json" "$CFG/config.json"
  echo "created $CFG/config.json"
else
  echo "kept existing $CFG/config.json"
fi
echo "installed $BIN/heckler-tui"
echo "config: $CFG/config.json"
echo "run: $BIN/heckler-tui --help"
