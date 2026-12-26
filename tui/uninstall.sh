#!/usr/bin/env bash
# heckler-tui uninstaller: removes ~/.local/bin/heckler-tui and ~/.config/heckler/config.json
set -euo pipefail
rm -f "$HOME/.local/bin/heckler-tui"
rm -f "$HOME/.config/heckler/config.json"
rmdir "$HOME/.config/heckler" 2>/dev/null || true
echo "uninstalled heckler-tui"
