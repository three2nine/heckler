#!/usr/bin/env python3
"""Calibration self-test for heckler's objective gap detector (monitor mode, no stress).

Generates a 48 kHz 440 Hz tone with programmed silences (2, 5, 10, 20, 40, 100, 300 ms every
6 s), plays it in the active/plugin app, captures in monitor mode for --duration seconds and
compares the detected gap durations against the programmed classes.

Usage:
  detector_selftest.py [--duration 66] [--app dev.stefan.nocturne] [--tui PATH]
"""
from __future__ import annotations

import argparse
import importlib.util
import io
import json
import math
import os
import struct
import sys
import time
import wave
from collections import Counter
from pathlib import Path

RATE = 48000
SECONDS = 180
FREQ = 440.0
CYCLE_S = 6.0
DROPS = [(1.0, 0.002), (1.4, 0.005), (1.8, 0.010), (2.2, 0.020), (2.6, 0.040), (3.0, 0.100), (4.0, 0.300)]
CLICK_OFFSET = 5.0  # 3-sample polarity glitch per 6 s cycle (click/phase detector test)
CALIB_REMOTE = "/sdcard/Music/heckler-calib.wav"


def load_tui(path: str):
    cands = [path] if path else []
    cands += [
        str(Path(__file__).resolve().parent.parent / "tui" / "heckler_tui.py"),
        os.path.expanduser("~/.local/share/heckler/heckler_tui.py"),
        os.path.expanduser("~/dev/heckler/tui/heckler_tui.py"),
    ]
    for c in cands:
        if c and os.path.isfile(c):
            spec = importlib.util.spec_from_file_location("ht", c)
            ht = importlib.util.module_from_spec(spec)
            sys.modules["ht"] = ht
            spec.loader.exec_module(ht)
            return ht
    raise SystemExit("heckler_tui.py not found (pass --tui PATH)")


def build_calib_wav() -> bytes:
    n = int(RATE * SECONDS)
    amp = int(32767 * 0.5)
    omega = 2.0 * math.pi * FREQ / RATE
    pcm = [int(round(amp * math.sin(omega * i))) for i in range(n)]
    t = 0.0
    while t + CYCLE_S < SECONDS:
        for off, dur in DROPS:
            a = int((t + off) * RATE)
            b = min(n, a + max(1, int(round(dur * RATE))))
            for i in range(a, b):
                pcm[i] = 0
        c = int((t + CLICK_OFFSET) * RATE)
        for k in range(3):
            if c + k < n:
                pcm[c + k] = -pcm[c + k]
        t += CYCLE_S
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(struct.pack("<%dh" % n, *pcm))
    return buf.getvalue()


def bucket(ms: int) -> str:
    for label, target in (("2ms", 2), ("5ms", 5), ("10ms", 10), ("20ms", 20),
                          ("40ms", 40), ("100ms", 100), ("300ms", 300)):
        if abs(ms - target) <= max(1.5, target * 0.2):
            return label
    return "other"


def main() -> int:
    ap = argparse.ArgumentParser(description="heckler gap-detector calibration self-test")
    ap.add_argument("--duration", type=float, default=66.0)
    ap.add_argument("--app", default="dev.stefan.nocturne")
    ap.add_argument("--tui", default="")
    ap.add_argument("--reuse-file", action="store_true")
    args = ap.parse_args()
    ht = load_tui(args.tui)
    backend = ht.SshAdbBackend()

    if not args.reuse_file:
        data = build_calib_wav()
        print("calib wav bytes:", len(data), flush=True)
        backend.push_bytes(data, CALIB_REMOTE)
        backend.shell(["am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                       "-d", "file://" + CALIB_REMOTE], timeout=8.0)
        time.sleep(2.0)
    try:
        backend.shell(["input", "keyevent", "KEYCODE_MEDIA_PAUSE"], timeout=5.0)
    except Exception:
        pass
    time.sleep(1.0)
    is_nocturne = args.app == "dev.stefan.nocturne"
    if is_nocturne:
        backend.shell(["am", "start", "-n", "dev.stefan.nocturne/.MainActivity"], timeout=8.0)
        time.sleep(2.5)
        print("plugin prepare:", backend.plugin_control("prepare"), flush=True)
        time.sleep(2.0)
    demo = ht.DemoState()
    demo.is_live = True; demo.phone_connected = True; demo.agent_running = True; demo.safety_ok = True
    demo.audio_music_active = True; demo.audio_volume_music = 8
    demo.active_audio_pkg = args.app
    demo.audio_mode = "plugin" if is_nocturne else "pluginless"
    app = ht.AppState(demo, backend=backend)
    app.live = True
    app._run_command("content file heckler-calib")
    print("content:", app.message, flush=True)
    time.sleep(1.5)
    try:
        backend.shell(["input", "keyevent", "KEYCODE_MEDIA_PLAY"], timeout=5.0)
    except Exception:
        pass
    print("capture_on:", backend.capture_on(), flush=True)
    try:
        print("tone mode:", backend.broadcast("capture_tone_mode_on"), flush=True)
    except Exception as e:
        print("tone mode cmd failed:", e, flush=True)
    t0 = time.time()
    time.sleep(args.duration)
    try:
        backend.capture_off()
    except Exception:
        pass
    time.sleep(1.5)
    raw = backend.shell(["cat", "/sdcard/Android/data/dev.stefan.heckler/files/monitor_log.jsonl"], timeout=10.0)
    lines = []
    for ln in raw.splitlines():
        ln = ln.strip()
        if not ln:
            continue
        try:
            lines.append(json.loads(ln))
        except Exception:
            pass
    gaps_all = [o for o in lines if o.get("kind") == "gap"]
    clicks_all = [o for o in lines if o.get("kind") == "click"]
    maxm = max([int(g.get("monoStartMs") or 0) for g in gaps_all] + [int(c.get("monoMs") or 0) for c in clicks_all] + [0])
    win = (maxm - int(args.duration * 1000) - 8000, maxm)
    gaps = [g for g in gaps_all if win[0] <= int(g.get("monoStartMs") or 0) <= win[1]]
    clicks = [c for c in clicks_all if win[0] <= int(c.get("monoMs") or 0) <= win[1]]
    micro = [g for g in gaps if g.get("micro")]
    regular = [g for g in gaps if not g.get("micro")]
    expected_cycles = int((args.duration - 2.0) / CYCLE_S)
    bucketed = Counter(bucket(int(g.get("durationMs") or 0)) for g in gaps)
    print(f"captured {time.time() - t0:.0f}s · expected cycles ~{expected_cycles} x 7 drops = ~{expected_cycles * 7} events")
    print("detected gaps:", len(gaps), "micro:", len(micro), "regular:", len(regular))
    print("micro durations:", dict(Counter(g.get("durationMs") for g in micro)))
    print("regular durations:", dict(Counter(g.get("durationMs") for g in regular)))
    print("bucketed:", dict(bucketed))
    need = max(1, int(expected_cycles * 0.8))
    print(f"clicks (3-sample polarity glitch at +{CLICK_OFFSET:.0f}s/cycle): {len(clicks)} (expected ~{expected_cycles})",
          [c.get("residual") for c in clicks[:6]])
    missing = [lbl for lbl in ("2ms", "5ms", "10ms", "20ms", "40ms", "100ms", "300ms") if bucketed[lbl] < need]
    if missing:
        print("FAIL missing/under-detected classes (<80% of cycles):", ", ".join(missing))
        return 1
    if len(clicks) < need:
        print(f"FAIL clicks under-detected: {len(clicks)} < {need}")
        return 1
    print("PASS: all programmed dropout classes detected (2–300 ms) + click/phase glitches")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
