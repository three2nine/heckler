#!/usr/bin/env python3
"""heckler-tap: low-latency external keyboard tap listener for heckler runs.

Runs in its own terminal, reads SPACE presses directly (no curses TUI in the path), captures the
keypress wall time immediately and forwards it to heckler-agent together with a calibrated phone
wall-clock timestamp (`tap_wall_ms`). The agent maps it back to the run clock, so adb/broadcast
delivery latency under CPU stress does not shift the event time or the 350 ms debounce.

Why: the interactive TUI's single adb backend serialises polling and tap broadcasts; at 4 fps
redraw + CPU stress, taps can arrive hundreds of ms late or be dropped by arrival-time debounce.
This listener has its own adb connection, a single ordered sender thread and timestamp correction.

Usage (own terminal window/tab, preferably on the machine with local adb):
  heckler-tap                 # SPACE = tap, q = quit
Keys: SPACE tap · q quit · any other key ignored. A JSONL log is written under
~/.local/share/heckler/ or --log-dir.
"""
from __future__ import annotations

import argparse
import importlib.util
import importlib.machinery
import json
import os
import queue
import re
import select
import sys
import termios
import threading
import time
from datetime import datetime
from pathlib import Path


def load_tui(path: str):
    cands = [path] if path else []
    cands += [
        str(Path(__file__).resolve().parent.parent / "tui" / "heckler_tui.py"),
        os.path.expanduser("~/.local/share/heckler/heckler_tui.py"),
        os.path.expanduser("~/dev/heckler/tui/heckler_tui.py"),
        os.path.expanduser("~/.local/bin/heckler-tui"),
    ]
    for c in cands:
        if c and os.path.isfile(c):
            try:
                spec = importlib.util.spec_from_file_location("ht", c)
                if spec is None or spec.loader is None:
                    loader = importlib.machinery.SourceFileLoader("ht", c)
                    spec = importlib.util.spec_from_loader("ht", loader)
                mod = importlib.util.module_from_spec(spec)
                sys.modules["ht"] = mod
                spec.loader.exec_module(mod)
                return mod
            except Exception:
                continue
    raise SystemExit("heckler_tui.py not found (pass --tui PATH)")


def calibrate_clock(backend, samples: int = 5) -> tuple[float, float]:
    """Estimate phone_wall_ms - host_wall_ms using the agent 'time' command."""
    best = None
    for _ in range(max(1, samples)):
        t0 = time.time() * 1000.0
        try:
            out = backend.broadcast("time", timeout=4.0)
        except Exception:
            break
        t1 = time.time() * 1000.0
        m = re.search(r"(\d{12,})", out or "")
        if not m:
            break
        phone = int(m.group(1))
        rtt = t1 - t0
        off = phone - (t0 + t1) / 2.0
        if best is None or rtt < best[0]:
            best = (rtt, off)
    if best is None:
        return 0.0, -1.0
    return best[1], best[0]


def main() -> int:
    ap = argparse.ArgumentParser(description="heckler-tap low-latency external tap listener")
    ap.add_argument("--tui", default="", help="path to heckler_tui.py")
    ap.add_argument("--source", default="ext", help="tap event source label")
    ap.add_argument("--transport", default=None, help="auto | local | ssh")
    ap.add_argument("--host", default=None)
    ap.add_argument("--serial", default=None)
    ap.add_argument("--log-dir", default=os.path.expanduser("~/.local/share/heckler"))
    ap.add_argument("--no-log", action="store_true")
    args = ap.parse_args()

    ht = load_tui(args.tui)
    cfg = ht.load_config()
    transport = args.transport if args.transport is not None else str(cfg.get("transport") or "auto")
    host = args.host if args.host is not None else (os.environ.get("HECKLER_SSH_HOST") or str(cfg.get("host") or ht.DEFAULT_HOST))
    serial = args.serial if args.serial is not None else (os.environ.get("HECKLER_ADB_SERIAL") if os.environ.get("HECKLER_ADB_SERIAL") is not None else str(cfg.get("serial") or ""))
    adb_path = str(cfg.get("adb_path") or "")
    backend = ht.make_backend(transport, host, serial, adb_path)
    backend.plugin_package = str(cfg.get("plugin_package") or "")
    try:
        ph = str(getattr(backend, "label", "?"))
    except Exception:
        ph = "?"
    offset_ms, min_rtt = calibrate_clock(backend)
    if min_rtt < 0:
        print("warning: 'time' calibration failed (agent < 1.6.4?) — timestamps uncorrected", flush=True)
    else:
        print(f"clock calibration: offset {offset_ms:+.0f} ms (min rtt {min_rtt:.0f} ms)", flush=True)

    log_path = None
    if not args.no_log:
        try:
            ld = Path(os.path.expanduser(args.log_dir))
            ld.mkdir(parents=True, exist_ok=True)
            log_path = ld / f"taps-{datetime.now().strftime('%Y%m%d-%H%M%S')}.jsonl"
        except Exception:
            log_path = None
    log_lock = threading.Lock()

    def log(obj: dict) -> None:
        if not log_path:
            return
        try:
            with log_lock, open(log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(obj, ensure_ascii=False) + "\n")
        except Exception:
            pass

    q: "queue.Queue" = queue.Queue()
    stop = threading.Event()
    print_lock = threading.Lock()
    state = {"sent": 0, "accepted": 0, "ignored": 0, "errors": 0}

    def sender() -> None:
        while not stop.is_set():
            try:
                item = q.get(timeout=0.2)
            except queue.Empty:
                continue
            if item is None:
                break
            seq, key_wall, phone_wall, key_mono = item
            t0 = time.time() * 1000.0
            try:
                res = backend.broadcast("tap", {"source": args.source, "tap_wall_ms": str(phone_wall)}, timeout=6.0)
            except Exception as e:
                res = f"error: {e}"
            t1 = time.time() * 1000.0
            state["sent"] += 1
            if res == "accepted":
                state["accepted"] += 1
            elif "ignored" in res:
                state["ignored"] += 1
            else:
                state["errors"] += 1
            log({"seq": seq, "key_wall_ms": int(key_wall), "phone_wall_ms": int(phone_wall),
                 "send_started_wall_ms": int(t0), "rtt_ms": round(t1 - t0, 1),
                 "host_delivery_delay_ms": round(t0 - key_wall, 1), "result": res,
                 "offset_ms": round(offset_ms, 1)})
            kt = time.strftime("%H:%M:%S", time.localtime(key_wall / 1000.0)) + f".{int(key_wall) % 1000:03d}"
            tag = "OK" if res == "accepted" else ("SKIP" if "ignored" in res else "ERR")
            with print_lock:
                print(f"[{seq:03d}] {kt} {tag} rtt={t1 - t0:.0f}ms delay={t0 - key_wall:.0f}ms  "
                      f"sent={state['sent']} ok={state['accepted']} skip={state['ignored']} err={state['errors']}  ({res[:60]})",
                      flush=True)

    th = threading.Thread(target=sender, name="heckler-tap-sender", daemon=True)
    th.start()
    print(f"heckler-tap ready via {ph}" + (f" · log {log_path}" if log_path else "") +
          "\nSPACE = tap, q = quit (keep this window focused while listening)", flush=True)

    fd = sys.stdin.fileno()
    old = termios.tcgetattr(fd)
    seq = 0
    try:
        new = termios.tcgetattr(fd)
        new[3] &= ~(termios.ICANON | termios.ECHO)
        new[6][termios.VMIN] = 0
        new[6][termios.VTIME] = 0
        termios.tcsetattr(fd, termios.TCSANOW, new)
        while True:
            r, _, _ = select.select([fd], [], [], 0.1)
            if not r:
                continue
            data = os.read(fd, 1)
            if not data:
                break
            if data in (b"q", b"Q", b"\x03"):
                break
            if data == b" ":
                key_wall = time.time() * 1000.0
                key_mono = time.monotonic() * 1000.0
                phone_wall = round(key_wall + offset_ms)
                seq += 1
                q.put((seq, key_wall, phone_wall, key_mono))
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, old)
        stop.set()
        q.put(None)
        th.join(timeout=2.0)
    print(f"stopped: {state['sent']} key(s): {state['accepted']} accepted, {state['ignored']} ignored, {state['errors']} errors", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
