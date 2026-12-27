#!/usr/bin/env python3
"""
heckler tui — draft 0.1.0

Three-pane terminal UI for the heckler audio-cutout stress tester.
This first draft runs entirely on invented demo data; it does not talk to a
phone or to the heckler agent yet.  The layout and data model are separated
from the transport so an ADB/agent backend can be plugged in later.

Run the interactive demo:
    python3 heckler_tui.py --demo

Print a static preview (no terminal needed):
    python3 heckler_tui.py --snapshot --width 200 --height 55
"""
from __future__ import annotations

import argparse
import copy
import curses
from datetime import datetime
import json
import math
import os
import random
import re
import shlex
import shutil
import subprocess
import sys
import textwrap
import threading
import time
from dataclasses import dataclass, field

# ---------------------------------------------------------------------------
# constants / helpers
# ---------------------------------------------------------------------------

TUI_VERSION = "2.9.17"
DEFAULT_HOST = "stefan@10.0.1.9"
MIN_W, MIN_H = 104, 28
SPARK = "▁▂▃▄▅▆▇█"

# Nerd Font (Font Awesome) icon glyphs — single-cell in a Nerd Font terminal.
I_TERM = "\uf120"
I_LIST = "\uf03a"
I_CHART = "\uf080"
I_COGS = "\uf085"
I_WARN = "\uf071"
I_OK = "\uf058"
I_GAP = "\uf05b"
I_BOLT = "\uf0e7"
I_CHIP = "\uf2db"
I_TEMP = "\uf2c9"
I_DISK = "\uf0a0"
I_VOL = "\uf028"
I_HEART = "\uf21e"
I_HAND = "\uf0a4"
I_PAUSE = "\uf04c"
I_PLAY = "\uf04b"
I_STOP = "\uf04d"
I_KEYB = "\uf11c"
I_SLIDER = "\uf1de"
I_FLAG = "\uf024"
I_CLOCK = "\uf017"
I_PHONE = "\uf3cd"
I_MUSIC = "\uf001"
I_AGENT = "\uf2db"
I_APPS = "\uf00a"
I_WIFI = "\uf1eb"
I_SIGNAL = "\uf012"
I_NO = "\uf00d"
I_CIRCLE = "\uf111"
# Terminal key auto-repeat arrives as a tight stream of identical characters. We accept the
# first press and ignore further presses that follow the previous one faster than this gap,
# until the key has been released long enough for the next press to count as deliberate.
AUTO_REPEAT_GAP_S = 0.070
STRESSORS = ["cpu", "memory", "storage"]
DISPLAY = {"cpu": "CPU", "memory": "memory", "storage": "storage"}

LEVEL_STYLE = {
    "STEP": "accent",
    "EVENT": "good",
    "INFO": "default",
    "WARN": "warn",
    "ERROR": "bad",
    "NOTE": "magenta",
    "PROBE": "accent",
}


@dataclass
class Seg:
    text: str
    style: str = "default"


def seg(text: str, style: str = "default") -> Seg:
    return Seg(text, style)


def pad_segments(segs: list[Seg], width: int, fill_style: str = "default") -> list[Seg]:
    """Truncate / extend a segment list to exactly `width` characters."""
    out: list[Seg] = []
    remaining = width
    for s in segs:
        if remaining <= 0:
            break
        text = s.text
        if len(text) > remaining:
            text = text[:remaining]
        if text:
            out.append(Seg(text, s.style))
            remaining -= len(text)
    if remaining > 0:
        out.append(Seg(" " * remaining, fill_style))
    return out


def fmt_time(sec: float) -> str:
    sec = max(0, int(sec))
    return f"{sec // 60:02d}:{sec % 60:02d}"


def fmt_track_time(sec: float) -> str:
    sec = max(0, int(sec))
    h = sec // 3600
    m = (sec % 3600) // 60
    s = sec % 60
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m:02d}:{s:02d}"


def fmt_clock_time(sec: float) -> str:
    """HH:MM:SS.cc timestamp for log lines, gaps and events."""
    total_cs = int(max(0.0, float(sec)) * 100.0 + 0.5)
    h = total_cs // 360000
    rem = total_cs % 360000
    m = rem // 6000
    rem %= 6000
    secs = rem // 100
    cs = rem % 100
    return f"{h:02d}:{m:02d}:{secs:02d}.{cs:02d}"


def fmt_time_dec(sec: float) -> str:
    sec = max(0.0, sec)
    m = int(sec) // 60
    s = sec - m * 60
    return f"{m:02d}:{s:04.1f}"


_BRAILLE_BITS = ((0x01, 0x08), (0x02, 0x10), (0x04, 0x20), (0x40, 0x80))


def braille_chart(values: list[float], width: int, rows: int = 2) -> list[str]:
    """Render a smooth multi-row curve with Unicode Braille dot cells.

    Each terminal cell is 2 dot-columns x 4 dot-rows, so a 2-row-tall chart has
    2*width horizontal samples and 8 vertical levels per cell, and adjacent
    columns are connected vertically to form a continuous line. Braille is part
    of Unicode, so it renders in JetBrains Mono NF as well as any monospace font.
    """
    if width <= 0 or rows <= 0:
        return ["" for _ in range(rows)]
    if not values:
        return [" " * width for _ in range(rows)]
    dots_x = width * 2
    dots_y = rows * 4
    vals = [float(v) for v in values[-max(dots_x, 40):]]

    # resample to dot-column resolution by linear interpolation
    if len(vals) == 1:
        samples = vals * dots_x
    else:
        samples = []
        last = len(vals) - 1
        for x in range(dots_x):
            pos = x * last / max(1, dots_x - 1)
            i0 = int(pos)
            i1 = min(last, i0 + 1)
            frac = pos - i0
            samples.append(vals[i0] * (1.0 - frac) + vals[i1] * frac)
    lo, hi = min(samples), max(samples)
    if hi - lo < 1e-9:
        lo -= 1.0
        hi += 1.0

    grid = [[0] * width for _ in range(rows)]
    prev_y: int | None = None
    for x, v in enumerate(samples):
        rel = (v - lo) / (hi - lo)
        y = int(round((1.0 - rel) * (dots_y - 1)))
        y = max(0, min(dots_y - 1, y))
        ya, yb = (y, y) if prev_y is None else (min(prev_y, y), max(prev_y, y))
        cell_x = x // 2
        bit_col = x % 2
        for yy in range(ya, yb + 1):
            cell_row = yy // 4
            row_in = yy % 4
            grid[cell_row][cell_x] |= _BRAILLE_BITS[row_in][bit_col]
        prev_y = y

    return [
        "".join(chr(0x2800 + mask) if mask else " " for mask in row)
        for row in grid
    ]


def sparkline(values: list[float], width: int, style: str = "accent") -> list[Seg]:
    if width <= 0:
        return []
    if not values:
        return [Seg(" " * width, style)]
    vals = list(values[-width:])
    if len(vals) < width:
        vals = [vals[0]] * (width - len(vals)) + vals
    lo, hi = min(vals), max(vals)
    if hi - lo < 1e-9:
        hi = lo + 1.0
    chars = []
    for v in vals:
        idx = int((v - lo) / (hi - lo) * (len(SPARK) - 1))
        chars.append(SPARK[max(0, min(len(SPARK) - 1, idx))])
    return [Seg("".join(chars), style)]


def safe_int(x: float) -> int:
    return int(round(x))


# ---------------------------------------------------------------------------
# demo data model (all values are fictitious)
# ---------------------------------------------------------------------------

@dataclass
class LogEntry:
    t: float
    level: str
    source: str
    text: str


@dataclass
class EventRec:
    id: int
    t: float
    source: str
    phase: str
    stress: str
    attribution: str
    undone: bool = False


@dataclass
class AudioStopRec:
    id: int
    t_start: float
    t_end: float | None
    phase: str
    stress: str
    recovered: bool = False

    def duration(self, now_elapsed: float) -> float:
        return ((self.t_end if self.t_end is not None else now_elapsed) - self.t_start)


@dataclass
class GapRec:
    t: float
    duration_ms: int
    min_dbfs: float
    phase: str
    gid: int = 0


@dataclass
class ThresholdRow:
    stressor: str
    levels: list[str]
    trials: list[int]
    hits: list[int]
    outcome: str
    confirmed: bool = False


@dataclass
class DemoStep:
    kind: str
    title: str
    hold: float
    targets: dict[str, float]


class DemoState:
    """Self-contained simulated run used while the real backend is not wired."""

    def __init__(self) -> None:
        self.rng = random.Random(4242)
        self.is_live = False
        self.connection_error = ""
        self.next_label = ""
        self.safety_label = f"{I_OK} safety OK"
        self.safety_ok = True
        self.churn_info = ""
        self.capture_label = "listening"
        self.capture_ok = True
        # mini-dashboard (wide header row 3)
        self.phone_connected = True
        self.agent_running = True
        self.screen_on = True
        self.keyguard_locked = False
        self.wifi_active = False
        self.mobile_active = False
        self.probe_primary = "plugin:nocturne"
        self.probe_age = 0.99
        self.probe_metrics = {"playReady": 1, "remainingMs": 985000.0, "crossfadeMs": 20000.0}
        self.probe_labels = {"title": "Defect_ 4_ - 1 Hour Soundfield", "artist": ""}
        self.auto_need_s = 669.0
        self.churn_wanted = True
        self.churn_worker_active = True
        self.churn_has_targets = True
        self.capture_option = True
        self.audio_music_active = True
        self.audio_volume_music = 9
        self.audio_route = "speaker"
        self.active_audio_pkg = "dev.stefan.nocturne"
        self.active_audio_playing = True
        self.active_audio_source = "media_session"
        self.active_audio_title = "Defect_ 4_ - 1 Hour Soundfield"
        self.active_audio_artist = ""
        self.audio_mode = "plugin"
        self.monitor_cpu = False
        self.monitor_mem = False
        self.monitor_workers = 0
        self.device = "Galaxy A05s (sim) · Android 14 · 8c · 3.6 GB"
        self.agent = "heckler-agent 1.2.1-draft (mock adb)"
        self.run_id = "20261226-1830-demo"
        self.mode = "auto"
        self.running = True
        self.paused = False
        self.finished = False
        self.finish_reason = ""
        self.budget_s = 15 * 60
        self.elapsed = 271.0

        self.steps = [
            DemoStep("stair", "CPU staircase at 85% — trial 2 of 3", 20.0, {"cpu": 85.0}),
            DemoStep("recovery", "CPU recovery hold at 70% after cutout", 8.0, {"cpu": 70.0}),
            DemoStep("stair", "CPU staircase at 85% — trial 3 of 3", 20.0, {"cpu": 85.0}),
            DemoStep("soak", "CPU soak at 100% — sustained max load for 45 s", 45.0, {"cpu": 100.0}),
            DemoStep("sham", "control check — no stress applied", 10.0, {}),
            DemoStep("combo", "combo CPU 85% + memory 70%", 20.0, {"cpu": 85.0, "memory": 70.0}),
        ]
        self.step_idx = 0
        self.step_elapsed = 6.0
        self.intensities = {k: 0.0 for k in STRESSORS}
        self.intensities["cpu"] = 85.0

        self.events: list[EventRec] = [
            EventRec(1, 187.2, "overlay", "memory staircase at 70% — trial 1 of 3",
                     "memory 70%", "memory 70% — cutout 1/2, repeating level"),
            EventRec(2, 198.5, "overlay", "memory staircase at 70% — trial 2 of 3",
                     "memory 70%", "memory 70% — cutout 2/2, reproducible → threshold candidate"),
            EventRec(3, 262.8, "overlay", "CPU staircase at 85% — trial 1 of 3",
                     "CPU 85%", "CPU 85% — cutout 1/2, repeating level"),
            EventRec(4, 268.1, "overlay", "CPU recovery hold at 70% after cutout",
                     "CPU 70%", "cutout during recovery — logged, not counted as a trial", undone=True),
        ]
        self.gaps: list[GapRec] = [
            GapRec(258.9, 240, -120.0, "memory staircase at 70% — trial 2 of 3"),
        ]
        self.combos: list[tuple[str, bool, str]] = []
        self.thresholds: list[ThresholdRow] = [
            ThresholdRow("cpu", ["30", "50", "70", "85", "100"], [0, 1, 1, 1, 0], [0, 0, 0, 1, 0],
                         "in progress · 85%: 1 hit, trial 2 running"),
            ThresholdRow("memory", ["30", "50", "70", "85", "100"], [0, 1, 2, 0, 0], [0, 0, 2, 0, 0],
                         "reproducible at 70% (2/2)", confirmed=True),
            ThresholdRow("storage", ["30", "50", "70", "85", "100"], [0, 1, 1, 0, 0], [0, 0, 0, 0, 0],
                         "in progress · not reproduced up to 85%"),
        ]
        self._next_event_id = 5
        self._order_seq = 0
        self._cut_order: dict[int, int] = {}
        self._stop_order: dict[int, int] = {}
        self.audio_stops: list[AudioStopRec] = []

        self.log: list[LogEntry] = []
        self._seed_log()

        # telemetry histories (last ~30 s at 2 samples/s)
        self.cpu_hist: list[float] = []
        self.mem_hist: list[float] = []
        self.zone_hist: list[float] = []
        self.dbfs_hist: list[float] = []
        self.beat_hist: list[float] = []
        self.io_hist: list[float] = []
        self.cpu_now = 0.0
        self.freq_now = 0.0
        self.mem_now = 0
        self.zone_now = 0.0
        self.batt_now = 36.1
        self.batt_pct = 79
        self.dbfs_now = -28.0
        self.storage_free_mb = 18432
        self.io_w = 312.4
        self.io_r = 298.1
        self.probe_buffer = 64.0
        self.probe_underruns = 0
        self.probe_last = 0.99
        self.probe_max = 1.02
        self.probe_late_count = 0
        self.gap_active = False
        self._sample_acc = 0.0
        self._log_acc = 0.0
        self._beat_acc = 0.0
        self._seed_telemetry()

    # -- seeding ------------------------------------------------------------

    def _seed_log(self) -> None:
        entries = [
            (0.0, "INFO", "agent", "auto session started · seed 4242 · stressors cpu, memory, storage · budget 15 min"),
            (0.0, "INFO", "agent", "baseline — listening without stress (20 s)"),
            (20.4, "STEP", "agent", "memory screening at 50% (5 s ramp + 20 s dwell)"),
            (46.9, "STEP", "agent", "storage screening at 50% (5 s ramp + 20 s dwell)"),
            (73.1, "STEP", "agent", "CPU screening at 50% (5 s ramp + 20 s dwell)"),
            (99.9, "STEP", "agent", "memory staircase at 70% — trial 1 of 3"),
            (111.4, "STEP", "agent", "control check — no stress applied (12 s)"),
            (123.0, "STEP", "agent", "memory staircase at 70% — trial 1 of 3"),
            (137.6, "STEP", "agent", "memory recovery hold at 50% after cutout (7 s)"),
            (144.7, "STEP", "agent", "memory staircase at 70% — trial 2 of 3"),
        ]
        for t, lvl, src, txt in entries:
            self.log.append(LogEntry(t, lvl, src, txt))
        self.log.extend([
            LogEntry(187.2, "EVENT", "overlay", "cutout #1 logged · memory 70% — cutout 1/2, repeating level"),
            LogEntry(198.5, "EVENT", "overlay", "cutout #2 logged · memory 70% — cutout 2/2, reproducible → threshold candidate"),
            LogEntry(207.0, "STEP", "agent", "memory recovery hold at 50% after confirmation (8 s)"),
            LogEntry(215.2, "STEP", "agent", "control check — no stress applied (12 s)"),
            LogEntry(227.4, "STEP", "agent", "storage staircase at 70% — trial 1 of 3"),
            LogEntry(251.5, "STEP", "agent", "storage staircase at 85% — trial 1 of 3"),
            LogEntry(258.9, "EVENT", "capture", "objective gap 240 ms (min -120.0 dBFS) during memory staircase at 70%"),
            LogEntry(262.8, "EVENT", "overlay", "cutout #3 logged · CPU 85% — cutout 1/2, repeating level"),
            LogEntry(265.0, "STEP", "agent", "CPU staircase at 85% — trial 2 of 3"),
            LogEntry(268.1, "EVENT", "overlay", "cutout #4 logged · CPU recovery hold at 70% — not counted as trial"),
            LogEntry(270.3, "INFO", "host", "undo last cutout → event #4 marked undone"),
            LogEntry(270.6, "PROBE", "probe", "heartbeat 1.00 s · buffer 64% · underruns 0"),
        ])

    def _seed_telemetry(self) -> None:
        for _ in range(48):
            self._append_sample()
        for _ in range(48):
            v = self.rng.uniform(0.98, 1.01)
            self.beat_hist.append(v)
        self.beat_hist[-1] = 0.99
        self.probe_last = self.beat_hist[-1]
        self.probe_max = max(self.beat_hist)

    def _append_sample(self) -> None:
        i_cpu = self.intensities.get("cpu", 0.0)
        i_mem = self.intensities.get("memory", 0.0)
        i_sto = self.intensities.get("storage", 0.0)
        noise = self.rng.uniform(-1.0, 1.0)

        cpu = 6.0 + i_cpu * 7.55 + i_mem * 0.30 + i_sto * 0.16 + self.rng.uniform(-5, 5)
        self.cpu_now = max(1.0, cpu)
        self.freq_now = max(12.0, min(100.0, 22.0 + (i_cpu + i_mem + i_sto) / 3.0 * 0.82 + noise * 2.0))
        mem = 1175.0 - i_mem * 5.65 - i_cpu * 0.45 + self.rng.uniform(-14, 14)
        self.mem_now = max(280, safe_int(mem))
        heat_drift = min(3.0, self.elapsed / 300.0)
        zone = 45.2 + i_cpu * 0.295 + i_mem * 0.055 + i_sto * 0.020 + heat_drift + self.rng.uniform(-0.35, 0.35)
        self.zone_now = max(30.0, zone)
        self.batt_now = 34.8 + min(4.2, self.elapsed / 260.0) + self.rng.uniform(-0.1, 0.1)
        self.dbfs_now = max(-70.0, min(-8.0, -24.5 - i_cpu * 0.045 + self.rng.uniform(-4.5, 3.5)))
        self.probe_buffer = max(6.0, min(95.0, 66.0 - i_cpu * 0.38 + self.rng.uniform(-3, 3)))
        rate = 0.25 + (i_sto / 100.0) * 2.2 + self.rng.uniform(0.0, 0.15)
        self.io_w += rate
        self.io_r += rate * 0.94

        self.cpu_hist.append(self.cpu_now)
        self.mem_hist.append(float(self.mem_now))
        self.zone_hist.append(self.zone_now)
        self.dbfs_hist.append(self.dbfs_now)
        self.io_hist.append(self.io_w)
        for arr in (self.cpu_hist, self.mem_hist, self.zone_hist, self.dbfs_hist, self.beat_hist, self.io_hist):
            if len(arr) > 80:
                del arr[:-80]

    # -- helpers ------------------------------------------------------------

    @property
    def step(self) -> DemoStep:
        return self.steps[min(self.step_idx, len(self.steps) - 1)]

    @property
    def phase_title(self) -> str:
        if self.finished:
            return "session complete"
        return self.step.title

    @property
    def active_events(self) -> list[EventRec]:
        return [e for e in self.events if not e.undone]

    def add_log(self, level: str, source: str, text: str) -> None:
        self.log.append(LogEntry(self.elapsed, level, source, text))
        if len(self.log) > 400:
            self.log = self.log[-400:]

    def stress_text(self) -> str:
        parts = []
        for k in STRESSORS:
            v = self.intensities.get(k, 0.0)
            if v > 0.5:
                parts.append(f"{DISPLAY[k]} {v:.0f}%")
        return ", ".join(parts) if parts else "no stress"

    # -- actions ------------------------------------------------------------

    def advance(self, dt: float) -> None:
        if not self.running or self.paused or self.finished:
            return
        self.elapsed += dt
        self.step_elapsed += dt

        target = self.step.targets
        for k in STRESSORS:
            cur = self.intensities.get(k, 0.0)
            tgt = target.get(k, 0.0)
            step = 28.0 * dt
            if cur < tgt:
                cur = min(tgt, cur + step)
            elif cur > tgt:
                cur = max(tgt, cur - step)
            self.intensities[k] = cur

        self._sample_acc += dt
        while self._sample_acc >= 0.5:
            self._sample_acc -= 0.5
            self._append_sample()

        self._beat_acc += dt
        while self._beat_acc >= 1.0:
            self._beat_acc -= 1.0
            self._tick_probe()

        self._log_acc += dt
        if self._log_acc >= 5.0:
            self._log_acc = 0.0
            self.add_log("INFO", "agent", f"telemetry seq={safe_int(self.elapsed * 2)} · app cpu {self.cpu_now:.0f}% · mem {self.mem_now} MB · zone {self.zone_now:.1f}°C")

        if self.step_elapsed >= self.step.hold:
            self._next_step()

    def _tick_probe(self) -> None:
        cpu = self.intensities.get("cpu", 0.0)
        stress = cpu > 55.0 or self.intensities.get("memory", 0.0) > 80.0
        if stress and self.rng.random() < 0.22:
            interval = 1.10 + self.rng.random() * 0.28
            self.probe_late_count += 1
            if self.rng.random() < 0.45:
                self.add_log("WARN", "probe", f"heartbeat late {interval:.2f} s (expected 1.00 s) · buffer {self.probe_buffer:.0f}%")
            if self.rng.random() < 0.35:
                self.probe_underruns += 1
                self.add_log("WARN", "probe", f"audio underrun #{self.probe_underruns} · buffer {self.probe_buffer:.0f}% · fg thread stalled 180 ms")
        else:
            interval = 0.985 + self.rng.random() * 0.03
        self.probe_last = interval
        self.probe_max = max(self.probe_max, interval)
        self.beat_hist.append(interval)
        if len(self.beat_hist) > 80:
            del self.beat_hist[:-80]

    def _next_step(self) -> None:
        self.step_idx += 1
        self.step_elapsed = 0.0
        if self.step_idx >= len(self.steps):
            self.running = False
            self.finished = True
            self.finish_reason = "auto_protocol_complete"
            for k in STRESSORS:
                self.intensities[k] = 0.0
            self.add_log("STEP", "agent", "ramp-down complete → report written · auto protocol complete (demo finished)")
            self.add_log("INFO", "host", "run finished · conclusion available in analysis pane (demo data)")
            return
        step = self.step
        self.add_log("STEP", "agent", step.title)
        if step.kind == "soak":
            # simulate one objective gap during the soak so the gap display stays exercised
            g = GapRec(self.elapsed, 190, -118.0, step.title)
            self.gaps.append(g)
            self.add_log("EVENT", "capture", f"objective gap {g.duration_ms} ms (min {g.min_dbfs:.1f} dBFS) during {step.title}")

    def tap(self, source: str = "tui-key") -> None:
        if not self.running:
            return
        eid = self._next_event_id
        self._next_event_id += 1
        ev = EventRec(eid, self.elapsed, source, self.phase_title, self.stress_text(),
                      "logged from TUI (simulated tap; demo protocol is not advanced)")
        self.events.append(ev)
        self._order_seq += 1
        self._cut_order[eid] = self._order_seq
        self.add_log("EVENT", "host", f"cutout #{eid} logged (simulated tap) · {self.stress_text()} · phase: {self.phase_title}")

    def undo(self) -> bool:
        for ev in reversed(self.events):
            if not ev.undone:
                ev.undone = True
                self.add_log("INFO", "host", f"undo last cutout → event #{ev.id} marked undone")
                return True
        return False

    def delete_last_event(self) -> str:
        """Delete the chronologically latest active event: cutout tap or audio stop record."""
        last_cut = next((ev for ev in reversed(self.events) if not ev.undone), None)
        last_stop = self.audio_stops[-1] if self.audio_stops else None
        if last_cut is None and last_stop is None:
            return "nothing to delete"
        cut_order = self._cut_order.get(last_cut.id, -1) if last_cut is not None else -1
        stop_order = self._stop_order.get(last_stop.id, -1) if last_stop is not None else -1
        stop_later = last_stop is not None and (last_cut is None or stop_order > cut_order)
        if stop_later and last_stop is not None:
            self.audio_stops.pop()
            dur = last_stop.duration(self.elapsed)
            state = f"recovered after {dur:.1f} s" if last_stop.recovered else "unrecovered"
            self.add_log("INFO", "host", f"delete last event → audio stop S{last_stop.id} removed ({state})")
            return f"deleted audio stop S{last_stop.id} ({state})"
        if last_cut is not None:
            last_cut.undone = True
            self.add_log("INFO", "host", f"delete last event → cutout #{last_cut.id} removed")
            return f"deleted cutout #{last_cut.id}"
        return "nothing to delete"

    @property
    def active_audio_stop(self) -> AudioStopRec | None:
        for rec in reversed(self.audio_stops):
            if rec.t_end is None:
                return rec
        return None

    @property
    def audio_is_stopped(self) -> bool:
        return self.active_audio_stop is not None

    def mark_audio_stopped(self) -> str:
        """` , ` — audio has stopped. Returns '' on success or a short reason."""
        if not self.running:
            return "run is not active"
        if self.audio_is_stopped:
            return "audio is already marked stopped — press . when it returns"
        rec = AudioStopRec(len(self.audio_stops) + 1, self.elapsed, None,
                           self.phase_title, self.stress_text())
        self.audio_stops.append(rec)
        self._order_seq += 1
        self._stop_order[rec.id] = self._order_seq
        self.add_log("EVENT", "host", f"audio STOPPED (,) · {self.stress_text()} · phase: {self.phase_title}")
        return ""

    def mark_audio_continued(self) -> str:
        """` . ` — audio has continued. Returns '' on success or a short reason."""
        if not self.running:
            return "run is not active"
        rec = self.active_audio_stop
        if rec is None:
            return "audio is not marked stopped — press , first"
        rec.t_end = self.elapsed
        rec.recovered = True
        dur = rec.duration(self.elapsed)
        self.add_log("EVENT", "host", f"audio CONTINUED (.) after {dur:.1f} s · recovered (stop S{rec.id} closed)")
        return ""

    def stop_run(self, reason: str = "user_stop") -> None:
        if not self.running:
            return
        self.running = False
        self.finished = True
        self.finish_reason = reason
        for k in STRESSORS:
            self.intensities[k] = 0.0
        self.add_log("WARN", "host", "stop requested from host — ramp-down 1.5 s → finished (simulated)")
        self.add_log("INFO", "agent", f"run finished · reason {reason} · report written (demo)")

    def add_note(self, text: str) -> None:
        if not text.strip():
            return
        self.add_log("NOTE", "host", text.strip())

    def sample_for_header(self) -> dict[str, float]:
        return {
            "zone": self.zone_now,
            "batt": self.batt_now,
            "mem": self.mem_now,
            "cpu": self.cpu_now,
            "dbfs": self.dbfs_now,
        }


# ---------------------------------------------------------------------------
# live agent backend: heckler-tui on pi5 -> ssh iMac -> adb -> heckler-agent
# ---------------------------------------------------------------------------

class AgentError(Exception):
    pass


class SshAdbBackend:
    """Runs adb on the build host over ssh (default stefan@10.0.1.9)."""

    CMD_ACTION = "dev.stefan.heckler.CMD"

    def __init__(self, host: str | None = None, serial: str | None = None,
                 package: str = "dev.stefan.heckler") -> None:
        self.host = host or os.environ.get("HECKLER_SSH_HOST", DEFAULT_HOST)
        self.serial = serial if serial is not None else os.environ.get("HECKLER_ADB_SERIAL", "")
        self.package = package
        self.plugin_package = ""
        try:
            self.plugin_package = str(os.environ.get("HECKLER_PLUGIN_PACKAGE")
                                      or load_config().get("plugin_package") or "")
        except Exception:
            pass
        self.label = f"ssh {self.host}"
        self.lock = threading.Lock()

    def _run_ssh(self, remote_command: str, timeout: float = 8.0) -> str:
        ssh_cmd = [
            "ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5",
            "-o", "ControlMaster=auto",
            "-o", "ControlPath=/tmp/heckler-tui-ssh-%C",
            "-o", "ControlPersist=300",
            self.host, remote_command,
        ]
        with self.lock:
            try:
                p = subprocess.run(ssh_cmd, capture_output=True, text=True, timeout=timeout)
            except subprocess.TimeoutExpired:
                raise AgentError(f"ssh timeout after {timeout:.0f}s")
            except FileNotFoundError:
                raise AgentError("ssh not found on this host")
        if p.returncode != 0:
            lines = (p.stderr or p.stdout or "").strip().splitlines()
            raise AgentError(lines[-1] if lines else f"ssh exit {p.returncode}")
        return p.stdout

    def _run_adb(self, args: list[str], timeout: float = 8.0) -> str:
        adb_parts = ["adb"] + (["-s", self.serial] if self.serial else []) + args
        adb_cmd = " ".join(shlex.quote(a) for a in adb_parts)
        remote = f"source ~/dev/toolchain/env.sh >/dev/null 2>&1; {adb_cmd}"
        return self._run_ssh(remote, timeout=timeout)

    def host_shell(self, command: str, timeout: float = 8.0) -> str:
        """Run a read-only diagnostics command on the host (the iMac where adb runs)."""
        return self._run_ssh(command, timeout=timeout)

    def shell(self, cmd_args: list[str], timeout: float = 8.0) -> str:
        """Run a device shell command with per-argument quoting preserved through adb shell."""
        return self._run_adb(["shell", " ".join(shlex.quote(a) for a in cmd_args)], timeout=timeout)

    def broadcast(self, cmd: str, extras: dict[str, str] | None = None, timeout: float = 6.0) -> str:
        args = ["am", "broadcast", "-a", self.CMD_ACTION, "-p", self.package, "--es", "cmd", cmd]
        for k, v in (extras or {}).items():
            args += ["--es", k, str(v)]
        out = self.shell(args, timeout=timeout)
        m = re.search(r'data="(.*)"', out, re.DOTALL)
        if not m:
            raise AgentError("no broadcast result: " + out.strip().replace("\n", " ")[:100])
        return m.group(1)

    def snapshot(self) -> dict:
        raw = self.broadcast("snapshot", timeout=6.0)
        try:
            return json.loads(raw)
        except Exception as e:
            raise AgentError(f"bad snapshot json: {e}")

    def start_activity(self, cmd: str, extra_args: list[str] | None = None) -> str:
        args = ["am", "start", "-n", f"{self.package}/.AdbStartActivity", "--es", "cmd", cmd]
        if extra_args:
            args += extra_args
        return self.shell(args, timeout=8.0).strip()

    def plugin_control(self, cmd: str, plugin_package: str | None = None,
                       extras: dict[str, str] | None = None) -> str:
        """Ask a heckler-plugin inside an app to prepare for a test (play / background off / tone)."""
        pkg = plugin_package if plugin_package is not None else str(getattr(self, "plugin_package", "") or "")
        if not pkg:
            return "ignored: plugin_package not configured (set plugin_package in config.json)"
        args = ["am", "broadcast", "-a", "dev.stefan.heckler.PLUGIN_CONTROL",
                "-p", pkg, "--es", "cmd", cmd]
        for k, v in (extras or {}).items():
            args += ["--es", str(k), str(v)]
        out = self.shell(args, timeout=6.0)
        m = re.search(r'data="(.*)"', out, re.DOTALL)
        if m:
            return m.group(1)
        return out.strip().replace("\n", " ")[:140] or "ok"

    def push_bytes(self, data: bytes, remote_path: str, timeout: float = 30.0) -> str:
        """Upload a locally generated file to the adb host and push it to the phone."""
        tmp = "/tmp/heckler-tui-push.bin"
        ssh_cmd = [
            "ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5",
            "-o", "ControlMaster=auto",
            "-o", "ControlPath=/tmp/heckler-tui-ssh-%C",
            "-o", "ControlPersist=300",
            self.host, "cat > " + shlex.quote(tmp),
        ]
        with self.lock:
            try:
                p = subprocess.run(ssh_cmd, input=data, capture_output=True, timeout=timeout)
            except subprocess.TimeoutExpired:
                raise AgentError(f"ssh upload timeout after {timeout:.0f}s")
            except FileNotFoundError:
                raise AgentError("ssh not found on this host")
        if p.returncode != 0:
            err = (p.stderr or b"").decode("utf-8", "replace").strip().splitlines()
            raise AgentError(err[-1] if err else f"ssh upload exit {p.returncode}")
        return self._run_adb(["push", tmp, remote_path], timeout=timeout)

    def os_sample(self, sample: dict) -> str:
        """Push one OS-layer counter sample (adb dumpsys) into the active heckler run."""
        payload = json.dumps(sample, separators=(",", ":"))
        return self.broadcast("os_sample", {"payload": payload}, timeout=5.0)

    def capture_on(self, package: str = "dev.stefan.heckler") -> str:
        """Enable objective gap capture via ADB: appops allow + agent MediaProjection capture_on.

        Android normally requires an on-screen MediaProjection consent dialog. Granting
        PROJECT_MEDIA via appops makes the consent activity return immediately, so the
        TUI/ADB can switch capture on without touching the phone UI.
        """
        try:
            self.shell(["pm", "grant", package, "android.permission.RECORD_AUDIO"], timeout=4.0)
        except Exception:
            pass
        for op in ("RECORD_AUDIO", "PROJECT_MEDIA"):
            try:
                self.shell(["appops", "set", package, op, "allow"], timeout=4.0)
            except Exception:
                pass
        try:
            self.start_activity("capture_on")
        except Exception as e:
            return f"error: {e}"
        deadline = time.time() + 3.5
        last = "starting"
        while time.time() < deadline:
            try:
                snap = self.snapshot()
                cap = (snap.get("state") or {}).get("capture") or {}
                st = str(cap.get("state") or "")
                if cap.get("listening") or st.startswith("listening"):
                    return "ON — listening"
                if st.startswith("unavailable"):
                    return f"failed: {st}"
                if st:
                    last = st
            except Exception as e:
                last = str(e)
            time.sleep(0.2)
        return f"starting ({last})"

    def capture_off(self) -> str:
        try:
            self.broadcast("capture_stop", timeout=5.0)
            return "OFF — tap-only"
        except Exception as e:
            return f"error: {e}"

    def _uid_package(self, uid: str) -> str:
        cache = getattr(self, "_uid_pkg_cache", None)
        if cache is None:
            cache = {}
            self._uid_pkg_cache = cache
        if uid in cache:
            return cache[uid]
        pkg = ""
        try:
            out = self.shell(["cmd", "package", "list", "packages", "--uid", uid], timeout=4.0)
            for line in out.splitlines():
                t = line.strip()
                if t.startswith("package:"):
                    pkg = t.split("package:", 1)[1].split()[0].strip()
                    break
        except Exception:
            pass
        cache[uid] = pkg
        return pkg

    def active_audio_app(self) -> dict:
        """Detect which app is currently playing media + best-effort title/artist."""
        try:
            out = self.shell(["dumpsys", "media_session"], timeout=5.0)
        except Exception:
            out = ""
        sessions = []
        cur = None
        for line in out.splitlines():
            t = line.strip()
            if t.startswith("package="):
                if cur is not None:
                    sessions.append(cur)
                cur = {"package": t.split("=", 1)[1].strip(), "active": False,
                       "playing": False, "title": "", "subtitle": ""}
            elif cur is not None:
                if t.startswith("active="):
                    cur["active"] = t.split("=", 1)[1].strip().lower() == "true"
                elif "state=PlaybackState" in t and "state=PLAYING" in t and cur["active"]:
                    cur["playing"] = True
                elif t.startswith("metadata:") and cur["active"]:
                    m = re.search(r"description=(.*)$", t)
                    if m:
                        desc = m.group(1).strip()
                        parts = desc.rsplit(", ", 2)
                        if len(parts) == 3:
                            title = "" if parts[0].strip().lower() == "null" else parts[0].strip()
                            sub = "" if parts[1].strip().lower() == "null" else parts[1].strip()
                            if title:
                                cur["title"] = title
                                cur["subtitle"] = sub
                        elif desc and desc.lower() != "null":
                            cur["title"] = desc
        if cur is not None:
            sessions.append(cur)
        playing = [x for x in sessions if x["active"] and x["playing"] and x["package"]]
        if playing:
            pick = next((x for x in playing if x.get("title")), playing[0])
            return {"package": pick["package"], "playing": True, "source": "media_session",
                    "title": pick.get("title", ""), "subtitle": pick.get("subtitle", "")}
        # fallback: started AudioTrack with media/game/unknown usage -> resolve uid to package
        try:
            out2 = self._run_adb(["shell", "dumpsys audio | grep -E 'AudioPlaybackConfiguration.*state:started'"], timeout=5.0)
        except Exception:
            out2 = ""
        for line in out2.splitlines():
            if "state:started" not in line:
                continue
            if not any(u in line for u in ("usage=USAGE_MEDIA", "usage=USAGE_GAME", "usage=USAGE_UNKNOWN")):
                continue
            m = re.search(r"u/pid:(\d+)/(\d+)", line)
            if not m:
                continue
            pkg = self._uid_package(m.group(1))
            if pkg:
                return {"package": pkg, "playing": True, "source": "audio", "title": "", "subtitle": ""}
        return {"package": "", "playing": False, "source": "", "title": "", "subtitle": ""}

    def phone_connected(self) -> bool:
        try:
            out = self._run_adb(["get-state"], timeout=3.0)
            return out.strip().splitlines()[-1].strip() == "device"
        except Exception:
            return False

    def agent_pid(self) -> str:
        """Return heckler-agent's pid on the phone, or '' when not running/unreachable."""
        try:
            out = self.shell(["pidof", self.package], timeout=4.0)
            return out.strip().splitlines()[-1].strip() if out.strip() else ""
        except Exception:
            return ""

    def start_agent(self) -> None:
        self.shell(["am", "start", "-n", f"{self.package}/.MainActivity"], timeout=8.0)

    def force_stop_agent(self) -> None:
        self.shell(["am", "force-stop", self.package], timeout=6.0)

    def shutdown_agent(self, was_running: bool = False) -> None:
        """Graceful stop (if a run is active) followed by force-stopping heckler-agent on the phone."""
        if was_running:
            try:
                self.broadcast("stop", timeout=4.0)
            except Exception:
                pass
            deadline = time.time() + 3.5
            while time.time() < deadline:
                try:
                    snap = self.snapshot()
                    if not (snap.get("state") or {}).get("running"):
                        break
                except Exception:
                    break
                time.sleep(0.3)
        try:
            self.force_stop_agent()
        except Exception:
            pass


def find_local_adb(configured: str = "") -> str:
    """Locate a local adb binary (used when heckler-tui runs on the same host as the phone)."""
    candidates = [
        configured,
        os.environ.get("HECKLER_ADB_PATH", ""),
        shutil.which("adb") or "",
        os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"),
        os.path.expanduser("~/Android/Sdk/platform-tools/adb"),
        "/opt/homebrew/bin/adb",
        "/usr/local/bin/adb",
    ]
    for c in candidates:
        if c and os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    return ""


class LocalAdbBackend(SshAdbBackend):
    """Runs adb directly on this machine (e.g. heckler-tui on the iMac with the phone attached)."""

    def __init__(self, serial: str | None = None, package: str = "dev.stefan.heckler",
                 adb_path: str = "") -> None:
        super().__init__(host="local", serial=serial, package=package)
        self.label = "local adb"
        self.adb_path = find_local_adb(adb_path) or (adb_path or "adb")

    def host_shell(self, command: str, timeout: float = 8.0) -> str:
        """Run a read-only diagnostics command on the local host (iMac when TUI runs there)."""
        try:
            p = subprocess.run(["/bin/sh", "-c", command], capture_output=True, text=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise AgentError(f"host command timeout after {timeout:.0f}s")
        except FileNotFoundError:
            raise AgentError("shell not found on this host")
        if p.returncode != 0 and not (p.stdout or "").strip():
            lines = (p.stderr or p.stdout or "").strip().splitlines()
            raise AgentError(lines[-1] if lines else f"host command exit {p.returncode}")
        return p.stdout

    def _run_adb(self, args: list[str], timeout: float = 8.0) -> str:
        cmd = [self.adb_path] + (["-s", self.serial] if self.serial else []) + args
        with self.lock:
            try:
                p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
            except subprocess.TimeoutExpired:
                raise AgentError(f"adb timeout after {timeout:.0f}s")
            except FileNotFoundError:
                raise AgentError(f"adb not found ({self.adb_path}); set adb_path in ~/.config/heckler/config.json or install platform-tools")
        if p.returncode != 0:
            lines = (p.stderr or p.stdout or "").strip().splitlines()
            raise AgentError(lines[-1] if lines else f"adb exit {p.returncode}")
        return p.stdout


DEFAULT_AUTO = {
    "enabled": True,
    "modules": "cpu,memory,storage",
    "budget_min": 15,
    "baseline": 20,
    "ramp": 5,
    "dwell": 20,
    "stair_hold": 20,
    "soak": 60,
    "screening": 50,
    "confirm": 2,
    "sham": True,
    "seed": 0,
}

# Churn presets live in the config (churn_presets); no app-specific packages in code.
CHURN_PRESETS: dict = {}

# Auto protocol phases in which app churn runs: stress phases only.
# Baseline, sham control, recovery and ramp-down stay clean so comparisons remain valid.
CHURN_ACTIVE_PHASES = {"screen", "stair", "soak", "combo", "manual"}

DEFAULT_CHURN = {
    "enabled": False,        # start with app churn active in monitor mode (same as pressing c)
    "preset": "core",        # core | observed | camera | custom (targets below)
    "targets": [],           # optional explicit list: [{"label": "...", "package": "..."} or {"label": "...", "intent": "..."}]
    "hold_ms": 3000,         # time each launched app stays in front before the next action
    "gap_ms": 1000,          # pause after HOME/force-stop reset per cycle
    "cold_start": False,     # force-stop each package before launching (true cold starts)
    "reset": "home",         # home | force_stop | none
}

DEFAULT_CONFIG = {
    "transport": "auto",          # auto | local | ssh
    "host": DEFAULT_HOST,         # ssh host for transport=ssh
    "serial": "",                 # optional adb -s serial
    "adb_path": "",               # optional explicit adb binary for transport=local
    "plugin_package": "",  # from config.json (app package that hosts heckler-plugin)
    "auto": dict(DEFAULT_AUTO),   # auto session profile used by the TUI start_auto key
    "app_churn": dict(DEFAULT_CHURN),  # host-side app launch churn (via adb on the phone)
    "churn_presets": {},               # preset name -> [{label, package|intent}, ...] from config.json
}


def config_path() -> str:
    return os.path.expanduser(os.environ.get("HECKLER_CONFIG", "~/.config/heckler/config.json"))


def _default_config_candidates() -> list[str]:
    here = os.path.dirname(os.path.abspath(__file__))
    return [
        os.path.join(here, "config.default.json"),
        os.path.expanduser("~/.local/share/heckler/config.default.json"),
        os.path.expanduser("~/dev/heckler/tui/config.default.json"),
    ]


def _read_json_file(path: str) -> dict:
    try:
        with open(os.path.expanduser(path), "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def load_config(path: str | None = None) -> dict:
    cfg = dict(DEFAULT_CONFIG)
    cfg["auto"] = dict(DEFAULT_AUTO)
    cfg["app_churn"] = dict(DEFAULT_CHURN)
    cfg["churn_presets"] = {}
    p = path or config_path()
    data = _read_json_file(p)
    if not data:
        # fresh install: fall back to packaged default config
        for cand in _default_config_candidates():
            d = _read_json_file(cand)
            if d:
                data = d
                break
    # defaults file fills fields absent from an existing user config (e.g. churn_presets, plugin_package)
    defaults_data = data
    if os.path.abspath(os.path.expanduser(p)) != os.path.abspath(os.path.expanduser(config_path())):
        pass
    for cand in _default_config_candidates():
        d = _read_json_file(cand)
        if d:
            for k in ("plugin_package", "churn_presets"):
                if not data.get(k) and d.get(k):
                    defaults_data = dict(defaults_data)
                    defaults_data[k] = d[k]
            break
    data = defaults_data
    if isinstance(data, dict):
        for k in ("transport", "host", "serial", "adb_path", "plugin_package"):
            if k in data and data[k] is not None:
                cfg[k] = data[k]
        cp = data.get("churn_presets")
        if isinstance(cp, dict):
            cfg["churn_presets"] = {str(name): [dict(t) for t in targets if isinstance(t, dict)]
                                    for name, targets in cp.items() if isinstance(targets, list)}
        auto = data.get("auto")
        if isinstance(auto, dict):
            for k, v in auto.items():
                if k in DEFAULT_AUTO and v is not None:
                    cfg["auto"][k] = v
        churn = data.get("app_churn")
        if isinstance(churn, dict):
            for k, v in churn.items():
                if k in DEFAULT_CHURN and v is not None:
                    cfg["app_churn"][k] = v
    global CHURN_PRESETS
    CHURN_PRESETS = dict(cfg["churn_presets"])
    return cfg


def build_auto_args(auto: dict) -> list[str]:
    """Translate the TUI auto config into AdbStarter extras for AdbStartActivity."""
    a = dict(DEFAULT_AUTO)
    a.update(auto or {})
    if not a.get("enabled", True):
        return []
    args: list[str] = []
    mods = str(a.get("modules") or "").strip()
    if mods:
        args += ["--es", "modules", mods]
    for key in ("budget_min", "baseline", "dwell", "stair_hold", "soak", "screening", "confirm"):
        if key in a and a[key] is not None:
            try:
                args += ["--ei", key, str(int(round(float(a[key]))))]
            except Exception:
                pass
    try:
        args += ["--ef", "ramp", str(float(a.get("ramp", 2)))]
    except Exception:
        pass
    try:
        sd = int(a.get("seed", 0) or 0)
        if sd != 0:
            args += ["--el", "seed", str(sd)]
    except Exception:
        pass
    args += ["--ez", "sham", "true" if a.get("sham", True) else "false"]
    return args


def local_adb_has_device(adb_path: str = "", serial: str = "") -> bool:
    """True when a local adb binary exists AND actually sees an attached device in 'device' state."""
    adb = find_local_adb(adb_path or "")
    if not adb:
        return False
    try:
        p = subprocess.run([adb] + (["-s", serial] if serial else []) + ["devices"],
                           capture_output=True, text=True, timeout=3.0)
        for line in (p.stdout or "").splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                return True
    except Exception:
        return False
    return False


def make_backend(transport: str, host: str, serial: str, adb_path: str) -> SshAdbBackend:
    t = (transport or "auto").lower()
    if t == "auto":
        # Prefer local adb only when it really sees a device; otherwise use the configured SSH
        # host (e.g. heckler-tui on the pi5 while the phone is attached to the iMac).
        if local_adb_has_device(adb_path or "", serial or ""):
            t = "local"
        elif host:
            t = "ssh"
        elif find_local_adb(adb_path or ""):
            t = "local"
        else:
            t = "ssh"
    if t == "local":
        return LocalAdbBackend(serial=serial or None, adb_path=adb_path or "")
    return SshAdbBackend(host=host, serial=serial or None)


def resolve_churn_targets(churn: dict) -> list[dict]:
    targets = churn.get("targets")
    if isinstance(targets, list) and targets:
        out = []
        for t in targets:
            if isinstance(t, dict) and (t.get("package") or t.get("intent")):
                out.append(dict(t))
        return out
    preset = str(churn.get("preset") or "core").lower()
    presets = CHURN_PRESETS or {}
    chosen = presets.get(preset)
    if chosen is None:
        chosen = presets.get("core") or (next(iter(presets.values())) if presets else [])
    return [dict(t) for t in chosen]


class AppChurnWorker:
    """Host-side app launch churn: launches configured apps through adb, resets to HOME / force-stops.

    Runs on its own thread; each launch/HOME/reset is sent to heckler-agent as a timeline marker
    (when a run is active) so cutouts/gaps/plugin events can be aligned with app switches.
    """

    def __init__(self, backend, targets: list[dict], cfg: dict, on_event) -> None:
        self.backend = backend
        self.targets = targets
        self.cfg = cfg
        self.on_event = on_event
        self.stop_event = threading.Event()
        self.pause_event = threading.Event()
        self.thread: threading.Thread | None = None
        self.active = False
        self.current = ""
        self.launches = 0
        self.cycles = 0
        self._start_idx = 0
        self.preset = str(cfg.get("preset") or "custom")

    def _ms(self, key: str, default: int) -> int:
        try:
            return max(0, min(60000, int(cfg_num(self.cfg.get(key, default)))))
        except Exception:
            return default

    def _marker(self, typ: str, detail: str) -> None:
        try:
            self.backend.broadcast("marker", {"type": typ, "detail": detail})
        except Exception:
            pass

    def _run(self, args: list[str], timeout: float = 8.0) -> str:
        if args and args[0] == "shell":
            return self.backend.shell(args[1:], timeout=timeout)
        return self.backend._run_adb(args, timeout=timeout)

    def _label(self, t: dict) -> str:
        return str(t.get("label") or t.get("package") or t.get("intent") or "app")

    def _launch(self, t: dict) -> None:
        pkg = t.get("package")
        intent = t.get("intent")
        label = self._label(t)
        cold = bool(self.cfg.get("cold_start", False))
        if cold and pkg:
            try:
                self._run(["shell", "am", "force-stop", str(pkg)])
            except Exception:
                pass
        if intent:
            self._run(["shell", "am", "start", "-a", str(intent)])
            detail = f"{label} ({intent})"
        else:
            self._run(["shell", "monkey", "-p", str(pkg), "-c", "android.intent.category.LAUNCHER", "1"])
            detail = f"{label} ({pkg})"
        self.launches += 1
        self._marker("app_launch", detail)
        self.on_event("INFO", "app_churn", f"launched {label}")

    def _reset_cycle(self, targets: list[dict]) -> None:
        reset = str(self.cfg.get("reset", "home")).lower()
        if reset == "home":
            try:
                self._run(["shell", "input", "keyevent", "KEYCODE_HOME"])
            except Exception as e:
                self.on_event("WARN", "app_churn", f"HOME failed: {e}")
            self._marker("home", "app_churn cycle reset")
        elif reset == "force_stop":
            for t in targets:
                pkg = t.get("package")
                if pkg:
                    try:
                        self._run(["shell", "am", "force-stop", str(pkg)])
                    except Exception:
                        pass
            self._marker("reset", "app_churn cycle force_stop")

    def start(self) -> bool:
        if self.thread is not None and self.thread.is_alive():
            return False
        if not self.targets:
            self.on_event("WARN", "app_churn", "no valid targets configured")
            return False
        self.stop_event.clear()
        self.pause_event.clear()
        self.active = True
        self.thread = threading.Thread(target=self._loop, name="heckler-tui-churn", daemon=True)
        self.thread.start()
        self.on_event("INFO", "app_churn", f"started · preset={self.preset} · targets={len(self.targets)} · hold={self._ms('hold_ms', 3000)}ms cold={bool(self.cfg.get('cold_start', False))}")
        return True

    def stop(self) -> None:
        if self.stop_event.is_set():
            return
        if not self.active and (self.thread is None or not self.thread.is_alive()):
            return
        self.stop_event.set()
        self.on_event("INFO", "app_churn", "stop requested")

    def pause(self) -> None:
        if not self.active or self.pause_event.is_set():
            return
        self.pause_event.set()
        self.on_event("INFO", "app_churn", "paused (non-stress phase)")
        try:
            self._run(["shell", "input", "keyevent", "KEYCODE_HOME"])
        except Exception:
            pass

    def resume(self) -> None:
        if not self.active or not self.pause_event.is_set():
            return
        self.pause_event.clear()
        self.on_event("INFO", "app_churn", "resumed (stress phase active)")

    def _sleep(self, seconds: float) -> bool:
        """Sleep up to seconds; returns False when stop requested or paused."""
        end = time.monotonic() + max(0.0, seconds)
        while not self.stop_event.is_set() and not self.pause_event.is_set():
            rem = end - time.monotonic()
            if rem <= 0:
                return True
            self.stop_event.wait(min(0.1, rem))
        return False

    def _wait_resumed(self) -> bool:
        while not self.stop_event.is_set():
            if not self.pause_event.is_set():
                return True
            self.stop_event.wait(0.1)
        return False

    def _loop(self) -> None:
        hold = self._ms("hold_ms", 3000)
        gap = self._ms("gap_ms", 1000)
        cold = bool(self.cfg.get("cold_start", False))
        try:
            while not self.stop_event.is_set():
                if not self._wait_resumed():
                    break
                n = len(self.targets)
                if n <= 0:
                    break
                # Rotate the start index on every resumed cycle/phase so short stress phases do
                # not always exercise only the first few configured apps. Record the order used.
                start = self._start_idx % n
                order = list(self.targets[start:]) + list(self.targets[:start])
                self._start_idx = (start + 1) % n
                self._marker("churn_order", ", ".join(self._label(t) for t in order))
                self.on_event("INFO", "app_churn",
                              "order: " + ", ".join(self._label(t) for t in order[:6]) + (" …" if n > 6 else ""))
                for t in order:
                    if self.stop_event.is_set() or self.pause_event.is_set():
                        break
                    self.current = self._label(t)
                    try:
                        self._launch(t)
                    except Exception as e:
                        self.on_event("WARN", "app_churn", f"launch {self.current} failed: {e}")
                    if not self._sleep(hold / 1000.0):
                        break
                    if cold and t.get("package"):
                        try:
                            self._run(["shell", "am", "force-stop", str(t.get("package"))])
                        except Exception:
                            pass
                if self.stop_event.is_set():
                    break
                if self.pause_event.is_set():
                    continue
                self.cycles += 1
                self._reset_cycle(self.targets)
                self._sleep(gap / 1000.0)
        finally:
            self.current = ""
            self.active = False
            self.on_event("INFO", "app_churn", "stopped")


def cfg_num(v, default: float = 0.0) -> float:
    try:
        return float(v)
    except Exception:
        return default


class LivePoller:
    """Background snapshot poller so ssh/adb latency never blocks key handling."""

    def __init__(self, backend: SshAdbBackend, interval: float = 0.7) -> None:
        self.backend = backend
        self.interval = interval
        self.stop_event = threading.Event()
        self.lock = threading.Lock()
        self.latest: dict | None = None
        self.latest_error = ""
        self.link = {"phone": False, "agent": False}
        self.version = 0
        self.thread = threading.Thread(target=self._loop, name="heckler-tui-poll", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()

    def _loop(self) -> None:
        while not self.stop_event.is_set():
            try:
                snap = self.backend.snapshot()
                with self.lock:
                    self.latest = snap
                    self.latest_error = ""
                    self.link = {"phone": True, "agent": True}
                    self.version += 1
            except Exception as e:
                phone = False
                try:
                    phone = bool(self.backend.phone_connected())
                except Exception:
                    pass
                with self.lock:
                    self.latest_error = str(e)
                    self.link = {"phone": phone, "agent": False}
                    self.version += 1
            self.stop_event.wait(self.interval)

    def link_status(self) -> dict:
        with self.lock:
            return dict(self.link)

    def pop_update(self, applied: int) -> tuple[int, dict | None, str]:
        with self.lock:
            if self.version == applied:
                return applied, None, ""
            return self.version, self.latest, self.latest_error

    def force_refresh(self) -> None:
        # trigger an immediate poll when an interactive command was just sent
        try:
            snap = self.backend.snapshot()
            with self.lock:
                self.latest = snap
                self.latest_error = ""
                self.link = {"phone": True, "agent": True}
                self.version += 1
        except Exception as e:
            phone = False
            try:
                phone = bool(self.backend.phone_connected())
            except Exception:
                pass
            with self.lock:
                self.latest_error = str(e)
                self.link = {"phone": phone, "agent": False}
                self.version += 1


class AudioAppPoller:
    """Background poller for the currently playing audio app (dumpsys media_session/audio)."""

    def __init__(self, backend, interval: float = 1.5) -> None:
        self.backend = backend
        self.interval = interval
        self.stop_event = threading.Event()
        self.lock = threading.Lock()
        self.latest = {"package": "", "playing": False, "source": "", "title": "", "subtitle": ""}
        self.thread = threading.Thread(target=self._loop, name="heckler-tui-audioapp", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()

    def status(self) -> dict:
        with self.lock:
            return dict(self.latest)

    def _loop(self) -> None:
        while not self.stop_event.is_set():
            try:
                info = self.backend.active_audio_app()
            except Exception:
                info = {"package": "", "playing": False, "source": "error", "title": "", "subtitle": ""}
            with self.lock:
                self.latest = info
            self.stop_event.wait(self.interval)


TONE_FREQ_HZ = 440.0
TONE_SECONDS = 180.0
TONE_RATE = 48000
TONE_REMOTE = "/sdcard/Music/heckler-440hz-tone.wav"
PERFETTO_CFG_REMOTE = "/data/local/tmp/heckler-perfetto.cfg"
PERFETTO_TRACE_DIR = "/data/misc/perfetto-traces"
# 192 MB ring buffer: an 8 MB buffer wrapped after ~2.7 s under CPU 100 % stress.
# sched_switch/waking cover scheduler latency; atrace audio covers AudioFlinger/HAL slices.
# binder_driver and atrace sched were dropped to cut trace volume (~3 MB/s -> ~1.5-2 MB/s).
PERFETTO_CONFIG = (
    "buffers { size_kb: 196608 }\n"
    "duration_ms: 180000\n"
    "data_sources { config { name: \"linux.ftrace\" ftrace_config { "
    "ftrace_events: \"sched/sched_switch\" ftrace_events: \"sched/sched_waking\" "
    "atrace_categories: \"audio\" } } }\n"
)


def build_tone_wav(freq: float = TONE_FREQ_HZ, seconds: float = TONE_SECONDS,
                   rate: int = TONE_RATE) -> bytes:
    """Constant-amplitude sine test tone as 16-bit mono PCM WAV (loop-seamless phase).

    Content control for threshold runs: constant 440 Hz avoids quiet-passage gap false
    positives. seconds is rounded to whole cycles so the loop point has no phase jump.
    """
    import io
    import math
    import struct
    import wave
    cycles = max(1, int(round(freq * seconds)))
    n = int(round(cycles * rate / freq))
    amp = int(32767 * 0.5)
    omega = 2.0 * math.pi * freq / rate
    pcm = b"".join(struct.pack("<h", int(round(amp * math.sin(omega * i)))) for i in range(n))
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm)
    return buf.getvalue()


OS_SAMPLE_CMD = (
    "echo @@AF; dumpsys media.audio_flinger | grep -E 'Normal mixer raw underrun counters|Tracks of which' | head -n 20; "
    "echo @@BT; dumpsys bluetooth_manager | grep -E 'ConnectionState:|State: ON|State: OFF|A2dpOffloadEnabled' | head -n 6; "
    "echo @@MS; dumpsys media_session | grep -E 'package=|state=PlaybackState|description=' | head -n 60; "
    "echo @@AU; dumpsys audio | grep -E 'pack: |state:started|mBluetoothName=' | head -n 40"
)


def parse_os_sample(text: str) -> dict:
    """Parse the minimal dumpsys sample used for OS-layer counters (L3 attribution)."""
    out: dict = {}
    parts = str(text or "").split("@@")
    sections: dict[str, str] = {}
    for chunk in parts:
        head, sep, body = chunk.partition("\n")
        tag = head.strip()
        if sep and tag in ("AF", "BT", "MS", "AU"):
            sections[tag] = sections.get(tag, "") + body
    af = sections.get("AF", "")
    pairs = re.findall(r"Normal mixer raw underrun counters:\s*partial=(\d+)\s+empty=(\d+)", af)
    if pairs:
        out["afPartial"] = sum(int(p) for p, _ in pairs)
        out["afEmpty"] = sum(int(e) for _, e in pairs)
    act = re.findall(r"\d+ Tracks of which (\d+) are active", af)
    if act:
        out["afTracks"] = sum(int(x) for x in act)
    bt = sections.get("BT", "")
    m = re.search(r"ConnectionState:\s*(?:STATE_)?([A-Z_]+)", bt)
    if m:
        out["bt"] = m.group(1)[:24]
    m = re.search(r"State:\s*(ON|OFF)", bt)
    if m:
        out["btOn"] = m.group(1)
    ms = sections.get("MS", "")
    playing = None
    fallback = None
    for block in ms.split("package=")[1:]:
        pkg = block.split()[0] if block.split() else ""
        if not pkg or pkg in ("com.android.server.telecom", "com.android.bluetooth"):
            continue
        st = re.search(r"state=PlaybackState \{state=([A-Z_]+)", block)
        state = st.group(1) if st else ""
        if state == "PLAYING":
            playing = (pkg, state)
            break
        if fallback is None and state:
            fallback = (pkg, state)
    pick = playing or None
    if pick:
        out["mediaApp"] = pick[0][:60]
        out["mediaState"] = pick[1]
        for block in ms.split("package=")[1:]:
            if not block.startswith(pick[0]):
                continue
            mt = re.search(r"description=(.*)$", block, re.M)
            if mt:
                title = mt.group(1).split(", ")[0].strip()
                if title and title.lower() != "null":
                    out["mediaTitle"] = title[:80]
            break
    if "AU" in sections:
        au = sections["AU"]
        out["playersStarted"] = len(re.findall(r"state:started", au))
        m = re.search(r"pack:\s*([^\s]+)", au)
        if m:
            out["focusApp"] = m.group(1)[:60]
        m = re.search(r"gain:\s*(\w+)", au)
        if m:
            out["focusGain"] = m.group(1)[:16]
        m = re.search(r"mBluetoothName=(.+)", au)
        if m and m.group(1).strip() not in ("", "null"):
            out["btName"] = m.group(1).strip()[:60]
    if not out:
        return {}
    return out


class OsCounterPoller:
    """During a live run, polls OS-layer audio counters (~2.5 s) and pushes them to the agent."""

    def __init__(self, backend, is_running_fn, interval: float = 2.5) -> None:
        self.backend = backend
        self.is_running = is_running_fn
        self.interval = interval
        self.stop_event = threading.Event()
        self.last = {}
        self.sent = 0
        self.thread = threading.Thread(target=self._loop, name="heckler-tui-os", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()

    def _loop(self) -> None:
        while not self.stop_event.is_set():
            self.stop_event.wait(self.interval)
            if self.stop_event.is_set():
                break
            try:
                if not self.is_running():
                    continue
                text = self.backend.shell(["sh", "-c", OS_SAMPLE_CMD], timeout=6.0)
                sample = parse_os_sample(text)
                if not sample:
                    continue
                self.last = sample
                self.backend.os_sample(sample)
                self.sent += 1
            except Exception:
                pass


HOST_DATA_SCRIPT = r'''
echo @@SYSTEM
hostname
uname -srm
sw_vers 2>/dev/null || true
uptime
echo @@CPU
sysctl -n vm.loadavg 2>/dev/null || cat /proc/loadavg 2>/dev/null || true
sysctl -n hw.ncpu 2>/dev/null || nproc 2>/dev/null || true
ps -Ao pid,pcpu,pmem,rss,comm -r 2>/dev/null | head -n 16 || true
echo @@MEMORY
sysctl -n hw.memsize 2>/dev/null || grep -E 'MemTotal|MemAvailable' /proc/meminfo 2>/dev/null || true
vm_stat 2>/dev/null | head -n 10 || free -m 2>/dev/null | head -n 4 || true
ps -Ao pid,pcpu,pmem,rss,comm 2>/dev/null | sort -k4 -nr | head -n 12 || true
echo @@THERMAL
pmset -g therm 2>/dev/null | head -n 12 || true
echo @@STORAGE
df -h / 2>/dev/null | head -n 4 || true
echo @@NETWORK
netstat -an 2>/dev/null | grep -c ESTABLISHED 2>/dev/null || true
'''

PHONE_DATA_SCRIPT = r'''
echo @@IDENTITY
getprop ro.product.manufacturer
getprop ro.product.model
getprop ro.product.device
getprop ro.serialno
getprop ro.build.version.release
getprop ro.build.version.sdk
getprop ro.build.display.id
getprop ro.product.cpu.abi
getprop ro.board.platform
uname -a
uptime
cat /proc/loadavg
echo @@MEMORY
grep -E 'MemTotal|MemFree|MemAvailable|Buffers:|^Cached|SwapTotal|SwapFree|SReclaimable|SUnreclaim' /proc/meminfo
ps -A -o PID,USER,RSS,NAME 2>/dev/null | sort -k3 -nr | head -n 16
echo @@CPU
cat /sys/devices/system/cpu/online 2>/dev/null
for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_cur_freq; do echo "$f $(cat $f 2>/dev/null)"; done 2>/dev/null | head -n 12
cat /proc/stat | head -n 9
top -b -n 1 -m 12 2>&1 | head -n 20
echo @@STORAGE
df -h /data /storage/emulated/0 2>/dev/null | head -n 8
echo @@POWER
dumpsys battery | head -n 20
dumpsys thermalservice | grep -E 'Thermal Status|Temperature|mStatus|mCurrent|mLevel' | head -n 25
dumpsys power | grep -E 'mWakefulness=|mIsPowered|mHolding|Display Power|mScreenBrightness' | head -n 16
echo @@AUDIO
dumpsys audio | grep -E '^size:|^device:|MultiFocusStack|Devices:|STREAM_MUSIC|Current: 1' | head -n 25
dumpsys audio | grep -E 'requestAudioFocus|abandonAudioFocus' | tail -n 5
dumpsys media_session | grep -E 'package=|active=|state=PlaybackState|metadata:' | head -n 32
echo @@AUDIOFLINGER
dumpsys media.audio_flinger | grep -E 'Output thread|Standby:|HAL frame|Normal mixer raw underrun|Tracks of which|No FastMixer|FastMixer' | head -n 25
echo @@BLUETOOTH
dumpsys bluetooth_manager | grep -E 'ConnectionState:|State:|A2dpOffloadEnabled|mConnectionState:' | head -n 14
echo @@NETWORK
ip -brief addr 2>/dev/null | head -n 10
echo @@WINDOW
dumpsys window | grep -E 'mCurrentFocus|mFocusedApp|mAwake|mScreenOnEarly|mDreamingLockscreen' | head -n 10
wm size
wm density
dumpsys activity activities | grep -E 'topResumedActivity|ResumedActivity' | head -n 4
echo @@CRASHLOG
logcat -d -v brief -b crash -t 12 2>/dev/null | tail -n 12
'''


def _marked_sections(raw: str, expected: list[str]) -> list[dict]:
    """Split output containing '@@NAME' marker lines into named sections."""
    by_name: dict[str, list[str]] = {name: [] for name in expected}
    order: list[str] = []
    current: str | None = None
    for line in (raw or "").replace("\r", "").splitlines():
        t = line.strip()
        if t.startswith("@@"):
            name = t[2:].strip()
            current = name
            if name not in by_name:
                by_name[name] = []
            if name not in order:
                order.append(name)
            continue
        if current is not None:
            by_name[current].append(line.rstrip())
    if not order:
        # command produced no markers at all (error text, timeout fragment, ...)
        lines = [ln.rstrip() for ln in (raw or "").splitlines() if ln.strip()]
        return [{"name": expected[0] if expected else "OUTPUT", "lines": lines[:80]}]
    out: list[dict] = []
    for name in expected:
        if name not in order and not by_name.get(name):
            continue
        lines = by_name.get(name, [])
        while lines and not lines[0].strip():
            lines.pop(0)
        while lines and not lines[-1].strip():
            lines.pop()
        out.append({"name": name, "lines": lines})
    for name in order:
        if name not in expected:
            lines = by_name.get(name, [])
            while lines and not lines[0].strip():
                lines.pop(0)
            while lines and not lines[-1].strip():
                lines.pop()
            out.append({"name": name, "lines": lines})
    return out


def _parse_ps_rows(lines: list[str], limit: int = 7) -> list[dict]:
    rows = []
    for ln in lines:
        parts = ln.strip().split(None, 4)
        if len(parts) == 5 and parts[0].isdigit():
            try:
                cpu = float(parts[1]); mem = float(parts[2]); rss_mb = int(parts[3]) / 1024.0
            except Exception:
                continue
            cmd = parts[4].split()[0] if parts[4].split() else parts[4]
            cmd = os.path.basename(cmd)
            rows.append({"pid": int(parts[0]), "cpu": cpu, "mem": mem, "rss_mb": rss_mb, "cmd": cmd[:26]})
            if len(rows) >= limit:
                break
    return rows


def _parse_df(lines: list[str]) -> dict:
    for ln in lines:
        t = ln.strip()
        parts = t.split()
        if len(parts) >= 5 and "/" in t and "%" in t and not t.startswith("Filesystem"):
            cap = parts[4].rstrip("%")
            try:
                pct = int(float(cap))
            except Exception:
                pct = 0
            return {"size": parts[1], "used": parts[2], "avail": parts[3], "pct": pct,
                    "mounted": parts[-1] if len(parts) > 5 else ""}
    return {}


def parse_host_info(host: dict) -> dict:
    secs = {s.get("name"): s.get("lines") or [] for s in (host.get("sections") or [])}
    info: dict = {"hostname": "?", "os": "?", "kernel": "", "uptime": "", "load": [], "cores": 0,
                  "mem_total_mb": 0.0, "mem_used_mb": 0.0, "mem_used_pct": 0.0,
                  "disk": {}, "procs_cpu": [], "procs_mem": [], "thermal": "", "estab": 0}
    sys_lines = secs.get("SYSTEM", [])
    if sys_lines:
        info["hostname"] = sys_lines[0].strip()
        os_name = os_ver = ""
        for ln in sys_lines:
            t = ln.strip()
            if t.startswith(("Darwin", "Linux")):
                info["kernel"] = t
            elif t.startswith("ProductName:"):
                os_name = t.split(":", 1)[1].strip()
            elif t.startswith("ProductVersion:"):
                os_ver = t.split(":", 1)[1].strip()
            elif "load average" in t or "load averages" in t:
                info["uptime"] = t
        if os_name or os_ver:
            info["os"] = f"{os_name} {os_ver}".strip()
    cpu_lines = secs.get("CPU", [])
    for ln in cpu_lines:
        t = ln.strip()
        if not t or t.startswith("PID"):
            continue
        if not info["load"]:
            m = re.search(r"([0-9]+(?:\.[0-9]+)?)\s+([0-9]+(?:\.[0-9]+)?)\s+([0-9]+(?:\.[0-9]+)?)", t)
            if m and ("{" in t or len(t.split()) <= 5):
                info["load"] = [float(m.group(1)), float(m.group(2)), float(m.group(3))]
                continue
        if t.isdigit() and info["cores"] == 0:
            info["cores"] = int(t)
            continue
        parts = t.split(None, 4)
        if len(parts) == 5 and parts[0].isdigit():
            try:
                cmd = os.path.basename(parts[4].split()[0])
                info["procs_cpu"].append({"pid": int(parts[0]), "cpu": float(parts[1]), "mem": float(parts[2]),
                                          "rss_mb": int(parts[3]) / 1024.0, "cmd": cmd[:26]})
            except Exception:
                pass
            if len(info["procs_cpu"]) >= 7:
                break
    mem_lines = secs.get("MEMORY", [])
    pages: dict[str, int] = {}
    page_size = 4096
    for ln in mem_lines:
        t = ln.strip()
        if not t:
            continue
        if t.isdigit() and info["mem_total_mb"] == 0:
            info["mem_total_mb"] = int(t) / (1024.0 * 1024.0)
            continue
        if "page size of" in t:
            m = re.search(r"page size of (\d+)", t)
            if m:
                page_size = int(m.group(1))
            continue
        if t.startswith("Pages ") or t.startswith('"Pages') or t.startswith("File-backed") or t.startswith("Anonymous"):
            m = re.match(r"[^:]+:\s+(\d+)", t)
            if m:
                pages[t.split(":", 1)[0].strip()] = int(m.group(1))
            continue
        parts = t.split(None, 4)
        if len(parts) == 5 and parts[0].isdigit():
            try:
                cmd = os.path.basename(parts[4].split()[0])
                info["procs_mem"].append({"pid": int(parts[0]), "cpu": float(parts[1]), "mem": float(parts[2]),
                                          "rss_mb": int(parts[3]) / 1024.0, "cmd": cmd[:26]})
            except Exception:
                pass
    if info["mem_total_mb"] <= 0 and pages:
        # Linux fallback not expected on the iMac, leave what we have
        pass
    if pages and info["mem_total_mb"] > 0:
        active = pages.get("Pages active", 0)
        wired = pages.get("Pages wired down", 0)
        comp = pages.get("Pages occupied by compressor", 0)
        used_pages = active + wired + comp
        total_pages = info["mem_total_mb"] * 1024.0 * 1024.0 / page_size
        used_mb = used_pages * page_size / (1024.0 * 1024.0)
        info["mem_used_mb"] = used_mb
        info["mem_used_pct"] = max(0.0, min(100.0, used_pages / total_pages * 100.0 if total_pages > 0 else 0.0))
        info["mem_pressure"] = (pages.get("Pages free", 0) + pages.get("Pages speculative", 0)) * page_size / (1024.0 * 1024.0)
    info["disk"] = _parse_df(secs.get("STORAGE", []))
    therm = [ln.strip() for ln in secs.get("THERMAL", []) if ln.strip()]
    info["thermal"] = therm[0] if therm else ""
    net = [ln.strip() for ln in secs.get("NETWORK", []) if ln.strip()]
    if net:
        try:
            info["estab"] = int(net[0].split()[0])
        except Exception:
            info["estab"] = 0
    return info


def parse_adb_info(adb: dict) -> dict:
    secs = {s.get("name"): s.get("lines") or [] for s in (adb.get("sections") or [])}
    info: dict = {"devices": [], "state": "", "version": "", "features": 0, "error": adb.get("error", "")}
    for ln in secs.get("DEVICES", []):
        t = ln.strip()
        if not t or t.startswith("List of devices") or t.startswith("*"):
            continue
        parts = t.split()
        if len(parts) >= 2:
            d = {"serial": parts[0], "state": parts[1], "model": "", "device": "", "transport": "", "extra": ""}
            for tok in parts[2:]:
                if tok.startswith("model:"):
                    d["model"] = tok.split(":", 1)[1]
                elif tok.startswith("device:"):
                    d["device"] = tok.split(":", 1)[1]
                elif tok.startswith("transport_id:"):
                    d["transport"] = tok.split(":", 1)[1]
            info["devices"].append(d)
    st = secs.get("STATE", [])
    info["state"] = st[0].strip() if st else ""
    ver = secs.get("VERSION", [])
    info["version"] = ver[0].strip() if ver else ""
    info["features"] = len([ln for ln in secs.get("FEATURES", []) if ln.strip()])
    return info


def parse_phone_info(phone: dict, prev_ticks: dict | None = None) -> tuple[dict, dict]:
    secs = {s.get("name"): s.get("lines") or [] for s in (phone.get("sections") or [])}
    info: dict = {"manufacturer": "", "model": "?", "device": "", "serial": "", "release": "?",
                  "sdk": "?", "abi": "", "board": "", "uname": "", "uptime": "", "load": [],
                  "cpu_pct": 0.0, "core_pct": [], "freq_min_mhz": 0.0, "freq_max_mhz": 0.0,
                  "cores_online": "", "mem_total_mb": 0.0, "mem_available_mb": 0.0, "mem_used_pct": 0.0,
                  "swap_total_mb": 0.0, "swap_used_mb": 0.0, "procs_cpu": [], "procs_mem": [],
                  "storage": {}, "batt_pct": -1, "batt_temp_c": None, "batt_status": "",
                  "usb_powered": False, "ac_powered": False, "thermal_status": -1,
                  "wakefulness": "", "devices": "", "focus": "", "media_app": "", "media_state": "",
                  "media_title": "", "af_underrun_partial": None, "af_underrun_empty": None,
                  "af_tracks_active": None, "af_tracks_total": None, "af_outputs": [],
                  "bt_adapter": "", "bt_a2dp": "", "interfaces": [], "focus_window": "",
                  "top_activity": "", "screen_on": None, "dreaming": None, "crash_lines": 0,
                  "packages": []}
    ident = secs.get("IDENTITY", [])
    if len(ident) >= 12:
        (info["manufacturer"], info["model"], info["device"], info["serial"], info["release"],
         info["sdk"], _, info["abi"], info["board"], info["uname"], info["uptime"], loadline) = [x.strip() for x in ident[:12]]
        m = re.search(r"([0-9]+(?:\.[0-9]+)?)\s+([0-9]+(?:\.[0-9]+)?)\s+([0-9]+(?:\.[0-9]+)?)", loadline)
        if m:
            info["load"] = [float(m.group(1)), float(m.group(2)), float(m.group(3))]
    # memory
    mem_lines = secs.get("MEMORY", [])
    for ln in mem_lines:
        m = re.match(r"(MemTotal|MemFree|MemAvailable|SwapTotal|SwapFree|Cached|Buffers):\s+(\d+)\s+kB", ln.strip())
        if m:
            kb = int(m.group(2)) / 1024.0
            if m.group(1) == "MemTotal":
                info["mem_total_mb"] = kb
            elif m.group(1) == "MemAvailable":
                info["mem_available_mb"] = kb
            elif m.group(1) == "SwapTotal":
                info["swap_total_mb"] = kb
            elif m.group(1) == "SwapFree":
                info["swap_used_mb"] = max(0.0, info["swap_total_mb"] - kb)
        else:
            parts = ln.strip().split(None, 3)
            if len(parts) == 4 and parts[0].isdigit():
                try:
                    info["procs_mem"].append({"pid": int(parts[0]), "user": parts[1],
                                              "rss_mb": int(parts[2]) / 1024.0, "cmd": parts[3][:28]})
                except Exception:
                    pass
    if info["mem_total_mb"] > 0:
        info["mem_used_pct"] = max(0.0, min(100.0, (info["mem_total_mb"] - info["mem_available_mb"]) / info["mem_total_mb"] * 100.0))
    info["procs_mem"] = info["procs_mem"][:8]
    # cpu
    cpu_lines = secs.get("CPU", [])
    freq_vals = []
    stats_lines = []
    top_lines_start = None
    for idx, ln in enumerate(cpu_lines):
        t = ln.strip()
        if not t:
            continue
        if "scaling_cur_freq" in t:
            parts = t.split()
            if len(parts) >= 2 and parts[-1].isdigit():
                try:
                    freq_vals.append(int(parts[-1]) / 1000.0)
                except Exception:
                    pass
        elif t.startswith("cpu") and not t.startswith("cpufreq"):
            stats_lines.append(t)
        elif "%cpu" in t and "%idle" in t:
            top_lines_start = idx + 1
            m1 = re.search(r"(\d+)%cpu", t); m2 = re.search(r"(\d+)%idle", t)
            if m1 and m2 and int(m1.group(1)) > 0:
                info["cpu_pct"] = max(0.0, min(100.0, (1.0 - int(m2.group(1)) / int(m1.group(1))) * 100.0))
        elif info["cores_online"] == "" and re.match(r"^[0-9,\-]+$", t):
            info["cores_online"] = t
            if "-" in t:
                try:
                    a, b = t.split("-", 1)
                    info["cores_online"] = str(int(b) - int(a) + 1)
                except Exception:
                    pass
    if freq_vals:
        info["freq_min_mhz"] = min(freq_vals)
        info["freq_max_mhz"] = max(freq_vals)
    # per-core cpu delta from /proc/stat
    new_ticks: dict = {}
    core_pct: list[float] = []
    for t in stats_lines:
        parts = t.split()
        name = parts[0]
        try:
            vals = [int(x) for x in parts[1:9]]
        except Exception:
            continue
        idle = vals[3] + (vals[4] if len(vals) > 4 else 0)
        total = sum(vals)
        new_ticks[name] = (total, idle)
        if prev_ticks and name in prev_ticks and name != "cpu":
            pt, pi = prev_ticks[name]
            dt = total - pt; di = idle - pi
            if dt > 0:
                core_pct.append(max(0.0, min(100.0, (1.0 - di / dt) * 100.0)))
    if core_pct:
        info["core_pct"] = core_pct
        if info["cpu_pct"] <= 0.0:
            info["cpu_pct"] = sum(core_pct) / len(core_pct)
    elif new_ticks.get("cpu") and prev_ticks and "cpu" in prev_ticks:
        dt = new_ticks["cpu"][0] - prev_ticks["cpu"][0]
        di = new_ticks["cpu"][1] - prev_ticks["cpu"][1]
        if dt > 0:
            info["cpu_pct"] = max(0.0, min(100.0, (1.0 - di / dt) * 100.0))
    if top_lines_start is not None:
        for ln in cpu_lines[top_lines_start:]:
            parts = ln.strip().split()
            if len(parts) >= 12 and parts[0].isdigit() and parts[7] in ("S", "R", "D", "I", "T", "Z"):
                if " ".join(parts[11:]).startswith(("top ", "top")):
                    continue
                try:
                    info["procs_cpu"].append({"pid": int(parts[0]), "user": parts[1], "cpu": float(parts[8]),
                                              "mem": float(parts[9]), "cmd": " ".join(parts[11:])[:28]})
                except Exception:
                    pass
            if len(info["procs_cpu"]) >= 8:
                break
    info["storage"] = _parse_df(secs.get("STORAGE", []))
    # power / thermal
    for ln in secs.get("POWER", []):
        t = ln.strip()
        m = re.match(r"level:\s*(\d+)", t)
        if m:
            info["batt_pct"] = int(m.group(1))
        m = re.match(r"temperature:\s*(\d+)", t)
        if m:
            info["batt_temp_c"] = int(m.group(1)) / 10.0
        if t.startswith("status:"):
            info["batt_status"] = t.split(":", 1)[1].strip()
        if t.startswith("USB powered:"):
            info["usb_powered"] = t.split(":", 1)[1].strip() == "true"
        if t.startswith("AC powered:"):
            info["ac_powered"] = t.split(":", 1)[1].strip() == "true"
        m = re.search(r"Thermal Status:\s*(\d+)", t)
        if m:
            info["thermal_status"] = int(m.group(1))
        m = re.search(r"mWakefulness=(\w+)", t)
        if m:
            info["wakefulness"] = m.group(1)
    # audio / sessions / flinger / bluetooth / window
    for ln in secs.get("AUDIO", []):
        t = ln.strip()
        if t.startswith("Devices:"):
            info["devices"] = t.split(":", 1)[1].strip()
        if "requestAudioFocus" in t or "abandonAudioFocus" in t:
            action = "focus request" if "requestAudioFocus" in t else "focus abandon"
            m = re.search(r"callingPack=(\S+)", t)
            pkg = m.group(1) if m else "?"
            info["focus"] = f"{action} · {pkg}"
        if t.startswith("package="):
            info["_cur_pkg"] = t.split("=", 1)[1].strip()
        elif t.startswith("active="):
            info["_cur_active"] = t.split("=", 1)[1].strip().lower() == "true"
        elif "state=PlaybackState" in t:
            m = re.search(r"state=([A-Z_]+)\(", t)
            st = m.group(1) if m else ""
            if info.get("_cur_active") and st:
                info["media_app"] = info.get("_cur_pkg", "")
                info["media_state"] = st.lower()
        elif t.startswith("metadata:") and info.get("_cur_active"):
            m = re.search(r"description=(.*)$", t)
            if m and info.get("media_app") and not info["media_title"]:
                desc = m.group(1).strip()
                if desc.lower() != "null":
                    info["media_title"] = desc[:60]
    for ln in secs.get("AUDIOFLINGER", []):
        t = ln.strip()
        m = re.search(r"Normal mixer raw underrun counters:\s*partial=(\d+)\s+empty=(\d+)", t)
        if m:
            info["af_underrun_partial"] = int(m.group(1)); info["af_underrun_empty"] = int(m.group(2))
        m = re.search(r"(\d+) Tracks of which (\d+) are active", t)
        if m:
            info["af_tracks_total"] = int(m.group(1)); info["af_tracks_active"] = int(m.group(2))
        if t.startswith("Output thread"):
            info["af_outputs"].append(t.split(",", 1)[0][:60])
    for ln in secs.get("BLUETOOTH", []):
        t = ln.strip()
        if t.startswith("State:"):
            info["bt_adapter"] = t.split(":", 1)[1].strip()
        if "mConnectionState:" in t:
            m = re.search(r"mConnectionState:\s*(\w+)", t)
            if m:
                info["bt_a2dp"] = m.group(1)
    for ln in secs.get("NETWORK", []):
        parts = ln.strip().split()
        if len(parts) >= 3 and parts[0] != "lo":
            addrs = [x for x in parts[2:] if "." in x or ":" in x]
            info["interfaces"].append((parts[0], addrs[0] if addrs else ""))
    for ln in secs.get("WINDOW", []):
        t = ln.strip()
        if t.startswith("mCurrentFocus="):
            m = re.search(r"u\d+\s+([^}]+)\}", t)
            if m:
                info["focus_window"] = m.group(1).strip()
            else:
                m = re.search(r"\s([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)\}", t)
                info["focus_window"] = m.group(1) if m else t.split("=", 1)[1][:50]
        if t.startswith("mAwake="):
            m = re.search(r"mAwake=(\w+)", t)
            if m:
                info["screen_on"] = m.group(1)
            m = re.search(r"mDreamingLockscreen=(\w+)", t)
            if m:
                info["dreaming"] = m.group(1)
        if "topResumedActivity=" in t:
            m = re.search(r"ActivityRecord\{\S+\s+\S+\s+(\S+)", t)
            if m:
                info["top_activity"] = m.group(1)
    info["crash_lines"] = len([x for x in secs.get("CRASHLOG", []) if x.strip()])
    codes: list[int] = []
    names: list[str] = []
    for ln in secs.get("PACKAGES", []):
        t = ln.strip()
        m = re.match(r"versionCode=(\d+)", t)
        if m:
            codes.append(int(m.group(1)))
        m = re.match(r"versionName=(\S+)", t)
        if m:
            names.append(m.group(1))
    for code, name in zip(codes, names):
        info["packages"].append((name, code))
    info.pop("_cur_pkg", None); info.pop("_cur_active", None)
    return info, new_ticks


class AllDataPoller:
    """Background collector for the ALL DATA mode: host (iMac), adb, phone system and raw agent/plugin.

    Runs only while the ALL DATA page is open so it does not add dumpsys/ssh load during normal
    operation or measurement runs. All commands are read-only diagnostics.
    """

    def __init__(self, backend: SshAdbBackend, interval: float = 3.0) -> None:
        self.backend = backend
        self.interval = interval
        self.stop_event = threading.Event()
        self.wake_event = threading.Event()
        self.enabled = threading.Event()
        self.lock = threading.Lock()
        self.version = 0
        self.latest: dict | None = None
        self.history: dict[str, list[float]] = {
            "host_load": [], "host_mem": [], "phone_cpu": [], "phone_mem": [],
            "phone_temp": [], "phone_batt": [],
        }
        self._prev_phone_ticks: dict = {}
        self.thread = threading.Thread(target=self._loop, name="heckler-tui-alldata", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()
        self.wake_event.set()

    def set_enabled(self, on: bool) -> None:
        if on:
            self.enabled.set()
            self.wake_event.set()
        else:
            self.enabled.clear()

    def force_refresh(self) -> None:
        self.wake_event.set()

    def latest_copy(self) -> dict | None:
        with self.lock:
            return copy.deepcopy(self.latest) if self.latest is not None else None

    def pop_update(self, applied: int) -> tuple[int, dict | None]:
        with self.lock:
            if self.version == applied:
                return applied, None
            return self.version, copy.deepcopy(self.latest)

    def _loop(self) -> None:
        while not self.stop_event.is_set():
            if not self.enabled.is_set():
                self.wake_event.wait(0.2)
                self.wake_event.clear()
                continue
            data = self.collect()
            with self.lock:
                self.latest = data
                self.version += 1
            self.wake_event.wait(self.interval)
            self.wake_event.clear()

    def _collect_host(self) -> dict:
        out = {"target": getattr(self.backend, "host", "local") or "local", "sections": [], "error": ""}
        try:
            raw = self.backend.host_shell(HOST_DATA_SCRIPT, timeout=9.0)
            out["sections"] = _marked_sections(raw, ["SYSTEM", "CPU", "MEMORY", "THERMAL", "STORAGE", "NETWORK"])
        except Exception as e:
            out["error"] = str(e)
            out["sections"] = [{"name": "ERROR", "lines": [str(e)]}]
        return out

    def _collect_adb(self) -> dict:
        out = {"sections": [], "error": ""}
        specs = [
            ("DEVICES", ["devices", "-l"], 4.0),
            ("STATE", ["get-state"], 3.0),
            ("VERSION", ["version"], 3.0),
            ("FEATURES", ["features"], 3.0),
        ]
        sections = []
        errors = []
        for name, args, timeout in specs:
            try:
                raw = self.backend._run_adb(args, timeout=timeout)
                lines = [ln.rstrip() for ln in raw.replace("\r", "").splitlines() if ln.strip()]
                sections.append({"name": name, "lines": lines or ["(no output)"]})
            except Exception as e:
                errors.append(f"{name}: {e}")
                sections.append({"name": name, "lines": [f"error: {e}"]})
        out["sections"] = sections
        out["error"] = "; ".join(errors)
        return out

    def _phone_script(self) -> str:
        script = PHONE_DATA_SCRIPT
        pkg = str(getattr(self.backend, "package", "dev.stefan.heckler") or "dev.stefan.heckler")
        plugin_pkg = str(getattr(self.backend, "plugin_package", "") or "")
        script += "\necho @@PACKAGES\n"
        script += f"dumpsys package {pkg} | grep -E 'versionName|versionCode|lastUpdateTime' | head -n 6\n"
        if plugin_pkg and re.fullmatch(r"[A-Za-z0-9._]+", plugin_pkg):
            script += f"dumpsys package {plugin_pkg} | grep -E 'versionName|versionCode|lastUpdateTime' | head -n 6\n"
        return script

    _PHONE_SECTIONS = ["IDENTITY", "MEMORY", "CPU", "STORAGE", "POWER", "AUDIO", "AUDIOFLINGER",
                       "BLUETOOTH", "NETWORK", "WINDOW", "CRASHLOG", "PACKAGES"]

    def _collect_phone(self) -> dict:
        out = {"sections": [], "error": ""}
        try:
            raw = self.backend._run_adb(["shell", self._phone_script()], timeout=20.0)
            out["sections"] = _marked_sections(raw, self._PHONE_SECTIONS)
        except Exception as e:
            out["error"] = str(e)
            out["sections"] = [{"name": "ERROR", "lines": [str(e)]}]
        return out

    def collect(self) -> dict:
        host = self._collect_host()
        adb = self._collect_adb()
        phone = self._collect_phone()
        host_info = parse_host_info(host)
        phone_info, new_ticks = parse_phone_info(phone, self._prev_phone_ticks)
        self._prev_phone_ticks = new_ticks
        adb_info = parse_adb_info(adb)

        def hist_add(key: str, val: float) -> None:
            arr = self.history.setdefault(key, [])
            arr.append(float(val))
            if len(arr) > 80:
                del arr[:-80]

        if host_info.get("load") and host_info.get("cores"):
            hist_add("host_load", host_info["load"][0] / max(1, host_info["cores"]) * 100.0)
        if host_info.get("mem_used_pct", 0) > 0:
            hist_add("host_mem", host_info["mem_used_pct"])
        if phone_info.get("cpu_pct", 0) > 0:
            hist_add("phone_cpu", phone_info["cpu_pct"])
        if phone_info.get("mem_used_pct", 0) > 0:
            hist_add("phone_mem", phone_info["mem_used_pct"])
        if phone_info.get("batt_temp_c") is not None:
            hist_add("phone_temp", phone_info["batt_temp_c"])
        if phone_info.get("batt_pct", -1) >= 0:
            hist_add("phone_batt", phone_info["batt_pct"])
        return {
            "ts": time.time(),
            "host": host, "adb": adb, "phone": phone,
            "host_info": host_info, "adb_info": adb_info, "phone_info": phone_info,
            "history": copy.deepcopy(self.history),
            "backend": getattr(self.backend, "label", ""),
            "host_target": getattr(self.backend, "host", "local") or "local",
        }


class LiveState(DemoState):
    """Read-only TUI view model populated from heckler-agent snapshots."""

    def __init__(self, label: str) -> None:
        self.is_live = True
        self.raw_snapshot: dict = {}
        self.connection_error = ""
        self.next_label = ""
        self.device = "connecting…"
        self.agent = f"heckler-agent · adb via {label}"
        self.run_id = "—"
        self.mode = ""
        self.phase_kind = ""
        self.running = False
        self.paused = False
        self.finished = False
        self.finish_reason = ""
        self.budget_s = 0
        self.elapsed = 0.0
        self.rng = random.Random(1)
        self.steps = [DemoStep("", "idle", 0.0, {})]
        self.step_idx = 0
        self.step_elapsed = 0.0
        self.intensities = {k: 0.0 for k in STRESSORS}
        self.events: list[EventRec] = []
        self.gaps: list[GapRec] = []
        self.audio_stops: list[AudioStopRec] = []
        self.combos: list[tuple[str, bool, str]] = []
        self.thresholds: list[ThresholdRow] = []
        self.log: list[LogEntry] = []
        self.cpu_hist: list[float] = []
        self.mem_hist: list[float] = []
        self.zone_hist: list[float] = []
        self.dbfs_hist: list[float] = []
        self.beat_hist: list[float] = []
        self.io_hist: list[float] = []
        self.cpu_now = 0.0
        self.freq_now = 0.0
        self.mem_now = 0
        self.zone_now = 0.0
        self.batt_now = 0.0
        self.batt_pct = 0
        self.dbfs_now = 0.0
        self.storage_free_mb = 0
        self.io_w = 0.0
        self.io_r = 0.0
        self.probe_buffer = 0.0
        self.probe_underruns = 0
        self.probe_last = 0.0
        self.probe_max = 0.0
        self.probe_late_count = 0
        self.gap_active = False
        self.safety_label = f"{I_OK} safety OK"
        self.safety_ok = True
        self.capture_label = "n/a"
        self.capture_ok = False
        self._last_run_id: str | None = None
        self._seen_event_ids: set[int] = set()
        self._seen_stop_ids: set[int] = set()
        self._seen_stop_closed: set[int] = set()
        self._seen_gap_count = 0
        self._seen_gap_ids: set[int] = set()
        self._prev_title = ""
        self._prev_running = False
        self._last_tel_seq: int | None = None
        # heckler-plugin probe state (from snapshot.probes)
        self.probes_raw: dict = {}
        self.probe_events: list[dict] = []
        self._seen_probe_event_keys: set[str] = set()
        self.probe_hist: dict[str, dict[str, list[float]]] = {}
        self.probe_last_seq: dict[str, int] = {}
        self.probe_primary: str = ""
        self.probe_age: float | None = None
        self.probe_underruns: int = 0
        self.probe_buffer_ms: float = 0.0
        self.probe_state: str = ""
        self.probe_labels: dict = {}
        self.probe_metrics: dict = {}
        # mini-dashboard state
        self.phone_connected = False
        self.agent_running = False
        self.screen_on = True
        self.keyguard_locked = False
        self.wifi_active = False
        self.mobile_active = False
        self.auto_need_s = 669.0
        self.churn_wanted = False
        self.churn_worker_active = False
        self.churn_has_targets = False
        self.capture_option = False
        self.audio_music_active = False
        self.audio_volume_music = -1
        self.audio_route = ""
        self.active_audio_pkg = ""
        self.active_audio_playing = False
        self.active_audio_source = ""
        self.active_audio_title = ""
        self.active_audio_artist = ""
        self.audio_mode = "none"
        self.monitor_cpu = False
        self.monitor_mem = False
        self.monitor_workers = 0

    def _reset_run(self) -> None:
        self.events = []
        self.gaps = []
        self.audio_stops = []
        self.combos = []
        self.thresholds = []
        self.cpu_hist = []
        self.mem_hist = []
        self.zone_hist = []
        self.dbfs_hist = []
        self.beat_hist = []
        self.io_hist = []
        self._seen_event_ids = set()
        self._seen_stop_ids = set()
        self._seen_stop_closed = set()
        self._seen_gap_count = 0
        self._seen_gap_ids = set()
        self._last_tel_seq = None

    def add_log(self, level: str, source: str, text: str) -> None:
        self.log.append(LogEntry(self.elapsed, level, source, text))
        if len(self.log) > 400:
            self.log = self.log[-400:]

    def add_local_note(self, text: str) -> None:
        self.add_log("NOTE", "host", text.strip())

    @staticmethod
    def _stress_from_intensities(ints: dict | None) -> str:
        parts = []
        for k in STRESSORS:
            try:
                v = float((ints or {}).get(k, 0) or 0)
            except Exception:
                v = 0.0
            if v > 0.5:
                parts.append(f"{DISPLAY[k]} {v:.0f}%")
        return ", ".join(parts) if parts else "no stress"

    @staticmethod
    def _fnum(v, default: float = 0.0) -> float:
        try:
            if v is None:
                return default
            return float(v)
        except Exception:
            return default

    @staticmethod
    def _inum(v, default: int = 0) -> int:
        try:
            if v is None:
                return default
            return int(float(v))
        except Exception:
            return default

    def update_snapshot(self, snapshot: dict) -> None:
        self.connection_error = ""
        self.phone_connected = True
        self.agent_running = True
        self.raw_snapshot = snapshot
        st = snapshot.get("state") or {}
        evs = snapshot.get("events") or []

        dev = st.get("device") or {}
        if dev:
            self.device = f"{dev.get('model') or 'device'} · Android {dev.get('release') or '?'} · SDK {dev.get('sdkInt') or '?'}"
        self.agent = f"heckler-agent {st.get('version') or '?'} · {st.get('package') or 'dev.stefan.heckler'} · adb via {self.agent.split('adb via ')[-1] if 'adb via ' in self.agent else 'iMac'}"

        run_id = st.get("runId") or "—"
        if run_id != self._last_run_id:
            self._last_run_id = run_id
            # Also clear live run data when the agent clears its history (run_id -> "—"),
            # so stale events/gaps/thresholds do not survive a history clear.
            self._reset_run()
            self._prev_title = ""
            self._prev_running = False
            if run_id != "—":
                self.log = []
                self.log.append(LogEntry(0.0, "INFO", "host", f"connected to heckler-agent · run {run_id}"))
            elif not self.log:
                self.log.append(LogEntry(
                    0.0, "INFO", "host",
                    f"connected to heckler-agent {st.get('version') or '?'} · monitor mode (no active run · telemetry 1 Hz)"))
        self.run_id = run_id
        self.mode = st.get("mode") or ""
        ms = st.get("monitorStress") or {}
        if isinstance(ms, dict):
            self.monitor_cpu = bool(ms.get("cpu", False))
            self.monitor_mem = bool(ms.get("memory", False))
            self.monitor_workers = self._inum(ms.get("workers"))
        self.running = bool(st.get("running"))
        self.finished = bool(st.get("finished"))
        self.finish_reason = st.get("finishReason") or ""
        self.budget_s = self._inum(st.get("budgetSec"))
        self.elapsed = self._fnum(st.get("elapsedMs")) / 1000.0
        phase = st.get("phase") or {}
        self.phase_kind = str(phase.get("kind") or "")
        title = phase.get("title") or "idle"
        self.next_label = phase.get("next") or ""
        hold = self._fnum(phase.get("holdSec"))
        dwell = self._fnum(phase.get("dwellElapsedSec"))
        targets_raw = st.get("targets") or {}
        targets = {k: self._fnum(targets_raw.get(k)) for k in STRESSORS}
        self.steps = [DemoStep(str(phase.get("kind") or ""), title, hold, targets)]
        self.step_idx = 0
        self.step_elapsed = dwell
        ints_raw = st.get("intensities") or {}
        self.intensities = {k: self._fnum(ints_raw.get(k)) for k in STRESSORS}

        if self.running and not self._prev_running:
            self.add_log("INFO", "agent", f"{self.mode or 'run'} session started · run {self.run_id}")
        if not self.running and self._prev_running:
            self.add_log("STEP", "agent", f"run finished · {self.finish_reason or 'stopped'}")
        if self.running and title != self._prev_title:
            self.add_log("STEP", "agent", title)
        self._prev_running = self.running
        self._prev_title = title

        # telemetry (appended once per new sample seq)
        tel = st.get("telemetry") or {}
        if tel:
            seq = self._inum(tel.get("seq"), -1)
            if self._last_tel_seq is None or seq != self._last_tel_seq:
                self._last_tel_seq = seq
                self.cpu_now = self._fnum(tel.get("appCpuPct"))
                self.freq_now = self._fnum(tel.get("freqLoadPct"))
                self.mem_now = self._inum(tel.get("memAvailableMb"))
                self.zone_now = self._fnum(tel.get("thermalZoneMaxC"))
                self.batt_now = self._fnum(tel.get("batteryTempC"))
                self.batt_pct = self._inum(tel.get("batteryPct"))
                dbfs = tel.get("dbfs")
                self.dbfs_now = self._fnum(dbfs, -120.0) if dbfs is not None else -120.0
                self.storage_free_mb = self._inum(tel.get("storageFreeMb"))
                self.io_w = self._fnum(tel.get("ioWriteMb"))
                self.io_r = self._fnum(tel.get("ioReadMb"))
                self.screen_on = bool(tel.get("screenOn", self.screen_on))
                self.keyguard_locked = bool(tel.get("keyguardLocked", False))
                self.wifi_active = bool(tel.get("wifiActive", False))
                self.mobile_active = bool(tel.get("mobileDataActive", False))
                self.audio_music_active = bool(tel.get("audioMusicActive", self.audio_music_active))
                self.audio_volume_music = self._inum(tel.get("volumeMusic"), self.audio_volume_music)
                self.audio_route = str(tel.get("audioRoute") or self.audio_route)
                self.cpu_hist.append(self.cpu_now)
                self.mem_hist.append(float(self.mem_now))
                self.zone_hist.append(self.zone_now)
                self.dbfs_hist.append(self.dbfs_now)
                self.io_hist.append(self.io_w)
                for arr in (self.cpu_hist, self.mem_hist, self.zone_hist, self.dbfs_hist, self.io_hist):
                    if len(arr) > 80:
                        del arr[:-80]
        cap = st.get("capture") or {}
        self.gap_active = bool(cap.get("gapActive"))
        cap_state = cap.get("state") or "tap-only"
        self.capture_label = cap_state if len(cap_state) <= 18 else cap_state[:17] + "…"
        self.capture_ok = cap_state.startswith("listening")
        safety = st.get("safety") or {}
        self.safety_ok = bool(safety.get("ok", True))
        self.safety_label = f"{I_OK} safety OK" if self.safety_ok else f"{I_WARN} SAFETY LIMIT HIT"

        # thresholds
        ths: list[ThresholdRow] = []
        for t in st.get("thresholds") or []:
            levels = [str(int(x) if float(x).is_integer() else x) for x in (t.get("levels") or [])]
            ths.append(ThresholdRow(
                str(t.get("stressor") or "?"), levels,
                [self._inum(x) for x in (t.get("trials") or [])],
                [self._inum(x) for x in (t.get("cutOuts") or [])],
                str(t.get("outcome") or ""),
                confirmed=t.get("confirmedLevel") is not None,
            ))
        self.thresholds = ths

        # combinations
        combos: list[tuple[str, bool, str]] = []
        for c in st.get("combos") or []:
            names = [DISPLAY.get(str(x), str(x)) for x in (c.get("stressors") or [])]
            title_c = ("triple " if len(names) >= 3 else "combo ") + " + ".join(names)
            cut = bool(c.get("cutOut"))
            combos.append((title_c, cut, "cutout (attributed to combination)" if cut else "no cutout"))
        self.combos = combos

        # cutout events (from snapshot's event list)
        new_events: list[EventRec] = []
        for e in evs:
            eid = self._inum(e.get("id"))
            stress = self._stress_from_intensities(e.get("intensities"))
            ev = EventRec(
                eid, self._fnum(e.get("tMs")) / 1000.0, str(e.get("source") or "?"),
                str(e.get("phaseText") or ""), stress, str(e.get("attribution") or ""),
                bool(e.get("undone")),
            )
            new_events.append(ev)
            if eid not in self._seen_event_ids:
                self._seen_event_ids.add(eid)
                self.add_log("EVENT", "host", f"cutout #{eid} [{ev.source}] · {stress} · {ev.phase}")
        self.events = new_events

        # audio stop records
        stops: list[AudioStopRec] = []
        for s in st.get("audioStops") or []:
            sid = self._inum(s.get("id"))
            t_start = self._fnum(s.get("tStartMs")) / 1000.0
            t_end_raw = s.get("tEndMs")
            t_end = self._fnum(t_end_raw) / 1000.0 if t_end_raw is not None else None
            stress = self._stress_from_intensities(s.get("intensities"))
            rec = AudioStopRec(sid, t_start, t_end, str(s.get("phaseText") or ""), stress, bool(s.get("recovered")))
            stops.append(rec)
            if sid not in self._seen_stop_ids:
                self._seen_stop_ids.add(sid)
                self.add_log("EVENT", "host", f"{I_PAUSE} audio STOPPED (,) · {stress} · {rec.phase}")
            if rec.recovered and sid not in self._seen_stop_closed:
                self._seen_stop_closed.add(sid)
                self.add_log("EVENT", "host", f"{I_PLAY} audio CONTINUED (.) after {rec.duration(self.elapsed):.1f} s")
        self.audio_stops = stops

        # objective gaps: consume the agent's recent list (dedupe by id) so bursts of
        # multiple gaps between two snapshot polls are all shown
        gaps_state = st.get("objectiveGaps") or {}
        gcount = self._inum(gaps_state.get("count"))
        if gcount < self._seen_gap_count:
            self.gaps = []
            self._seen_gap_count = 0
            self._seen_gap_ids = set()
        recent = gaps_state.get("recent")
        if isinstance(recent, list) and recent:
            for item in recent:
                if not isinstance(item, dict):
                    continue
                gid = self._inum(item.get("id"), 0)
                if gid > 0 and gid in self._seen_gap_ids:
                    continue
                g = GapRec(
                    self._fnum(item.get("tStartMs")) / 1000.0,
                    self._inum(item.get("durationMs")),
                    self._fnum(item.get("minDbfs"), float("nan")),
                    str(item.get("phaseText") or ""),
                    gid,
                )
                self.gaps.append(g)
                if len(self.gaps) > 200:
                    del self.gaps[:-200]
                if gid > 0:
                    self._seen_gap_ids.add(gid)
                self.add_log("EVENT", "capture", f"objective gap {g.duration_ms} ms during {g.phase}")
            self._seen_gap_count = gcount
        elif gcount > self._seen_gap_count:
            last = gaps_state.get("last") or {}
            if last:
                g = GapRec(
                    self._fnum(last.get("tStartMs")) / 1000.0,
                    self._inum(last.get("durationMs")),
                    self._fnum(last.get("minDbfs"), float("nan")),
                    str(last.get("phaseText") or ""),
                )
                self.gaps.append(g)
                self.add_log("EVENT", "capture", f"objective gap {g.duration_ms} ms during {g.phase}")
            self._seen_gap_count = gcount

        # heckler-plugin probe sources (from snapshot.probes)
        probes = snapshot.get("probes") or {}
        if not isinstance(probes, dict):
            probes = {}
        self.probes_raw = probes
        if not probes:
            self.probe_primary = ""
            self.probe_age = None
            self.probe_underruns = 0
            self.probe_buffer_ms = 0.0
            self.probe_state = ""
            self.probe_labels = {}
            self.probe_metrics = {}
            self.beat_hist = []
        else:
            src_names = sorted(probes.keys())
            primary = src_names[0]
            self.probe_primary = primary
            info = probes.get(primary) or {}
            last_pkt = info.get("last") or {}
            if not isinstance(last_pkt, dict):
                last_pkt = {}
            metrics = last_pkt.get("metrics") or {}
            labels = last_pkt.get("labels") or {}
            if not isinstance(metrics, dict):
                metrics = {}
            if not isinstance(labels, dict):
                labels = {}
            seq = self._inum(last_pkt.get("seq"), -1)
            if self.probe_last_seq.get(primary) != seq:
                self.probe_last_seq[primary] = seq
                h = self.probe_hist.setdefault(primary, {})
                for k, v in metrics.items():
                    if isinstance(v, (int, float)) and not isinstance(v, bool):
                        arr = h.setdefault(str(k), [])
                        arr.append(float(v))
                        if len(arr) > 80:
                            del arr[:-80]
            age_ms = self._fnum(info.get("ageMs"), -1.0)
            self.probe_age = age_ms / 1000.0 if age_ms >= 0 else None
            self.probe_underruns = self._inum(metrics.get("underrunCount"))
            self.probe_buffer_ms = self._fnum(metrics.get("bufferedAheadMs"))
            self.probe_state = str(labels.get("stateLabel") or metrics.get("state") or "")
            self.probe_labels = labels
            self.probe_metrics = dict(metrics) if isinstance(metrics, dict) else {}
            if self.probe_age is not None:
                self.beat_hist.append(self.probe_age)
                if len(self.beat_hist) > 80:
                    del self.beat_hist[:-80]
            # accumulate probe events for every source, dedupe by id/ts, mirror into status stream
            for src in src_names:
                inf = probes.get(src) or {}
                for ev in (inf.get("events") or []):
                    if not isinstance(ev, dict):
                        continue
                    if ev.get("id") is not None:
                        key = f"{src}:id:{ev.get('id')}"
                    else:
                        key = f"{src}:ts:{ev.get('monoNanos')}:{ev.get('type')}:{str(ev.get('detail'))[:40]}"
                    if key in self._seen_probe_event_keys:
                        continue
                    self._seen_probe_event_keys.add(key)
                    e = dict(ev)
                    e["source"] = src
                    self.probe_events.append(e)
                    if len(self.probe_events) > 200:
                        del self.probe_events[:-200]
                    etype = str(ev.get("type") or "event")
                    detail = str(ev.get("detail") or "")
                    lvl = "WARN" if etype in ("underrun", "sink_error", "codec_error", "player_error", "load_error", "output_lost") else "PROBE"
                    self.add_log(lvl, "probe", f"{src} {etype}: {detail}")


# ---------------------------------------------------------------------------
# layout: frame = list of rows, each row = list of Seg
# ---------------------------------------------------------------------------

BIG_DIGITS = {
    "0": ["█▀█", "█ █", "▀▀▀"],
    "1": ["▀█ ", " █ ", "▀▀▀"],
    "2": ["▀▀█", "█▀▀", "▀▀▀"],
    "3": ["▀▀█", " ▀█", "▀▀▀"],
    "4": ["█ █", "▀▀█", "  ▀"],
    "5": ["█▀▀", "▀▀█", "▀▀▀"],
    "6": ["█▀▀", "█▀█", "▀▀▀"],
    "7": ["▀▀█", "  █", "  ▀"],
    "8": ["█▀█", "█▀█", "▀▀▀"],
    "9": ["█▀█", "▀▀█", "▀▀▀"],
    ":": [" ", "█", " "],
}
CLOCK_BLOCK_W = 31  # 27 cols big HH:MM:SS + 1 space + 3 cols ".cc"
CLOCK_CLOCK_SEP = " │ "
CLOCK_W = CLOCK_BLOCK_W * 2 + len(CLOCK_CLOCK_SEP)  # wall clock + separator + run-relative clock


def _clock_block(hhmmss: str, frac: str, style_main: str, style_frac: str, label: str) -> list[list[Seg]]:
    big = ["", "", ""]
    for i, ch in enumerate(hhmmss):
        glyph = BIG_DIGITS.get(ch, BIG_DIGITS[":"])
        for r in range(3):
            if i:
                big[r] += " "
            big[r] += glyph[r]
    out: list[list[Seg]] = []
    for r in range(3):
        if r == 0:
            line = [Seg(big[r], style_main), Seg(label[-4:].rjust(4), "dim")]
        elif r == 1:
            line = [Seg(big[r], style_main), Seg(" ", "default"), Seg(frac, style_frac)]
        else:
            line = [Seg(big[r], style_main), Seg(" " * 4, "default")]
        out.append(pad_segments(line, CLOCK_BLOCK_W))
    return out


def build_clock_lines(now: datetime | None = None) -> list[list[Seg]]:
    """Three-row large digital wall clock with normal-size hundredths right-aligned."""
    if now is None:
        now = datetime.now()
    hhmmss = f"{now.hour:02d}:{now.minute:02d}:{now.second:02d}"
    frac = f".{(now.microsecond // 10000) % 100:02d}"
    return _clock_block(hhmmss, frac, "clock", "clock_frac", "WALL")


def build_relative_clock_lines(elapsed: float) -> list[list[Seg]]:
    """Three-row large run-relative clock (elapsed since run start, HH:MM:SS.cc)."""
    txt = fmt_clock_time(elapsed)
    hhmmss, frac = txt[:8], txt[8:]
    return _clock_block(hhmmss, frac, "clock_rel", "clock_rel_frac", " RUN")


def build_dual_clock_lines(elapsed: float, now: datetime | None = None) -> list[list[Seg]]:
    """Wall clock and run-relative clock side by side (3 rows, CLOCK_W cols)."""
    wall = build_clock_lines(now)
    rel = build_relative_clock_lines(elapsed)
    out: list[list[Seg]] = []
    for r in range(3):
        line = wall[r] + [Seg(CLOCK_CLOCK_SEP, "line")] + rel[r]
        out.append(pad_segments(line, CLOCK_W))
    return out


def status_log_width(width: int) -> int:
    return max(36, width - 2 - CLOCK_W - 1)


def overlay_clock(box_rows: list[list[Seg]], width: int, clock_lines: list[list[Seg]] | None = None,
                  elapsed: float = 0.0) -> list[list[Seg]]:
    if clock_lines is None:
        clock_lines = build_dual_clock_lines(elapsed)
    inner_rows = max(0, len(box_rows) - 2)
    for i, cline in enumerate(clock_lines[:inner_rows]):
        row = box_rows[1 + i]
        if not row:
            continue
        border_style = row[-1].style
        limit = width - 1 - CLOCK_W
        trimmed: list[Seg] = []
        rem = limit
        for seg in row[:-1]:
            if rem <= 0:
                break
            t = seg.text[:rem]
            if t:
                trimmed.append(Seg(t, seg.style))
                rem -= len(t)
        if rem > 0:
            trimmed.append(Seg(" " * rem, "default"))
        box_rows[1 + i] = trimmed + pad_segments(cline, CLOCK_W) + [Seg("│", border_style)]
    return box_rows


def make_box(title: str, lines: list[list[Seg]], width: int, height: int,
             focused: bool = False, badge: str = "", tone: str = "line") -> list[list[Seg]]:
    bstyle = "focus" if focused else ("line" if tone == "line" else tone)
    title_style = "focus" if focused else ("title" if tone == "line" else tone)
    inner_w = width - 2
    inner_h = height - 2

    core = f"─ {title} "
    badge_part = f" {badge} ─" if badge else "─"
    fill_n = width - 2 - len(core) - len(badge_part)
    if fill_n < 0:
        badge_part = "─"
        fill_n = width - 2 - len(core) - len(badge_part)
    if fill_n < 0:
        core = f"─ {title[:max(0, width - 8)]} "
        badge_part = "─"
        fill_n = max(0, width - 2 - len(core) - 1)

    top = [
        Seg("╭", bstyle), Seg(core, title_style), Seg("─" * fill_n, bstyle),
        Seg(badge_part, bstyle), Seg("╮", bstyle),
    ]
    top = pad_segments(top, width, bstyle)

    rows: list[list[Seg]] = [top]
    for i in range(inner_h):
        line = lines[i] if i < len(lines) else []
        content = pad_segments([Seg(" ")] + line, inner_w)
        rows.append([Seg("│", bstyle)] + content + [Seg("│", bstyle)])
    rows.append([Seg("╰" + "─" * (width - 2) + "╯", bstyle)])
    return rows


def log_entry_style(entry: LogEntry) -> str:
    """Colour log lines by logical function (same palette as their panels/headers)."""
    if entry.level in ("WARN", "ERROR"):
        return LEVEL_STYLE.get(entry.level, "default")
    text_l = entry.text.lower()
    if entry.source == "capture" or "objective gap" in text_l:
        return "capture"
    if entry.source == "probe" or text_l.startswith("plugin:"):
        return "plugin"
    if entry.source == "app_churn" or "cutout" in text_l or "audio stop" in text_l:
        return "events"
    if entry.source == "agent" or entry.level == "STEP":
        return "agent"
    return LEVEL_STYLE.get(entry.level, "default")


def wrap_log_line(entry: LogEntry, width: int) -> list[Seg]:
    prefix = f"{fmt_clock_time(entry.t)}  {entry.level:<5} {entry.source:<7} "
    text = prefix + entry.text
    style = log_entry_style(entry)
    lines = textwrap.wrap(text, width=max(10, width), break_long_words=True) or [""]
    indent = " " * min(len(prefix), max(0, width - 8))
    out: list[Seg] = []
    for i, ln in enumerate(lines):
        if i == 0:
            out.append(Seg(ln, style))
        else:
            out.append(Seg(indent + ln, style))
    return out


def build_status_lines(demo: DemoState, inner_w: int) -> list[Seg]:
    lines: list[Seg] = []
    for entry in demo.log:
        lines.extend(wrap_log_line(entry, inner_w))
    return lines


def _threshold_levels(demo: DemoState) -> list[str]:
    """Level columns for the threshold table, derived from the run's own stairLevels."""
    cols: list[str] = []
    for row in demo.thresholds:
        for lvl in row.levels:
            if lvl not in cols:
                cols.append(lvl)
    if not cols:
        cols = ["30", "50", "70", "85", "100"]
    return cols


def _threshold_cell(row: ThresholdRow, lvl: str) -> tuple[str, str]:
    """Return (text, style) for one stressor row at the given level."""
    try:
        i = row.levels.index(lvl)
    except ValueError:
        return "—", "dim"
    if i >= len(row.trials) or row.trials[i] <= 0:
        return "—", "dim"
    hits = row.hits[i] if i < len(row.hits) else 0
    cell = f"{hits}/{row.trials[i]}"
    if hits <= 0:
        return cell, "default"
    return cell, ("good" if row.confirmed else "warn")


def build_analysis_lines(demo: DemoState, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    w = max(40, inner_w)

    if demo.is_live and not demo.running and not demo.cpu_hist:
        out.append([Seg(f" {I_PLAY} AGENT IDLE", "title"),
                    Seg("  no active run on heckler-agent", "warn")])
        out.append([Seg("  press a in CONTROL to start an auto session, or m for a manual session", "default")])
        out.append([Seg("  (click this terminal window first so it has keyboard focus)", "dim")])
        out.append([])
        out.append([Seg(" waiting for telemetry…", "dim")])
        return out

    def section(title: str, note: str = "") -> None:
        segs = [Seg(title, "title")]
        if note:
            segs.append(Seg("  " + note, "dim"))
        out.append(segs)

    # --- live telemetry -----------------------------------------------------
    section(f" {I_CHART} LIVE TELEMETRY", "1 Hz telemetry · 1 Hz probe · Braille curves (demo values)")

    # label 14 + 2-row Braille curve + 2 + value 13 + detail; 2 rows per metric
    curve_w = max(12, min(58, w - 14 - 2 - 12 - 1 - 30))

    def metric_row(label: str, values: list[float], value: str, detail: str,
                   vstyle: str = "default", sstyle: str = "agent", invert: bool = False) -> None:
        # invert flips the plotted curve only (e.g. memory: up = less available = more stress);
        # the numeric value next to the curve always stays the real measurement.
        chart = braille_chart([-v for v in values] if invert else values, curve_w, rows=2)
        out.append([Seg(f"{label:<13} ", "agent"), Seg(chart[0], sstyle),
                    Seg("  "), Seg(f"{value:<12}  ", vstyle), Seg(detail, "dim")])
        out.append([Seg(" " * 14, "dim"), Seg(chart[1], sstyle)])

    cpu_style = "warn" if demo.cpu_now > 85 else "default"
    cpu_workers = int(getattr(demo, "monitor_workers", 0) or 0) if demo.is_live else (1 if demo.intensities.get("cpu", 0) > 1 else 0)
    metric_row(f" {I_BOLT} CPU (app)", demo.cpu_hist, f"{demo.cpu_now:.0f} %",
               f"freq {demo.freq_now:.0f}% · {cpu_workers} worker",
               cpu_style, "warn" if demo.cpu_now > 85 else "agent")

    mem_style = "warn" if demo.mem_now < 600 else "default"
    metric_row(f" {I_CHIP} Memory", demo.mem_hist, f"{demo.mem_now} MB",
               "available · floor 450 · swap 1.3/2.0 GB",
               mem_style, "agent", invert=True)

    zone_style = "warn" if demo.zone_now >= 76 else "default"
    metric_row(f" {I_TEMP} SoC zone", demo.zone_hist, f"{demo.zone_now:.1f}°C",
               f"limit 80 · batt {demo.batt_now:.1f}°C {demo.batt_pct}%",
               zone_style, "warn" if demo.zone_now >= 70 else "agent")

    if demo.audio_is_stopped:
        st = demo.active_audio_stop
        audio_detail = f"{I_PAUSE} SILENT {st.duration(demo.elapsed):.1f} s · waiting for '.'"
        audio_val_style = "bad"
        audio_curve_style = "bad"
    else:
        gap_txt = "gap active" if demo.gap_active else "no gap"
        last_gap = f"last {demo.gaps[-1].duration_ms} ms @ {fmt_clock_time(demo.gaps[-1].t)}" if demo.gaps else "no gaps yet"
        audio_detail = f"{gap_txt} · {last_gap}"
        audio_val_style = "warn" if demo.gap_active else "default"
        audio_curve_style = "agent"
    metric_row(f" {I_VOL} Audio", demo.dbfs_hist, f"{demo.dbfs_now:.1f} dBFS",
               audio_detail, audio_val_style, audio_curve_style)

    if demo.is_live:
        p_src = getattr(demo, "probe_primary", "")
        p_age = getattr(demo, "probe_age", None)
        if p_src and p_age is not None:
            p_style = "good" if p_age <= 3.0 else "warn"
            metric_row(
                f" {I_HEART} Probe", getattr(demo, "beat_hist", []), f"{p_age:.1f} s",
                f"{p_src} · ur {getattr(demo, 'probe_underruns', 0)} · buf {getattr(demo, 'probe_buffer_ms', 0.0):.0f} ms · p probe view",
                p_style, p_style,
            )
        else:
            metric_row(f" {I_HEART} Probe", [], "—", "no plugin source (heckler-plugin not sending)", "dim", "dim")
    else:
        beat_style = "warn" if demo.probe_last > 1.05 else "good"
        metric_row(f" {I_HEART} Probe", [v * 10.0 for v in demo.beat_hist], f"{demo.probe_last:.2f} s",
                   f"max {demo.probe_max:.2f} s · buf {demo.probe_buffer:.0f}% · ur {demo.probe_underruns}",
                   beat_style, beat_style)

    metric_row(f" {I_DISK} Storage", demo.io_hist, f"{demo.storage_free_mb / 1024:.1f} GB free",
               f"io w {demo.io_w:.1f} / r {demo.io_r:.1f} MB",
               "default", "agent")

    out.append([])

    # --- thresholds ---------------------------------------------------------
    th_levels = _threshold_levels(demo)
    section(f" {I_SLIDER} THRESHOLDS", "cells = hits/trials")
    hdr = [Seg(f"{'stressor':<9}", "dim")]
    for lvl in th_levels:
        hdr.append(Seg(f"{lvl:>5} ", "dim"))
    hdr.append(Seg("outcome", "dim"))
    out.append(hdr)
    for row in demo.thresholds:
        line = [Seg(f"{DISPLAY[row.stressor]:<9}", "default")]
        for lvl in th_levels:
            cell, cstyle = _threshold_cell(row, lvl)
            line.append(Seg(f"{cell:>4}", cstyle))
            line.append(Seg(" ", "default"))
        if row.confirmed:
            ostyle = "good"
        elif "in progress" in row.outcome:
            ostyle = "accent"
        else:
            ostyle = "dim"
        line.append(Seg(row.outcome, ostyle))
        out.append(line)

    out.append([])

    # --- combinations -------------------------------------------------------
    section(f" {I_COGS} COMBINATIONS")
    if not demo.combos:
        out.append([Seg("none yet — queued after staircases (fallback: max tested level)", "dim")])
    else:
        for label, cut, detail in demo.combos:
            st = "bad" if cut else "good"
            out.append([Seg(label, "default"), Seg("  " + detail, st)])

    return out


def _merged_events(demo: DemoState) -> list[tuple[float, str, object]]:
    """Cutout events and audio-stop records on one chronological list."""
    merged: list[tuple[float, str, object]] = []
    for ev in demo.events:
        merged.append((ev.t, "cutout", ev))
    for rec in demo.audio_stops:
        merged.append((rec.t_start, "audio_stop", rec))
    merged.sort(key=lambda x: x[0])
    return merged


def build_events_lines(demo: DemoState, inner_w: int) -> tuple[list[list[Seg]], list[list[Seg]]]:
    """Dedicated events pane: returns (fixed header lines, scrollable event rows)."""
    w = max(40, inner_w)
    merged = _merged_events(demo)
    active_cut = len(demo.active_events)
    stops = len(demo.audio_stops)
    open_stop = demo.active_audio_stop
    note = f"{active_cut} active / {len(demo.events)} cutouts · {stops} stop{'s' if stops != 1 else ''}"
    if open_stop is not None:
        note += f" · SILENT {open_stop.duration(demo.elapsed):.1f} s"
    head = [[Seg("  " + note, "warn" if open_stop is not None else "events")]]

    stress_w = 9
    time_w = 12
    pre_w = 5 + (time_w + 1) + 8  # id(5) + time(13) + src(8)
    phase_w = min(38, max(18, w - pre_w - stress_w - 24))
    attr_w = max(16, w - pre_w - phase_w - 1 - stress_w - 2)
    head.append([Seg(f"{'#':>3}  {'time':<{time_w}} {'src':<7} {f'step':<{phase_w}} {f'stress':<{stress_w}} attribution", "dim")])

    rows: list[list[Seg]] = []
    if not merged:
        rows.append([Seg("no cutouts reported yet", "dim")])
        return head, rows

    cont_indent = " " * (pre_w + phase_w + 1 + stress_w + 1)
    for _t, kind, obj in merged:
        if kind == "cutout":
            ev = obj  # type: EventRec
            base = "dim" if ev.undone else "default"
            stress_short = ev.stress.replace("memory", "mem").replace("storage", "sto")
            attr = ev.attribution + ("  [undone]" if ev.undone else "")
            attr_lines = textwrap.wrap(attr, width=attr_w, break_long_words=True) or [""]
            rows.append([
                Seg(f"{ev.id:>3}  ", "dim" if ev.undone else "events"),
                Seg(f"{fmt_clock_time(ev.t):<{time_w}} ", base),
                Seg(f"{ev.source[:7]:<7} ", "dim" if ev.undone else "events"),
                Seg(f"{ev.phase[:phase_w]:<{phase_w}} ", base),
                Seg(f"{stress_short[:stress_w]:<{stress_w}} ", "dim" if ev.undone else "warn"),
                Seg(attr_lines[0], base),
            ])
            for extra in attr_lines[1:]:
                rows.append([Seg(cont_indent, "dim"), Seg(extra, base)])
        else:
            rec = obj  # type: AudioStopRec
            dur = rec.duration(demo.elapsed)
            stress_short = rec.stress.replace("memory", "mem").replace("storage", "sto")
            if rec.t_end is None:
                if demo.running:
                    attr = f"{I_PAUSE} audio STOPPED (,) — still silent ({dur:.1f} s)"
                    base = "bad"
                else:
                    attr = f"{I_PAUSE} audio STOPPED (,) — still silent at run end ({dur:.1f} s)"
                    base = "warn"
            else:
                attr = f"{I_PLAY} audio stopped (,) → continued (.) after {dur:.1f} s — recovered"
                base = "good"
            attr_lines = textwrap.wrap(attr, width=attr_w, break_long_words=True) or [""]
            rows.append([
                Seg(f"S{rec.id:<2}  ", "warn"),
                Seg(f"{fmt_clock_time(rec.t_start):<{time_w}} ", "warn"),
                Seg(f"{'host':<7} ", "good"),
                Seg(f"{rec.phase[:phase_w]:<{phase_w}} ", "warn"),
                Seg(f"{stress_short[:stress_w]:<{stress_w}} ", "warn"),
                Seg(attr_lines[0], base),
            ])
            for extra in attr_lines[1:]:
                rows.append([Seg(cont_indent, "dim"), Seg(extra, base)])
    return head, rows


def build_gaps_readout_lines(demo: DemoState, inner_w: int, max_gaps: int = 4) -> list[list[Seg]]:
    """Bottom-left pane: objective gaps and the provisional readout."""
    out: list[list[Seg]] = []
    w = max(40, inner_w)
    max_gaps = max(0, max_gaps)

    gap_note = f"  {len(demo.gaps)} detected" if len(demo.gaps) <= max_gaps else f"  {len(demo.gaps)} detected · last {max_gaps} shown"
    out.append([Seg(f" {I_GAP} OBJECTIVE GAPS", "capture"), Seg(gap_note, "capture" if demo.gaps else "dim")])
    if not demo.gaps:
        out.append([Seg("none detected", "dim")])
    elif max_gaps > 0:
        for g in demo.gaps[-max_gaps:]:
            out.append([
                Seg(f"{fmt_clock_time(g.t)}  ", "dim"),
                Seg(f"{g.duration_ms:>4} ms  ", "capture"),
                Seg(f"min {g.min_dbfs:.1f} dBFS  ", "dim"),
                Seg(g.phase, "default"),
            ])

    out.append([])
    out.append([Seg(f" {I_FLAG} READOUT", "title"), Seg("  provisional, from current trials", "dim")])
    confirmed = [r for r in demo.thresholds if r.confirmed]
    running = [r for r in demo.thresholds if not r.confirmed and "in progress" in r.outcome]
    parts: list[Seg] = []
    if confirmed:
        parts.append(Seg("reproducible: " + ", ".join(f"{DISPLAY[r.stressor]} {r.outcome.split(' at ')[1].split(' (')[0]}" for r in confirmed) + "   ", "good"))
    if running:
        parts.append(Seg("in progress: " + ", ".join(DISPLAY[r.stressor] for r in running) + "   ", "accent"))
    if parts:
        out.append(parts)
    stops = demo.audio_stops
    if stops:
        last = stops[-1]
        dur = last.duration(demo.elapsed)
        rec_txt = "recovered" if last.recovered else ("ongoing" if last.t_end is None and demo.running else "unrecovered")
        stop_seg = Seg(f"audio stops: {len(stops)} (last {dur:.1f} s, {rec_txt})   ", "good" if last.recovered else "warn")
    else:
        stop_seg = Seg("audio stops: 0   ", "dim")
    line2: list[Seg] = [
        stop_seg,
        Seg(f"objective gaps: {len(demo.gaps)} ({demo.gaps[-1].duration_ms} ms last)   " if demo.gaps else "objective gaps: 0   ", "capture" if demo.gaps else "dim"),
        Seg(f"cutouts: {len(demo.active_events)} active / {len(demo.events)} total", "events"),
    ]
    out.append(line2)
    return out


def _fmt_probe_metric(key: str, value) -> str:
    try:
        v = float(value)
    except Exception:
        return str(value)
    if key in ("remainingMs", "positionMs", "durationMs"):
        return f"{v / 1000.0:.1f} s"
    if key.endswith("Ms"):
        return f"{v:.0f} ms"
    if abs(v - round(v)) < 1e-6:
        return str(int(round(v)))
    return f"{v:.1f}"


def chart_table(rows: list[tuple], inner_w: int, label_style: str = "dim") -> list[list[Seg]]:
    """Thin-lined metric table: each curve sits in its own cell with explicit scale + value.

    rows: (label, values, value_text, detail_text, value_style, chart_style, unit)
    label_style colours the metric names (e.g. agent teal / plugin purple).
    """
    out: list[list[Seg]] = []
    label_w = 13
    scale_w = 12
    now_w = 9
    fixed = label_w + scale_w + now_w + 4  # 4 vertical separators
    avail = max(18, inner_w - fixed)
    note_w = min(32, max(12, int(avail * 0.45)))
    chart_w = max(8, avail - note_w)
    # recalc exact widths so every row is exactly inner_w chars
    total = label_w + 1 + scale_w + 1 + chart_w + 1 + now_w + 1 + note_w
    if total != inner_w:
        note_w = max(8, note_w + (inner_w - total))
    sep = Seg("│", "line")

    def row_line(label: str, scale: str, chart: str, now: str, note: str,
                 lstyle: str = "dim", sstyle: str = "dim", cstyle: str = "accent",
                 vstyle: str = "default", nstyle: str = "dim") -> list[Seg]:
        return [
            Seg(f"{label:<{label_w}}", lstyle), sep,
            Seg(f"{scale:<{scale_w}}", sstyle), sep,
            Seg(f"{chart:<{chart_w}}"[:chart_w], cstyle), sep,
            Seg(f"{now:<{now_w}}", vstyle), sep,
            Seg(f"{note:<{note_w}}"[:note_w], nstyle),
        ]

    def thin_rule() -> list[Seg]:
        return [Seg("─" * label_w + "┼" + "─" * scale_w + "┼" + "─" * chart_w + "┼" + "─" * now_w + "┼" + "─" * note_w, "line")]

    out.append(row_line("metric", "scale", "trend (last 60)", "now", "reference / note", cstyle="dim"))
    out.append(thin_rule())
    for row in rows:
        label, values, value_text, detail, vstyle, cstyle, unit = row[:7]
        invert = bool(row[7]) if len(row) > 7 else False
        vals = [float(v) for v in (values or [])][-60:]
        if vals:
            lo, hi = min(vals), max(vals)
            if hi - lo < 1e-9:
                scale = f"{lo:.0f}{unit}"
            else:
                scale = f"{lo:.0f}-{hi:.0f}{unit}"
            scale = scale[:scale_w]
            # invert flips the plotted curve only; scale and numeric value stay real
            chart = braille_chart([-v for v in vals] if invert else vals, chart_w, rows=2)
        else:
            scale = f"--{unit}"[:scale_w]
            chart = [" " * chart_w, " " * chart_w]
        out.append(row_line(label[:label_w], scale, chart[0], value_text[:now_w], detail, lstyle=label_style, vstyle=vstyle, cstyle=cstyle))
        out.append(row_line("", "", chart[1], "", ""))
        out.append(thin_rule())
    return out


def build_probe_lines(demo: DemoState, inner_w: int) -> list[list[Seg]]:
    """Full plugin telemetry view (heckler-plugin packets received through the agent)."""
    out: list[list[Seg]] = []
    probes = getattr(demo, "probes_raw", None) or {}
    if not probes:
        out.append([Seg(f" {I_HEART} PROBE — plugin telemetry", "plugin")])
        out.append([Seg(" no plugin source connected", "warn")])
        out.append([Seg(" via dev.stefan.heckler.PROBE broadcasts", "dim")])
        return out

    src_names = sorted(probes.keys())
    for idx, src in enumerate(src_names[:2]):
        info = probes.get(src) or {}
        last = info.get("last") or {}
        if not isinstance(last, dict):
            last = {}
        metrics = last.get("metrics") or {}
        labels = last.get("labels") or {}
        if not isinstance(metrics, dict):
            metrics = {}
        if not isinstance(labels, dict):
            labels = {}
        age_ms = info.get("ageMs", -1)
        try:
            age_s = float(age_ms) / 1000.0
        except Exception:
            age_s = -1.0
        stale = age_s < 0 or age_s > 3.0
        health_style = "good" if not stale else "warn"
        seq = info.get("lastSeq", last.get("seq", "?"))

        # metric curves first, at the very top of the box (aligned with AGENT curves)
        prio = ["bufferedAheadMs", "underrunCount", "bufferingEvents", "playerErrorCount", "sinkErrorCount",
                "codecErrorCount", "bgBusy", "audioFocus", "localCrossfading"]
        present = [k for k in prio if k in metrics]
        if not present:
            present = [k for k in metrics.keys() if k not in ("seq",)][:4]
        max_curves = 4 if idx == 0 else 2
        shown = present[:max_curves]
        hist_for_src = getattr(demo, "probe_hist", {}).get(src, {}) if hasattr(demo, "probe_hist") else {}
        notes = {
            "bufferedAheadMs": "playback buffer",
            "underrunCount": f"last {metrics.get('underrunBufferMs', 0)}ms/feed {metrics.get('underrunSinceFeedMs', 0)}ms",
            "bufferingEvents": "rebuffer events",
            "playerErrorCount": "player errors",
            "sinkErrorCount": "AudioSink errors",
            "codecErrorCount": "codec errors",
            "bgBusy": "background tasks",
            "audioFocus": "focus held",
            "localCrossfading": "crossfade active",
        }
        short_names = {
            "bufferedAheadMs": "bufferAhead",
            "underrunCount": "underruns",
            "bufferingEvents": "rebufferEvt",
            "playerErrorCount": "playerErr",
            "sinkErrorCount": "sinkErr",
            "codecErrorCount": "codecErr",
            "bgBusy": "bgBusy",
            "audioFocus": "audioFocus",
            "localCrossfading": "crossfade",
        }
        table_rows = []
        for k in shown:
            v = metrics.get(k)
            hist = hist_for_src.get(k, [])
            bad_metric = (k in ("underrunCount", "bufferingEvents", "playerErrorCount", "sinkErrorCount", "codecErrorCount") and float(v or 0) > 0)
            style = "warn" if bad_metric else "plugin"
            unit = "ms" if k.endswith("Ms") else ""
            table_rows.append((short_names.get(k, k), hist, _fmt_probe_metric(k, v), notes.get(k, ""), style, style, unit))
        out.extend(chart_table(table_rows, inner_w, label_style="plugin"))
        out.append([])

        # source + state/labels below the curves
        out.append([
            Seg(f" {I_HEART} {src}", "plugin"),
            Seg(f"  seq {seq} · age {age_s:.1f} s · pkts {info.get('packets', 0)} · bad {info.get('badPackets', 0)}",
                health_style),
        ])
        st_label = labels.get("stateLabel") or str(metrics.get("state", "?"))
        state_line: list[Seg] = [
            Seg(f" state {st_label}", "good" if int(metrics.get("playReady", 0) or 0) == 1 else "warn"),
        ]
        if labels.get("source"):
            state_line.append(Seg(f"  src {labels.get('source')}", "dim"))
        if int(metrics.get("playing", 0) or 0) == 1:
            state_line.append(Seg("  playing", "good"))
        out.append(state_line)
        if labels.get("title"):
            out.append([Seg(f" title {labels.get('title')}", "default")])
        if labels.get("artist"):
            out.append([Seg(f" artist {labels.get('artist')}", "dim")])
        if labels.get("radioName"):
            out.append([Seg(f" radio {labels.get('radioName')}", "default")])
        if labels.get("track"):
            out.append([Seg(f" file {labels.get('track')}", "dim")])
        # timing / preflight in two lines so it fits the narrower PLUGIN column
        rem = _fmt_probe_metric("remainingMs", metrics.get("remainingMs", 0))
        xfade = float(metrics.get("crossfadeMs", 0) or 0) / 1000.0
        pf_play = int(metrics.get("playReady", 0) or 0) == 1
        pf_bg = int(metrics.get("preflightBackground", 0) or 0) == 1
        out.append([
            Seg(f" preflight playing {'OK' if pf_play else 'NO'}", "good" if pf_play else "bad"),
            Seg("  background " + ("OK" if pf_bg else "NO"), "good" if pf_bg else "bad"),
        ])
        out.append([Seg(
            f" rem {rem} · xfade {xfade:.0f}s · repeatOne {int(metrics.get('repeatOne', 0) or 0)} · q {int(metrics.get('queueIndex', 0) or 0) + 1}/{int(metrics.get('queueCount', 0) or 0)}",
            "plugin")])
        if not pf_bg:
            bg_line = (f" bg: waveform={metrics.get('waveformDecoding', '?')} analysis={metrics.get('analysisRunning', '?')} "
                       f"meta={metrics.get('metaActive', '?')} search={metrics.get('searchIndexing', '?')} cache={metrics.get('cacheFillRunning', '?')} "
                       f"| scanWhilePlaying={metrics.get('scanWhilePlaying', '?')} scanOthers={metrics.get('scanOthers', '?')} songJump={metrics.get('songJumpEnabled', '?')}")
            for ln in textwrap.wrap(bg_line, width=max(20, inner_w - 1)) or [bg_line]:
                out.append([Seg(" " + ln, "warn")])

        # other metrics compact line
        shown_set = set(shown)
        others = [f"{k}={_fmt_probe_metric(k, v)}" for k, v in metrics.items() if k not in shown_set and k not in ("state", "seq")]
        if others:
            out.append([Seg(" " + " · ".join(others), "dim")])

        # recent plugin events for this source
        pevs = [e for e in getattr(demo, "probe_events", []) if e.get("source") == src]
        if pevs:
            out.append([])
            out.append([Seg(f" {I_GAP} plugin events", "plugin"), Seg(f"  last {min(4, len(pevs))} of {len(pevs)}", "dim")])
            for ev in pevs[-4:]:
                et = str(ev.get("type") or "event")
                style = "warn" if et in ("underrun", "sink_error", "codec_error", "player_error", "load_error", "output_lost") else "plugin"
                out.append([
                    Seg(f"  #{ev.get('id', '?')} ", "dim"),
                    Seg(f"{et}  ", style),
                    Seg(str(ev.get("detail") or ""), "dim"),
                ])
        if idx == 0 and len(src_names) > 1:
            out.append([])
    if len(src_names) > 2:
        out.append([Seg(f" +{len(src_names) - 2} more probe source(s): " + ", ".join(src_names[2:]), "dim")])
    return out


def build_control_lines(demo: DemoState, inner_w: int, *, command_mode: bool, command_text: str,
                        message: str, frozen: bool, stop_armed: bool,
                        history: list[str] | None = None, probe_view: bool = False) -> list[list[Seg]]:
    out: list[list[Seg]] = []

    def key(k: str, desc: str, style: str = "default") -> None:
        out.append([Seg(f"  {k:<10}", "key"), Seg(desc, style)])

    def head(t: str) -> None:
        out.append([Seg(t, "control")])

    head(f"{I_PLAY} RUN")
    if demo.running:
        key("space", "report cutout", "events")
        key(",", "audio has stopped", "events")
        key(".", "audio has continued", "events")
        key("u", "undo last cutout", "events")
        key("`", "delete last event (cutout/stop)", "events")
        key("s", "stop run" + (" — press s again!" if stop_armed else " (2 taps)"),
            "warn" if stop_armed else "default")
    elif demo.is_live:
        key("a", "start auto test (no app churn)", "agent")
        key("A", "start auto test (with app churn)", "agent")
        key("m", "start manual session", "agent")
        out.append([Seg("  run finished: " + (demo.finish_reason or "stopped"), "dim")])
    else:
        key("r", "restart demo", "accent")
        out.append([Seg("  run finished: " + (demo.finish_reason or "stopped"), "dim")])
    if not demo.is_live:
        key("p", "pause / resume demo" + (" [paused]" if demo.paused else ""))
    else:
        key("p", "probe view" + (" [on]" if probe_view else " [off]"), "plugin")
    key("f", "freeze view" + (" [frozen]" if frozen else ""))
    key("t", "key repeat test")
    if demo.is_live:
        _agent_up = bool(getattr(demo, "agent_running", True) and not getattr(demo, "connection_error", ""))
        key("e", "heckler-agent " + ("ON — press to stop" if _agent_up else "OFF — press to start"),
            "warn" if _agent_up else "good")
        key("b", "prepare player (plugin: play + bg off)", "plugin")
        key("c", "toggle app churn (monitor / run)", "events")
        key("o", "toggle objective gap capture (ADB)", "capture")
        if not demo.running:
            key("1", "monitor CPU 100% " + ("ON" if demo.monitor_cpu else "off"), "good" if demo.monitor_cpu else "agent")
            key("2", "monitor memory 100% " + ("ON" if demo.monitor_mem else "off"), "good" if demo.monitor_mem else "agent")
    key("n", "add note (command)")
    key(":", "command line")
    out.append([])
    head(f"{I_COGS} VIEW")
    key("tab", "cycle status/analysis/events")
    key("↑ ↓", "scroll focused pane")
    key("pgup/pgdn", "page scroll")
    key("g / G", "top / follow end")
    key("\\", "ALL DATA mode (host/adb/phone/agent/plugin)")
    key("?", "all keys")
    key("q", "quit TUI" + (" (2 taps)" if demo.running else ""))
    out.append([])
    head(f"{I_TERM} COMMAND")
    if command_mode:
        out.append([Seg("> ", "accent"), Seg(command_text + "▌", "default")])
    else:
        out.append([Seg("> ", "dim"), Seg("press : or / to type a command", "dim")])
    if message:
        out.append([Seg(message[:max(8, inner_w)], "warn")])
    else:
        out.append([Seg("", "dim")])
    out.append([])
    head(f"{I_CLOCK} UP NEXT")
    if demo.is_live:
        if demo.running:
            txt = demo.next_label or "(none reported)"
            wrapped = textwrap.wrap(txt, width=max(10, inner_w - 3)) or [""]
            out.append([Seg("  ", "dim"), Seg(wrapped[0], "default")])
            for extra in wrapped[1:]:
                out.append([Seg("    ", "dim"), Seg(extra, "dim")])
        else:
            out.append([Seg("  " + ("press a for auto or m for manual" if not demo.running else "idle"), "dim")])
    elif demo.running and demo.step_idx + 1 < len(demo.steps):
        for i, st in enumerate(demo.steps[demo.step_idx + 1: demo.step_idx + 4]):
            marker = "then " if i == 0 else "     "
            prefix = f"  {marker}{st.hold:>3.0f} s  "
            width = max(10, inner_w - len(prefix) - 1)
            wrapped = textwrap.wrap(st.title, width=width) or [""]
            style = "default" if i == 0 else "dim"
            out.append([Seg(prefix, "dim"), Seg(wrapped[0], style)])
            for extra in wrapped[1:]:
                out.append([Seg(" " * len(prefix), "dim"), Seg(extra, "dim")])
    else:
        out.append([Seg("  " + ("run finished — press r to restart" if demo.finished else "idle"), "dim")])
    out.append([])
    head(f"{I_LIST} HISTORY")
    if history:
        for h in history[-3:]:
            out.append([Seg("  : ", "dim"), Seg(h[:max(10, inner_w - 4)], "dim")])
    else:
        out.append([Seg("  no commands yet", "dim")])
    out.append([])
    head(f"{I_HEART} STATUS")
    state = "running" if demo.running else ("finished" if demo.finished else "idle")
    out.append([Seg("  state: ", "dim"), Seg(state, "good" if demo.running else "warn")])
    out.append([Seg("  button: ", "dim"), Seg("overlay" if demo.is_live else "overlay (sim)", "default")])
    out.append([Seg("  capture: ", "dim"),
                Seg("ON — listening" if demo.capture_ok else "OFF — tap-only", "capture")])
    out.append([Seg("  monitor CPU: ", "dim"),
                Seg(f"{I_CIRCLE} ", "green_hi" if demo.monitor_cpu else "bad"),
                Seg("ON 100%" if demo.monitor_cpu else "off", "good" if demo.monitor_cpu else "dim")])
    out.append([Seg("  monitor mem: ", "dim"),
                Seg(f"{I_CIRCLE} ", "green_hi" if demo.monitor_mem else "bad"),
                Seg("ON 100%" if demo.monitor_mem else "off", "good" if demo.monitor_mem else "dim")])
    wifi = bool(getattr(demo, "wifi_active", False))
    mobile = bool(getattr(demo, "mobile_active", False))
    out.append([Seg("  Wi-Fi: ", "dim"), Seg("ON" if wifi else "OFF", "warn" if wifi else "dim")])
    out.append([Seg("  mobile data: ", "dim"), Seg("ON" if mobile else "OFF", "warn" if mobile else "dim")])
    if demo.is_live and getattr(demo, "churn_info", ""):
        ch = demo.churn_info
        out.append([Seg("  churn: ", "dim"),
                    Seg(ch[:max(12, inner_w - 9)], "events" if ch.startswith(("ON", "ARMED")) else "dim")])
    if demo.is_live:
        if demo.connection_error:
            out.append([Seg("  link: ", "dim"), Seg("ERROR " + demo.connection_error[:max(10, inner_w - 12)], "bad")])
        else:
            out.append([Seg("  link: ", "dim"), Seg("live via adb (iMac)", "agent")])
    else:
        out.append([Seg("  link: ", "dim"), Seg("mock adb bridge", "default")])
    return out


def build_header(demo: DemoState, width: int, frozen: bool) -> list[list[Seg]]:
    # row 1 — identity bar
    demo_badge = "LIVE AGENT DATA" if demo.is_live else "DEMO DATA — FICTITIOUS"
    left = f" {I_TERM} heckler-tui {TUI_VERSION}"
    mid = f"  ·  {I_WARN} {demo_badge}  ·  {I_COGS} {demo.agent}"
    right = f"  ·  {I_CHIP} {demo.device}"
    row1 = pad_segments([Seg(left + mid + right, "bar")], width, "bar")

    # row 2 — run / phase summary
    state = "AUTO" if demo.running else ("FINISHED" if demo.finished else "IDLE")
    if demo.running:
        phase = demo.phase_title
        hold = demo.step.hold
        dwell = min(demo.step_elapsed, hold)
        timing = f"dwell {dwell:.0f}/{hold:.0f} s"
    elif demo.is_live:
        phase = "monitor — no active run (a auto / m manual)"
        timing = ("last: " + demo.finish_reason) if (demo.finished and demo.finish_reason) else "idle"
    else:
        phase = "session complete"
        timing = demo.finish_reason or "stopped"
    parts = [
        ("", " "),
        (f"{I_PLAY} {state}", "good" if demo.running else "warn"),
        ("  run ", "dim"), (demo.run_id, "default"),
        ("  │  ", "line"), (phase, "title"),
        ("  │  ", "line"), (timing, "default"),
        ("  │  elapsed ", "dim"), (fmt_time(demo.elapsed), "default"),
        (" / ", "dim"), (fmt_time(demo.budget_s), "default"),
        ("  │  cutouts ", "dim"), (str(len(demo.active_events)), "events"),
        ("  │  gaps ", "dim"), (str(len(demo.gaps)), "capture" if demo.gaps else "dim"),
        ("  │  seed ", "dim"), ("4242", "default"),
    ]
    if demo.audio_is_stopped:
        st = demo.active_audio_stop
        parts.append(("  │  ", "line"))
        parts.append((f"{I_PAUSE} TARGET SILENT {st.duration(demo.elapsed):.1f} s", "bad"))
    else:
        parts.append(("  │  ", "line"))
        parts.append((f"{I_VOL} playing", "good"))
    if demo.paused:
        parts.append(("  │  PAUSED", "warn"))
    if frozen:
        parts.append(("  │  VIEW FROZEN", "warn"))
    if demo.is_live and demo.connection_error:
        parts.append(("  │  DISCONNECTED", "bad"))
    row2 = pad_segments([Seg(t, s) for t, s in parts], width)

    # row 3 — vitals strip
    safety = demo.safety_label
    vital = [
        (f" {I_TEMP} SoC ", "dim"), (f"{demo.zone_now:.1f}°C", "warn" if demo.zone_now >= 76 else "default"),
        (" (limit 80)  │  batt ", "dim"), (f"{demo.batt_now:.1f}°C {demo.batt_pct}%", "default"),
        (f"  │  {I_CHIP} MemAvailable ", "dim"), (f"{demo.mem_now} MB", "warn" if demo.mem_now < 600 else "default"),
        ("  │  app CPU ", "dim"), (f"{demo.cpu_now:.0f}%", "default"),
        (f"  │  {I_VOL} audio ", "dim"), (f"{demo.dbfs_now:.1f} dBFS", "default"),
        ("  │  gap capture ", "dim"), ("ON — listening" if demo.capture_ok else "OFF — tap-only", "capture"),
        (f"  │  {I_HEART} probe ", "dim"),
    ]
    if demo.is_live:
        p_src = getattr(demo, "probe_primary", "")
        p_age = getattr(demo, "probe_age", None)
        if p_src and p_age is not None:
            vital.append((f"{p_age:.1f} s", "good" if p_age <= 3.0 else "warn"))
        else:
            vital.append(("—", "dim"))
    else:
        vital.append((f"{demo.probe_last:.2f} s", "warn" if demo.probe_last > 1.05 else "good"))
    vital.extend([("  │  ", "line"), (safety, "good" if demo.safety_ok else "bad")])
    row3 = pad_segments([Seg(t, s) for t, s in vital], width)
    return [row1, row2, row3]


def pane_sizes(width: int, height: int) -> tuple[int, int, int, int, int, int, int]:
    """Return (top_h, bottom_h, control_w, left_w, analysis_h, events_h, gaps_h).

    Target 175x60: header 3 rows; status stream 175x13 on top; below, the
    left 131 columns stack ANALYSIS (25), EVENTS (10) and GAPS & READOUT (9)
    while CONTROL fills the right 44x44.
    """
    body_h = height - 3  # three header rows
    top_h = max(8, min(16, int(round(body_h * 0.22))))
    top_h = min(top_h, max(8, body_h - 12))
    bottom_h = body_h - top_h
    control_w = max(38, min(54, int(round(width * 0.25))))
    left_w = width - control_w

    gaps_h = max(8, min(11, int(round(bottom_h * 0.21))))
    analysis_h = max(12, min(25, int(round(bottom_h * 0.56))))
    events_h = bottom_h - analysis_h - gaps_h
    if events_h < 5:
        events_h = 5
        deficit = bottom_h - analysis_h - gaps_h - events_h
        take_a = min(max(0, analysis_h - 12), deficit)
        analysis_h -= take_a
        deficit -= take_a
        if deficit > 0:
            gaps_h = max(8, gaps_h - deficit)
        events_h = max(4, bottom_h - analysis_h - gaps_h)
    return top_h, bottom_h, control_w, left_w, analysis_h, events_h, gaps_h


def pane_wide_middle_widths(width: int, demo: DemoState | None = None) -> tuple[int, int, int]:
    """Widths for the three side-by-side middle boxes: AGENT | PLUGIN | DASHBOARD.

    DASHBOARD width is computed from its actual content every frame (longest line + borders),
    so it is always as narrow as possible and automatically adapts when its text changes.
    """
    if demo is not None:
        lines = build_dashboard_lines(demo, max(60, width), include_now_playing=False)
        content_w = max((sum(len(s.text) for s in line) for line in lines), default=30)
        dash_w = max(28, content_w + 3)
        dash_w = min(dash_w, max(28, width - 60))
    else:
        dash_w = 38
    rest = width - dash_w
    agent_w = rest // 2
    plugin_w = rest - agent_w
    return agent_w, plugin_w, dash_w


def pane_wide_sizes(width: int, height: int) -> tuple[int, int, int, int, int, int, int]:
    """Return (top_h, middle_h, bottom_h, left_w, right_w, events_h, gaps_h) for wide layout.

    Wide layout has no separate GAPS box: objective gaps live inside AGENT and
    cutouts/audio stops fill the full-height EVENTS box below it.
    """
    body_h = height - 3
    top_h = max(6, min(8, int(round(body_h * 0.11))))
    bottom_h = max(20, min(27, int(round(body_h * 0.38))))
    bottom_h = min(bottom_h, max(12, body_h - top_h - 14))
    middle_h = body_h - top_h - bottom_h
    left_w = width // 2
    right_w = width - left_w
    events_h = bottom_h
    gaps_h = 0
    return top_h, middle_h, bottom_h, left_w, right_w, events_h, gaps_h


def build_dashboard_lines(demo: DemoState, inner_w: int, include_now_playing: bool = True) -> list[list[Seg]]:
    """Vertical readiness dashboard in its own middle-row container."""
    out: list[list[Seg]] = []
    live = bool(getattr(demo, "is_live", False))
    w = max(24, inner_w)

    def section(text: str) -> None:
        if out:
            out.append([])
        out.append([Seg(f" {text}", "dim")])

    def item(icon: str, label: str, status: str, style: str, light: str) -> None:
        # light = 'good' (green Go), 'warn' (amber user decision), 'bad' (red blocks test)
        circle = f" {I_CIRCLE} "
        label_seg = f"{icon} {label:<13}"
        avail = max(4, w - len(circle) - len(label_seg) - 1)
        lstyle = "default" if style in ("dim", "warn", "bad") else style
        light_style = {"good": "green_hi", "warn": "amber"}.get(light, light)
        st_style = "amber" if style == "warn" else style
        out.append([
            Seg(circle, light_style),
            Seg(label_seg, lstyle),
            Seg(status[:avail], st_style),
        ])

    mode = str(getattr(demo, "audio_mode", "plugin") or "plugin")
    pluginless = mode == "pluginless"

    section("LINK & RADIOS")
    phone = bool(getattr(demo, "phone_connected", not live))
    item(I_PHONE, "phone", "connected" if phone else "NOT connected", "agent" if phone else "bad",
         "good" if phone else "bad")
    wifi = bool(getattr(demo, "wifi_active", False))
    item(I_WIFI, "Wi-Fi", "ON" if wifi else "OFF", "warn" if wifi else "dim",
         "warn" if wifi else "good")
    mobile = bool(getattr(demo, "mobile_active", False))
    item(I_SIGNAL, "mobile data", "ON" if mobile else "OFF", "warn" if mobile else "dim",
         "warn" if mobile else "good")

    section("APPS")
    p_src = str(getattr(demo, "probe_primary", "") or "")
    p_age = getattr(demo, "probe_age", None)
    fresh = bool(p_src) and p_age is not None and 0.0 <= float(p_age) <= 3.0
    app_name = p_src.split(":", 1)[-1] if p_src else "no source"
    if pluginless:
        pkg = str(getattr(demo, "active_audio_pkg", "") or "")
        short = pkg.split(".")[-1] if pkg else "unknown"
        running = bool(getattr(demo, "active_audio_playing", False)) or bool(getattr(demo, "audio_music_active", False))
        item(I_MUSIC, "audio app", f"no plugin · {short}", "warn" if running else "dim",
             "good" if running else "bad")
    else:
        audio_ok = True if not live else fresh
        item(I_MUSIC, "audio app", f"running · {app_name}" if audio_ok else ("stale · " + app_name if p_src else "not running"),
             "plugin" if audio_ok else ("warn" if p_src else "dim"), "good" if audio_ok else "bad")
    # plugin-reported background activity (waveform analysis, song detection, scans ...)
    if pluginless or mode == "none":
        item(I_COGS, "background", "n/a · no plugin", "dim", "warn")
    elif live and not fresh:
        item(I_COGS, "background", "no data", "dim", "warn")
    else:
        pm = getattr(demo, "probe_metrics", {}) or {}

        def iv(key: str) -> int:
            try:
                return int(float(pm.get(key, 0) or 0))
            except Exception:
                return 0

        tags = []
        if iv("scanWhilePlaying") or iv("scanOthers") or iv("scanWhenIdle"):
            tags.append("scan")
        if iv("songJumpEnabled"):
            tags.append("song")
        for key, label in (("waveformDecoding", "wave"), ("analysisRunning", "ana"),
                           ("metaActive", "meta"), ("searchIndexing", "search"),
                           ("cacheFillRunning", "cache")):
            if iv(key):
                tags.append(label)
        if not tags and iv("bgBusy") > 0:
            tags.append(f"bg{iv('bgBusy')}")
        if tags:
            status = "ON · " + "+".join(tags[:3]) + ("+" if len(tags) > 3 else "")
            item(I_COGS, "background", status, "warn", "warn")
        else:
            item(I_COGS, "background", "off · quiet", "plugin", "good")
    agent_ok = bool(getattr(demo, "agent_running", not live))
    item(I_AGENT, "agent app", "running" if agent_ok else "NOT running", "agent" if agent_ok else "bad",
         "good" if agent_ok else "bad")

    section("PLAYBACK")
    m = getattr(demo, "probe_metrics", {}) or {}
    if pluginless:
        play_ok = (bool(getattr(demo, "active_audio_playing", False))
                   or (not getattr(demo, "active_audio_pkg", "") and bool(getattr(demo, "audio_music_active", False))))                   and bool(getattr(demo, "audio_music_active", False))
        item(I_PLAY, "player", "playing" if play_ok else "not playing",
             "plugin" if play_ok else "warn", "good" if play_ok else "bad")
    else:
        play_ok = (fresh or not live) and int(m.get("playReady", 0) or 0) == 1
        item(I_PLAY, "player", "playing" if play_ok else ("not playing" if (fresh or not live) else "no data"),
             "plugin" if play_ok else ("warn" if (fresh or not live) else "dim"), "good" if play_ok else "bad")
    try:
        est = float(getattr(demo, "auto_need_s", 669.0) or 669.0)
    except Exception:
        est = 669.0
    try:
        xfade = float(m.get("crossfadeMs", 0) or 0) / 1000.0
    except Exception:
        xfade = 0.0
    needed = max(est * 1.10, est + 30.0) + xfade + 30.0
    try:
        remaining = float(m.get("remainingMs", 0) or 0) / 1000.0
    except Exception:
        remaining = 0.0
    if pluginless:
        item(I_CLOCK, "track rem", "n/a · no plugin", "dim", "warn")
    elif live and not fresh:
        item(I_CLOCK, "track rem", "no data", "dim", "bad")
    else:
        track_ok = remaining >= needed and remaining > 0
        item(I_CLOCK, "track rem", f"{remaining:.0f}s / {needed:.0f}s" + (" ok" if track_ok else " TOO SHORT"),
             "plugin" if track_ok else "bad", "good" if track_ok else "bad")

    section("OPTIONS")
    wanted = bool(getattr(demo, "churn_wanted", False))
    has_targets = bool(getattr(demo, "churn_has_targets", True))
    worker_active = bool(getattr(demo, "churn_worker_active", False))
    screen_on = bool(getattr(demo, "screen_on", True))
    locked = bool(getattr(demo, "keyguard_locked", False))
    if not wanted:
        item(I_APPS, "churn C", "off", "dim", "warn")
    elif not has_targets:
        item(I_APPS, "churn C", "! no targets", "warn", "bad")
    elif not screen_on:
        item(I_APPS, "churn C", "! screen off", "warn", "bad")
    elif locked:
        item(I_APPS, "churn C", "! screen locked", "warn", "bad")
    else:
        item(I_APPS, "churn C", "ON ok" if worker_active else "ARMED ok", "default", "good")
    cap_ok = bool(getattr(demo, "capture_ok", False))
    cap_opt = bool(getattr(demo, "capture_option", cap_ok))
    if cap_opt and cap_ok:
        item(I_VOL, "capture O", "ready ok", "capture", "good")
    elif cap_opt:
        item(I_VOL, "capture O", "! not ready", "warn", "bad")
    elif cap_ok:
        item(I_VOL, "capture O", "on ok", "capture", "good")
    else:
        item(I_VOL, "capture O", "off", "dim", "warn")

    section("MONITOR LOAD")
    m_cpu = bool(getattr(demo, "monitor_cpu", False))
    m_mem = bool(getattr(demo, "monitor_mem", False))
    item(I_BOLT, "CPU load", "ON 100%" if m_cpu else "off", "good" if m_cpu else "dim",
         "good" if m_cpu else "bad")
    item(I_CHIP, "memory load", "ON 100%" if m_mem else "off", "good" if m_mem else "dim",
         "good" if m_mem else "bad")

    section("SAFETY")
    item(I_OK if demo.safety_ok else I_WARN, "safety", "ok" if demo.safety_ok else "LIMIT HIT",
         "good" if demo.safety_ok else "bad", "good" if demo.safety_ok else "bad")

    if include_now_playing:
        section("NOW PLAYING")
        wrap_w = max(8, inner_w - 4)
        if pluginless:
            title = str(getattr(demo, "active_audio_title", "") or "")
            artist = str(getattr(demo, "active_audio_artist", "") or "")
            rem_line = "rem unknown (no plugin)"
            rem_style = "amber"
        else:
            labels = getattr(demo, "probe_labels", {}) or {}
            pm = getattr(demo, "probe_metrics", {}) or {}
            title = str(labels.get("title") or "")
            artist = str(labels.get("artist") or "")
            if not title:
                trk = str(labels.get("track") or "")
                if trk:
                    title = os.path.splitext(os.path.basename(trk))[0]
            if live and not fresh:
                rem_line = "rem — (no plugin data)"
                rem_style = "dim"
            else:
                try:
                    rem_s = float(pm.get("remainingMs", 0) or 0) / 1000.0
                except Exception:
                    rem_s = 0.0
                rem_line = f"rem {fmt_track_time(rem_s)} ({rem_s:.0f}s)"
                rem_style = "plugin"
        if title:
            tlines = textwrap.wrap(title, width=wrap_w) or [title]
            for i, ln in enumerate(tlines[:2]):
                prefix = f" {I_MUSIC} " if i == 0 else "   "
                out.append([Seg((prefix + ln)[:inner_w], "plugin")])
        else:
            out.append([Seg(f" {I_MUSIC} unknown track", "dim")])
        if artist:
            out.append([Seg(f"   {artist}"[:inner_w], "dim")])
        out.append([Seg(f" {I_CLOCK} {rem_line}"[:inner_w], rem_style)])
    return out


def build_header_wide(demo: DemoState, width: int, frozen: bool) -> list[list[Seg]]:
    demo_badge = "LIVE AGENT DATA" if demo.is_live else "DEMO DATA — FICTITIOUS"
    left = f" {I_TERM} heckler-tui {TUI_VERSION}"
    mid = f"  ·  {I_WARN} {demo_badge}  ·  {I_COGS} {demo.agent}"
    right = f"  ·  {I_CHIP} {demo.device}"
    row1 = pad_segments([Seg(left + mid + right, "bar")], width, "bar")

    state = "AUTO" if demo.running else ("FINISHED" if demo.finished else "IDLE")
    if demo.running:
        phase = demo.phase_title
        hold = demo.step.hold
        dwell = min(demo.step_elapsed, hold)
        timing = f"dwell {dwell:.0f}/{hold:.0f} s"
    elif demo.is_live:
        phase = "monitor — no active run (a auto / m manual)"
        timing = ("last: " + demo.finish_reason) if (demo.finished and demo.finish_reason) else "idle"
    else:
        phase = "session complete"
        timing = demo.finish_reason or "stopped"
    parts = [
        ("", " "),
        (f"{I_PLAY} {state}", "good" if demo.running else "warn"),
        ("  run ", "dim"), (demo.run_id, "default"),
        ("  │  ", "line"), (phase, "title"),
        ("  │  ", "line"), (timing, "default"),
        ("  │  elapsed ", "dim"), (fmt_time(demo.elapsed), "default"),
        (" / ", "dim"), (fmt_time(demo.budget_s), "default"),
        ("  │  cutouts ", "dim"), (str(len(demo.active_events)), "events"),
        ("  │  gaps ", "dim"), (str(len(demo.gaps)), "capture" if demo.gaps else "dim"),
        ("  │  seed ", "dim"), ("4242" if not demo.is_live else "—", "default"),
    ]
    if demo.audio_is_stopped:
        st = demo.active_audio_stop
        parts.append(("  │  ", "line"))
        parts.append((f"{I_PAUSE} TARGET SILENT {st.duration(demo.elapsed):.1f} s", "bad"))
    else:
        parts.append(("  │  ", "line"))
        parts.append((f"{I_VOL} playing", "good"))
    if demo.paused:
        parts.append(("  │  PAUSED", "warn"))
    if frozen:
        parts.append(("  │  VIEW FROZEN", "warn"))
    if demo.is_live and demo.connection_error:
        parts.append(("  │  DISCONNECTED", "bad"))
    row2 = pad_segments([Seg(t, s) for t, s in parts], width)

    # row 3: compact global status (the full dashboard lives in its own middle box)
    v3: list[Seg] = [Seg(" ", "default")]
    if demo.is_live:
        if demo.connection_error:
            v3 += [Seg("agent link ERROR ", "bad"), Seg(demo.connection_error[:40], "dim")]
        else:
            v3 += [Seg(f"{I_OK} agent link OK", "agent")]
        v3.append(Seg("  │  ", "line"))
        probes = getattr(demo, "probes_raw", None) or {}
        p_src = getattr(demo, "probe_primary", "")
        p_age = getattr(demo, "probe_age", None)
        if getattr(demo, "audio_mode", "") == "pluginless":
            _pkg = str(getattr(demo, "active_audio_pkg", "") or "")
            _short = _pkg.split(".")[-1] if _pkg else "unknown"
            v3 += [Seg(f"{I_HEART} no plugin · {_short} · generic preflight", "warn")]
        elif p_src and p_age is not None:
            info = probes.get(p_src) or {}
            last = info.get("last") or {}
            m = (last.get("metrics") if isinstance(last, dict) else None) or {}
            if not isinstance(m, dict):
                m = {}
            play_ok = int(m.get("playReady", 0) or 0) == 1
            bg_ok = int(m.get("preflightBackground", 0) or 0) == 1
            rem = _fmt_probe_metric("remainingMs", m.get("remainingMs", 0))
            v3 += [Seg(f"{I_HEART} {p_src} {p_age:.1f}s", "plugin" if p_age <= 3 else "warn"),
                   Seg("  play " + ("OK" if play_ok else "NO"), "good" if play_ok else "bad"),
                   Seg("  bg " + ("OK" if bg_ok else "NO"), "good" if bg_ok else "bad"),
                   Seg(f"  rem {rem}", "plugin")]
        else:
            v3 += [Seg(f"{I_HEART} plugin —", "plugin")]
        v3.append(Seg("  │  ", "line"))
        v3 += [Seg(f"{I_VOL} OBJECTIVE GAP CAPTURE: ON — listening" if demo.capture_ok else f"{I_WARN} OBJECTIVE GAP CAPTURE: OFF — tap-only", "capture")]
        v3.append(Seg("  │  ", "line"))
        v3 += [Seg(demo.safety_label, "good" if demo.safety_ok else "bad")]
    else:
        v3 += [Seg(f"{I_WARN} demo mode", "warn"),
               Seg("  │  ", "line"), Seg("target audio " + ("SILENT" if demo.audio_is_stopped else "playing"), "dim"),
               Seg("  │  ", "line"),
               Seg("OBJECTIVE GAP CAPTURE: ON — listening" if demo.capture_ok else "OBJECTIVE GAP CAPTURE: OFF — tap-only", "capture"),
               Seg("  │  ", "line"), Seg(demo.safety_label, "good")]
    row3 = pad_segments(v3, width)
    return [row1, row2, row3]


def build_agent_wide_lines(demo: DemoState, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    cpu_style = "warn" if demo.cpu_now > 85 else "default"
    mem_style = "warn" if demo.mem_now < 600 else "default"
    zone_style = "warn" if demo.zone_now >= 76 else "default"
    if demo.audio_is_stopped:
        st = demo.active_audio_stop
        audio_detail = f"SILENT {st.duration(demo.elapsed):.1f} s"
        audio_vstyle, audio_cstyle = "bad", "bad"
    else:
        last_gap = f"last gap {demo.gaps[-1].duration_ms} ms @ {fmt_clock_time(demo.gaps[-1].t)}" if demo.gaps else "no gaps yet"
        audio_detail = last_gap
        audio_vstyle, audio_cstyle = ("warn" if demo.gap_active else "default"), "good"
    cpu_workers = int(getattr(demo, "monitor_workers", 0) or 0) if demo.is_live else (1 if demo.intensities.get("cpu", 0) > 1 else 0)
    rows = [
        (f" {I_BOLT} CPU app", demo.cpu_hist, f"{demo.cpu_now:.0f} %",
         f"freq {demo.freq_now:.0f}% · {cpu_workers} wrk", cpu_style,
         "warn" if demo.cpu_now > 85 else "agent", "%"),
        (f" {I_CHIP} Memory", demo.mem_hist, f"{demo.mem_now} MB",
         "avail · floor 450 MB", mem_style, "agent", "MB", True),
        (f" {I_TEMP} SoC zone", demo.zone_hist, f"{demo.zone_now:.1f}°C",
         f"lim 80 · bat {demo.batt_now:.1f}°C {demo.batt_pct}%", zone_style,
         "warn" if demo.zone_now >= 70 else "agent", "°C"),
        (f" {I_VOL} App audio", demo.dbfs_hist, f"{demo.dbfs_now:.1f}dB",
         audio_detail.replace("last gap ", "gap ").replace("no gaps yet", "no gaps yet"), audio_vstyle,
         "bad" if demo.audio_is_stopped else "agent", "dB"),
        (f" {I_DISK} Storage IO", demo.io_hist, f"{demo.io_w:.1f} MB",
         f"free {demo.storage_free_mb / 1024:.1f}GB · r {demo.io_r:.0f}MB", "default", "agent", "MB"),
    ]
    out.extend(chart_table(rows, inner_w, label_style="agent"))
    out.append([])
    # objective audio gap capture line below the aligned curve table
    if demo.capture_ok:
        if demo.gap_active:
            out.append([
                Seg(f" {I_VOL} OBJECTIVE GAP CAPTURE: ON — listening", "capture"),
                Seg(" · GAP ACTIVE", "bad"),
            ])
        else:
            # active capture is plain text, no highlighted bar
            out.append([Seg(f" {I_VOL} OBJECTIVE GAP CAPTURE: ON — listening", "capture")])
    else:
        btxt = f" {I_WARN} OBJECTIVE GAP CAPTURE: OFF — tap-only (o / auto on test)"
        out.append([Seg(btxt[:inner_w].ljust(inner_w), "banner_off")])
    out.append([])
    # objective gaps live in the AGENT window
    gap_note = f"  {len(demo.gaps)} detected" if len(demo.gaps) <= 2 else f"  {len(demo.gaps)} detected · last 2 shown"
    out.append([Seg(f" {I_GAP} OBJECTIVE GAPS", "capture"), Seg(gap_note, "capture" if demo.gaps else "dim")])
    if not demo.gaps:
        if not demo.capture_ok:
            out.append([Seg("  none — capture OFF (tap-only; press o or start a test)", "warn")])
        elif demo.is_live and not demo.running:
            out.append([Seg("  none — listening · objective gaps recorded live", "dim")])
        else:
            out.append([Seg("  none detected", "dim")])
    else:
        for g in demo.gaps[-2:]:
            out.append([
                Seg(f"  {fmt_clock_time(g.t)}  ", "capture"),
                Seg(f"{g.duration_ms:>4} ms  ", "capture"),
                Seg(f"min {g.min_dbfs:.1f} dBFS  ", "dim"),
                Seg(g.phase, "default"),
            ])
    out.append([])
    if demo.is_live and not demo.running and not demo.thresholds:
        out.append([Seg(" MONITOR MODE", "agent"),
                    Seg("  no active run · a auto · A auto+churn · m manual", "dim")])
        return out
    # thresholds
    th_levels = _threshold_levels(demo)
    out.append([Seg(f" {I_SLIDER} THRESHOLDS", "agent"), Seg("  cells = hits/trials", "dim")])
    hdr = [Seg(f"{'stressor':<9}", "dim")]
    for lvl in th_levels:
        hdr.append(Seg(f"{lvl:>5} ", "dim"))
    hdr.append(Seg("outcome", "dim"))
    out.append(hdr)
    for row in demo.thresholds:
        line = [Seg(f"{DISPLAY[row.stressor]:<9}", "default")]
        for lvl in th_levels:
            cell, cstyle = _threshold_cell(row, lvl)
            line.append(Seg(f"{cell:>4}", cstyle))
            line.append(Seg(" ", "default"))
        ostyle = "good" if row.confirmed else ("accent" if "in progress" in row.outcome else "dim")
        line.append(Seg(row.outcome, ostyle))
        out.append(line)
    out.append([])
    out.append([Seg(f" {I_COGS} COMBINATIONS", "agent")])
    if not demo.combos:
        out.append([Seg("none yet — queued after staircases (fallback: max tested level)", "dim")])
    else:
        for label, cut, detail in demo.combos:
            out.append([Seg(label, "default"), Seg("  " + detail, "bad" if cut else "good")])
    return out


def build_control_lines_wide(demo: DemoState, inner_w: int, *, command_mode: bool, command_text: str,
                             message: str, frozen: bool, stop_armed: bool,
                             history: list[str] | None = None, probe_view: bool = False) -> list[list[Seg]]:
    colw = max(20, (inner_w - 1) // 2)
    colw2 = max(20, inner_w - 1 - colw)
    left: list[list[Seg]] = []
    right: list[list[Seg]] = []

    def key(dst: list[list[Seg]], k: str, desc: str, style: str = "default", width: int = colw) -> None:
        limit = max(8, width - 13)
        dst.append([Seg(f"  {k:<10}", "key"), Seg(desc[:limit], style)])

    def head(dst: list[list[Seg]], t: str) -> None:
        dst.append([Seg(t, "control")])

    head(left, f"{I_PLAY} RUN")
    if demo.running:
        key(left, "space", "report cutout", "events")
        key(left, ",", "audio stopped", "events")
        key(left, ".", "audio continued", "events")
        key(left, "u", "undo last cutout", "events")
        key(left, "`", "delete last event", "events")
        key(left, "s", "stop run" + (" — press s again!" if stop_armed else " (2 taps)"),
            "warn" if stop_armed else "default")
    elif demo.is_live:
        key(left, "a", "start auto test (no app churn)", "agent")
        key(left, "A", "start auto test (with app churn)", "agent")
        key(left, "m", "start manual session", "agent")
        left.append([Seg("  " + ("finished: " + (demo.finish_reason or "stopped") if demo.finished else "idle — no active run"), "dim")])
    else:
        key(left, "r", "restart demo", "accent")
        left.append([Seg("  finished: " + (demo.finish_reason or "stopped"), "dim")])
    if demo.is_live:
        _agent_up = bool(getattr(demo, "agent_running", True) and not getattr(demo, "connection_error", ""))
        key(left, "e", "heckler-agent " + ("ON — press to stop" if _agent_up else "OFF — press to start"),
            "warn" if _agent_up else "good")
        key(left, "b", "prepare player (play+bg off)", "plugin")
        key(left, "c", "toggle app churn (monitor / run)", "events")
        key(left, "o", "toggle objective gap capture (ADB)", "capture")
        if not demo.running:
            key(left, "1", "monitor CPU 100% " + ("ON" if demo.monitor_cpu else "off"), "good" if demo.monitor_cpu else "agent")
            key(left, "2", "monitor memory 100% " + ("ON" if demo.monitor_mem else "off"), "good" if demo.monitor_mem else "agent")
    else:
        key(left, "p", "pause / resume demo" + (" [paused]" if demo.paused else ""))
    key(left, "f", "freeze view" + (" [frozen]" if frozen else ""))
    key(left, "t", "key repeat test")
    key(left, "n", "add note (command)")
    key(left, ":", "command line")
    left.append([])
    head(left, f"{I_COGS} VIEW")
    if demo.is_live:
        key(left, "p", "toggle probe view (narrow)", "plugin")
    key(left, "tab", "cycle focus status/analysis/events")
    key(left, "↑ ↓", "scroll focused pane")
    key(left, "pgup/pgdn", "page scroll")
    key(left, "g / G", "top / follow end")
    key(left, "\\", "ALL DATA mode (host/adb/phone/agent/plugin)")
    key(left, "?", "all keys")
    key(left, "q", "quit TUI" + (" (2 taps)" if demo.running else ""))

    head(right, f"{I_TERM} COMMAND")
    if command_mode:
        right.append([Seg("> ", "accent"), Seg(command_text + "▌", "default")])
    else:
        right.append([Seg("> ", "dim"), Seg("press : or / to type a command", "dim")])
    if message:
        right.append([Seg(message[:max(8, colw2 - 2)], "warn")])
    else:
        right.append([Seg("", "dim")])
    right.append([])
    head(right, f"{I_CLOCK} UP NEXT")
    if demo.is_live:
        if demo.running:
            txt = demo.next_label or "(none reported)"
            wrapped = textwrap.wrap(txt, width=max(10, colw2 - 4)) or [""]
            right.append([Seg("  " + wrapped[0], "default")])
            for extra in wrapped[1:3]:
                right.append([Seg("    " + extra, "dim")])
        else:
            right.append([Seg("  press a for auto or m for manual", "dim")])
    elif demo.running and demo.step_idx + 1 < len(demo.steps):
        for st in demo.steps[demo.step_idx + 1: demo.step_idx + 2]:
            right.append([Seg(f"  then {st.hold:.0f}s {st.title}", "dim")])
    else:
        right.append([Seg("  " + ("press r to restart" if demo.finished else "idle"), "dim")])
    right.append([])
    head(right, f"{I_LIST} HISTORY")
    if history:
        for h in history[-2:]:
            right.append([Seg("  : " + h[:max(8, colw2 - 5)], "dim")])
    else:
        right.append([Seg("  no commands yet", "dim")])
    right.append([])
    head(right, f"{I_HEART} STATUS")
    state = "running" if demo.running else ("finished" if demo.finished else "idle")
    right.append([Seg("  state: ", "dim"), Seg(state, "good" if demo.running else "warn")])
    right.append([Seg("  button: ", "dim"), Seg("overlay" if demo.is_live else "overlay (sim)", "default")])
    right.append([Seg("  capture: ", "dim"),
                  Seg("ON — listening" if demo.capture_ok else "OFF — tap-only", "capture")])
    right.append([Seg("  monitor CPU: ", "dim"),
                  Seg(f"{I_CIRCLE} ", "green_hi" if demo.monitor_cpu else "bad"),
                  Seg("ON 100%" if demo.monitor_cpu else "off", "good" if demo.monitor_cpu else "dim")])
    right.append([Seg("  monitor mem: ", "dim"),
                  Seg(f"{I_CIRCLE} ", "green_hi" if demo.monitor_mem else "bad"),
                  Seg("ON 100%" if demo.monitor_mem else "off", "good" if demo.monitor_mem else "dim")])
    if demo.is_live and getattr(demo, "churn_info", ""):
        ch = demo.churn_info
        right.append([Seg("  churn: ", "dim"), Seg(ch[:max(12, colw2 - 9)], "events" if ch.startswith(("ON", "ARMED")) else "dim")])
    if demo.is_live:
        if demo.connection_error:
            right.append([Seg("  link: ", "dim"), Seg("ERROR " + demo.connection_error[:max(10, colw2 - 12)], "bad")])
        else:
            right.append([Seg("  link: ", "dim"), Seg("live via adb", "agent")])
    else:
        right.append([Seg("  link: ", "dim"), Seg("mock adb bridge", "default")])
    # threshold readout moved here from the removed GAPS & READOUT box
    confirmed = [r for r in demo.thresholds if r.confirmed]
    running = [r for r in demo.thresholds if not r.confirmed and "in progress" in r.outcome]
    if confirmed:
        txt = ", ".join(f"{DISPLAY[r.stressor]} {r.outcome.split(' at ')[1].split(' (')[0]}" for r in confirmed)
        right.append([Seg("  reproducible: ", "dim"), Seg(txt[:max(8, colw2 - 17)], "good")])
    if running:
        txt = ", ".join(DISPLAY[r.stressor] for r in running)
        right.append([Seg("  in progress: ", "dim"), Seg(txt[:max(8, colw2 - 16)], "accent")])

    rows = max(len(left), len(right))
    out: list[list[Seg]] = []
    for i in range(rows):
        l = left[i] if i < len(left) else []
        r = right[i] if i < len(right) else []
        out.append(pad_segments(l, colw) + [Seg("│", "line")] + pad_segments(r, colw2))
    return out


def build_pluginless_lines(demo: DemoState, inner_w: int) -> list[list[Seg]]:
    pkg = str(getattr(demo, "active_audio_pkg", "") or "")
    short = pkg.split(".")[-1] if pkg else "unknown app"
    src = str(getattr(demo, "active_audio_source", "") or "")
    return [
        [Seg(" active audio app has no heckler-plugin", "amber")],
        [],
        [Seg(f" {I_PLAY} {short}", "plugin")],
        [Seg(f" package: {pkg or '—'}", "dim")],
        [Seg(f" detected: {src or 'audio output'}", "dim")],
        [],
        [Seg(" generic preflight (plugin-less)", "plugin")],
        [Seg("  phone + agent connected", "dim")],
        [Seg("  audioMusicActive = true", "dim")],
        [Seg("  media volume > 0", "dim")],
        [Seg("  safety watchdog OK", "dim")],
        [],
        [Seg(" skipped: plugin playReady,", "dim")],
        [Seg(" background scans, track remaining", "dim")],
        [],
        [Seg(" objective gap capture is the only", "capture")],
        [Seg(" automatic dropout detection here", "capture")],
    ]


def compose_wide_frame(demo: DemoState, width: int, height: int, *,
                       focus: str = "status", log_follow: bool = True, log_scroll: int = 0,
                       center_scroll: int = 0, events_follow: bool = True, events_scroll: int = 0,
                       command_mode: bool = False, command_text: str = "",
                       message: str = "", frozen: bool = False, stop_armed: bool = False,
                       history: list[str] | None = None, probe_view: bool = False) -> list[list[Seg]]:
    header = build_header_wide(demo, width, frozen)
    top_h, middle_h, bottom_h, left_w, right_w, events_h, gaps_h = pane_wide_sizes(width, height)
    agent_w, plugin_w, dash_w = pane_wide_middle_widths(width, demo)

    # top status stream full width, with large wall clock in the top-right corner
    inner_top_w = status_log_width(width)
    inner_top_h = top_h - 2
    wrapped_all = build_status_lines(demo, inner_top_w)
    rows_top = [[s] for s in wrapped_all]
    if log_follow:
        visible_top = rows_top[-inner_top_h:] if len(rows_top) > inner_top_h else rows_top
        badge_top = "follow:on"
    else:
        max_scroll = max(0, len(rows_top) - inner_top_h)
        sc = max(0, min(log_scroll, max_scroll))
        end = len(rows_top) - sc
        visible_top = rows_top[max(0, end - inner_top_h):end]
        badge_top = f"scroll -{sc}"
    status_box = make_box(f" {I_LIST} STATUS — event stream", visible_top, width, top_h,
                          focused=(focus == "status"), badge=badge_top)
    status_box = overlay_clock(status_box, width, elapsed=demo.elapsed)

    # middle row: AGENT | PLUGIN | DASHBOARD (three side-by-side containers with narrower curves)
    agent_lines = build_agent_wide_lines(demo, agent_w - 2)
    agent_box = make_box(f" {I_CHIP} AGENT — telemetry · gaps", agent_lines, agent_w, middle_h,
                         focused=(focus == "analysis"))
    if getattr(demo, "audio_mode", "") == "pluginless":
        plugin_lines = build_pluginless_lines(demo, plugin_w - 2)
        plugin_badge = "no plugin"
    else:
        plugin_lines = build_probe_lines(demo, plugin_w - 2)
        plugin_badge = "live" if getattr(demo, "probe_primary", "") else "no source"
    plugin_box = make_box(f" {I_HEART} PLUGIN — telemetry", plugin_lines, plugin_w, middle_h,
                          focused=False, badge=plugin_badge)
    dash_lines = build_dashboard_lines(demo, dash_w - 2)
    dash_box = make_box(f" {I_FLAG} DASHBOARD — readiness", dash_lines, dash_w, middle_h,
                        focused=False)

    # bottom left: EVENTS (cutouts / audio stops) full height; gaps now live in AGENT
    inner_left_w = left_w - 2
    ev_head, ev_rows = build_events_lines(demo, inner_left_w)
    body_cap = max(1, (events_h - 2) - len(ev_head))
    if events_follow:
        visible_ev = ev_rows[-body_cap:] if len(ev_rows) > body_cap else ev_rows
        badge_events = "follow:on"
    else:
        max_scroll = max(0, len(ev_rows) - body_cap)
        sc = max(0, min(events_scroll, max_scroll))
        end = len(ev_rows) - sc
        visible_ev = ev_rows[max(0, end - body_cap):end]
        badge_events = f"scroll -{sc}"
    events_box = make_box(f" {I_HAND} EVENTS — cutouts / audio stop", ev_head + visible_ev, left_w, events_h,
                          focused=(focus == "events"), badge=badge_events)
    left_rows = events_box

    # bottom right: CONTROL in two sub-columns
    control_lines = build_control_lines_wide(demo, right_w - 2, command_mode=command_mode,
                                             command_text=command_text, message=message,
                                             frozen=frozen, stop_armed=stop_armed, history=history,
                                             probe_view=probe_view)
    control_box = make_box(f" {I_KEYB} CONTROL", control_lines, right_w, bottom_h,
                           focused=command_mode, badge="keys" if not command_mode else "input")

    body: list[list[Seg]] = list(status_box)
    for y in range(middle_h):
        body.append(pad_segments(agent_box[y] + plugin_box[y] + dash_box[y], width))
    for y in range(bottom_h):
        body.append(pad_segments(left_rows[y] + control_box[y], width))
    return header + body


def compose_frame(demo: DemoState, width: int, height: int, *,
                  focus: str = "status", log_follow: bool = True, log_scroll: int = 0,
                  center_scroll: int = 0, events_follow: bool = True, events_scroll: int = 0,
                  command_mode: bool = False, command_text: str = "",
                  message: str = "", frozen: bool = False, stop_armed: bool = False,
                  history: list[str] | None = None, probe_view: bool = False) -> list[list[Seg]]:
    if width < MIN_W or height < MIN_H:
        msg = f"terminal too small — resize to at least {MIN_W} x {MIN_H} (current {width} x {height})"
        rows = [[Seg(msg, "warn")]]
        return [pad_segments(r, width) for r in rows]
    if width >= 190 and height >= 60:
        return compose_wide_frame(
            demo, width, height, focus=focus, log_follow=log_follow, log_scroll=log_scroll,
            center_scroll=center_scroll, events_follow=events_follow, events_scroll=events_scroll,
            command_mode=command_mode, command_text=command_text, message=message,
            frozen=frozen, stop_armed=stop_armed, history=history, probe_view=probe_view,
        )

    header = build_header(demo, width, frozen)
    top_h, bottom_h, control_w, left_w, analysis_h, events_h, gaps_h = pane_sizes(width, height)

    # --- top pane: full-width status / event stream + top-right wall clock ---
    inner_top_w = status_log_width(width)
    inner_top_h = top_h - 2
    wrapped_all: list[Seg] = build_status_lines(demo, inner_top_w)
    rows_top: list[list[Seg]] = [[s] for s in wrapped_all]
    if log_follow:
        visible_top = rows_top[-inner_top_h:] if len(rows_top) > inner_top_h else rows_top
        badge_top = "follow:on"
    else:
        max_scroll = max(0, len(rows_top) - inner_top_h)
        sc = max(0, min(log_scroll, max_scroll))
        end = len(rows_top) - sc
        start = max(0, end - inner_top_h)
        visible_top = rows_top[start:end]
        badge_top = f"scroll -{sc}"
    status_box = make_box(f" {I_LIST} STATUS — event stream", visible_top, width, top_h,
                          focused=(focus == "status"), badge=badge_top)
    status_box = overlay_clock(status_box, width, elapsed=demo.elapsed)

    # --- left column top: analysis (telemetry / thresholds / combinations) or probe view ---
    inner_left_w = left_w - 2
    if probe_view and demo.is_live:
        analysis_lines = build_probe_lines(demo, inner_left_w)
        analysis_title = f" {I_HEART} PROBE — plugin telemetry"
    else:
        analysis_lines = build_analysis_lines(demo, inner_left_w)
        analysis_title = f" {I_CHART} ANALYSIS — telemetry / thresholds / combinations"
    analysis_scroll = max(0, min(center_scroll, max(0, len(analysis_lines) - (analysis_h - 2))))
    if analysis_scroll > 0:
        analysis_lines = analysis_lines[analysis_scroll:]
    badge_analysis = "scroll " + str(analysis_scroll) if analysis_scroll > 0 else ""
    analysis_box = make_box(analysis_title,
                            analysis_lines, left_w, analysis_h,
                            focused=(focus == "analysis"), badge=badge_analysis)

    # --- left column middle: dedicated cutout events / audio stop window ---
    ev_head, ev_rows = build_events_lines(demo, inner_left_w)
    inner_ev_h = events_h - 2
    body_cap = max(1, inner_ev_h - len(ev_head))
    if events_follow:
        visible_ev = ev_rows[-body_cap:] if len(ev_rows) > body_cap else ev_rows
        badge_events = "follow:on"
    else:
        max_scroll = max(0, len(ev_rows) - body_cap)
        sc = max(0, min(events_scroll, max_scroll))
        end = len(ev_rows) - sc
        visible_ev = ev_rows[max(0, end - body_cap):end]
        badge_events = f"scroll -{sc}"
    events_lines = ev_head + visible_ev
    events_box = make_box(f" {I_HAND} EVENTS — cutouts / audio stop", events_lines, left_w, events_h,
                          focused=(focus == "events"), badge=badge_events)

    # --- left column bottom: objective gaps + readout (fixed at bottom-left) ---
    # reserve room in the gaps pane for gap title, blank separator, readout title, readout lines
    has_readout_parts = any(r.confirmed for r in demo.thresholds) or any(not r.confirmed and "in progress" in r.outcome for r in demo.thresholds)
    gap_cap = max(0, (gaps_h - 2) - (4 + (1 if has_readout_parts else 0)))
    gaps_lines = build_gaps_readout_lines(demo, inner_left_w, max_gaps=gap_cap)
    gaps_box = make_box(f" {I_GAP} GAPS & READOUT", gaps_lines, left_w, gaps_h)

    left_rows = analysis_box + events_box + gaps_box

    # --- right column: control console ---
    control_lines = build_control_lines(demo, control_w - 2, command_mode=command_mode,
                                        command_text=command_text, message=message,
                                        frozen=frozen, stop_armed=stop_armed, history=history,
                                        probe_view=probe_view)
    control_box = make_box(f" {I_KEYB} CONTROL", control_lines, control_w, bottom_h,
                           focused=command_mode, badge="keys" if not command_mode else "input")

    body: list[list[Seg]] = list(status_box)
    for y in range(bottom_h):
        row = left_rows[y] + control_box[y]
        body.append(pad_segments(row, width))
    return header + body


# ---------------------------------------------------------------------------
# ALL DATA mode: complete host / adb / phone / agent / plugin diagnostic page
# ---------------------------------------------------------------------------

def _wrap_text_line(text: str, width: int) -> list[str]:
    width = max(8, width)
    if len(text) <= width:
        return [text]
    out: list[str] = []
    rest = text
    while len(rest) > width:
        cut = rest.rfind(" ", 0, width + 1)
        if cut < max(8, width // 2):
            cut = width
        out.append(rest[:cut].rstrip())
        rest = rest[cut:].lstrip()
    if rest:
        out.append(rest)
    return out or [""]


def _flatten_json(obj, prefix: str = "", out: list[tuple[str, str]] | None = None) -> list[tuple[str, str]]:
    if out is None:
        out = []
    if isinstance(obj, dict):
        if not obj:
            out.append((prefix or "(root)", "{}"))
        for k, v in obj.items():
            p = f"{prefix}.{k}" if prefix else str(k)
            _flatten_json(v, p, out)
    elif isinstance(obj, (list, tuple)):
        if not obj:
            out.append((prefix or "(root)", "[]"))
        for i, v in enumerate(obj):
            _flatten_json(v, f"{prefix}[{i}]", out)
    else:
        if obj is None:
            val = "null"
        elif isinstance(obj, bool):
            val = "true" if obj else "false"
        else:
            val = str(obj)
        out.append((prefix or "(root)", val))
    return out


def _add_kv_lines(out: list[list[Seg]], items: list[tuple[str, str]], inner_w: int,
                  key_style: str = "dim", val_style: str = "default") -> None:
    avail = max(12, inner_w - 4)
    for key, val in items:
        prefix = f"{key} = "
        wrapped = _wrap_text_line(prefix + val, avail)
        first = wrapped[0]
        if first.startswith(prefix):
            out.append([Seg("  ", "dim"), Seg(key, key_style), Seg(" = ", "dim"),
                        Seg(first[len(prefix):], val_style)])
        else:
            out.append([Seg("  ", "dim"), Seg(first, val_style)])
        for w in wrapped[1:]:
            out.append([Seg("    " + w, val_style)])


def _add_alldata_section(out: list[list[Seg]], title: str, style: str, inner_w: int) -> None:
    if out:
        out.append([])
    label = f" {title} "
    rule = "─" * max(0, inner_w - len(label) - 1)
    out.append([Seg(label, style), Seg(rule, "line")])


def _add_raw_lines(out: list[list[Seg]], lines: list[str], inner_w: int,
                   style: str = "default", empty_text: str = "(no output)") -> None:
    shown = False
    for raw in lines or []:
        text = str(raw).replace("\r", "").expandtabs(4).rstrip()
        if not text.strip():
            continue
        shown = True
        for w in _wrap_text_line(text, max(12, inner_w - 4)):
            out.append([Seg("  ", "dim"), Seg(w, style)])
    if not shown:
        out.append([Seg("  " + empty_text, "dim")])


def _add_named_sections(out: list[list[Seg]], group_style: str, sections: list[dict],
                        inner_w: int, source_label: str) -> None:
    if not sections:
        out.append([Seg("  (no data collected yet)", "dim")])
        return
    for sec in sections:
        name = str(sec.get("name") or "SECTION")
        lines = sec.get("lines") or []
        out.append([Seg(f"[{source_label}:{name}]", group_style),
                    Seg(f"  {len(lines)} lines", "dim")])
        _add_raw_lines(out, lines, inner_w)


def _gauge_text(pct: float, width: int = 10) -> str:
    try:
        p = max(0.0, min(100.0, float(pct)))
    except Exception:
        p = 0.0
    filled = int(round(p / 100.0 * width))
    return "█" * filled + "░" * (width - filled)


def _add_stat(out: list[list[Seg]], inner_w: int, icon: str, label: str, value: str,
              detail: str = "", *, icon_style: str = "agent", value_style: str = "default",
              gauge_pct: float | None = None, gauge_style: str = "accent", label_w: int = 12) -> None:
    segs = [Seg(f" {icon} ", icon_style), Seg(f"{label:<{label_w}}", "dim")]
    if gauge_pct is not None:
        segs += [Seg(_gauge_text(gauge_pct, 10), gauge_style), Seg(" ")]
    segs.append(Seg(str(value), value_style))
    if detail:
        segs.append(Seg("  " + str(detail), "dim"))
    out.append(pad_segments(segs, inner_w))


def _add_chart_stat(out: list[list[Seg]], inner_w: int, icon: str, label: str,
                    values: list, value_text: str, detail: str = "", *, invert: bool = False,
                    icon_style: str = "agent", value_style: str = "default",
                    chart_style: str = "accent", label_w: int = 12) -> None:
    prefix = f" {icon} {label:<{label_w}} "
    prefix_len = len(prefix)
    val_w = max(8, min(20, len(value_text)))
    reserve = min(len(detail), 24) if detail else 0
    chart_w = max(8, min(26, inner_w - prefix_len - val_w - 4 - reserve))
    vals: list[float] = []
    for v in values or []:
        try:
            vals.append(float(v))
        except Exception:
            pass
    vals = vals[-60:]
    if vals:
        chart = braille_chart([-v for v in vals] if invert else vals, chart_w, rows=2)
    else:
        chart = [" " * chart_w, " " * chart_w]
    out.append(pad_segments([Seg(f" {icon} ", icon_style), Seg(f"{label:<{label_w}} ", "dim"),
                             Seg(chart[0], chart_style), Seg("  "),
                             Seg(value_text[:val_w], value_style)], inner_w))
    detail_avail = max(0, inner_w - prefix_len - chart_w - 2)
    det = detail[:detail_avail] if detail_avail > 0 else ""
    out.append(pad_segments([Seg(" " * prefix_len, "dim"), Seg(chart[1], chart_style),
                             Seg("  " + det, "dim")], inner_w))


def _join_columns(left: list[list[Seg]], right: list[list[Seg]], left_w: int, right_w: int) -> list[list[Seg]]:
    rows: list[list[Seg]] = []
    for i in range(max(len(left), len(right))):
        l = left[i] if i < len(left) else []
        r = right[i] if i < len(right) else []
        rows.append(pad_segments(l, left_w) + pad_segments(r, right_w))
    return rows


def _add_kv_grid(out: list[list[Seg]], inner_w: int, pairs: list[tuple[str, object]], cols: int = 2) -> None:
    if not pairs:
        return
    cols = max(1, cols)
    cell_w = max(16, inner_w // cols)
    rows = (len(pairs) + cols - 1) // cols
    for r in range(rows):
        line: list[Seg] = []
        for c in range(cols):
            idx = r * cols + c
            cell: list[Seg] = []
            if idx < len(pairs):
                label, val = pairs[idx]
                vtxt = str(val)
                avail = max(4, cell_w - 14)
                if len(vtxt) > avail:
                    vtxt = vtxt[:max(1, avail - 1)] + "…"
                cell = [Seg(f" {label:<11}", "dim"), Seg(vtxt, "default")]
            line += pad_segments(cell, cell_w)
        out.append(pad_segments(line, inner_w))


def _ellipsis(text: str, width: int) -> str:
    if width <= 0:
        return ""
    return text if len(text) <= width else text[:max(1, width - 1)] + "…"


def _proc_style(cpu: float, warn: float = 50.0) -> str:
    return "warn" if cpu >= warn else "default"


def _alldata_host_lines(alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    ad = alldata if isinstance(alldata, dict) else {}
    hi = ad.get("host_info") or {}
    hist = ad.get("history") or {}
    if not hi:
        out.append([Seg(" collecting host data …", "warn")])
        return out
    up = str(hi.get("uptime") or "")
    m = re.search(r"up\s+(.+?),\s*(?:\d+\s+users?|load average)", up)
    up_txt = ("up " + m.group(1)) if m else up[:28]
    out.append(pad_segments([Seg(f" {I_TERM} ", "control"), Seg(str(hi.get("hostname") or "?"), "default"),
                             Seg(f"  {hi.get('os') or '?'}  ·  {up_txt}", "dim")], inner_w))
    load = hi.get("load") or []
    cores = int(hi.get("cores") or 0)
    load_pct = (load[0] / cores * 100.0) if (load and cores > 0) else 0.0
    detail = (f"{load[0]:.2f} {load[1]:.2f} {load[2]:.2f} · {cores} cores" if len(load) >= 3 else f"{cores} cores")
    _add_chart_stat(out, inner_w, I_BOLT, "CPU load", hist.get("host_load"), f"{load_pct:.0f}%", detail,
                    icon_style="control", value_style="warn" if load_pct >= 80 else "default", chart_style="control")
    mem_pct = float(hi.get("mem_used_pct") or 0.0)
    tot_gb = float(hi.get("mem_total_mb") or 0) / 1024.0
    used_gb = float(hi.get("mem_used_mb") or 0) / 1024.0
    detail = f"{used_gb:.1f}/{tot_gb:.0f} GB"
    mp = hi.get("mem_pressure")
    if mp is not None:
        detail += f" · {float(mp) / 1024.0:.1f} GB free"
    _add_chart_stat(out, inner_w, I_CHIP, "Memory", hist.get("host_mem"), f"{mem_pct:.0f}%", detail,
                    icon_style="control", value_style="warn" if mem_pct >= 85 else "default", chart_style="control")
    disk = hi.get("disk") or {}
    if disk:
        _add_stat(out, inner_w, I_DISK, "Disk /", f"{disk.get('pct', 0)}%",
                  _ellipsis(f"{disk.get('used', '?')} / {disk.get('size', '?')} · {disk.get('avail', '?')} free", max(8, inner_w - 33)),
                  icon_style="control", gauge_pct=disk.get("pct", 0), gauge_style="control")
    th = str(hi.get("thermal") or "").strip()
    if th:
        short = th if len(th) <= inner_w - 20 else th[:max(8, inner_w - 23)].rstrip() + "…"
        out.append(pad_segments([Seg(f" {I_TEMP} ", "control"), Seg("thermal ", "dim"), Seg(short, "default")], inner_w))
    out.append(pad_segments([Seg(f" {I_WIFI} ", "control"), Seg("net ", "dim"),
                             Seg(f"{hi.get('estab', 0)} established connections", "default")], inner_w))
    out.append([Seg(f" {I_COGS} TOP PROCESSES — CPU (iMac)", "title")])
    procs = hi.get("procs_cpu") or []
    if not procs:
        out.append([Seg("  n/a", "dim")])
    for p in procs[:5]:
        cpu = float(p.get("cpu") or 0.0)
        out.append(pad_segments([Seg("  ", "dim"), Seg(f"{str(p.get('cmd', '?')):<20}", "default"),
                                 Seg(f"{cpu:5.1f}% ", _proc_style(cpu)),
                                 Seg(f"mem {float(p.get('mem') or 0):4.1f}% · {float(p.get('rss_mb') or 0):,.0f} MB", "dim")], inner_w))
    mem_procs = hi.get("procs_mem") or []
    if mem_procs:
        out.append([Seg(f" {I_CHIP} TOP PROCESSES — memory", "title")])
        for p in mem_procs[:3]:
            out.append(pad_segments([Seg("  ", "dim"), Seg(f"{str(p.get('cmd', '?')):<20}", "default"),
                                     Seg(f"{float(p.get('rss_mb') or 0) / 1024.0:5.2f} GB ", "default"),
                                     Seg(f"CPU {float(p.get('cpu') or 0):4.1f}%", "dim")], inner_w))
    return out


def _alldata_adb_lines(demo: DemoState, alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    ad = alldata if isinstance(alldata, dict) else {}
    ai = ad.get("adb_info") or {}
    if not ai:
        out.append([Seg(" collecting adb data …", "warn")])
        return out
    devs = ai.get("devices") or []
    if devs:
        d = devs[0]
        out.append(pad_segments([Seg(f" {I_PHONE} ", "control"), Seg(str(d.get("model") or d.get("serial") or "device"), "default")], inner_w))
        st = str(d.get("state") or ai.get("state") or "?")
        ok = st == "device"
        _add_stat(out, inner_w, I_CIRCLE, "link", st, "", icon_style="good" if ok else "bad",
                  value_style="good" if ok else "bad", label_w=8)
        out.append(pad_segments([Seg(f" {I_CIRCLE} ", "control"), Seg(f"{'serial':<8}", "dim"), Seg(str(d.get("serial") or "—"), "default")], inner_w))
        if d.get("device"):
            out.append(pad_segments([Seg(f" {I_TERM} ", "control"), Seg(f"{'device':<8}", "dim"), Seg(str(d.get("device")), "default"),
                                     Seg(f" · tr {d.get('transport') or '—'}", "dim")], inner_w))
    else:
        out.append([Seg(f" {I_NO} no adb device detected", "bad")])
    ver = str(ai.get("version") or "")
    m = re.search(r"(\d+\.\d+\.\d+)", ver)
    _add_stat(out, inner_w, I_TERM, "adb", (m.group(1) if m else ver[:18]) or "—",
              f"{ai.get('features', 0)} features", icon_style="control", label_w=8)
    target = str(ad.get("host_target") or "local")
    if "@" in target:
        target = target.split("@", 1)[1]
    backend = str(ad.get("backend") or "?")
    backend_short = backend.split()[0] if backend else "?"
    out.append(pad_segments([Seg(f" {I_COGS} ", "control"), Seg(f"{'host':<8}", "dim"), Seg(_ellipsis(target, max(4, inner_w - 12)), "dim")], inner_w))
    out.append(pad_segments([Seg(f" {I_COGS} ", "control"), Seg(f"{'via':<8}", "dim"), Seg(backend_short[:max(4, inner_w - 12)], "dim")], inner_w))
    pi = ad.get("phone_info") or {}
    pkgs = pi.get("packages") or []
    if pkgs:
        out.append([Seg(f" {I_APPS} APPS", "title")])
        labels = ["heckler-agent", "plugin app"]
        short_labels = ["heckler", "plugin", "app"]
        for i, (name, code) in enumerate(pkgs[:3]):
            label = short_labels[i] if i < len(short_labels) else "app"
            ver_txt = str(name)
            code_txt = f" ({code})"
            if len(f" {label:<8}{ver_txt}{code_txt}") + 3 > inner_w:
                code_txt = ""
            out.append(pad_segments([Seg(f" {I_CHIP} ", "control"), Seg(f"{label:<8}", "dim"),
                                     Seg(ver_txt, "default"), Seg(code_txt, "dim")], inner_w))
    ts = ad.get("ts")
    if isinstance(ts, (int, float)):
        age = max(0.0, time.time() - ts)
        out.append(pad_segments([Seg(f" {I_CLOCK} ", "control"), Seg(f"age {age:.1f} s", "good" if age <= 8 else "warn")], inner_w))
    return out


def _alldata_phone_lines(alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    ad = alldata if isinstance(alldata, dict) else {}
    pi = ad.get("phone_info") or {}
    hist = ad.get("history") or {}
    if not pi:
        return [[Seg(" collecting phone telemetry …", "warn")]]
    left_w = inner_w // 2
    right_w = inner_w - left_w
    left: list[list[Seg]] = []
    right: list[list[Seg]] = []
    left.append(pad_segments([Seg(f" {I_PHONE} ", "agent"), Seg(f"{pi.get('manufacturer', '')} {pi.get('model', '?')}".strip(), "default"),
                              Seg(f"  Android {pi.get('release', '?')} · SDK {pi.get('sdk', '?')}", "dim")], left_w))
    up = str(pi.get("uptime") or "")
    m = re.search(r"up\s+(.+?),\s*\d+\s+users?", up)
    up_txt = ("up " + m.group(1)) if m else up[:26]
    load = pi.get("load") or []
    load_txt = f"load {' '.join(f'{v:.1f}' for v in load[:3])}" if load else ""
    left.append(pad_segments([Seg(f" {I_CLOCK} ", "agent"), Seg(f"{up_txt}", "dim"), Seg(f" · {load_txt}", "dim")], left_w))
    cpu_pct = float(pi.get("cpu_pct") or 0.0)
    freq_detail = f"freq {pi.get('freq_min_mhz', 0):.0f}-{pi.get('freq_max_mhz', 0):.0f} MHz · {pi.get('cores_online', '?')} cores"
    _add_chart_stat(left, left_w, I_BOLT, "CPU", hist.get("phone_cpu"), f"{cpu_pct:.0f}%", freq_detail,
                    value_style="warn" if cpu_pct >= 85 else "default")
    cps = pi.get("core_pct") or []
    if cps:
        mini = " ".join(f"{int(round(c)):>3}" for c in cps[:8])
        left.append(pad_segments([Seg(f" {I_COGS} ", "agent"), Seg(f"{'core %':<12}", "dim"), Seg(mini, "default")], left_w))
    mem_pct = float(pi.get("mem_used_pct") or 0.0)
    mem_detail = (f"avail {pi.get('mem_available_mb', 0):.0f}/{pi.get('mem_total_mb', 0):.0f} · "
                  f"sw {pi.get('swap_used_mb', 0):.0f}/{pi.get('swap_total_mb', 0):.0f}")
    _add_chart_stat(left, left_w, I_CHIP, "Memory", hist.get("phone_mem"), f"{mem_pct:.0f}%", mem_detail,
                    invert=True, value_style="warn" if mem_pct >= 85 else "default")
    st = pi.get("storage") or {}
    if st:
        _add_stat(left, left_w, I_DISK, "Storage", f"{st.get('pct', 0)}%",
                  f"{st.get('used', '?')} / {st.get('size', '?')} · {st.get('avail', '?')} free",
                  icon_style="agent", gauge_pct=st.get("pct", 0))
    batt = pi.get("batt_pct", -1)
    btemp = pi.get("batt_temp_c")
    btxt = f"{batt}%" if batt >= 0 else "—"
    detail = (f"{btemp:.1f}°C" if btemp is not None else "temp —")
    if pi.get("usb_powered"):
        detail += " · USB"
    elif pi.get("ac_powered"):
        detail += " · AC"
    _add_stat(left, left_w, I_TEMP, "Battery", btxt, detail, icon_style="agent",
              gauge_pct=batt if batt >= 0 else None, gauge_style="good" if batt >= 30 else "warn",
              value_style="warn" if (btemp or 0) >= 40 else "default")
    therm = pi.get("thermal_status", -1)
    left.append(pad_segments([Seg(f" {I_TEMP} ", "agent"), Seg(f"{'thermal':<12}", "dim"),
                              Seg(f"status {therm}" if therm >= 0 else "status —", "default"),
                              Seg(f" · wake {pi.get('wakefulness') or '—'}", "dim")], left_w))

    # right column: audio path / media / flinger / bluetooth / window / network
    right.append(pad_segments([Seg(f" {I_VOL} ", "agent"), Seg("AUDIO ROUTE  ", "dim"),
                               Seg(str(pi.get("devices") or "—")[:max(10, right_w - 18)], "default")], right_w))
    if pi.get("focus"):
        right.append(pad_segments([Seg(f" {I_FLAG} ", "agent"), Seg("focus  ", "dim"),
                                   Seg(str(pi.get("focus"))[:max(10, right_w - 12)], "default")], right_w))
    if pi.get("media_app"):
        media_txt = f"{str(pi.get('media_app')).split('.')[-1]} {pi.get('media_state', '')}"
        if pi.get("media_title"):
            media_txt += f" · {pi['media_title']}"
        right.append(pad_segments([Seg(f" {I_MUSIC} ", "agent"), Seg("media  ", "dim"),
                                   Seg(_ellipsis(media_txt, max(10, right_w - 12)), "default")], right_w))
    af = []
    if pi.get("af_underrun_partial") is not None:
        af.append(f"underrun partial {pi.get('af_underrun_partial')} empty {pi.get('af_underrun_empty')}")
    if pi.get("af_tracks_active") is not None:
        af.append(f"tracks {pi.get('af_tracks_active')}/{pi.get('af_tracks_total')} active")
    if af:
        right.append(pad_segments([Seg(f" {I_VOL} ", "agent"), Seg("flinger  ", "dim"),
                                   Seg(" · ".join(af)[:max(10, right_w - 14)], "default")], right_w))
    bt = f"adapter {pi.get('bt_adapter') or '—'}"
    if pi.get("bt_a2dp"):
        bt += f" · a2dp {pi.get('bt_a2dp')}"
    right.append(pad_segments([Seg(f" {I_WIFI} ", "agent"), Seg("bluetooth  ", "dim"),
                               Seg(bt[:max(10, right_w - 16)], "default")], right_w))
    win = []
    if pi.get("focus_window"):
        win.append(str(pi["focus_window"]))
    if pi.get("screen_on") is not None:
        win.append(f"screen {pi.get('screen_on')}")
    if pi.get("dreaming") is not None:
        win.append(f"dream {pi.get('dreaming')}")
    if win:
        right.append(pad_segments([Seg(f" {I_TERM} ", "agent"), Seg("window  ", "dim"),
                                   Seg(" · ".join(win)[:max(10, right_w - 12)], "default")], right_w))
    if pi.get("interfaces"):
        ifs = " · ".join(f"{n} {a}".strip() for n, a in pi["interfaces"][:3])
        right.append(pad_segments([Seg(f" {I_WIFI} ", "agent"), Seg("net  ", "dim"),
                                   Seg(ifs[:max(10, right_w - 10)], "default")], right_w))
    crash_n = int(pi.get("crash_lines") or 0)
    right.append(pad_segments([Seg(f" {I_WARN if crash_n else I_OK} ", "warn" if crash_n else "good"),
                               Seg(f"crash log {crash_n} line(s)", "warn" if crash_n else "dim")], right_w))
    # simple distribution / context line for screen summary
    right.append(pad_segments([Seg(f" {I_PHONE} ", "agent"), Seg("serial ", "dim"),
                               Seg(str(pi.get("serial") or "—")[:max(8, right_w - 12)], "dim")], right_w))
    rows = _join_columns(left, right, left_w, right_w)
    extra_pairs = [
        ("device", pi.get("device") or "—"), ("abi", pi.get("abi") or "—"),
        ("board", pi.get("board") or "—"), ("top act", pi.get("top_activity") or pi.get("focus_window") or "—"),
        ("bt", f"{pi.get('bt_adapter') or '—'} / {pi.get('bt_a2dp') or '—'}"),
        ("outputs", len(pi.get("af_outputs") or [])),
        ("ifs", len(pi.get("interfaces") or [])),
        ("kernel", " ".join(str(pi.get("uname") or "—").split()[:3])),
    ]
    _add_kv_grid(rows, inner_w, extra_pairs, cols=2)
    return rows


def _agent_state_telemetry(demo: DemoState) -> tuple[dict, dict]:
    raw = getattr(demo, "raw_snapshot", None)
    if isinstance(raw, dict):
        st = raw.get("state") or {}
        tel = st.get("telemetry") or {}
        if isinstance(st, dict) and isinstance(tel, dict):
            return st, tel
    return {}, {}


def _alldata_agent_lines(demo: DemoState, alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    st, tel = _agent_state_telemetry(demo)
    if not st:
        out.append([Seg(" no live agent snapshot (live mode required)", "warn")])
        return out
    mode = str(st.get("mode") or "")
    run_txt = "AUTO" if mode == "auto" else ("MANUAL" if mode == "manual" else "IDLE")
    running = bool(st.get("running"))
    phase = str((st.get("phase") or {}).get("title") or "idle")
    out.append(pad_segments([Seg(f" {I_FLAG} ", "agent"), Seg(f"{run_txt:<6}", "good" if running else "warn"),
                             Seg(f" {phase[:max(10, inner_w - 46)]}", "default"),
                             Seg(f" · {st.get('runId') or '—'}", "dim")], inner_w))
    capture = (st.get("capture") or {})
    cap_state = str(tel.get("captureState") or capture.get("state") or "tap-only")
    cap_short = "ON" if cap_state.startswith("listening") else "tap-only"
    gap_txt = f"{len(demo.gaps)} gap(s)"
    out.append(pad_segments([Seg(f" {I_CLOCK} ", "agent"), Seg(f"{fmt_time(demo.elapsed)} / {fmt_time(demo.budget_s)}", "default"),
                             Seg(f" · cutouts {len(demo.active_events)} · {gap_txt}", "dim"),
                             Seg(f" · capture {cap_short}", "capture" if cap_short == "ON" else "dim"),
                             Seg(f" · safety {'OK' if demo.safety_ok else 'LIMIT'}", "good" if demo.safety_ok else "bad")], inner_w))
    app_cpu = float(tel.get("appCpuPct") if tel.get("appCpuPct") is not None else demo.cpu_now)
    freq = float(tel.get("freqLoadPct") if tel.get("freqLoadPct") is not None else demo.freq_now)
    workers = int(tel.get("workers") if tel.get("workers") is not None else 0)
    _add_chart_stat(out, inner_w, I_BOLT, "App CPU", demo.cpu_hist, f"{app_cpu:.0f}%",
                    f"freq load {freq:.0f}% · {workers} workers",
                    value_style="warn" if app_cpu >= 85 else "default")
    mem_av = float(tel.get("memAvailableMb") if tel.get("memAvailableMb") is not None else demo.mem_now)
    mem_total = float(tel.get("memTotalMb") or 0)
    mem_used = float(tel.get("memUsedPct") or 0)
    swap_used = float(tel.get("swapUsedMb") or 0); swap_total = float(tel.get("swapTotalMb") or 0)
    mem_detail = f"{mem_used:.0f}% used" + (f" · total {mem_total:.0f} MB" if mem_total else "")
    if swap_total > 0:
        mem_detail += f" · swap {swap_used:.0f}/{swap_total:.0f} MB"
    _add_chart_stat(out, inner_w, I_CHIP, "Memory", demo.mem_hist, f"{mem_av:.0f} MB", mem_detail,
                    invert=True, value_style="warn" if mem_av < 600 else "default")
    zone = float(tel.get("thermalZoneMaxC") if tel.get("thermalZoneMaxC") is not None else demo.zone_now)
    btemp = tel.get("batteryTempC"); bpct = tel.get("batteryPct", demo.batt_pct)
    th_detail = f"limit 80 · batt {btemp if btemp is not None else '—'}°C / {bpct}%"
    _add_chart_stat(out, inner_w, I_TEMP, "Thermal", demo.zone_hist, f"{zone:.1f}°C", th_detail,
                    value_style="warn" if zone >= 76 else "default")
    dbfs = float(tel.get("dbfs") if tel.get("dbfs") is not None else demo.dbfs_now)
    last_gap = f"last {demo.gaps[-1].duration_ms} ms" if demo.gaps else "last —"
    gap_act = "GAP ACTIVE" if (tel.get("audioGap") or demo.gap_active) else "no gap"
    _add_chart_stat(out, inner_w, I_VOL, "Audio", demo.dbfs_hist, f"{dbfs:.0f} dBFS",
                    f"{cap_short} · {gap_act} · {last_gap}",
                    value_style="bad" if gap_act == "GAP ACTIVE" else "default", chart_style="capture")
    storage_free = tel.get("storageFreeMb")
    io_w = float(tel.get("ioWriteMb") or demo.io_w)
    io_r = float(tel.get("ioReadMb") or demo.io_r)
    net_b = tel.get("netBytes", 0)
    net_e = tel.get("netErrors", 0)
    notif = tel.get("notifPosted", 0)
    _add_chart_stat(out, inner_w, I_DISK, "Storage/IO", demo.io_hist,
                    f"{storage_free if storage_free is not None else '—'} MB",
                    f"io w {io_w:.1f} / r {io_r:.1f} MB · net {net_b} B/{net_e} err · notif {notif}",
                    chart_style="agent")
    per_core = tel.get("perCorePct") or []
    if isinstance(per_core, list) and per_core:
        mini = " ".join(f"{float(v):>3.0f}" for v in per_core[:8])
        out.append(pad_segments([Seg(f" {I_COGS} ", "agent"), Seg(f"{'core %':<12}", "dim"), Seg(mini, "default")], inner_w))
    inten = tel.get("intensities") or st.get("intensities") or {}
    stress_txt = " · ".join(f"{DISPLAY.get(str(k), str(k))} {float(v):.0f}%" for k, v in inten.items() if float(v) > 0.5) or "none"
    out.append(pad_segments([Seg(f" {I_SLIDER} ", "agent"), Seg(f"{'stress':<12}", "dim"), Seg(stress_txt[:max(10, inner_w - 16)], "default")], inner_w))
    route = str(tel.get("audioRoute") or demo.audio_route or "—").replace("bluetooth ", "bt ")
    vol = tel.get("volumeMusic"); vmax = tel.get("volumeMax")
    screen = "on" if tel.get("screenOn") else "off"
    keyguard = "locked" if tel.get("keyguardLocked") else "unlocked"
    wifi = "on" if tel.get("wifiActive") else "off"
    mob = "on" if tel.get("mobileDataActive") else "off"
    ctx = f"screen {screen}/{keyguard} · route {route} · vol {vol}/{vmax} · wifi {wifi} · mobile {mob}"
    out.append(pad_segments([Seg(f" {I_WIFI} ", "agent"), Seg(f"{'context':<12}", "dim"), Seg(ctx[:max(10, inner_w - 16)], "default")], inner_w))
    freqs = tel.get("coreFreqsMhz") or []
    freq_txt = "/".join(str(v) for v in freqs[:8]) if isinstance(freqs, list) and freqs else "—"
    extra_pairs = [
        ("cpu raw", tel.get("cpuPct")), ("cpu src", tel.get("cpuSource") or "—"),
        ("core freq", freq_txt), ("low mem", tel.get("memLowMemory")),
        ("thermal st", tel.get("thermalStatus")), ("music act", tel.get("audioMusicActive")),
        ("gpu gl", tel.get("gpuGl")), ("audio stop", st.get("audioStopActive")),
        ("markers", len(st.get("markers") or [])), ("thresholds", len(st.get("thresholds") or [])),
        ("mon markers", len(st.get("monitorMarkers") or [])), ("combos", len(st.get("combos") or [])),
        ("button", st.get("buttonMode") or "—"), ("overlay", st.get("overlayActive")),
        ("reduce fx", st.get("reduceEffects")), ("sample #", tel.get("seq")),
        ("elapsed ms", st.get("elapsedMs")), ("mon log", (st.get("monitorLog") or {}).get("file") or "—"),
    ]
    _add_kv_grid(out, inner_w, extra_pairs, cols=2)
    return out


def _alldata_plugin_lines(demo: DemoState, alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    probes = getattr(demo, "probes_raw", None)
    if not isinstance(probes, dict) or not probes:
        raw = getattr(demo, "raw_snapshot", None)
        if isinstance(raw, dict) and isinstance(raw.get("probes"), dict):
            probes = raw.get("probes")
    if not isinstance(probes, dict) or not probes:
        out.append([Seg(f" {I_HEART} no plugin probe source in agent snapshot", "warn")])
        out.append([Seg("  start the instrumented app and play a track (plugin debug build)", "dim")])
        return out
    src = "plugin:nocturne" if "plugin:nocturne" in probes else sorted(probes.keys())[0]
    info = probes.get(src) or {}
    last = info.get("last") or {}
    metrics = last.get("metrics") or {}
    labels = last.get("labels") or {}
    try:
        age = float(info.get("ageMs", -1)) / 1000.0
    except Exception:
        age = -1.0
    fresh = 0.0 <= age <= 3.0
    state_label = str(labels.get("stateLabel") or metrics.get("state") or "—")
    play_ready = int(metrics.get("playReady", 0) or 0) == 1
    playing = int(metrics.get("playing", 0) or 0) == 1
    when_ready = int(metrics.get("playWhenReady", 0) or 0) == 1
    out.append(pad_segments([Seg(f" {I_HEART} ", "plugin"), Seg(src, "plugin"),
                             Seg(f"  {I_CIRCLE} {age:.1f} s", "good" if fresh else "warn"),
                             Seg(f" · {state_label}", "default"),
                             Seg(f" · playReady {'YES' if play_ready else 'no'}", "good" if play_ready else "bad"),
                             Seg(f" · playing {'yes' if playing else 'no'} / whenReady {'yes' if when_ready else 'no'}", "dim")], inner_w))
    title = str(labels.get("title") or labels.get("radioName") or labels.get("track") or "—")
    artist = str(labels.get("artist") or labels.get("radioSong") or "")
    source = str(labels.get("source") or ("radio" if metrics.get("radioActive") else "local"))
    qcount = metrics.get("queueCount", 0); qidx = metrics.get("queueIndex", 0)
    track_txt = (title + (f" — {artist}" if artist else ""))
    out.append(pad_segments([Seg(f" {I_MUSIC} ", "plugin"), Seg(track_txt[:max(12, inner_w - 36)], "default"),
                             Seg(f" · {source} · queue {qidx}/{qcount}", "dim")], inner_w))
    pos = float(metrics.get("positionMs", 0) or 0) / 1000.0
    dur = float(metrics.get("durationMs", 0) or 0) / 1000.0
    rem = float(metrics.get("remainingMs", 0) or 0) / 1000.0
    if dur > 0:
        pct = max(0.0, min(100.0, pos / dur * 100.0))
        out.append(pad_segments([Seg(f" {I_PLAY} ", "plugin"), Seg(_gauge_text(pct, 22), "plugin"),
                                 Seg(f" {fmt_track_time(pos)} / {fmt_track_time(dur)}", "default"),
                                 Seg(f" · rem {fmt_track_time(rem)}", "dim")], inner_w))
    else:
        out.append(pad_segments([Seg(f" {I_PAUSE} ", "plugin"), Seg(f"{'position':<10}", "dim"),
                                 Seg(f"{fmt_track_time(pos)} · duration — · rem {fmt_track_time(rem)}", "default")], inner_w))
    phist = (getattr(demo, "probe_hist", None) or {}).get(src, {})
    buffer_vals = phist.get("bufferedAheadMs") or []
    buf_ms = float(metrics.get("bufferedAheadMs", 0) or 0)
    buffering = metrics.get("bufferingEvents", 0)
    under = metrics.get("underrunCount", 0)
    sink_e = metrics.get("sinkErrorCount", 0); codec_e = metrics.get("codecErrorCount", 0); player_e = metrics.get("playerErrorCount", 0)
    _add_chart_stat(out, inner_w, I_HEART, "Buffer", buffer_vals, f"{buf_ms:.0f} ms",
                    f"buffering {buffering} · underruns {under} · errors sink/codec/player {sink_e}/{codec_e}/{player_e}",
                    icon_style="plugin", value_style="bad" if under or sink_e or codec_e or player_e else "default",
                    chart_style="plugin")
    fmt = f"format {metrics.get('audioSampleRate', 0)} Hz · ch 0x{int(metrics.get('audioChannelConfig', 0) or 0):x} · enc {metrics.get('audioEncoding', 0)} · buf {metrics.get('audioBufferSize', 0)} · init {metrics.get('audioTrackInitCount', 0)} · offload {metrics.get('audioOffload', 0)} · tunnel {metrics.get('audioTunneling', 0)}"
    out.append(pad_segments([Seg(f" {I_SLIDER} ", "plugin"), Seg(f"{'audio':<12}", "dim"), Seg(fmt[:max(10, inner_w - 16)], "default")], inner_w))
    bg_busy = metrics.get("bgBusy", 0)
    bg_line = (f"bg busy {bg_busy} · wave {metrics.get('waveformDecoding', 0)} · analysis {metrics.get('analysisRunning', 0)} "
               f"· meta {metrics.get('metaActive', 0)}/{metrics.get('metaQueued', 0)} · search {metrics.get('searchIndexing', 0)} · cache {metrics.get('cacheFillRunning', 0)}")
    out.append(pad_segments([Seg(f" {I_COGS} ", "plugin"), Seg(f"{'background':<12}", "dim"), Seg(bg_line[:max(10, inner_w - 16)], "default")], inner_w))
    bg_set = (f"preflight bg {'ok' if int(metrics.get('preflightBackground', 0) or 0) == 1 else 'NO'} "
              f"· quiet {metrics.get('backgroundQuiet', 0)} · settingsOff {metrics.get('backgroundSettingsOff', 0)} "
              f"· scan {metrics.get('scanWhilePlaying', 0)}/{metrics.get('scanOthers', 0)}/{metrics.get('scanWhenIdle', 0)} "
              f"· songJump {metrics.get('songJumpEnabled', 0)} · segs {metrics.get('songSegments', 0)}")
    out.append(pad_segments([Seg(f" {I_FLAG} ", "plugin"), Seg(f"{'preflight':<12}", "dim"), Seg(bg_set[:max(10, inner_w - 16)], "default")], inner_w))
    modes = (f"focus {metrics.get('audioFocus', 0)} · loopXF {metrics.get('loopCrossfade', 0)} · trackXF {metrics.get('trackCrossfade', 0)} "
             f"· radio {metrics.get('radioSource', 0)} · repeat {metrics.get('repeatOne', 0)} · scrub {metrics.get('scrubbing', 0)} "
             f"· fade {metrics.get('fadingOut', 0)}")
    out.append(pad_segments([Seg(f" {I_PLAY} ", "plugin"), Seg(f"{'state flags':<12}", "dim"), Seg(modes[:max(10, inner_w - 16)], "default")], inner_w))
    modes2 = (f"timer {metrics.get('timerRemaining', -1)} · peak {metrics.get('peakActive', 0)} "
              f"· mode {metrics.get('transitionMode', 0)} · xfade {metrics.get('crossfadeMs', 0)} ms "
              f"· underrun buf {metrics.get('underrunBufferMs', 0)} ms")
    out.append(pad_segments([Seg(f" {I_CLOCK} ", "plugin"), Seg(f"{'timing':<12}", "dim"), Seg(modes2[:max(10, inner_w - 16)], "default")], inner_w))
    events = []
    for ev in (info.get("events") or []):
        if isinstance(ev, dict):
            events.append(ev)
    if not events:
        events = [e for e in (getattr(demo, "probe_events", None) or []) if isinstance(e, dict)]
    events = events[-8:]
    out.append([Seg(f" {I_LIST} PLUGIN EVENTS", "title"), Seg(f"  last {len(events)}", "dim")])
    if not events:
        out.append([Seg("  no plugin events recorded", "dim")])
    for ev in reversed(events):
        etype = str(ev.get("type") or "event")
        detail = str(ev.get("detail") or "")
        role = str(ev.get("role") or "")
        style = "warn" if etype in ("underrun", "sink_error", "codec_error", "player_error", "load_error", "output_lost") else "plugin"
        prefix = f"{etype}" + (f" [{role}]" if role else "")
        out.append(pad_segments([Seg("  ", "dim"), Seg(f"{prefix:<18}", style), Seg(detail[:max(8, inner_w - 22)], "dim")], inner_w))
    return out


def _alldata_phone_detail_lines(alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    ad = alldata if isinstance(alldata, dict) else {}
    pi = ad.get("phone_info") or {}
    if not pi:
        return [[Seg(" collecting phone process data …", "warn")]]
    left_w = inner_w // 2
    right_w = inner_w - left_w
    left: list[list[Seg]] = [[Seg(f" {I_BOLT} TOP PROCESSES — CPU (phone)", "title")]]
    for p in (pi.get("procs_cpu") or [])[:8]:
        cpu = float(p.get("cpu") or 0.0)
        left.append(pad_segments([Seg("  ", "dim"), Seg(f"{str(p.get('cmd', '?'))[:24]:<24}", "default"),
                                  Seg(f"{cpu:5.1f}% ", _proc_style(cpu)),
                                  Seg(f"mem {float(p.get('mem') or 0):4.1f}%", "dim")], left_w))
    right: list[list[Seg]] = [[Seg(f" {I_CHIP} TOP PROCESSES — memory (phone)", "title")]]
    for p in (pi.get("procs_mem") or [])[:8]:
        right.append(pad_segments([Seg("  ", "dim"), Seg(f"{str(p.get('cmd', '?'))[:24]:<24}", "default"),
                                   Seg(f"{float(p.get('rss_mb') or 0):6.0f} MB", "default"),
                                   Seg(f" · {str(p.get('user', ''))[:10]}", "dim")], right_w))
    return _join_columns(left, right, left_w, right_w)


def _alldata_events_lines(demo: DemoState, alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    active = [e for e in demo.events if not e.undone]
    out.append([Seg(f" {I_HAND} AGENT — cutouts", "title"), Seg(f"  {len(active)} active", "dim")])
    if not active:
        out.append([Seg("  none", "dim")])
    for ev in active[-3:]:
        out.append(pad_segments([Seg(f"  {fmt_clock_time(ev.t)}  ", "events"), Seg(f"{ev.source:<8}", "dim"),
                                 Seg(f"{ev.stress:<12}"[:12], "default"), Seg(ev.phase[:max(8, inner_w - 36)], "dim")], inner_w))
    out.append([Seg(f" {I_GAP} AGENT — objective gaps", "capture"), Seg(f"  {len(demo.gaps)} total", "dim")])
    if not demo.gaps:
        out.append([Seg("  none", "dim")])
    for g in demo.gaps[-4:]:
        out.append(pad_segments([Seg(f"  {fmt_clock_time(g.t)}  ", "capture"), Seg(f"{g.duration_ms:>5} ms  ", "capture"),
                                 Seg(f"min {g.min_dbfs:6.1f} dBFS  ", "dim"), Seg(g.phase[:max(8, inner_w - 42)], "default")], inner_w))
    if demo.audio_stops:
        last_st = demo.audio_stops[-1]
        out.append(pad_segments([Seg(f" {I_PAUSE} audio stop ", "events"),
                                 Seg(f"{fmt_clock_time(last_st.t)} · {last_st.duration(demo.elapsed):.1f} s", "default")], inner_w))
    probes = getattr(demo, "probes_raw", None)
    if isinstance(probes, dict) and probes:
        src = "plugin:nocturne" if "plugin:nocturne" in probes else sorted(probes.keys())[0]
        info = probes.get(src) or {}
        evs = [e for e in (info.get("events") or []) if isinstance(e, dict)][-3:]
        out.append([Seg(f" {I_HEART} PLUGIN — recent events", "plugin"), Seg(f"  {len(evs)} shown", "dim")])
        if not evs:
            out.append([Seg("  none", "dim")])
        for ev in reversed(evs):
            etype = str(ev.get("type") or "event")
            detail = str(ev.get("detail") or "")
            out.append(pad_segments([Seg("  ", "dim"), Seg(f"{etype:<16}", "plugin"), Seg(detail[:max(8, inner_w - 20)], "dim")], inner_w))
    return out


def _alldata_box(title: str, lines: list[list[Seg]], width: int, height: int, tone: str,
                 badge: str = "") -> list[list[Seg]]:
    return make_box(title, lines[:max(0, height - 2)], width, height, focused=False, badge=badge, tone=tone)


def _build_alldata_body_wide(demo: DemoState, alldata: dict | None, width: int) -> list[list[Seg]]:
    host_w = max(48, width * 26 // 100)
    adb_w = max(24, width * 12 // 100)
    phone_w = width - host_w - adb_w
    agent_w = width // 2
    plugin_w = width - agent_w
    detail_w = width * 58 // 100
    events_w = width - detail_w
    top_h, mid_h, bot_h = 20, 25, 22

    top = []
    host_lines = _alldata_host_lines(alldata, host_w - 2)
    adb_lines = _alldata_adb_lines(demo, alldata, adb_w - 2)
    phone_lines = _alldata_phone_lines(alldata, phone_w - 2)
    host_box = _alldata_box(f" {I_TERM} iMac — HOST", host_lines, host_w, top_h, "control")
    adb_box = _alldata_box(f" {I_PHONE} ADB", adb_lines, adb_w, top_h, "control")
    phone_box = _alldata_box(f" {I_CHIP} PHONE — system telemetry via ADB", phone_lines, phone_w, top_h, "agent")
    for y in range(top_h):
        top.append(pad_segments(host_box[y] + adb_box[y] + phone_box[y], width))

    mid = []
    agent_box = _alldata_box(f" {I_CHIP} HECKLER-AGENT — telemetry", _alldata_agent_lines(demo, alldata, agent_w - 2), agent_w, mid_h, "agent")
    plugin_box = _alldata_box(f" {I_HEART} HECKLER-PLUGIN — music app telemetry", _alldata_plugin_lines(demo, alldata, plugin_w - 2), plugin_w, mid_h, "plugin")
    for y in range(mid_h):
        mid.append(pad_segments(agent_box[y] + plugin_box[y], width))

    bot = []
    detail_box = _alldata_box(f" {I_COGS} PHONE — processes", _alldata_phone_detail_lines(alldata, detail_w - 2), detail_w, bot_h, "agent")
    events_box = _alldata_box(f" {I_HAND} EVENTS — cutouts · gaps · plugin", _alldata_events_lines(demo, alldata, events_w - 2), events_w, bot_h, "events")
    for y in range(bot_h):
        bot.append(pad_segments(detail_box[y] + events_box[y], width))
    return top + mid + bot


def _build_alldata_body_narrow(demo: DemoState, alldata: dict | None, width: int) -> list[list[Seg]]:
    inner_w = width - 2
    panels: list[tuple[str, str, list[list[Seg]]]] = [
        (f" {I_TERM} iMac — HOST", "control", _alldata_host_lines(alldata, inner_w)),
        (f" {I_PHONE} ADB", "control", _alldata_adb_lines(demo, alldata, inner_w)),
        (f" {I_CHIP} PHONE — system telemetry via ADB", "agent", _alldata_phone_lines(alldata, inner_w)),
        (f" {I_CHIP} HECKLER-AGENT — telemetry", "agent", _alldata_agent_lines(demo, alldata, inner_w)),
        (f" {I_HEART} HECKLER-PLUGIN — music app telemetry", "plugin", _alldata_plugin_lines(demo, alldata, inner_w)),
        (f" {I_COGS} PHONE — processes", "agent", _alldata_phone_detail_lines(alldata, inner_w)),
        (f" {I_HAND} EVENTS — cutouts · gaps · plugin", "events", _alldata_events_lines(demo, alldata, inner_w)),
    ]
    body: list[list[Seg]] = []
    for title, tone, lines in panels:
        body.extend(_alldata_box(title, lines, width, max(5, len(lines) + 2), tone))
    return body


def build_alldata_content(demo: DemoState, alldata: dict | None, inner_w: int) -> list[list[Seg]]:
    """Legacy flat content helper retained for callers/tests; ALL DATA mode now uses compact panels."""
    return _alldata_host_lines(alldata, inner_w) + _alldata_adb_lines(demo, alldata, inner_w) + \
        _alldata_phone_lines(alldata, inner_w) + _alldata_agent_lines(demo, alldata, inner_w) + \
        _alldata_plugin_lines(demo, alldata, inner_w) + _alldata_phone_detail_lines(alldata, inner_w) + \
        _alldata_events_lines(demo, alldata, inner_w)


def _build_alldata_header(demo: DemoState, alldata: dict | None, width: int, message: str,
                          page_info: str = "") -> list[list[Seg]]:
    demo_badge = "LIVE AGENT DATA" if demo.is_live else "DEMO DATA — FICTITIOUS"
    left = f" {I_TERM} heckler-tui {TUI_VERSION}"
    mid = f"  ·  {I_WARN} ALL DATA / DIAGNOSTIC SNAPSHOT  ·  {demo_badge}  ·  {I_COGS} {demo.agent}"
    right = f"  ·  {I_CHIP} {demo.device}"
    row1 = pad_segments([Seg((left + mid + right)[:width], "bar")], width, "bar")

    state = "AUTO" if demo.running else ("FINISHED" if demo.finished else "IDLE")
    if demo.running:
        phase = demo.phase_title
        timing = f"dwell {min(demo.step_elapsed, demo.step.hold):.0f}/{demo.step.hold:.0f} s"
    elif demo.is_live:
        phase = "monitor — no active run"
        timing = ("last: " + demo.finish_reason) if (demo.finished and demo.finish_reason) else "idle"
    else:
        phase = "session complete" if demo.finished else "demo"
        timing = demo.finish_reason or "stopped"
    parts = [
        ("", "default"),
        (f"{I_CHART} ALL DATA", "title"),
        ("  │  ", "line"),
        (f"{I_PLAY} {state}", "good" if demo.running else "warn"),
        ("  run ", "dim"), (demo.run_id, "default"),
        ("  │  ", "line"), (phase, "title"),
        ("  │  ", "line"), (timing, "default"),
        ("  │  elapsed ", "dim"), (fmt_time(demo.elapsed), "default"),
        (" / ", "dim"), (fmt_time(demo.budget_s), "default"),
        ("  │  cutouts ", "dim"), (str(len(demo.active_events)), "events"),
        ("  │  gaps ", "dim"), (str(len(demo.gaps)), "capture" if demo.gaps else "dim"),
        ("  │  ", "line"),
        (f"{I_VOL} capture ", "dim"),
        ("ON" if demo.capture_ok else "OFF", "capture" if demo.capture_ok else "dim"),
        ("  │  ", "line"), (demo.safety_label, "good" if demo.safety_ok else "bad"),
        ("  │  ", "line"),
        ("\\ / Esc back · ↑↓ PgUp/PgDn scroll · Home/End · r refresh", "dim"),
    ]
    row2 = pad_segments([Seg(t, s) for t, s in parts], width)

    ts = alldata.get("ts") if isinstance(alldata, dict) else None
    if isinstance(ts, (int, float)):
        age = max(0.0, time.time() - ts)
        data_txt = f"collected {time.strftime('%H:%M:%S', time.localtime(ts))} · age {age:.1f} s"
        fresh_style = "good" if age <= 8.0 else "warn"
    else:
        data_txt = "collecting host/adb/phone data …"
        fresh_style = "warn"
    v3: list[Seg] = [Seg(" ", "default"),
                     Seg(f"{I_CLOCK} {data_txt}", fresh_style),
                     Seg("  │  ", "line")]
    if isinstance(alldata, dict):
        v3 += [Seg("host ", "dim"), Seg(str(alldata.get("host_target") or "local"), "agent"),
               Seg("  ·  adb ", "dim"), Seg(str(alldata.get("backend") or "?"), "dim"),
               Seg("  │  ", "line")]
    if page_info:
        v3 += [Seg(page_info[:40], "accent"), Seg("  │  ", "line")]
    if message:
        v3 += [Seg(message[:max(12, width - 74)], "warn")]
    else:
        v3 += [Seg("read-only diagnostics · refresh 3 s while open", "dim")]
    row3 = pad_segments(v3, width)
    return [row1, row2, row3]


def compose_alldata_frame(demo: DemoState, alldata: dict | None, width: int, height: int, *,
                          scroll: int = 0, message: str = "") -> tuple[list[list[Seg]], int]:
    if width < MIN_W or height < MIN_H:
        msg = f"terminal too small — resize to at least {MIN_W} x {MIN_H} (current {width} x {height})"
        return [[Seg(msg, "warn")]], 0
    if width >= 190:
        body_all = _build_alldata_body_wide(demo, alldata, width)
    else:
        body_all = _build_alldata_body_narrow(demo, alldata, width)
    avail_h = max(1, height - 3)
    max_scroll = max(0, len(body_all) - avail_h)
    sc = max(0, min(scroll, max_scroll))
    page_info = f"rows {sc + 1}-{min(len(body_all), sc + avail_h)}/{len(body_all)}" if max_scroll > 0 else ""
    header = _build_alldata_header(demo, alldata, width, message, page_info)
    visible = body_all[sc:sc + avail_h]
    while len(visible) < avail_h:
        visible.append([Seg("", "default")])
    body = [pad_segments(r, width) for r in visible]
    return header + body, max_scroll


# ---------------------------------------------------------------------------
# curses front end
# ---------------------------------------------------------------------------

class CursesAttr:
    """Kanagawa Dragon palette mapped onto 256-colour (or 8-colour) curses pairs.

    Dragon hex -> xterm-256 approximations:
      dragonBlack1 #12120F = 233, dragonBlack3 #282727 = 235, dragonWhite #C5C9C5 = 251,
      dragonGray #625E5A/#737C73 = 242, dragonRed #C4746E = 167, dragonOrange #CC8A5F = 173,
      dragonYellow #C4B28A = 187, dragonGreen #87A987 = 108, dragonBlue/Teal #8BA4B0/#8EA4A2 = 109,
      dragonPurple #A292A3 = 139.
    """

    def __init__(self) -> None:
        self.colors = 0
        self.map: dict[str, int] = {}
        self.default_attr = 0

    def init(self) -> None:
        bold, dim, rev = curses.A_BOLD, curses.A_DIM, curses.A_REVERSE
        self.map = {
            "title": bold, "accent": bold, "good": 0, "warn": bold, "bad": bold,
            "magenta": bold, "line": dim, "dim": dim, "default": 0, "bar": rev | bold,
            "key": bold | rev, "orange": bold,
            "agent": bold, "plugin": bold, "events": bold, "control": bold,
            "status": bold, "focus": bold, "capture": bold, "amber": bold, "green_hi": bold,
            "clock": bold, "clock_frac": 0, "clock_rel": bold, "clock_rel_frac": 0, "banner_on": rev | bold, "banner_off": rev | bold, "banner_gap": rev | bold,
        }
        self.default_attr = self.map["default"]
        try:
            if not curses.has_colors():
                return
            curses.start_color()
            try:
                curses.use_default_colors()
            except curses.error:
                pass
            if curses.COLORS >= 256:
                self.colors = 256
                pairs = {
                    "default": (251, 233),  # dragonWhite on dragonBlack1
                    "title": (109, 233),    # dragonBlue/Teal
                    "accent": (109, 233),
                    "good": (108, 233),     # dragonGreen
                    "warn": (187, 233),     # dragonYellow
                    "bad": (167, 233),      # dragonRed
                    "magenta": (139, 233),  # dragonPurple
                    "line": (240, 233),     # soft border
                    "dim": (242, 233),      # dragonGray
                    "bar": (251, 235),      # dragonWhite on dragonBlack3 panel
                    "key": (173, 233),      # dragonOrange keys
                    "orange": (173, 233),
                    # component-group border/title colors
                    "agent": (109, 233),    # teal — phone/telemetry/gap capture
                    "plugin": (139, 233),   # purple — heckler-plugin
                    "events": (173, 233),   # orange — cutouts/audio stops
                    "control": (108, 233),  # green — control/keys/status
                    "status": (251, 233),   # white bold — event stream
                    "focus": (251, 233),    # focused border
                    "capture": (175, 233),     # dragonPink — objective gap capture
                    "clock": (251, 233),       # bright white large wall-clock digits
                    "clock_frac": (251, 233),  # bright white normal-size hundredths
                    "clock_rel": (109, 233),   # teal — run-relative clock digits
                    "clock_rel_frac": (109, 233),  # teal — run-relative hundredths
                    "amber": (214, 233),       # bright amber — distinguishable from green
                    "green_hi": (114, 233),    # strong bright green — dashboard Go circles
                    "banner_on": (233, 175),   # dark on dragonPink
                    "banner_off": (175, 235),  # dragonPink on dark panel
                    "banner_gap": (233, 167),  # dark on red — gap active alarm
                }
                flags = {"title": bold, "bad": bold, "bar": bold, "key": bold,
                         "agent": bold, "plugin": bold, "events": bold, "control": bold,
                         "status": bold, "focus": bold, "capture": bold, "amber": bold,
                         "green_hi": bold, "clock": bold, "clock_rel": bold, "banner_on": bold, "banner_off": bold,
                         "banner_gap": bold}
                for idx, (style, (fg, bg)) in enumerate(pairs.items(), start=1):
                    curses.init_pair(idx, fg, bg)
                    self.map[style] = curses.color_pair(idx) | flags.get(style, 0)
            else:
                self.colors = 8
                pairs8 = {
                    "default": (curses.COLOR_WHITE, -1),
                    "title": (curses.COLOR_CYAN, -1),
                    "accent": (curses.COLOR_CYAN, -1),
                    "good": (curses.COLOR_GREEN, -1),
                    "warn": (curses.COLOR_YELLOW, -1),
                    "bad": (curses.COLOR_RED, -1),
                    "magenta": (curses.COLOR_MAGENTA, -1),
                    "line": (curses.COLOR_BLUE, -1),
                    "dim": (curses.COLOR_WHITE, -1),
                    "bar": (curses.COLOR_WHITE, curses.COLOR_BLUE),
                    "key": (curses.COLOR_YELLOW, -1),
                    "orange": (curses.COLOR_YELLOW, -1),
                    "agent": (curses.COLOR_CYAN, -1),
                    "plugin": (curses.COLOR_MAGENTA, -1),
                    "events": (curses.COLOR_YELLOW, -1),
                    "control": (curses.COLOR_GREEN, -1),
                    "status": (curses.COLOR_WHITE, -1),
                    "focus": (curses.COLOR_WHITE, -1),
                    "capture": (curses.COLOR_MAGENTA, -1),
                    "clock": (curses.COLOR_WHITE, -1),
                    "clock_frac": (curses.COLOR_WHITE, -1),
                    "clock_rel": (curses.COLOR_CYAN, -1),
                    "clock_rel_frac": (curses.COLOR_CYAN, -1),
                    "amber": (curses.COLOR_YELLOW, -1),
                    "green_hi": (curses.COLOR_GREEN, -1),
                    "banner_on": (curses.COLOR_BLACK, curses.COLOR_MAGENTA),
                    "banner_off": (curses.COLOR_MAGENTA, curses.COLOR_BLACK),
                    "banner_gap": (curses.COLOR_BLACK, curses.COLOR_RED),
                }
                flags = {"title": bold, "bad": bold, "bar": bold, "key": bold, "line": dim, "dim": dim,
                         "agent": bold, "plugin": bold, "events": bold, "control": bold,
                         "status": bold, "focus": bold, "capture": bold, "amber": bold,
                         "green_hi": bold, "clock": bold, "clock_rel": bold, "banner_on": bold, "banner_off": bold,
                         "banner_gap": bold}
                for idx, (style, (fg, bg)) in enumerate(pairs8.items(), start=1):
                    curses.init_pair(idx, fg, bg)
                    self.map[style] = curses.color_pair(idx) | flags.get(style, 0)
            self.default_attr = self.map["default"]
        except curses.error:
            self.colors = 0
            self.map = {
                "title": bold, "accent": bold, "good": 0, "warn": bold, "bad": bold,
                "magenta": bold, "line": dim, "dim": dim, "default": 0, "bar": rev | bold,
                "key": bold | rev, "orange": bold,
                "agent": bold, "plugin": bold, "events": bold, "control": bold,
                "status": bold, "focus": bold, "capture": bold, "amber": bold, "green_hi": bold,
                "clock": bold, "clock_frac": 0, "clock_rel": bold, "clock_rel_frac": 0, "banner_on": rev | bold, "banner_off": rev | bold, "banner_gap": rev | bold,
            }
            self.default_attr = 0

    def for_style(self, style: str) -> int:
        return self.map.get(style, self.default_attr)


HELP_SECTIONS = [
    ("RUN", [
        ("space", "report a cutout at the current moment (live: sends tap to heckler-agent)"),
        (",", "audio has stopped — opens a silence interval (start time)"),
        (".", "audio has continued — closes the interval and measures duration"),
        ("u", "undo the last active cutout"),
        ("`", "delete the last event — cutout tap or audio stop record (use repeatedly to walk back)"),
        ("a", "live mode only: preflight check, then start an auto session on the agent"),
        ("m", "live mode only: preflight check, then start a manual session on the agent"),
        ("b", "live mode only: ask plugin to prepare the player (play + background scans/song detection off)"),
        ("c", "live mode only: toggle app churn (monitor mode starts/stops launches; a=no churn, A=with churn)"),
        ("o", "live mode only: toggle objective gap capture in monitor mode via ADB; tests auto-enable it"),
        ("e", "live mode only: toggle heckler-agent on/off on the phone (single key; startup auto-starts it)"),
        ("1", "live monitor mode only: toggle full CPU load 100% (disabled for tests and stays off afterwards)"),
        ("2", "live monitor mode only: toggle full memory load 100% (disabled for tests and stays off afterwards)"),
        ("p", "live mode only: toggle PROBE view (plugin telemetry / preflight status)"),
        ("preflight / check", "command line: run the plugin preflight check without starting"),
        ("trace on|off", "command line: opt-in Perfetto trace (sched + audio) during the next run"),
        ("content tone|file", "command line: 440 Hz tone loop, or a MediaStore audio file by query (e.g. 'content file ruhe/defect 4')"),
        ("s  s", "stop the run (second press within 2 s confirms)"),
        ("r", "restart the demo after it has finished"),
        ("p", "pause / resume the demo simulation"),
        ("f", "freeze / unfreeze the live view"),
        ("t", "open the key repeat test panel (hold/release space)"),
        ("n", "open the command line prefilled with 'note '"),
    ]),
    ("VIEW", [
        ("tab", "cycle focus: status → analysis → cutout events"),
        ("↑ / ↓", "scroll the focused pane by one line"),
        ("pgup/pgdn", "scroll the focused pane by one page"),
        ("g / G", "jump to top / follow end (status pane)"),
        ("\\", "ALL DATA mode: all host (iMac), adb, phone system and full agent/plugin telemetry; \\ or Esc returns, arrows/PgUp/PgDn scroll, r refresh"),
        ("q  q", "detach TUI while a run is active (agent keeps running)"),
        ("?", "toggle this key reference"),
    ]),
    ("COMMANDS", [
        ("tap", "same as space"),
        ("undo", "same as u"),
        ("stop", "stop the run immediately"),
        ("note <text>", "append a timestamped note to the status stream"),
        ("pause / resume", "pause or resume the demo simulation"),
        ("freeze / unfreeze", "freeze or unfreeze the live view"),
        ("follow", "re-enable log auto-follow"),
        ("restart", "restart the demo"),
        ("help / clear / quit", "help overlay, clear status log, leave TUI"),
    ]),
]


def draw_help(stdscr: curses.window, attrs: CursesAttr, height: int, width: int) -> None:
    lines: list[tuple[str, str]] = []
    for title, items in HELP_SECTIONS:
        lines.append((title, "title"))
        for k, d in items:
            lines.append((f"  {k:<16} {d}", "default"))
        lines.append(("", "default"))
    inner = [ln for ln, _ in lines]
    box_w = min(width - 6, max(64, max(len(x) for x in inner) + 4))
    box_h = min(height - 4, len(lines) + 4)
    y = max(0, (height - box_h) // 2)
    x = max(0, (width - box_w) // 2)
    try:
        win = curses.newwin(box_h, box_w, y, x)
    except curses.error:
        return
    win.erase()
    try:
        win.bkgd(" ", attrs.for_style("default"))
    except curses.error:
        pass
    try:
        win.attron(attrs.for_style("title"))
        win.box()
        win.attroff(attrs.for_style("title"))
        win.addstr(0, 2, " KEY REFERENCE — heckler-tui (demo) ", attrs.for_style("title"))
        row = 1
        for (text, style) in lines:
            if row >= box_h - 2:
                break
            win.addstr(row, 2, text[:box_w - 4], attrs.for_style(style))
            row += 1
        win.addstr(box_h - 2, 2, " press any key to close ", attrs.for_style("dim"))
    except curses.error:
        pass
    win.noutrefresh()


def draw_key_test(stdscr: curses.window, attrs: CursesAttr, app: AppState,
                  height: int, width: int) -> None:
    import statistics
    times = app.key_test_times
    intervals = [(times[i] - times[i - 1]) * 1000.0 for i in range(1, len(times))]
    gap_ms = AUTO_REPEAT_GAP_S * 1000.0
    accepted = 1 + sum(1 for iv in intervals if iv >= gap_ms) if times else 0
    suppressed = max(0, len(times) - accepted) if times else 0

    lines: list[tuple[str, str]] = []
    lines.append(("hold [space] for about 3 seconds, then release; wait ~0.5 s and", "default"))
    lines.append(("press [space] once more.  r = reset data,  Esc = close panel.", "default"))
    lines.append(("", "default"))
    lines.append((f"raw space events       {len(times)}", "default"))
    if intervals:
        last_iv = intervals[-1]
        med = statistics.median(intervals)
        fast = [iv for iv in intervals if iv < 150.0]
        fast_med = statistics.median(fast) if fast else None
        lines.append((f"last interval          {last_iv:.0f} ms", "warn" if last_iv < gap_ms else "good"))
        lines.append((f"min / median / max     {min(intervals):.0f} / {med:.0f} / {max(intervals):.0f} ms", "default"))
        lines.append((f"would be accepted      {accepted}", "good"))
        lines.append((f"suppressed as repeat   {suppressed}", "warn" if suppressed else "dim"))
        lines.append((f"filter threshold       {gap_ms:.0f} ms  (AUTO_REPEAT_GAP_S)", "dim"))
        if fast_med is not None:
            if fast_med < gap_ms:
                verdict = f"held-key cadence ~{fast_med:.0f} ms < {gap_ms:.0f} ms  →  repeats ARE suppressed"
                vstyle = "good"
            else:
                verdict = f"held-key cadence ~{fast_med:.0f} ms >= {gap_ms:.0f} ms  →  repeats may LEAK, raise threshold"
                vstyle = "bad"
            lines.append((verdict, vstyle))
        else:
            lines.append(("no tight repeat stream seen yet — hold space longer", "dim"))
        lines.append(("", "default"))
        tail = intervals[-14:]
        lines.append((f"last {len(tail)} intervals (ms):", "dim"))
        segs: list[Seg] = []
        for iv in tail:
            style = "warn" if iv < gap_ms else "good"
            segs.append(Seg(f"{iv:.0f} ", style))
            segs.append(Seg("rep " if iv < gap_ms else "ok  ", "dim" if iv < gap_ms else "good"))
        lines.append(("", "default"))
    else:
        lines.append(("last interval          —", "dim"))
        lines.append(("min / median / max     —", "dim"))
        lines.append((f"filter threshold       {gap_ms:.0f} ms  (AUTO_REPEAT_GAP_S)", "dim"))
        lines.append(("", "default"))
        lines.append(("waiting for space presses ...", "dim"))
        tail = []
        segs = []

    box_w = min(width - 4, 84)
    box_h = min(height - 4, len(lines) + 6)
    y = max(0, (height - box_h) // 2)
    x = max(0, (width - box_w) // 2)
    try:
        win = curses.newwin(box_h, box_w, y, x)
    except curses.error:
        return
    win.erase()
    try:
        win.bkgd(" ", attrs.for_style("default"))
    except curses.error:
        pass
    try:
        win.attron(attrs.for_style("title"))
        win.box()
        win.attroff(attrs.for_style("title"))
        win.addstr(0, 2, " KEY REPEAT TEST — no cutouts are logged while this panel is open ", attrs.for_style("title"))
        row = 2
        for text, style in lines:
            if row >= box_h - 2:
                break
            win.addstr(row, 2, text[:box_w - 4], attrs.for_style(style))
            row += 1
        if segs and row < box_h - 2:
            cx = 2
            for s in segs:
                if cx + len(s.text) > box_w - 2:
                    break
                win.addstr(row, cx, s.text, attrs.for_style(s.style))
                cx += len(s.text)
        win.addstr(box_h - 2, 2, " Esc closes the test panel; demo simulation continues underneath ", attrs.for_style("dim"))
    except curses.error:
        pass
    win.noutrefresh()


def run_curses(demo: DemoState, start_key_test: bool = False,
               backend: SshAdbBackend | None = None, auto_args: list[str] | None = None,
               auto_profile: dict | None = None, churn_config: dict | None = None) -> None:
    def _main(stdscr: curses.window) -> None:
        curses.curs_set(0)
        stdscr.keypad(True)
        stdscr.timeout(60)
        attrs = CursesAttr()
        attrs.init()
        try:
            stdscr.bkgd(" ", attrs.for_style("default"))
        except curses.error:
            pass

        poller: LivePoller | None = None
        audio_poller: AudioAppPoller | None = None
        data_poller: AllDataPoller | None = None
        alldata_cache: dict | None = None
        alldata_version = 0
        applied_version = 0
        prev_run_active = False
        next_agent_relaunch_at = 0.0
        if backend is not None:
            startup_msgs: list[tuple[str, str, str]] = []
            pid = backend.agent_pid()
            if not pid:
                try:
                    backend.start_agent()
                    startup_msgs.append(("INFO", "host", "heckler-agent was not running — launched it on the phone"))
                    time.sleep(0.6)
                except Exception as e:
                    startup_msgs.append(("WARN", "host", f"could not start heckler-agent: {e}"))
            else:
                startup_msgs.append(("INFO", "host", f"heckler-agent already running on phone (pid {pid})"))
            state = LiveState(backend.label)
            try:
                state.update_snapshot(backend.snapshot())
            except Exception as e:
                state.connection_error = str(e)
                state.add_log("WARN", "host", f"connection failed: {e}")
            for lvl, src, txt in startup_msgs:
                state.add_log(lvl, src, txt)
            poller = LivePoller(backend)
            if state.connection_error == "":
                poller.link = {"phone": True, "agent": True}
            else:
                poller.link = {"phone": backend.phone_connected(), "agent": False}
            poller.start()
            audio_poller = AudioAppPoller(backend)
            audio_poller.start()
            app = AppState(state, backend=backend)
            os_poller = OsCounterPoller(backend, lambda: bool(app.demo.running))
            os_poller.start()
            app.auto_args = auto_args or []
            app.auto_profile = auto_profile or {}
            app.configure_churn(backend, churn_config or {})
            state.auto_need_s = app._estimate_auto_seconds()
            data_poller = AllDataPoller(backend)
            data_poller.start()
            app.alldata_poller = data_poller
        else:
            app = AppState(demo)
        if start_key_test:
            app.key_test_active = True
        last = time.monotonic()
        last_draw = 0.0
        force_draw = True

        while True:
            now = time.monotonic()
            dt = min(0.5, max(0.0, now - last))
            last = now
            for label, res in app.pop_results():
                app.set_msg(f"{label} → {res}")
                force_draw = True
            if poller is not None:
                new_ver, snap, err = poller.pop_update(applied_version)
                if new_ver != applied_version:
                    applied_version = new_ver
                    force_draw = True
                    if snap is not None and not err:
                        app.demo.update_snapshot(snap)
                    elif err:
                        app.demo.connection_error = err
                _link = poller.link_status()
                app.demo.phone_connected = bool(_link.get("phone", False))
                app.demo.agent_running = bool(_link.get("agent", False))
                if (app.demo.connection_error and app.demo.phone_connected
                        and not app.demo.agent_running and not app.user_agent_disabled
                        and time.monotonic() >= next_agent_relaunch_at):
                    next_agent_relaunch_at = time.monotonic() + 5.0
                    app.demo.add_log("WARN", "host", "heckler-agent not running — relaunching it on the phone")
                    _backend = backend
                    def _relaunch_agent(b=_backend):
                        try:
                            b.start_agent()
                        except Exception:
                            pass
                    threading.Thread(target=_relaunch_agent, name="heckler-tui-relaunch-agent", daemon=True).start()
            if audio_poller is not None:
                _ai = audio_poller.status()
                app.demo.active_audio_pkg = str(_ai.get("package") or "")
                app.demo.active_audio_playing = bool(_ai.get("playing", False))
                app.demo.active_audio_source = str(_ai.get("source") or "")
                app.demo.active_audio_title = str(_ai.get("title") or "")
                app.demo.active_audio_artist = str(_ai.get("subtitle") or "")
            if app.live:
                app.sync_monitor_pending()
                app.demo.audio_mode = app.audio_mode()
            for lvl, src, txt in app.pop_churn_events():
                app.demo.add_log(lvl, src, txt)
                app.set_msg(f"{src}: {txt}")
                force_draw = True
            if app.live and app.churn_worker is not None:
                run_now = bool(app.demo.running)
                app.sync_churn(run_now, str(getattr(app.demo, "phase_kind", "") or ""), prev_run_active)
                app.sync_capture(run_now, prev_run_active)
                app.sync_perfetto(run_now, prev_run_active)
                app.sync_keep_awake(app.keep_awake_wanted())
                prev_run_active = run_now
                if app.demo.running:
                    app.demo.churn_wanted = app.churn_effective()
                else:
                    app.demo.churn_wanted = bool(app.churn_monitor and app.run_churn_override is not False)
                app.demo.churn_worker_active = bool(app.churn_worker is not None and app.churn_worker.active)
                app.demo.churn_has_targets = bool(app.churn_worker is not None and len(app.churn_worker.targets) > 0)
                app.demo.capture_option = bool(app.capture_monitor or app.capture_run_override)
            if not app.frozen and not app.demo.is_live:
                app.demo.advance(dt)
            if data_poller is not None and app.data_mode:
                dver, dnew = data_poller.pop_update(alldata_version)
                if dver != alldata_version:
                    alldata_version = dver
                    force_draw = True
                    if dnew is not None:
                        alldata_cache = dnew

            # Redraw throttle: full-screen 220x70 Unicode frames at 60 ms cost iTerm2's Metal
            # renderer ~45% CPU. Redraw on input/state changes immediately, otherwise at most
            # 4 fps during an active run / command mode and 2 fps in monitor/idle. Clocks advance
            # at the redraw cadence; event/log timestamps stay ms/centisecond accurate.
            ui_active = bool(app.demo.running or app.command_mode or app.show_help or app.key_test_active
                             or app.frozen or app.stop_armed_at)
            draw_interval = 0.25 if ui_active else 0.5
            if force_draw or (now - last_draw) >= draw_interval:
                height, width = stdscr.getmaxyx()
                app.view_w, app.view_h = width, height
                if width >= MIN_W and height >= MIN_H:
                    if getattr(app, "data_mode", False):
                        frame, max_scroll = compose_alldata_frame(
                            app.demo, alldata_cache, width, height,
                            scroll=app.data_scroll, message=app.message,
                        )
                        app.data_max_scroll = max_scroll
                        if app.data_scroll > max_scroll:
                            app.data_scroll = max_scroll
                    else:
                        display_demo = app.frozen_snapshot if (app.frozen and app.frozen_snapshot) else app.demo
                        frame = compose_frame(
                            display_demo, width, height,
                            focus=app.focus, log_follow=app.log_follow, log_scroll=app.log_scroll,
                            center_scroll=app.center_scroll,
                            events_follow=app.events_follow, events_scroll=app.events_scroll,
                            command_mode=app.command_mode, command_text=app.command_text,
                            message=app.message, frozen=app.frozen,
                            stop_armed=(now - app.stop_armed_at < 2.0) if app.stop_armed_at else False,
                            history=app.history, probe_view=app.probe_view,
                        )
                    stdscr.erase()
                    for y, row in enumerate(frame):
                        if y >= height:
                            break
                        x = 0
                        for s in row:
                            if x >= width:
                                break
                            try:
                                stdscr.addstr(y, x, s.text[:max(0, width - x)], attrs.for_style(s.style))
                            except curses.error:
                                pass
                            x += len(s.text)
                    stdscr.noutrefresh()
                    if app.show_help:
                        draw_help(stdscr, attrs, height, width)
                    elif app.key_test_active:
                        draw_key_test(stdscr, attrs, app, height, width)
                    curses.doupdate()
                else:
                    stdscr.erase()
                    try:
                        msg = f"heckler-tui needs at least {MIN_W}x{MIN_H} (now {width}x{height}) — resize or press q"
                        stdscr.addstr(0, 0, msg, attrs.for_style("warn"))
                    except curses.error:
                        pass
                    stdscr.noutrefresh()
                    curses.doupdate()

                last_draw = now
                force_draw = False

            ch = stdscr.getch()
            if ch == -1:
                continue
            if app.handle_key(ch, now):
                break
            force_draw = True
        # proper quit (q / quit): stop app churn, return phone to HOME if needed, stop run + agent
        if poller is not None:
            poller.stop()
        if audio_poller is not None:
            audio_poller.stop()
        if data_poller is not None:
            data_poller.stop()
        if backend is not None:
            churn_was_active = app.churn_worker is not None and app.churn_worker.active
            if app.churn_worker is not None and app.churn_worker.active:
                app.churn_worker.stop()
                try:
                    app.churn_worker.thread.join(timeout=2.0)
                except Exception:
                    pass
            if churn_was_active:
                try:
                    backend.shell(["input", "keyevent", "KEYCODE_HOME"], timeout=4.0)
                except Exception:
                    pass
            if app.keep_awake_active:
                try:
                    backend.broadcast("keep_awake_off", timeout=3.0)
                except Exception:
                    pass
            try:
                backend.shutdown_agent(was_running=bool(app.demo.running))
            except Exception:
                pass

    curses.wrapper(_main)


class AppState:
    def __init__(self, demo: DemoState, backend: SshAdbBackend | None = None) -> None:
        self.demo = demo
        self.backend = backend
        self.live = backend is not None and demo.is_live
        self._result_lock = threading.Lock()
        self._cmd_results: list[tuple[str, str]] = []
        self.auto_args: list[str] = []
        self.auto_profile: dict = {}
        self.content_kind: str = "music"
        self.content_label: str = ""
        self.content_uri: str = ""
        self.content_path: str = ""
        self.content_mime: str = ""
        self.content_title: str = ""
        self.perfetto_enabled: bool = False
        self.perfetto_pid: str = ""
        self.perfetto_trace: str = ""
        self.perfetto_run_id: str = ""
        self.perfetto_result: str = ""
        self.churn_config: dict = {}
        self.churn_monitor: bool = False          # c toggle: churn active in monitor mode
        self.user_agent_disabled: bool = False    # e toggle: user explicitly disabled heckler-agent
        self._monitor_lock = threading.Lock()
        self._monitor_cmd_lock = threading.Lock()
        self.monitor_pending: dict[str, tuple[bool, float]] = {}
        self.run_churn_override: bool | None = None  # a=False (no churn), A=True (with churn), m=None (use c state)
        self.churn_worker: AppChurnWorker | None = None
        self.keep_awake_active: bool = False
        self.capture_monitor: bool = False            # o toggle: objective gap capture in monitor mode
        self.capture_run_override: bool | None = None # auto-enabled at test start
        self._churn_lock = threading.Lock()
        self._churn_events: list[tuple[str, str, str]] = []
        self.probe_view = False
        self.focus = "status"
        self.log_follow = True
        self.log_scroll = 0
        self.center_scroll = 0
        self.events_follow = True
        self.events_scroll = 0
        self.command_mode = False
        self.command_text = ""
        self.message = ""
        self.show_help = False
        self.frozen = False
        self.frozen_snapshot: DemoState | None = None
        self.stop_armed_at = 0.0
        self.quit_armed_at = 0.0
        self.last_space_at = 0.0
        self.suppressed_repeats = 0
        self.key_test_active = False
        self.key_test_times: list[float] = []
        self.data_mode = False
        self.data_scroll = 0
        self.data_max_scroll = 0
        self.alldata_poller: AllDataPoller | None = None
        self.history: list[str] = []
        self._hist_pos = 0
        self.view_w = 200
        self.view_h = 55

    def set_msg(self, text: str) -> None:
        self.message = text

    def pop_results(self) -> list[tuple[str, str]]:
        with self._result_lock:
            out = self._cmd_results
            self._cmd_results = []
            return out

    def _push_result(self, label: str, result: str) -> None:
        with self._result_lock:
            self._cmd_results.append((label, result))

    # --- app churn orchestration (host-side adb) --------------------------------------------
    def configure_churn(self, backend, churn_cfg: dict) -> None:
        self.churn_config = dict(DEFAULT_CHURN)
        if isinstance(churn_cfg, dict):
            for k, v in churn_cfg.items():
                if k in DEFAULT_CHURN and v is not None:
                    self.churn_config[k] = v
        targets = resolve_churn_targets(self.churn_config)

        def on_event(level: str, source: str, text: str) -> None:
            with self._churn_lock:
                self._churn_events.append((level, source, text))

        self.churn_worker = AppChurnWorker(backend, targets, self.churn_config, on_event)
        self.churn_monitor = bool(self.churn_config.get("enabled", False))

    def pop_churn_events(self) -> list[tuple[str, str, str]]:
        with self._churn_lock:
            out = self._churn_events
            self._churn_events = []
            return out

    def churn_effective(self) -> bool:
        if self.demo.running and self.run_churn_override is not None:
            return bool(self.run_churn_override)
        return bool(self.churn_monitor)

    def churn_status_text(self) -> str:
        w = self.churn_worker
        if w is None:
            return "off (not configured)"
        base = f"preset={w.preset} · {len(w.targets)} targets"
        if w.active:
            if w.pause_event.is_set():
                return f"ON · paused (non-stress phase) · {base}"
            cur = w.current or "-"
            return f"ON · {base} · {w.launches} launches · last={cur}"
        if self.demo.running:
            if not self.churn_effective():
                return f"off for this run · {base}"
            return f"ARMED (next stress phase) · {base}"
        if self.churn_monitor and self.run_churn_override is not False:
            return f"ON (starting) · {base}"
        if self.run_churn_override is False:
            return f"off for next run · {base}"
        return f"off · {base}"

    def toggle_churn(self) -> str:
        if not self.live or self.churn_worker is None:
            return "app churn is only available in live mode"
        self.churn_monitor = not self.churn_monitor
        if self.demo.running:
            self.run_churn_override = self.churn_monitor
        else:
            self.run_churn_override = None
        if self.churn_monitor:
            if self.demo.running:
                return "app churn ON for this run (during stress phases)"
            return "app churn ON — launching apps now (monitor mode)"
        return "app churn OFF"

    def keep_awake_wanted(self) -> bool:
        """Keep the phone screen awake while churn is active (monitor c or A/with-churn test)."""
        if not self.live or self.churn_worker is None:
            return False
        if self.demo.running:
            return self.churn_effective()
        return bool(self.churn_monitor and self.run_churn_override is not False)

    def sync_keep_awake(self, want: bool) -> None:
        if not self.live or self.backend is None:
            return
        if want == self.keep_awake_active:
            return
        self.keep_awake_active = want
        self.demo.add_log("INFO", "host",
                          "screen keep-awake ON — wake lock active (screen will not sleep)" if want
                          else "screen keep-awake OFF")
        backend = self.backend

        def work() -> None:
            try:
                if want:
                    backend.broadcast("keep_awake_on")
                    try:
                        backend.shell(["input", "keyevent", "KEYCODE_WAKEUP"], timeout=4.0)
                    except Exception:
                        pass
                    try:
                        backend.shell(["wm", "dismiss-keyguard"], timeout=4.0)
                    except Exception:
                        pass
                else:
                    backend.broadcast("keep_awake_off")
            except Exception:
                pass

        threading.Thread(target=work, name="heckler-tui-keepawake", daemon=True).start()

    def _send_capture(self, on: bool, quiet: bool = False) -> None:
        if not self.live or self.backend is None:
            return
        backend = self.backend

        def work() -> None:
            try:
                res = backend.capture_on() if on else backend.capture_off()
            except Exception as e:
                res = f"error: {e}"
            if quiet:
                lvl = "WARN" if str(res).startswith(("error", "failed")) else "INFO"
                with self._churn_lock:
                    self._churn_events.append((lvl, "capture", str(res)))
            else:
                self._push_result("objective capture " + ("ON" if on else "OFF"), res)

        threading.Thread(target=work, name="heckler-tui-capture", daemon=True).start()

    def set_capture(self, on: bool) -> str:
        if not self.live or self.backend is None:
            return "objective gap capture is only available in live mode"
        if self.demo.running:
            return "run active — objective gap capture is automatic during tests"
        self.capture_monitor = bool(on)
        if self.capture_monitor:
            self.user_agent_disabled = False
        self._send_capture(self.capture_monitor)
        if self.capture_monitor:
            return "objective gap capture ON — enabling via ADB (appops PROJECT_MEDIA + capture_on)…"
        return "objective gap capture OFF — tap-only"

    def toggle_capture(self) -> str:
        if not self.live or self.backend is None:
            return "objective gap capture is only available in live mode"
        if self.demo.running:
            return "run active — objective gap capture is automatic during tests"
        # trust actual agent state when connected; if connection is down assume OFF so o starts it
        actual_on = (bool(getattr(self.demo, "capture_ok", False))
                     and not bool(getattr(self.demo, "connection_error", "")))
        return self.set_capture(not actual_on)

    def toggle_agent(self) -> str:
        if not self.live or self.backend is None:
            return "agent control is only available in live mode"
        agent_up = bool(getattr(self.demo, "agent_running", False)
                        and not getattr(self.demo, "connection_error", ""))
        backend = self.backend
        if agent_up:
            if self.demo.running:
                return "run active — stop the run before disabling heckler-agent"
            self.user_agent_disabled = True
            if self.churn_worker is not None and self.churn_worker.active:
                self.churn_worker.stop()
            self.churn_monitor = False
            self.run_churn_override = None
            self.capture_monitor = False
            self.capture_run_override = None
            self.keep_awake_active = False
            self.demo.capture_ok = False
            self.demo.capture_label = "tap-only"
            self.clear_monitor_pending()
            self.demo.monitor_cpu = False
            self.demo.monitor_mem = False
            self.demo.add_log("INFO", "host", "heckler-agent disabled by user (e) — monitor churn/capture/loads stopped")

            def work() -> None:
                try:
                    backend.broadcast("keep_awake_off", timeout=3.0)
                except Exception:
                    pass
                try:
                    backend.shell(["input", "keyevent", "KEYCODE_HOME"], timeout=4.0)
                except Exception:
                    pass
                try:
                    backend.force_stop_agent()
                    res = "stopped on phone"
                except Exception as e:
                    res = f"error: {e}"
                self._push_result("agent OFF", res)

            threading.Thread(target=work, name="heckler-tui-agent-off", daemon=True).start()
            return "heckler-agent OFF — stopping on phone (press e again to start)"
        self.user_agent_disabled = False

        def work_on() -> None:
            try:
                backend.start_agent()
                res = "launched on phone"
            except Exception as e:
                res = f"error: {e}"
            self._push_result("agent ON", res)

        threading.Thread(target=work_on, name="heckler-tui-agent-on", daemon=True).start()
        return "heckler-agent ON — launching on phone (press e again to stop)"

    def toggle_monitor_load(self, which: str) -> str:
        if not self.live or self.backend is None:
            return "monitor load is only available in live mode"
        if self.demo.running:
            return "run active — monitor CPU/memory loads stay off during tests"
        backend = self.backend
        now = time.monotonic()
        with self._monitor_lock:
            cur = bool(self.demo.monitor_cpu if which == "cpu" else self.demo.monitor_mem)
            pend = self.monitor_pending.get(which)
            if pend is not None and pend[1] > now:
                cur = pend[0]
            want = not cur
            self.monitor_pending[which] = (want, now + 4.0)
            if which == "cpu":
                self.demo.monitor_cpu = want
                cmd = "monitor_cpu_on" if want else "monitor_cpu_off"
            else:
                self.demo.monitor_mem = want
                cmd = "monitor_mem_on" if want else "monitor_mem_off"

        def work() -> None:
            with self._monitor_cmd_lock:
                try:
                    res = backend.broadcast(cmd, timeout=5.0)
                except Exception as e:
                    res = f"error: {e}"
                self._push_result(f"monitor {which} {'ON' if want else 'OFF'}", res)

        threading.Thread(target=work, name="heckler-tui-monitor-load", daemon=True).start()
        label = "CPU" if which == "cpu" else "memory"
        return f"monitor {label} 100% {'ON' if want else 'OFF'} → sent"

    def sync_monitor_pending(self) -> None:
        """Keep optimistic monitor-load state until a fresh agent snapshot confirms it (or timeout)."""
        if not self.monitor_pending:
            return
        now = time.monotonic()
        with self._monitor_lock:
            for which in list(self.monitor_pending.keys()):
                want, exp = self.monitor_pending[which]
                actual = bool(self.demo.monitor_cpu if which == "cpu" else self.demo.monitor_mem)
                if actual == want or now > exp:
                    del self.monitor_pending[which]
                else:
                    if which == "cpu":
                        self.demo.monitor_cpu = want
                    else:
                        self.demo.monitor_mem = want

    def clear_monitor_pending(self) -> None:
        with self._monitor_lock:
            self.monitor_pending.clear()

    def sync_capture(self, run_now: bool, prev_run_active: bool) -> None:
        if not self.live or self.backend is None:
            return
        if not run_now and prev_run_active:
            if self.capture_run_override and not self.capture_monitor:
                self._send_capture(False, quiet=True)
            self.capture_run_override = None

    def _set_run_churn(self, with_churn: bool) -> None:
        """Set churn mode for the run about to start (a=False, A=True)."""
        self.run_churn_override = bool(with_churn)
        if not with_churn and self.churn_worker is not None and self.churn_worker.active:
            self.churn_worker.stop()
            try:
                if self.churn_worker.thread is not None:
                    self.churn_worker.thread.join(timeout=2.0)
            except Exception:
                pass

    def sync_churn(self, run_now: bool, kind: str, prev_run_active: bool) -> None:
        """Drive the churn worker from monitor mode / run phase state.

        - monitor mode: c on -> launches apps continuously; c off -> stopped
        - run active: a/A override decides; churn runs only during stress phases,
          pauses (HOME) in baseline/sham/recovery/ramp-down
        - when the run ends the a/A override is dropped, restoring the monitor c state
        """
        if not self.live or self.churn_worker is None:
            return
        w = self.churn_worker
        if not run_now and prev_run_active:
            self.run_churn_override = None
        if not run_now:
            # a pressed (override False) while the run start is still in flight: keep monitor churn off
            want_monitor = self.churn_monitor and self.run_churn_override is not False
            if want_monitor:
                if not w.active:
                    w.start()
                elif w.pause_event.is_set():
                    w.resume()
            elif w.active:
                w.stop()
        else:
            effective = self.churn_effective()
            stress_phase = effective and kind in CHURN_ACTIVE_PHASES
            if not effective:
                if w.active:
                    w.stop()
            elif stress_phase:
                if not w.active:
                    w.start()
                elif w.pause_event.is_set():
                    w.resume()
            else:
                if w.active and not w.pause_event.is_set():
                    w.pause()
        self.demo.churn_info = self.churn_status_text()

    def _probe_metrics(self):
        if not self.live:
            return None
        probes = getattr(self.demo, "probes_raw", {}) or {}
        if not probes:
            return None
        src = getattr(self.demo, "probe_primary", "") or sorted(probes.keys())[0]
        info = probes.get(src) or {}
        last = info.get("last") or {}
        if not isinstance(last, dict):
            last = {}
        metrics = last.get("metrics") or {}
        if not isinstance(metrics, dict):
            metrics = {}
        try:
            age = float(info.get("ageMs", -1)) / 1000.0
        except Exception:
            age = -1.0
        return src, metrics, age

    def _estimate_auto_seconds(self) -> float:
        p = dict(DEFAULT_AUTO)
        p.update(self.auto_profile or {})
        mods = [m.strip() for m in str(p.get("modules", "")).split(",") if m.strip()]
        n = max(1, len(mods))
        try:
            baseline = float(p.get("baseline", 20))
            ramp = float(p.get("ramp", 5))
            dwell = float(p.get("dwell", 20))
            stair = float(p.get("stair_hold", 20))
            soak = float(p.get("soak", 60))
            budget = float(p.get("budget_min", 15)) * 60.0
        except Exception:
            baseline, ramp, dwell, stair, soak, budget = 20, 5, 20, 20, 60, 900
        per_stressor = (ramp + dwell) + (4 + stair) * 3 + (2 + soak) + 14
        combos = (n - 1) * (5 + max(soak, 20.0)) if n >= 2 else 0.0
        total = baseline + n * per_stressor + combos
        return min(total, budget)

    def audio_mode(self) -> str:
        """Return 'plugin' (instrumented app), 'pluginless' (other app / no plugin) or 'none'."""
        if not self.live:
            return "plugin"
        d = self.demo
        pkg = str(getattr(d, "active_audio_pkg", "") or "")
        playing = bool(getattr(d, "active_audio_playing", False))
        plugin_pkg = str(getattr(self.backend, "plugin_package", "") or "")
        data = self._probe_metrics()
        fresh = False
        play_ready = False
        if data is not None:
            _src, m, age = data
            fresh = 0.0 <= age <= 3.0
            play_ready = fresh and int(m.get("playReady", 0) or 0) == 1
        if playing and pkg:
            if pkg == plugin_pkg:
                return "plugin" if fresh else "plugin_stale"
            return "pluginless"
        if play_ready:
            return "plugin"
        if pkg == plugin_pkg and not fresh:
            return "plugin_stale"
        if bool(getattr(d, "audio_music_active", False)):
            return "pluginless"
        return "none"

    def _preflight_error(self, test_duration_s: float | None) -> str:
        """Return '' when the active audio app reports a valid test precondition, else a reason."""
        mode = self.audio_mode()
        if mode == "pluginless":
            d = self.demo
            if getattr(d, "connection_error", ""):
                return f"agent link error: {d.connection_error[:60]}"
            if not getattr(d, "phone_connected", True):
                return "phone not connected"
            if not getattr(d, "agent_running", True):
                return "heckler-agent not running"
            if not getattr(d, "audio_music_active", False):
                return "no audio playback detected on phone (agent reports audioMusicActive=false)"
            try:
                vol = int(getattr(d, "audio_volume_music", -1))
            except Exception:
                vol = -1
            if vol == 0:
                return "media volume is 0 — playback is inaudible"
            if not getattr(d, "safety_ok", True):
                return "safety watchdog is not OK"
            return ""
        data = self._probe_metrics()
        if data is None:
            if not getattr(self.demo, "audio_music_active", False):
                return "no audio playback detected on phone (audioMusicActive=false)"
            return "no heckler-plugin source connected"
        src, m, age = data
        if age < 0 or age > 3.0:
            return f"{src} stale ({age:.1f} s since last packet)"
        if int(m.get("playReady", 0) or 0) != 1:
            return (f"{src}: player not playing/ready "
                    f"(state={m.get('state')} playing={m.get('playing')} whenReady={m.get('playWhenReady')})")
        if int(m.get("preflightBackground", 0) or 0) != 1 or int(m.get("scanWhenIdle", 0) or 0) != 0:
            reasons = []
            if int(m.get("bgBusy", 0) or 0) != 0:
                reasons.append(
                    f"background active (waveform={m.get('waveformDecoding')} analysis={m.get('analysisRunning')} "
                    f"meta={m.get('metaActive')} search={m.get('searchIndexing')} cache={m.get('cacheFillRunning')})")
            if int(m.get("scanWhilePlaying", 0) or 0):
                reasons.append("scanWhilePlaying ON")
            if int(m.get("scanOthers", 0) or 0):
                reasons.append("scanOthers ON")
            if int(m.get("scanWhenIdle", 0) or 0):
                reasons.append("scanWhenIdle ON")
            if int(m.get("songJumpEnabled", 0) or 0):
                reasons.append("song detection/jump ON")
            if not reasons:
                reasons.append("background work/settings active")
            return f"{src}: background not quiet/disabled: " + "; ".join(reasons)
        if test_duration_s is not None:
            try:
                remaining = float(m.get("remainingMs", 0) or 0) / 1000.0
                xfade = float(m.get("crossfadeMs", 0) or 0) / 1000.0
            except Exception:
                remaining, xfade = 0.0, 0.0
            # conservative: protocol estimate + 10 % (or at least +30 s) + crossfade guard + 30 s margin
            est = max(test_duration_s * 1.10, test_duration_s + 30.0)
            needed = est + xfade + 30.0
            if remaining < needed:
                return (f"{src}: track remaining {remaining:.0f} s < needed {needed:.0f} s "
                        f"(~{test_duration_s:.0f} s estimate + safety buffer + {xfade:.0f} s crossfade + 30 s margin)")
        return ""

    def _agent_cmd(self, cmd: str, extras: dict[str, str] | None = None) -> str:
        """Send a broadcast to heckler-agent on a worker thread so the UI never blocks."""
        if not self.live or self.backend is None:
            return "not connected"
        backend = self.backend

        def work() -> None:
            try:
                res = backend.broadcast(cmd, extras)
            except Exception as e:
                res = f"error: {e}"
                self.demo.connection_error = str(e)
            self._push_result(cmd, res)

        threading.Thread(target=work, name="heckler-tui-cmd", daemon=True).start()
        return "sent"

    def _plugin_cmd(self, cmd: str) -> str:
        """Ask the plugin app to prepare for a test (async; result arrives via pop_results)."""
        if not self.live or self.backend is None:
            return "not connected"
        mode = self.audio_mode()
        if mode == "pluginless":
            return "skipped — active audio app has no plugin"
        # audio_mode none/plugin_stale is allowed here: the plugin receiver itself refuses
        # to start a dead playback service (no FGS crash) but can still resume a live, paused
        # playback service.
        backend = self.backend
        pkg = str(getattr(backend, "plugin_package", "") or "")

        def work() -> None:
            try:
                res = backend.plugin_control(cmd, pkg)
            except Exception as e:
                res = f"error: {e}"
                self.demo.connection_error = str(e)
            self._push_result(f"plugin {cmd}", res)

        threading.Thread(target=work, name="heckler-tui-plugin-cmd", daemon=True).start()
        return "sent"

    def _ensure_tone_file(self) -> str:
        """Generate the 440 Hz test tone WAV on the host and push it to the phone.

        48 kHz mono (standard rate; VLC's 22.05 kHz mono resampling produced fine click
        artifacts, see detection tests). Skip re-pushing when the remote size already matches.
        """
        if not self.live or self.backend is None:
            raise RuntimeError("not connected")
        cycles = max(1, int(round(TONE_FREQ_HZ * TONE_SECONDS)))
        frames = int(round(cycles * TONE_RATE / TONE_FREQ_HZ))
        expected = 44 + frames * 2
        remote_size = 0
        try:
            out = self.backend.shell(["sh", "-c", f"stat -c %s {TONE_REMOTE} 2>/dev/null || echo 0"], timeout=4.0)
            remote_size = int((out or "0").strip().splitlines()[-1] or 0)
        except Exception:
            remote_size = 0
        if remote_size != expected:
            data = build_tone_wav()
            self.backend.push_bytes(data, TONE_REMOTE)
            try:
                self.backend.shell(["am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                                    "-d", "file://" + TONE_REMOTE], timeout=5.0)
            except Exception:
                pass
        return TONE_REMOTE

    def _tone_media_uri(self) -> str:
        """Resolve the pushed tone WAV's MediaStore content URI (for generic VIEW intents)."""
        if self.backend is None:
            return ""
        name = os.path.basename(TONE_REMOTE)
        try:
            out = self.backend.shell(
                ["content", "query", "--uri", "content://media/external/audio/media",
                 "--projection", "_id", "--where", f"_display_name='{name}'"], timeout=8.0)
        except Exception:
            return ""
        m = re.search(r"_id=(\d+)", out or "")
        return f"content://media/external/audio/media/{m.group(1)}" if m else ""

    def _resolve_media_file(self, query: str) -> dict:
        """Resolve a MediaStore audio file by tokens (folder/title tokens ANDed).

        Example: 'ruhe/defect 4' matches relative_path containing Ruhe and display name
        containing Defect and 4.
        """
        if self.backend is None:
            raise RuntimeError("not connected")
        toks = [t for t in re.split(r"[^0-9A-Za-z]+", query) if t]
        if not toks:
            raise RuntimeError("empty query")
        where_parts = []
        for t in toks[:6]:
            esc = t.replace("'", "")
            where_parts.append(
                f"(relative_path LIKE '%{esc}%' OR _display_name LIKE '%{esc}%' OR title LIKE '%{esc}%')")
        out = self.backend.shell(
            ["content", "query", "--uri", "content://media/external/audio/media",
             "--projection", "_id:_display_name:title:duration:mime_type:_data:relative_path",
             "--where", " AND ".join(where_parts)], timeout=10.0)
        for ln in (out or "").splitlines():
            if not ln.startswith("Row:"):
                continue
            m = re.search(
                r"_id=(\d+), _display_name=(.*?), title=(.*?), duration=(\d+), mime_type=(.*?), _data=(.*?), relative_path=(.*)$",
                ln)
            if not m:
                continue
            return {
                "id": m.group(1),
                "displayName": m.group(2),
                "title": m.group(3),
                "durationMs": int(m.group(4)),
                "mime": m.group(5) or "audio/*",
                "path": m.group(6),
                "relativePath": m.group(7),
                "uri": f"content://media/external/audio/media/{m.group(1)}",
            }
        raise RuntimeError(f"no audio file matches '{query}'")

    def _start_file_playback(self) -> str:
        """Start the resolved MediaStore file in the active audio app (plugin file cmd or VIEW)."""
        backend = self.backend
        if backend is None:
            return ""
        pkg = str(getattr(self.demo, "active_audio_pkg", "") or "").strip()
        if not pkg:
            return "no active audio app detected"
        if not self.content_uri or not self.content_path:
            return "no file resolved"
        mime = self.content_mime or "audio/*"
        plugin_pkg = str(getattr(backend, "plugin_package", "") or "") or "dev.stefan.nocturne"
        if pkg == plugin_pkg:
            try:
                res = backend.plugin_control(
                    "file", extras={"path": self.content_path, "title": self.content_title})
            except Exception as e:
                res = f"error: {e}"
            return f"{pkg} plugin → {res}"
        try:
            out = backend.shell(
                ["am", "start", "-a", "android.intent.action.VIEW", "-d", self.content_uri,
                 "-t", mime, "--grant-read-uri-permission", pkg], timeout=8.0)
        except Exception as e:
            return f"{pkg}: file launch failed: {e}"
        bad = "Error" in out or "Exception" in out or "does not exist" in out
        if bad:
            return f"{pkg}: file launch failed: {' '.join(out.split())[:90]}"
        return f"{pkg}: file play requested"

    def _start_tone_playback(self) -> str:
        """Start the tone in the active audio app: plugin tone command or generic VIEW intent."""
        backend = self.backend
        if backend is None:
            return ""
        pkg = str(getattr(self.demo, "active_audio_pkg", "") or "").strip()
        if not pkg:
            return "no active audio app detected — tone file ready on phone"
        plugin_pkg = str(getattr(backend, "plugin_package", "") or "") or "dev.stefan.nocturne"
        if pkg == plugin_pkg:
            try:
                res = backend.plugin_control("tone", extras={"path": TONE_REMOTE})
            except Exception as e:
                res = f"error: {e}"
            return f"{pkg} plugin → {res}"
        uri = self._tone_media_uri()
        if not uri:
            return f"{pkg}: tone file not in MediaStore yet — open/scan it in the app"
        try:
            out = backend.shell(
                ["am", "start", "-a", "android.intent.action.VIEW", "-d", uri,
                 "-t", "audio/x-wav", "--grant-read-uri-permission", pkg], timeout=8.0)
        except Exception as e:
            return f"{pkg}: tone launch failed: {e}"
        bad = "Error" in out or "Exception" in out or "does not exist" in out
        if bad:
            return f"{pkg}: tone launch failed: {' '.join(out.split())[:90]}"
        return f"{pkg}: tone play requested"

    def _run_context_args(self) -> list[str]:
        """Extras describing the tested app + content so reports are comparable across runs."""
        demo = self.demo
        pkg = str(getattr(demo, "active_audio_pkg", "") or "").strip()
        title = str(getattr(demo, "active_audio_title", "") or "").strip()
        artist = str(getattr(demo, "active_audio_artist", "") or "").strip()
        src = str(getattr(demo, "active_audio_source", "") or "").strip()
        auto_content = (title + (f" — {artist}" if title and artist else "")) if title else ""
        kind = getattr(self, "content_kind", "music") or "music"
        clabel = getattr(self, "content_label", "") or auto_content
        args = ["--es", "operator", "tui"]
        if pkg:
            args += ["--es", "target_app", pkg]
            args += ["--es", "target_label", title or pkg]
        if kind:
            args += ["--es", "content_kind", kind]
        if clabel:
            args += ["--es", "content_label", clabel]
        if src:
            args += ["--es", "content_source", src]
        if getattr(self, "perfetto_enabled", False):
            args += ["--es", "perfetto_trace", "perfetto.pftrace"]
        return args

    def _perfetto_start_async(self) -> None:
        """Start an opt-in background Perfetto trace (sched + audio) on the phone."""
        if not self.live or self.backend is None:
            return
        backend = self.backend
        remote = f"{PERFETTO_TRACE_DIR}/heckler-{int(time.time())}.pftrace"
        self.perfetto_trace = remote
        self.perfetto_pid = ""
        self.perfetto_result = ""

        def work() -> None:
            try:
                backend.push_bytes(PERFETTO_CONFIG.encode("utf-8"), PERFETTO_CFG_REMOTE)
                out = backend.shell(
                    ["sh", "-c",
                     f"cat {shlex.quote(PERFETTO_CFG_REMOTE)} | perfetto -c - --txt -o {shlex.quote(remote)} -d 2>&1 | tail -n 1"],
                    timeout=10.0)
                m = re.search(r"(\d+)\s*$", out or "")
                if m:
                    self.perfetto_pid = m.group(1)
                else:
                    self.perfetto_result = "perfetto start failed: " + " ".join((out or "").split())[:80]
            except Exception as e:
                self.perfetto_result = f"perfetto start failed: {e}"

        threading.Thread(target=work, name="heckler-tui-perfetto-start", daemon=True).start()

    def _perfetto_finish_async(self, run_id: str) -> None:
        """Stop the background trace gracefully and move it into the run directory."""
        backend = self.backend
        if backend is None:
            return
        pid = self.perfetto_pid
        remote = self.perfetto_trace
        if not remote:
            return
        dest_dir = f"/sdcard/Android/data/dev.stefan.heckler/files/runs/{run_id}"
        dest = dest_dir + "/perfetto.pftrace"

        def work() -> None:
            try:
                stop = f"kill -INT {pid} 2>/dev/null" if pid else "true"
                cmd = (f"{stop}; sleep 2; if [ -f {shlex.quote(remote)} ]; then "
                       f"mkdir -p {shlex.quote(dest_dir)} && mv {shlex.quote(remote)} {shlex.quote(dest)} "
                       f"&& chmod 644 {shlex.quote(dest)} && ls -l {shlex.quote(dest)}; else echo missing; fi")
                out = backend.shell(["sh", "-c", cmd], timeout=12.0)
                self.perfetto_result = " ".join((out or "").split())[:100]
            except Exception as e:
                self.perfetto_result = f"perfetto finish failed: {e}"
            finally:
                self.perfetto_pid = ""
                self.perfetto_trace = ""

        threading.Thread(target=work, name="heckler-tui-perfetto-finish", daemon=True).start()

    def sync_perfetto(self, run_now: bool, prev_run_active: bool) -> None:
        """Drive the optional Perfetto trace from run start/stop transitions."""
        if not self.live or self.backend is None:
            return
        if run_now and not prev_run_active and self.perfetto_enabled:
            self.perfetto_run_id = str(getattr(self.demo, "run_id", "") or "")
            self._perfetto_start_async()
        elif not run_now and prev_run_active and (self.perfetto_trace or self.perfetto_pid):
            rid = self.perfetto_run_id or str(getattr(self.demo, "run_id", "") or "")
            self._perfetto_finish_async(rid)

    def _agent_start(self, cmd: str, with_capture: bool = True) -> str:
        if not self.live or self.backend is None:
            return "not connected"
        backend = self.backend
        extra = list(getattr(self, "auto_args", []) or []) if cmd == "start_auto" else []
        if cmd in ("start_auto", "start_manual"):
            extra = extra + self._run_context_args()
        had_monitor_load = bool(getattr(self.demo, "monitor_cpu", False) or getattr(self.demo, "monitor_mem", False))
        if cmd in ("start_auto", "start_manual"):
            self.user_agent_disabled = False
            self.clear_monitor_pending()
            self.demo.monitor_cpu = False
            self.demo.monitor_mem = False
            if had_monitor_load:
                self.demo.add_log("INFO", "host", "monitor CPU/memory load disabled for test — stays off until re-enabled")
        if with_capture and cmd in ("start_auto", "start_manual"):
            self.capture_run_override = True
        if self.audio_mode() == "pluginless":
            pkg = str(getattr(self.demo, "active_audio_pkg", "") or "unknown app")
            self.demo.add_log("WARN", "host",
                              f"plugin-less mode: {pkg} has no plugin — generic preflight; "
                              f"objective gap capture is the only automatic dropout detection")

        def work() -> None:
            if had_monitor_load:
                for _cmd in ("monitor_cpu_off", "monitor_mem_off"):
                    try:
                        backend.broadcast(_cmd, timeout=3.0)
                    except Exception:
                        pass
            cap_res = ""
            if with_capture:
                try:
                    cap_res = backend.capture_on()
                except Exception as e:
                    cap_res = f"error: {e}"
            try:
                backend.start_activity(cmd, extra_args=extra)
                res = "requested" + (" (auto profile)" if cmd == "start_auto" and extra else "")
                if cap_res:
                    res += f" · objective capture {cap_res}"
            except Exception as e:
                res = f"error: {e}"
                self.demo.connection_error = str(e)
                self.capture_run_override = None
                if with_capture and not self.capture_monitor:
                    try:
                        backend.capture_off()
                    except Exception:
                        pass
            self._push_result(cmd, res)

        threading.Thread(target=work, name="heckler-tui-start", daemon=True).start()
        return "requested"

    # -- key handling -------------------------------------------------------

    def _handle_key_test_key(self, ch: int, now: float) -> None:
        if ch == ord(" "):
            self.key_test_times.append(now)
            if len(self.key_test_times) > 2000:
                del self.key_test_times[:-2000]
        elif ch == ord("r"):
            self.key_test_times.clear()
        elif ch == 27:  # Esc
            self.key_test_active = False
            self.set_msg("key repeat test closed")

    def handle_key(self, ch: int, now: float) -> bool:
        if self.key_test_active:
            self._handle_key_test_key(ch, now)
            return False
        if self.show_help:
            self.show_help = False
            return False
        if self.command_mode:
            self._handle_command_key(ch)
            return False
        if self.data_mode:
            return self._handle_data_mode_key(ch, now)

        if ch in (ord(" "),):
            prev = self.last_space_at
            self.last_space_at = now
            if prev > 0.0 and (now - prev) < AUTO_REPEAT_GAP_S:
                # auto-repeat stream from holding the key: swallow silently
                self.suppressed_repeats += 1
                return False
            if self.demo.running:
                if self.live:
                    r = self._agent_cmd("tap", {"source": "tui"})
                    self.set_msg(f"{I_HAND} tap → {r}")
                else:
                    self.demo.tap()
                    self.set_msg("cutout logged (simulated)")
            else:
                self.set_msg("run is not active")
        elif ch == ord(","):
            if self.live:
                r = self._agent_cmd("audio_stop", {"source": "tui"})
                self.set_msg(f"{I_PAUSE} audio_stop → {r}")
            else:
                err = self.demo.mark_audio_stopped()
                self.set_msg(err if err else f"{I_PAUSE} audio stop marked — press '.' when audio returns")
        elif ch == ord("."):
            if self.live:
                r = self._agent_cmd("audio_continue", {"source": "tui"})
                self.set_msg(f"{I_PLAY} audio_continue → {r}")
            else:
                err = self.demo.mark_audio_continued()
                if err:
                    self.set_msg(err)
                else:
                    rec = self.demo.audio_stops[-1]
                    self.set_msg(f"{I_PLAY} audio resumed after {rec.duration(self.demo.elapsed):.1f} s — stop closed")
        elif ch == ord("u"):
            if self.live:
                r = self._agent_cmd("undo")
                self.set_msg(f"undo → {r}")
            elif self.demo.undo():
                self.set_msg("last cutout undone")
            else:
                self.set_msg("nothing to undo")
        elif ch == ord("`"):
            if self.live:
                r = self._agent_cmd("delete_last")
                self.set_msg(f"delete_last → {r}")
            else:
                self.set_msg(self.demo.delete_last_event())
        elif ch == ord("s"):
            if not self.demo.running:
                self.set_msg("run already stopped")
            elif self.stop_armed_at and now - self.stop_armed_at < 2.0:
                if self.live:
                    r = self._agent_cmd("stop")
                    self.set_msg(f"stop requested → {r}")
                else:
                    self.demo.stop_run("user_stop")
                    self.set_msg("run stopped")
                self.stop_armed_at = 0.0
            else:
                self.stop_armed_at = now
                self.set_msg("press s again within 2 s to stop the run")
        elif ch == ord("a"):
            if self.live:
                if self.demo.running:
                    self.set_msg("a run is already active")
                else:
                    err = self._preflight_error(self._estimate_auto_seconds())
                    if err:
                        self.demo.add_log("WARN", "host", f"start_auto blocked by preflight: {err}")
                        if ("not playing" in err or "background" in err) and "no heckler-plugin" not in err and self.audio_mode() != "pluginless":
                            self._plugin_cmd("prepare")
                            self.set_msg(f"start blocked: {err} — sent plugin prepare; retry a in ~2 s")
                        else:
                            self.set_msg(f"start blocked: {err} — fix or use :start_auto force")
                    else:
                        self._set_run_churn(False)
                        r = self._agent_start("start_auto")
                        self.set_msg(f"preflight OK{' (plugin-less)' if self.audio_mode() == 'pluginless' else ''} · start_auto (no app churn) → {r}")
            else:
                self.set_msg("start_auto is only available in live mode")
        elif ch == ord("A"):
            if self.live:
                if self.demo.running:
                    self.set_msg("a run is already active")
                else:
                    err = self._preflight_error(self._estimate_auto_seconds())
                    if err:
                        self.demo.add_log("WARN", "host", f"start_auto blocked by preflight: {err}")
                        if ("not playing" in err or "background" in err) and "no heckler-plugin" not in err and self.audio_mode() != "pluginless":
                            self._plugin_cmd("prepare")
                            self.set_msg(f"start blocked: {err} — sent plugin prepare; retry A in ~2 s")
                        else:
                            self.set_msg(f"start blocked: {err} — fix or use :start_auto_churn force")
                    else:
                        self._set_run_churn(True)
                        r = self._agent_start("start_auto")
                        self.set_msg(f"preflight OK{' (plugin-less)' if self.audio_mode() == 'pluginless' else ''} · start_auto (with app churn) → {r}")
            else:
                self.set_msg("start_auto is only available in live mode")
        elif ch == ord("m"):
            if self.live:
                if self.demo.running:
                    self.set_msg("a run is already active")
                else:
                    err = self._preflight_error(None)
                    if err:
                        self.demo.add_log("WARN", "host", f"start_manual blocked by preflight: {err}")
                        if ("not playing" in err or "background" in err) and "no heckler-plugin" not in err and self.audio_mode() != "pluginless":
                            self._plugin_cmd("prepare")
                            self.set_msg(f"start blocked: {err} — sent plugin prepare; retry m in ~2 s")
                        else:
                            self.set_msg(f"start blocked: {err} — fix or use :start_manual force")
                    else:
                        self.run_churn_override = None
                        r = self._agent_start("start_manual")
                        self.set_msg(f"preflight OK{' (plugin-less)' if self.audio_mode() == 'pluginless' else ''} · start_manual → {r}")
            else:
                self.set_msg("start_manual is only available in live mode")
        elif ch in (ord("b"), ord("B")):
            if self.live:
                if self.demo.running:
                    self.set_msg("run is active — plugin prepare skipped")
                elif self.audio_mode() == "pluginless":
                    self.set_msg("active audio app has no plugin — plugin prepare skipped")
                else:
                    r = self._plugin_cmd("prepare")
                    self.set_msg(f"plugin prepare (play + background off) → {r}")
            else:
                self.set_msg("plugin prepare is only available in live mode")
        elif ch == ord("c"):
            if self.live:
                self.set_msg(self.toggle_churn())
            else:
                self.set_msg("app churn is only available in live mode")
        elif ch == ord("o"):
            if self.live:
                self.set_msg(self.toggle_capture())
            else:
                self.set_msg("objective gap capture is only available in live mode")
        elif ch == ord("e"):
            if self.live:
                self.set_msg(self.toggle_agent())
            else:
                self.set_msg("agent control is only available in live mode")
        elif ch == ord("1"):
            if self.live:
                self.set_msg(self.toggle_monitor_load("cpu"))
            else:
                self.set_msg("monitor load is only available in live mode")
        elif ch == ord("2"):
            if self.live:
                self.set_msg(self.toggle_monitor_load("memory"))
            else:
                self.set_msg("monitor load is only available in live mode")
        elif ch == ord("p"):
            if self.live:
                self.probe_view = not self.probe_view
                self.center_scroll = 0
                self.set_msg("probe view ON (plugin telemetry)" if self.probe_view else "probe view OFF (analysis)")
            elif self.demo.finished:
                self.set_msg("run finished — press r to restart demo")
            else:
                self.demo.paused = not self.demo.paused
                self.set_msg("demo paused" if self.demo.paused else "demo resumed")
        elif ch == ord("f"):
            self.frozen = not self.frozen
            if self.frozen:
                self.frozen_snapshot = copy.deepcopy(self.demo)
                self.set_msg("view frozen (live data continues underneath)" if self.live else "view frozen (demo continues)")
            else:
                self.frozen_snapshot = None
                self.set_msg("view unfrozen")
        elif ch == ord("n"):
            self.command_mode = True
            self.command_text = "note "
        elif ch in (ord(":"), ord("/")):
            self.command_mode = True
            self.command_text = ""
        elif ch == ord("\\"):
            self._toggle_data_mode(True)
        elif ch == ord("\t"):
            self._cycle_focus(forward=True)
        elif ch == ord("?"):
            self.show_help = True
        elif ch == ord("t"):
            self.key_test_active = True
            self.key_test_times = []
        elif ch == ord("r"):
            if self.live:
                self.set_msg("restart is demo-only")
            elif not self.demo.running:
                self.demo = DemoState()
                self.frozen = False
                self.frozen_snapshot = None
                self.events_follow = True
                self.events_scroll = 0
                self.log_follow = True
                self.log_scroll = 0
                self.center_scroll = 0
                self.set_msg("demo restarted")
            else:
                self.set_msg("run is active — stop it before restarting")
        elif ch == ord("q"):
            if self.demo.running:
                if self.quit_armed_at and now - self.quit_armed_at < 2.0:
                    return True
                self.quit_armed_at = now
                self.set_msg("press q again to quit TUI — stops the run and heckler-agent on the phone")
            else:
                return True
        elif ch == curses.KEY_BTAB:
            self._cycle_focus(forward=False)
        elif ch in (curses.KEY_UP, curses.KEY_DOWN, curses.KEY_PPAGE, curses.KEY_NPAGE,
                    curses.KEY_HOME, curses.KEY_END, ord("g"), ord("G")):
            self._handle_scroll(ch)
        return False

    def _toggle_data_mode(self, on: bool) -> None:
        self.data_mode = bool(on)
        if self.data_mode:
            self.data_scroll = 0
            self.data_max_scroll = 0
            if self.alldata_poller is not None:
                self.alldata_poller.set_enabled(True)
                self.alldata_poller.force_refresh()
            self.set_msg("ALL DATA mode — host · adb · phone · agent · plugin  (\\ or Esc returns)")
        else:
            if self.alldata_poller is not None:
                self.alldata_poller.set_enabled(False)
            self.set_msg("dashboard")

    def _handle_data_mode_key(self, ch: int, now: float) -> bool:
        if ch in (ord("\\"), 27):
            self._toggle_data_mode(False)
            return False
        if ch == ord("r"):
            if self.alldata_poller is not None:
                self.alldata_poller.force_refresh()
                self.set_msg("refreshing all data …")
            else:
                self.set_msg("ALL DATA mode: host/adb/phone collection needs live mode")
            return False
        if ch == ord("?"):
            self.show_help = True
            return False
        page = max(5, self.view_h - 8)
        max_scroll = max(0, getattr(self, "data_max_scroll", 0))
        if ch == curses.KEY_UP:
            self.data_scroll = max(0, self.data_scroll - 1)
        elif ch == curses.KEY_DOWN:
            self.data_scroll = min(max_scroll, self.data_scroll + 1)
        elif ch == curses.KEY_PPAGE:
            self.data_scroll = max(0, self.data_scroll - page)
        elif ch == curses.KEY_NPAGE:
            self.data_scroll = min(max_scroll, self.data_scroll + page)
        elif ch in (curses.KEY_HOME, ord("g")):
            self.data_scroll = 0
        elif ch in (curses.KEY_END, ord("G")):
            self.data_scroll = max_scroll
        elif ch == ord("q"):
            self.set_msg("ALL DATA mode — press \\ or Esc to return to the dashboard")
        else:
            self.set_msg("ALL DATA mode — \\ or Esc back · ↑↓ PgUp/PgDn Home/End scroll · r refresh")
        return False

    def _cycle_focus(self, forward: bool = True) -> None:
        order = ["status", "analysis", "events"]
        try:
            i = order.index(self.focus)
        except ValueError:
            i = 0
        self.focus = order[(i + (1 if forward else -1)) % len(order)]
        self.set_msg(f"focus: {self.focus}")

    def _handle_scroll(self, ch: int) -> None:
        page = 10
        wide = self.view_w >= 190 and self.view_h >= 60
        if wide:
            top_h, middle_h, bottom_h, left_w, right_w, events_h, gaps_h = pane_wide_sizes(self.view_w, self.view_h)
            analysis_h = middle_h
        else:
            top_h, bottom_h, _control_w, left_w, analysis_h, events_h, _gaps_h = pane_sizes(self.view_w, self.view_h)
        if self.focus == "status":
            wrapped = build_status_lines(self.demo, status_log_width(self.view_w)) if self.view_w >= MIN_W and self.view_h >= MIN_H else []
            max_scroll = max(0, len(wrapped) - (top_h - 2))
            if ch == curses.KEY_UP:
                self.log_follow = False
                self.log_scroll = min(max_scroll, self.log_scroll + 1)
            elif ch == curses.KEY_DOWN:
                self.log_scroll = max(0, self.log_scroll - 1)
                if self.log_scroll == 0:
                    self.log_follow = True
            elif ch == curses.KEY_PPAGE:
                self.log_follow = False
                self.log_scroll = min(max_scroll, self.log_scroll + page)
            elif ch == curses.KEY_NPAGE:
                self.log_scroll = max(0, self.log_scroll - page)
                if self.log_scroll == 0:
                    self.log_follow = True
            elif ch in (curses.KEY_HOME, ord("g")):
                self.log_follow = False
                self.log_scroll = max_scroll
            elif ch in (curses.KEY_END, ord("G")):
                self.log_follow = True
                self.log_scroll = 0
        elif self.focus == "analysis":
            if wide:
                content_h = 0
            elif self.view_w >= MIN_W and self.view_h >= MIN_H:
                if self.probe_view and self.demo.is_live:
                    content_h = len(build_probe_lines(self.demo, left_w - 2))
                else:
                    content_h = len(build_analysis_lines(self.demo, left_w - 2))
            else:
                content_h = 0
            max_scroll = max(0, content_h - (analysis_h - 2))
            if ch == curses.KEY_UP:
                self.center_scroll = max(0, self.center_scroll - 1)
            elif ch == curses.KEY_DOWN:
                self.center_scroll = min(max_scroll, self.center_scroll + 1)
            elif ch == curses.KEY_PPAGE:
                self.center_scroll = max(0, self.center_scroll - page)
            elif ch == curses.KEY_NPAGE:
                self.center_scroll = min(max_scroll, self.center_scroll + page)
            elif ch in (curses.KEY_HOME, ord("g")):
                self.center_scroll = 0
            elif ch in (curses.KEY_END, ord("G")):
                self.center_scroll = max_scroll
        elif self.focus == "events":
            head, rows = build_events_lines(self.demo, left_w - 2) if self.view_w >= MIN_W and self.view_h >= MIN_H else ([], [])
            body_cap = max(1, (events_h - 2) - len(head))
            max_scroll = max(0, len(rows) - body_cap)
            if ch == curses.KEY_UP:
                self.events_follow = False
                self.events_scroll = min(max_scroll, self.events_scroll + 1)
            elif ch == curses.KEY_DOWN:
                self.events_scroll = max(0, self.events_scroll - 1)
                if self.events_scroll == 0:
                    self.events_follow = True
            elif ch == curses.KEY_PPAGE:
                self.events_follow = False
                self.events_scroll = min(max_scroll, self.events_scroll + page)
            elif ch == curses.KEY_NPAGE:
                self.events_scroll = max(0, self.events_scroll - page)
                if self.events_scroll == 0:
                    self.events_follow = True
            elif ch in (curses.KEY_HOME, ord("g")):
                self.events_follow = False
                self.events_scroll = max_scroll
            elif ch in (curses.KEY_END, ord("G")):
                self.events_follow = True
                self.events_scroll = 0

    def _handle_command_key(self, ch: int) -> None:
        if ch in (10, 13, curses.KEY_ENTER):
            text = self.command_text.strip()
            self.command_mode = False
            self.command_text = ""
            if text:
                self.history.append(text)
                self._hist_pos = len(self.history)
                self._run_command(text)
        elif ch == 27:  # Esc
            self.command_mode = False
            self.command_text = ""
            self.set_msg("command cancelled")
        elif ch in (127, 8, curses.KEY_BACKSPACE):
            self.command_text = self.command_text[:-1]
        elif ch == curses.KEY_UP:
            if self.history:
                self._hist_pos = max(0, self._hist_pos - 1)
                self.command_text = self.history[self._hist_pos]
        elif ch == curses.KEY_DOWN:
            if self.history:
                self._hist_pos = min(len(self.history), self._hist_pos + 1)
                self.command_text = "" if self._hist_pos >= len(self.history) else self.history[self._hist_pos]
        elif 32 <= ch < 127:
            self.command_text += chr(ch)

    def _run_command(self, text: str) -> None:
        parts = text.split(maxsplit=1)
        cmd = parts[0].lower()
        arg = parts[1] if len(parts) > 1 else ""
        demo = self.demo
        if self.live:
            if cmd in ("tap", "undo", "stop", "audio_stop", "audio_continue", "delete_last", "delete", "undo_event"):
                wire = "delete_last" if cmd in ("delete", "undo_event") else cmd
                extras = {"source": "tui"} if wire in ("tap", "audio_stop", "audio_continue") else None
                r = self._agent_cmd(wire, extras)
                self.set_msg(f"{wire} → {r}")
                return
            if cmd in ("start", "start_auto", "auto", "start_auto_churn", "auto_churn", "start_auto_with_churn"):
                toks = [t.lower() for t in arg.split()]
                force = "force" in toks
                with_churn = cmd in ("start_auto_churn", "auto_churn", "start_auto_with_churn") or "churn" in toks or "with_churn" in toks
                if not force:
                    err = self._preflight_error(self._estimate_auto_seconds())
                    if err:
                        demo.add_log("WARN", "host", f"start_auto blocked by preflight: {err}")
                        self.set_msg(f"start blocked: {err} — use 'start_auto force' or 'start_auto_churn force' to override")
                        return
                self._set_run_churn(with_churn)
                self.set_msg(f"start_auto{' (with app churn)' if with_churn else ' (no app churn)'}{' (plugin-less)' if self.audio_mode() == 'pluginless' else ''} → {self._agent_start('start_auto')} (profile)")
                return
            if cmd in ("start_manual", "manual"):
                if arg.strip().lower() != "force":
                    err = self._preflight_error(None)
                    if err:
                        demo.add_log("WARN", "host", f"start_manual blocked by preflight: {err}")
                        self.set_msg(f"start blocked: {err} — use 'start_manual force' to override")
                        return
                self.run_churn_override = None
                self.set_msg(f"start_manual{' (plugin-less)' if self.audio_mode() == 'pluginless' else ''} → {self._agent_start('start_manual')}")
                return
            if cmd in ("content", "track"):
                toks = arg.split(maxsplit=1)
                kind = toks[0].lower() if toks else ""
                label = toks[1].strip() if len(toks) > 1 else ""
                if kind in ("music", "tone", "file", "other", "unknown"):
                    self.content_kind = kind
                    self.content_label = label
                    self.content_uri = ""
                    self.content_path = ""
                    self.content_mime = ""
                    self.content_title = ""
                    auto_now = ""
                    if kind == "tone":
                        try:
                            remote = self._ensure_tone_file()
                            if not label:
                                label = (f"{TONE_FREQ_HZ:.0f} Hz sine test tone, "
                                         f"{TONE_SECONDS:.0f} s loop ({remote})")
                            self.content_label = label
                            res = self._start_tone_playback()
                            self.set_msg(f"content = tone · {label} — {res or 'play it looped in the target app'}")
                        except Exception as e:
                            self.set_msg(f"tone file failed: {e}")
                        return
                    if kind == "file":
                        try:
                            meta = self._resolve_media_file(label)
                        except Exception as e:
                            self.set_msg(f"file resolve failed: {e}")
                            return
                        self.content_uri = meta["uri"]
                        self.content_path = meta["path"]
                        self.content_mime = meta["mime"]
                        self.content_title = meta["title"] or meta["displayName"]
                        self.content_label = meta["displayName"]
                        res = self._start_file_playback()
                        dur_s = int(meta["durationMs"] / 1000)
                        self.set_msg(f"content = file · {meta['displayName']} ({dur_s}s) — {res}")
                        return
                    if not label:
                        t = str(getattr(demo, "active_audio_title", "") or "").strip()
                        a = str(getattr(demo, "active_audio_artist", "") or "").strip()
                        if t:
                            auto_now = t + (f" — {a}" if a else "")
                    self.set_msg(f"content = {kind} · {label or auto_now or '(label auto from now playing)'}")
                else:
                    self.set_msg("usage: content music|tone|file|other|unknown [label|query] (empty label = auto from now playing)")
                return
            if cmd in ("trace", "perfetto"):
                a = arg.strip().lower()
                if a in ("on", "off"):
                    self.perfetto_enabled = (a == "on")
                elif a not in ("", "status"):
                    self.set_msg("usage: trace on|off|status")
                    return
                state_txt = "on (sched + audio, moved into run dir after the run)" if self.perfetto_enabled else "off"
                extra = f" · last: {self.perfetto_result}" if self.perfetto_result else ""
                self.set_msg(f"perfetto trace {state_txt}{extra}")
                return
            if cmd in ("preflight", "check"):
                err = self._preflight_error(self._estimate_auto_seconds())
                self.set_msg(("preflight OK" if not err else f"preflight FAIL: {err}"))
                return
            if cmd in ("prepare", "plugin"):
                pcmd = "prepare"
                if cmd == "plugin":
                    a = arg.strip().lower()
                    pcmd = a if a in ("prepare", "play", "background_off") else "prepare"
                self.set_msg(f"plugin {pcmd} → {self._plugin_cmd(pcmd)}")
                return
            if cmd in ("churn", "app_churn"):
                self.set_msg(self.toggle_churn())
                return
            if cmd in ("capture", "objective", "gapcapture", "gap_capture"):
                a = arg.strip().lower()
                if a in ("on", "off"):
                    self.set_msg(self.set_capture(a == "on"))
                else:
                    self.set_msg(self.toggle_capture())
                return
            if cmd in ("monitor_cpu", "monitor_mem", "monitor_memory"):
                self.set_msg(self.toggle_monitor_load("cpu" if cmd == "monitor_cpu" else "memory"))
                return
            if cmd in ("agent", "agent_toggle"):
                self.set_msg(self.toggle_agent())
                return
            if cmd in ("pause", "resume", "restart"):
                self.set_msg(f"{cmd} is demo-only")
                return
        if cmd == "tap":
            demo.tap()
            self.set_msg("cutout logged (simulated)")
        elif cmd == "undo":
            self.set_msg("last cutout undone" if demo.undo() else "nothing to undo")
        elif cmd in ("delete_last", "delete", "undo_event"):
            self.set_msg(demo.delete_last_event())
        elif cmd == "stop":
            demo.stop_run("user_stop")
            self.set_msg("run stopped")
        elif cmd == "note":
            if arg.strip():
                demo.add_note(arg)
                self.set_msg("note added")
            else:
                self.set_msg("usage: note <text>")
        elif cmd == "pause":
            demo.paused = True
            self.set_msg("demo paused")
        elif cmd == "resume":
            demo.paused = False
            self.set_msg("demo resumed")
        elif cmd == "freeze":
            self.frozen = True
            self.frozen_snapshot = copy.deepcopy(demo)
            self.set_msg("view frozen (demo continues)")
        elif cmd == "unfreeze":
            self.frozen = False
            self.frozen_snapshot = None
            self.set_msg("view unfrozen")
        elif cmd == "follow":
            self.log_follow = True
            self.log_scroll = 0
            self.set_msg("status log following")
        elif cmd == "clear":
            demo.log = [LogEntry(demo.elapsed, "INFO", "host", "status log cleared (demo)")]
            self.set_msg("status log cleared")
        elif cmd == "restart":
            if demo.running:
                self.set_msg("run is active — stop it before restarting")
            else:
                self.demo = DemoState()
                self.frozen = False
                self.frozen_snapshot = None
                self.events_follow = True
                self.events_scroll = 0
                self.log_follow = True
                self.log_scroll = 0
                self.center_scroll = 0
                self.set_msg("demo restarted")
        elif cmd == "help":
            self.show_help = True
        elif cmd == "quit":
            self.set_msg("use q (twice while running) to leave the TUI")
        else:
            self.set_msg(f"unknown command '{cmd}' — try 'help'")


# ---------------------------------------------------------------------------
# snapshot / entry point
# ---------------------------------------------------------------------------

def print_snapshot(demo: DemoState, width: int, height: int) -> None:
    frame = compose_frame(demo, width, height)
    for row in frame:
        print("".join(s.text for s in row))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="heckler-tui — live agent dashboard (or --demo with fictitious data)")
    parser.add_argument("--demo", action="store_true", help="run the interactive demo with invented data")
    parser.add_argument("--live", "--agent", dest="live", action="store_true",
                        help="connect to heckler-agent (default interactive mode)")
    parser.add_argument("--transport", choices=["auto", "local", "ssh"], default=None,
                        help="adb transport: local = adb on this machine, ssh = adb on the iMac (auto picks local if adb exists locally)")
    parser.add_argument("--host", default=None,
                        help=f"ssh host where adb and the phone live (default {DEFAULT_HOST})")
    parser.add_argument("--serial", default=None,
                        help="optional adb serial when several devices are attached")
    parser.add_argument("--adb-path", default=None, help="explicit adb binary path for local transport")
    parser.add_argument("--config", default=None,
                        help="config file path (default ~/.config/heckler/config.json)")
    parser.add_argument("--snapshot", action="store_true", help="print a static demo preview and exit")
    parser.add_argument("--key-test", action="store_true", help="open the key repeat test panel immediately")
    parser.add_argument("--width", type=int, default=220, help="snapshot width in columns (default 220)")
    parser.add_argument("--height", type=int, default=70, help="snapshot height in rows (default 70)")
    args = parser.parse_args(argv)

    if args.snapshot:
        print_snapshot(DemoState(), args.width, args.height)
        return 0

    cfg = load_config(args.config)
    transport = args.transport if args.transport is not None else str(cfg.get("transport") or "auto")
    host = args.host if args.host is not None else (
        os.environ.get("HECKLER_SSH_HOST") or str(cfg.get("host") or DEFAULT_HOST)
    )
    serial = args.serial if args.serial is not None else (
        os.environ.get("HECKLER_ADB_SERIAL") if os.environ.get("HECKLER_ADB_SERIAL") is not None
        else str(cfg.get("serial") or "")
    )
    adb_path = args.adb_path if args.adb_path is not None else str(cfg.get("adb_path") or "")

    auto_args = build_auto_args(cfg.get("auto") or {})

    live_mode = args.live or not (args.demo or args.key_test)
    try:
        if live_mode:
            backend = make_backend(transport, host, serial, adb_path)
            backend.plugin_package = str(cfg.get("plugin_package") or "")
            run_curses(DemoState(), start_key_test=args.key_test, backend=backend,
                       auto_args=auto_args, auto_profile=cfg.get("auto") or {},
                       churn_config=cfg.get("app_churn") or {})
        else:
            run_curses(DemoState(), start_key_test=args.key_test)
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
