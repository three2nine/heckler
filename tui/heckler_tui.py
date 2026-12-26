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
import math
import random
import sys
import textwrap
import time
from dataclasses import dataclass, field

# ---------------------------------------------------------------------------
# constants / helpers
# ---------------------------------------------------------------------------

MIN_W, MIN_H = 104, 28
SPARK = "▁▂▃▄▅▆▇█"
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


def fmt_time_dec(sec: float) -> str:
    sec = max(0.0, sec)
    m = int(sec) // 60
    s = sec - m * 60
    return f"{m:02d}:{s:04.1f}"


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
class GapRec:
    t: float
    duration_ms: int
    min_dbfs: float
    phase: str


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
        self.device = "Galaxy A05s (sim) · Android 14 · 8c · 3.6 GB"
        self.agent = "heckler-agent 1.2.0-draft (mock adb)"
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

        self.log: list[LogEntry] = []
        self._seed_log()

        # telemetry histories (last ~30 s at 2 samples/s)
        self.cpu_hist: list[float] = []
        self.mem_hist: list[float] = []
        self.zone_hist: list[float] = []
        self.dbfs_hist: list[float] = []
        self.beat_hist: list[float] = []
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

        self.cpu_hist.append(self.cpu_now)
        self.mem_hist.append(float(self.mem_now))
        self.zone_hist.append(self.zone_now)
        self.dbfs_hist.append(self.dbfs_now)
        for arr in (self.cpu_hist, self.mem_hist, self.zone_hist, self.dbfs_hist, self.beat_hist):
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
        self.add_log("EVENT", "host", f"cutout #{eid} logged (simulated tap) · {self.stress_text()} · phase: {self.phase_title}")

    def undo(self) -> bool:
        for ev in reversed(self.events):
            if not ev.undone:
                ev.undone = True
                self.add_log("INFO", "host", f"undo last cutout → event #{ev.id} marked undone")
                return True
        return False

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
# layout: frame = list of rows, each row = list of Seg
# ---------------------------------------------------------------------------

def make_box(title: str, lines: list[list[Seg]], width: int, height: int,
             focused: bool = False, badge: str = "") -> list[list[Seg]]:
    bstyle = "accent" if focused else "line"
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
        Seg("╭", bstyle), Seg(core, "title"), Seg("─" * fill_n, bstyle),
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


def wrap_log_line(entry: LogEntry, width: int) -> list[Seg]:
    prefix = f"{fmt_time_dec(entry.t)}  {entry.level:<5} {entry.source:<7} "
    text = prefix + entry.text
    style = LEVEL_STYLE.get(entry.level, "default")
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


def build_center_lines(demo: DemoState, inner_w: int) -> list[list[Seg]]:
    out: list[list[Seg]] = []
    w = max(40, inner_w)

    def section(title: str, note: str = "") -> None:
        segs = [Seg(title, "title")]
        if note:
            segs.append(Seg("  " + note, "dim"))
        out.append(segs)

    # --- live telemetry -----------------------------------------------------
    section("LIVE TELEMETRY", "1 Hz telemetry · 1 Hz probe (demo values)")

    # label 13 + spark + 2 + value 13 + detail <= 36 at the 160-col target
    spark_w = max(6, min(24, w - 64))

    def metric_row(label: str, values: list[float], value: str, detail: str,
                   vstyle: str = "default", sstyle: str = "accent") -> None:
        row: list[Seg] = [Seg(f"{label:<12} ", "dim")]
        row += sparkline(values, spark_w, sstyle)
        row += [Seg("  "), Seg(f"{value:<12} ", vstyle), Seg(detail, "dim")]
        out.append(row)

    cpu_style = "warn" if demo.cpu_now > 85 else "default"
    metric_row("CPU (app)", demo.cpu_hist, f"{demo.cpu_now:.0f} %",
               f"freq {demo.freq_now:.0f}% · {1 if demo.intensities.get('cpu', 0) > 1 else 0} worker",
               cpu_style, "accent")

    mem_style = "warn" if demo.mem_now < 600 else "default"
    metric_row("MemAvailable", demo.mem_hist, f"{demo.mem_now} MB",
               "floor 450 · swap 1.3/2.0 GB",
               mem_style, "magenta")

    zone_style = "warn" if demo.zone_now >= 76 else "default"
    metric_row("SoC zone", demo.zone_hist, f"{demo.zone_now:.1f}°C",
               f"limit 80 · batt {demo.batt_now:.1f}°C {demo.batt_pct}%",
               zone_style, "warn" if demo.zone_now >= 70 else "accent")

    gap_txt = "gap active" if demo.gap_active else "no gap"
    last_gap = f"last {demo.gaps[-1].duration_ms} ms @ {fmt_time_dec(demo.gaps[-1].t)}" if demo.gaps else "no gaps yet"
    metric_row("App audio", demo.dbfs_hist, f"{demo.dbfs_now:.1f} dBFS",
               f"{gap_txt} · {last_gap}",
               "warn" if demo.gap_active else "default", "good")

    beat_style = "warn" if demo.probe_last > 1.05 else "good"
    metric_row("Probe beat", [v * 10.0 for v in demo.beat_hist], f"{demo.probe_last:.2f} s",
               f"max {demo.probe_max:.2f} s · buf {demo.probe_buffer:.0f}% · ur {demo.probe_underruns}",
               beat_style, beat_style)

    metric_row("Storage", [], f"{demo.storage_free_mb / 1024:.1f} GB free",
               f"io w {demo.io_w:.1f} / r {demo.io_r:.1f} MB",
               "default", "accent")

    out.append([])

    # --- thresholds ---------------------------------------------------------
    section("THRESHOLDS", "levels 30-100% · confirm 2 · cells = hits/trials")
    hdr = [Seg(f"{'stressor':<9}", "dim")]
    for lvl in ("30", "50", "70", "85", "100"):
        hdr.append(Seg(f"{lvl:>5} ", "dim"))
    hdr.append(Seg("outcome", "dim"))
    out.append(hdr)
    for row in demo.thresholds:
        line = [Seg(f"{DISPLAY[row.stressor]:<9}", "default")]
        for i in range(5):
            if i < len(row.trials) and row.trials[i] > 0:
                cell = f"{row.hits[i]}/{row.trials[i]}"
                if row.hits[i] > 0:
                    cstyle = "good" if row.confirmed and row.hits[i] >= 2 else "warn"
                else:
                    cstyle = "default"
            else:
                cell = "—"
                cstyle = "dim"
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
    section("COMBINATIONS")
    if not demo.combos:
        out.append([Seg("none yet — queued after staircases (fallback: max tested level)", "dim")])
    else:
        for label, cut, detail in demo.combos:
            st = "bad" if cut else "good"
            out.append([Seg(label, "default"), Seg("  " + detail, st)])

    out.append([])

    # --- events & gaps ------------------------------------------------------
    max_ev = 14 if len(out) + 2 < 46 else 8
    section("CUTOUT EVENTS", f"{len(demo.active_events)} active / {len(demo.events)} total")
    if w >= 76:
        stress_w = 9
        phase_w = min(38, max(18, w - 21 - stress_w - 24))
        attr_w = max(16, w - 21 - phase_w - 1 - stress_w - 2)
        out.append([Seg(f"{'#':>2}  {'time':<8} {'src':<7} {f'step':<{phase_w}} {f'stress':<{stress_w}} attribution", "dim")])
        cont_indent = " " * (21 + phase_w + 1 + stress_w + 1)
        for ev in demo.events[-max_ev:]:
            base = "dim" if ev.undone else "default"
            stress_short = ev.stress.replace("memory", "mem").replace("storage", "sto")
            attr = ev.attribution + ("  [undone]" if ev.undone else "")
            attr_lines = textwrap.wrap(attr, width=attr_w, break_long_words=True) or [""]
            out.append([
                Seg(f"{ev.id:>2}  ", "dim" if ev.undone else "accent"),
                Seg(f"{fmt_time_dec(ev.t):<8} ", base),
                Seg(f"{ev.source[:7]:<7} ", "dim" if ev.undone else "good"),
                Seg(f"{ev.phase[:phase_w]:<{phase_w}} ", base),
                Seg(f"{stress_short[:stress_w]:<{stress_w}} ", "dim" if ev.undone else "warn"),
                Seg(attr_lines[0], base),
            ])
            for extra in attr_lines[1:]:
                out.append([Seg(cont_indent, "dim"), Seg(extra, base)])
    else:
        phase_w = max(12, w - 24)
        for ev in demo.events[-max_ev:]:
            base = "dim" if ev.undone else "default"
            stress_short = ev.stress.replace("memory", "mem").replace("storage", "sto")
            out.append([
                Seg(f"{ev.id:>2}  ", "dim" if ev.undone else "accent"),
                Seg(f"{fmt_time_dec(ev.t):<8} ", base),
                Seg(f"{ev.source[:7]:<7} ", "dim" if ev.undone else "good"),
                Seg(f"{ev.phase[:phase_w]:<{phase_w}} ", base),
                Seg(stress_short, "dim" if ev.undone else "warn"),
            ])
            out.append([
                Seg("     → ", "dim"),
                Seg(ev.attribution + ("  [undone]" if ev.undone else ""), base),
            ])
    if not demo.events:
        out.append([Seg("no cutouts reported", "dim")])

    out.append([])
    section("OBJECTIVE GAPS", f"{len(demo.gaps)} detected")
    if not demo.gaps:
        out.append([Seg("none detected", "dim")])
    for g in demo.gaps[-8:]:
        out.append([
            Seg(f"{fmt_time_dec(g.t)}  ", "dim"),
            Seg(f"{g.duration_ms:>4} ms  ", "warn"),
            Seg(f"min {g.min_dbfs:.1f} dBFS  ", "dim"),
            Seg(g.phase, "default"),
        ])

    out.append([])
    section("READOUT", "provisional, derived from the current trial table")
    confirmed = [r for r in demo.thresholds if r.confirmed]
    running = [r for r in demo.thresholds if not r.confirmed and "in progress" in r.outcome]
    parts: list[Seg] = []
    if confirmed:
        parts.append(Seg("reproducible: " + ", ".join(f"{DISPLAY[r.stressor]} {r.outcome.split(' at ')[1].split(' (')[0]}" for r in confirmed) + "   ", "good"))
    if running:
        parts.append(Seg("in progress: " + ", ".join(DISPLAY[r.stressor] for r in running) + "   ", "accent"))
    parts.append(Seg(f"objective gaps: {len(demo.gaps)} ({demo.gaps[-1].duration_ms} ms last)   " if demo.gaps else "objective gaps: 0   ", "warn" if demo.gaps else "dim"))
    parts.append(Seg(f"tap events: {len(demo.active_events)} active / {len(demo.events)} total", "dim"))
    out.append(parts)
    return out


def build_control_lines(demo: DemoState, inner_w: int, *, command_mode: bool, command_text: str,
                        message: str, frozen: bool, stop_armed: bool,
                        history: list[str] | None = None) -> list[list[Seg]]:
    out: list[list[Seg]] = []

    def key(k: str, desc: str, style: str = "default") -> None:
        out.append([Seg(f"  {k:<10}", "key"), Seg(desc, style)])

    def head(t: str) -> None:
        out.append([Seg(t, "title")])

    head("RUN")
    if demo.running:
        key("space", "report cutout")
        key("u", "undo last cutout")
        key("s", "stop run" + (" — press s again!" if stop_armed else " (2 taps)"),
            "warn" if stop_armed else "default")
    else:
        key("r", "restart demo", "accent")
        out.append([Seg("  run finished: " + (demo.finish_reason or "stopped"), "dim")])
    key("p", "pause / resume demo" + (" [paused]" if demo.paused else ""))
    key("f", "freeze view" + (" [frozen]" if frozen else ""))
    key("t", "key repeat test")
    key("n", "add note (command)")
    key(":", "command line")
    out.append([])
    head("VIEW")
    key("tab", "switch pane focus")
    key("↑ ↓", "scroll focused pane")
    key("pgup/pgdn", "page scroll")
    key("g / G", "top / follow end")
    key("?", "all keys")
    key("q", "quit TUI" + (" (2 taps)" if demo.running else ""))
    out.append([])
    head("COMMAND")
    if command_mode:
        out.append([Seg("> ", "accent"), Seg(command_text + "▌", "default")])
    else:
        out.append([Seg("> ", "dim"), Seg("press : or / to type a command", "dim")])
    if message:
        out.append([Seg(message[:max(8, inner_w)], "warn")])
    else:
        out.append([Seg("", "dim")])
    out.append([])
    head("UP NEXT")
    if demo.running and demo.step_idx + 1 < len(demo.steps):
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
    head("HISTORY")
    if history:
        for h in history[-3:]:
            out.append([Seg("  : ", "dim"), Seg(h[:max(10, inner_w - 4)], "dim")])
    else:
        out.append([Seg("  no commands yet", "dim")])
    out.append([])
    head("STATUS")
    state = "running" if demo.running else ("finished" if demo.finished else "idle")
    out.append([Seg("  state: ", "dim"), Seg(state, "good" if demo.running else "warn")])
    out.append([Seg("  button: ", "dim"), Seg("overlay (sim)", "default")])
    out.append([Seg("  capture: ", "dim"), Seg("listening", "good")])
    out.append([Seg("  link: ", "dim"), Seg("mock adb bridge", "default")])
    return out


def build_header(demo: DemoState, width: int, frozen: bool) -> list[list[Seg]]:
    # row 1 — identity bar
    demo_badge = "DEMO DATA — FICTITIOUS"
    left = " heckler-tui 0.1.0-draft"
    mid = f"  ·  {demo_badge}  ·  {demo.agent}"
    right = f"  ·  {demo.device}"
    row1 = pad_segments([Seg(left + mid + right, "bar")], width, "bar")

    # row 2 — run / phase summary
    state = "AUTO" if demo.running else ("FINISHED" if demo.finished else "IDLE")
    if demo.running:
        phase = demo.phase_title
        hold = demo.step.hold
        dwell = min(demo.step_elapsed, hold)
        timing = f"dwell {dwell:.0f}/{hold:.0f} s"
    else:
        phase = "session complete"
        timing = demo.finish_reason or "stopped"
    parts = [
        ("", " "),
        (state, "good" if demo.running else "warn"),
        ("  run ", "dim"), (demo.run_id, "default"),
        ("  │  ", "line"), (phase, "title"),
        ("  │  ", "line"), (timing, "default"),
        ("  │  elapsed ", "dim"), (fmt_time(demo.elapsed), "default"),
        (" / ", "dim"), (fmt_time(demo.budget_s), "default"),
        ("  │  cutouts ", "dim"), (str(len(demo.active_events)), "good"),
        ("  │  gaps ", "dim"), (str(len(demo.gaps)), "warn" if demo.gaps else "dim"),
        ("  │  seed ", "dim"), ("4242", "default"),
        ("  │  buttons ", "dim"), ("cutout + stop overlay", "default"),
    ]
    if demo.paused:
        parts.append(("  │  PAUSED", "warn"))
    if frozen:
        parts.append(("  │  VIEW FROZEN", "warn"))
    row2 = pad_segments([Seg(t, s) for t, s in parts], width)

    # row 3 — vitals strip
    safety = "safety OK"
    vital = [
        (" SoC ", "dim"), (f"{demo.zone_now:.1f}°C", "warn" if demo.zone_now >= 76 else "default"),
        (" (limit 80)  │  batt ", "dim"), (f"{demo.batt_now:.1f}°C {demo.batt_pct}%", "default"),
        ("  │  MemAvailable ", "dim"), (f"{demo.mem_now} MB", "warn" if demo.mem_now < 600 else "default"),
        ("  │  app CPU ", "dim"), (f"{demo.cpu_now:.0f}%", "default"),
        ("  │  audio ", "dim"), (f"{demo.dbfs_now:.1f} dBFS", "default"),
        ("  │  capture ", "dim"), ("listening", "good"),
        ("  │  probe ", "dim"),
        (f"{demo.probe_last:.2f} s", "warn" if demo.probe_last > 1.05 else "good"),
        ("  │  ", "line"), (safety, "good"),
    ]
    row3 = pad_segments([Seg(t, s) for t, s in vital], width)
    return [row1, row2, row3]


def pane_sizes(width: int, height: int) -> tuple[int, int, int, int]:
    """Return (top_h, bottom_h, analysis_w, control_w).

    Target 200x70: header 3 rows, top status event stream 200x17,
    bottom row analysis 150x50 left and control 50x50 right.
    """
    body_h = height - 3  # three header rows
    top_h = max(8, min(20, int(round(body_h * 0.26))))
    top_h = min(top_h, max(8, body_h - 9))
    bottom_h = body_h - top_h
    control_w = max(38, min(54, int(round(width * 0.25))))
    analysis_w = width - control_w
    return top_h, bottom_h, analysis_w, control_w


def compose_frame(demo: DemoState, width: int, height: int, *,
                  focus: str = "status", log_follow: bool = True, log_scroll: int = 0,
                  center_scroll: int = 0, command_mode: bool = False, command_text: str = "",
                  message: str = "", frozen: bool = False, stop_armed: bool = False,
                  history: list[str] | None = None) -> list[list[Seg]]:
    if width < MIN_W or height < MIN_H:
        msg = f"terminal too small — resize to at least {MIN_W} x {MIN_H} (current {width} x {height})"
        rows = [[Seg(msg, "warn")]]
        return [pad_segments(r, width) for r in rows]

    header = build_header(demo, width, frozen)
    top_h, bottom_h, analysis_w, control_w = pane_sizes(width, height)

    # --- top pane: full-width status / event stream ---
    inner_top_w = width - 2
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
    status_box = make_box("STATUS — event stream", visible_top, width, top_h,
                          focused=(focus == "status"), badge=badge_top)

    # --- bottom-left pane: analysis ---
    inner_analysis_w = analysis_w - 2
    analysis_lines = build_center_lines(demo, inner_analysis_w)
    analysis_scroll = max(0, min(center_scroll, max(0, len(analysis_lines) - (bottom_h - 2))))
    if analysis_scroll > 0:
        analysis_lines = analysis_lines[analysis_scroll:]
    badge_analysis = "scroll " + str(analysis_scroll) if analysis_scroll > 0 else ""
    analysis_box = make_box("ANALYSIS — telemetry / thresholds / events", analysis_lines,
                            analysis_w, bottom_h, focused=(focus == "analysis"), badge=badge_analysis)

    # --- bottom-right pane: control console ---
    control_lines = build_control_lines(demo, control_w - 2, command_mode=command_mode,
                                        command_text=command_text, message=message,
                                        frozen=frozen, stop_armed=stop_armed, history=history)
    control_box = make_box("CONTROL", control_lines, control_w, bottom_h,
                           focused=command_mode, badge="keys" if not command_mode else "input")

    body: list[list[Seg]] = list(status_box)
    for y in range(bottom_h):
        row = analysis_box[y] + control_box[y]
        body.append(pad_segments(row, width))
    return header + body


# ---------------------------------------------------------------------------
# curses front end
# ---------------------------------------------------------------------------

class CursesAttr:
    def __init__(self) -> None:
        self.colors = False

    def init(self) -> None:
        try:
            if curses.has_colors():
                curses.start_color()
                try:
                    curses.use_default_colors()
                except curses.error:
                    pass
                curses.init_pair(1, curses.COLOR_CYAN, -1)
                curses.init_pair(2, curses.COLOR_GREEN, -1)
                curses.init_pair(3, curses.COLOR_YELLOW, -1)
                curses.init_pair(4, curses.COLOR_RED, -1)
                curses.init_pair(5, curses.COLOR_MAGENTA, -1)
                curses.init_pair(6, curses.COLOR_WHITE, curses.COLOR_BLUE)
                self.colors = True
        except curses.error:
            self.colors = False

    def for_style(self, style: str) -> int:
        bold, dim, rev = curses.A_BOLD, curses.A_DIM, curses.A_REVERSE
        if not self.colors:
            return {
                "title": bold, "accent": bold, "good": 0, "warn": bold, "bad": bold,
                "magenta": bold, "line": dim, "dim": dim, "default": 0, "bar": rev | bold, "key": bold | rev,
            }.get(style, 0)
        return {
            "default": 0,
            "title": curses.color_pair(1) | bold,
            "accent": curses.color_pair(1),
            "good": curses.color_pair(2) | bold,
            "warn": curses.color_pair(3),
            "bad": curses.color_pair(4) | bold,
            "magenta": curses.color_pair(5),
            "line": curses.color_pair(1) | dim,
            "dim": dim,
            "bar": curses.color_pair(6) | bold,
            "key": curses.color_pair(1) | bold,
        }.get(style, 0)


HELP_SECTIONS = [
    ("RUN", [
        ("space", "report a simulated cutout at the current moment"),
        ("u", "undo the last active cutout"),
        ("s  s", "stop the run (second press within 2 s confirms)"),
        ("r", "restart the demo after it has finished"),
        ("p", "pause / resume the demo simulation"),
        ("f", "freeze / unfreeze the live view"),
        ("t", "open the key repeat test panel (hold/release space)"),
        ("n", "open the command line prefilled with 'note '"),
    ]),
    ("VIEW", [
        ("tab", "switch focus between status log and analysis"),
        ("↑ / ↓", "scroll the focused pane by one line"),
        ("pgup/pgdn", "scroll the focused pane by one page"),
        ("g / G", "jump to top / follow end (status pane)"),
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


def run_curses(demo: DemoState, start_key_test: bool = False) -> None:
    def _main(stdscr: curses.window) -> None:
        curses.curs_set(0)
        stdscr.keypad(True)
        stdscr.timeout(120)
        attrs = CursesAttr()
        attrs.init()

        app = AppState(demo)
        if start_key_test:
            app.key_test_active = True
        last = time.monotonic()
        last_draw = 0.0

        while True:
            now = time.monotonic()
            dt = min(0.5, max(0.0, now - last))
            last = now
            if not app.frozen:
                app.demo.advance(dt)

            height, width = stdscr.getmaxyx()
            app.view_w, app.view_h = width, height
            if width >= MIN_W and height >= MIN_H:
                display_demo = app.frozen_snapshot if (app.frozen and app.frozen_snapshot) else app.demo
                frame = compose_frame(
                    display_demo, width, height,
                    focus=app.focus, log_follow=app.log_follow, log_scroll=app.log_scroll,
                    center_scroll=app.center_scroll,
                    command_mode=app.command_mode, command_text=app.command_text,
                    message=app.message, frozen=app.frozen,
                    stop_armed=(now - app.stop_armed_at < 2.0) if app.stop_armed_at else False,
                    history=app.history,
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

            ch = stdscr.getch()
            if ch == -1:
                continue
            if app.handle_key(ch, now):
                break

    curses.wrapper(_main)


class AppState:
    def __init__(self, demo: DemoState) -> None:
        self.demo = demo
        self.focus = "status"
        self.log_follow = True
        self.log_scroll = 0
        self.center_scroll = 0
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
        self.history: list[str] = []
        self._hist_pos = 0
        self.view_w = 200
        self.view_h = 55

    def set_msg(self, text: str) -> None:
        self.message = text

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

        if ch in (ord(" "),):
            prev = self.last_space_at
            self.last_space_at = now
            if prev > 0.0 and (now - prev) < AUTO_REPEAT_GAP_S:
                # auto-repeat stream from holding the key: swallow silently
                self.suppressed_repeats += 1
                return False
            if self.demo.running:
                self.demo.tap()
                self.set_msg("cutout logged (simulated)")
            else:
                self.set_msg("run is not active")
        elif ch == ord("u"):
            if self.demo.undo():
                self.set_msg("last cutout undone")
            else:
                self.set_msg("nothing to undo")
        elif ch == ord("s"):
            if not self.demo.running:
                self.set_msg("run already stopped")
            elif self.stop_armed_at and now - self.stop_armed_at < 2.0:
                self.demo.stop_run("user_stop")
                self.stop_armed_at = 0.0
                self.set_msg("run stopped")
            else:
                self.stop_armed_at = now
                self.set_msg("press s again within 2 s to stop the run")
        elif ch == ord("p"):
            if self.demo.finished:
                self.set_msg("run finished — press r to restart demo")
            else:
                self.demo.paused = not self.demo.paused
                self.set_msg("demo paused" if self.demo.paused else "demo resumed")
        elif ch == ord("f"):
            self.frozen = not self.frozen
            if self.frozen:
                self.frozen_snapshot = copy.deepcopy(self.demo)
                self.set_msg("view frozen (demo continues)")
            else:
                self.frozen_snapshot = None
                self.set_msg("view unfrozen")
        elif ch == ord("n"):
            self.command_mode = True
            self.command_text = "note "
        elif ch in (ord(":"), ord("/")):
            self.command_mode = True
            self.command_text = ""
        elif ch == ord("\t"):
            self.focus = "analysis" if self.focus == "status" else "status"
        elif ch == ord("?"):
            self.show_help = True
        elif ch == ord("t"):
            self.key_test_active = True
            self.key_test_times = []
        elif ch == ord("r"):
            if not self.demo.running:
                self.demo = DemoState()
                self.frozen = False
                self.frozen_snapshot = None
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
                self.set_msg("agent keeps running — press q again to detach TUI")
            else:
                return True
        elif ch == curses.KEY_BTAB:
            self.focus = "analysis" if self.focus == "status" else "status"
        elif ch in (curses.KEY_UP, curses.KEY_DOWN, curses.KEY_PPAGE, curses.KEY_NPAGE,
                    curses.KEY_HOME, curses.KEY_END, ord("g"), ord("G")):
            self._handle_scroll(ch)
        return False

    def _handle_scroll(self, ch: int) -> None:
        page = 10
        top_h, bottom_h, analysis_w, _control_w = pane_sizes(self.view_w, self.view_h)
        if self.focus == "status":
            wrapped = build_status_lines(self.demo, self.view_w - 2) if self.view_w >= MIN_W and self.view_h >= MIN_H else []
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
        else:
            content_h = len(build_center_lines(self.demo, analysis_w - 2)) if self.view_w >= MIN_W and self.view_h >= MIN_H else 0
            max_scroll = max(0, content_h - (bottom_h - 2))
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
        if cmd == "tap":
            demo.tap()
            self.set_msg("cutout logged (simulated)")
        elif cmd == "undo":
            self.set_msg("last cutout undone" if demo.undo() else "nothing to undo")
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
    parser = argparse.ArgumentParser(description="heckler-tui draft (demo data, no device connection yet)")
    parser.add_argument("--demo", action="store_true", help="run the interactive demo (default)")
    parser.add_argument("--snapshot", action="store_true", help="print a static plain-text preview and exit")
    parser.add_argument("--key-test", action="store_true", help="open the key repeat test panel immediately")
    parser.add_argument("--width", type=int, default=200, help="snapshot width in columns (default 200)")
    parser.add_argument("--height", type=int, default=70, help="snapshot height in rows (default 70)")
    args = parser.parse_args(argv)

    demo = DemoState()
    if args.snapshot:
        print_snapshot(demo, args.width, args.height)
        return 0
    try:
        run_curses(demo, start_key_test=args.key_test)
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
