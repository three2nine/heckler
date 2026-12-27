#!/usr/bin/env python3
"""Cross-layer gap attribution for a heckler run directory (host-side, offline).

Inputs in <run_dir>: report.json, optional perfetto.pftrace, probes.jsonl, os_counters.jsonl.
Uses Perfetto's trace_processor_shell (auto-detected in ~/.local/share/perfetto/prebuilts or --tp)
to inspect scheduler/thread state around each objective gap and combines it with plugin telemetry
and OS counters. Prints an evidence table and a heuristic layer hint per gap:

  system_layer   audio/HAL thread starved or output thread blocked across the gap, app healthy
  app_layer      player thread stalled or plugin underrun/buffer failure at the gap
  capture_layer  heckler-capture thread starved across the gap
  unclear        no scheduling anomaly found in the trace window

The hint is evidence, not a proof; trace coverage and dropped data are reported.
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import random
import re
import shutil
import string
import subprocess
import sys

AUDIO_SYS_EXACT = ("writer", "reader")
AUDIO_SYS_PREFIX = ("AudioOut", "AudioIn", "FastMixer", "FastCapture", "AudioFlinger", "AudioHAL")
PLAYER_HINTS = ("ExoPlayer", "Playback", "MediaCodec", "AudioTrack", "player", "Player")
CAPTURE_HINTS = ("heckler-capture", "AudioRecord")


def find_tp(explicit: str = "") -> str:
    if explicit:
        return explicit
    cands = sorted(glob.glob(os.path.expanduser("~/.local/share/perfetto/prebuilts/trace_processor_shell-*")))
    if cands:
        return cands[-1]
    for name in ("trace_processor_shell", "trace_processor"):
        p = shutil.which(name)
        if p:
            return p
    raise SystemExit("trace_processor_shell not found (pass --tp PATH)")


class TP:
    def __init__(self, tp: str, trace: str) -> None:
        self.tp = tp
        self.trace = trace
        self.name = "heckler-an-" + "".join(random.choice(string.ascii_lowercase + string.digits) for _ in range(8))
        r = subprocess.run([tp, "server", "unix", "--name", self.name, "--daemonize", trace],
                           capture_output=True, text=True, timeout=120)
        if r.returncode != 0:
            raise RuntimeError(f"trace_processor server failed: {r.stderr[-300:]}")

    def q(self, sql: str) -> list[dict]:
        r = subprocess.run([self.tp, "query", "--remote", self.name, sql],
                           capture_output=True, text=True, timeout=120)
        out = r.stdout or ""
        if r.returncode != 0 and "|" not in out:
            raise RuntimeError(f"query failed: {r.stderr[-300:]}")
        lines = [ln for ln in out.splitlines() if ln.strip()]
        rows: list[dict] = []
        header = None
        for ln in lines:
            if ln.startswith("agent mode") or ln.startswith("Tip:") or ln.startswith("Scripts and") or ln.startswith("Query executed"):
                continue
            if not ln.startswith("|"):
                continue
            parts = [p.strip() for p in ln.strip().strip("|").split("|")]
            if header is None:
                header = parts
            else:
                if all(set(p) <= set("-") for p in parts):
                    continue
                rows.append(dict(zip(header, parts)))
        return rows

    def close(self) -> None:
        subprocess.run([self.tp, "server", "kill", self.name], capture_output=True, text=True, timeout=30)


def load_jsonl(path: str) -> list[dict]:
    if not os.path.isfile(path):
        return []
    out = []
    for ln in open(path, errors="replace"):
        ln = ln.strip()
        if not ln:
            continue
        try:
            out.append(json.loads(ln))
        except Exception:
            pass
    return out


def name_matches(name: str, pats) -> bool:
    low = (name or "").lower()
    return any(p.lower() in low for p in pats)


def is_audio_sys(name: str) -> bool:
    n = (name or "").strip()
    return n in AUDIO_SYS_EXACT or n.startswith(AUDIO_SYS_PREFIX)


def fmt(x) -> str:
    try:
        return f"{float(x):.1f}"
    except Exception:
        return str(x)


def main() -> int:
    ap = argparse.ArgumentParser(description="Cross-layer gap attribution for a heckler run")
    ap.add_argument("run_dir", help="local run directory with report.json (and perfetto.pftrace/probes.jsonl/os_counters.jsonl)")
    ap.add_argument("--tp", default="", help="path to trace_processor_shell")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    rd = args.run_dir
    report = json.load(open(os.path.join(rd, "report.json")))
    gaps = report.get("objectiveGaps") or []
    report_events = [e for e in (report.get("events") or []) if not e.get("undone")]
    plugins = load_jsonl(os.path.join(rd, "probes.jsonl"))
    osc = load_jsonl(os.path.join(rd, "os_counters.jsonl"))
    trace = os.path.join(rd, "perfetto.pftrace")
    tp = None
    bounds = None
    coverage_ok = True
    if os.path.isfile(trace):
        tp = TP(find_tp(args.tp), trace)
        b = tp.q("select start_ts, end_ts from trace_bounds")
        if b:
            bounds = (int(b[0]["start_ts"]), int(b[0]["end_ts"]))

    results = []
    try:
        for i, g in enumerate(gaps):
            t0_ms = int(g.get("monoStartMs") or 0)
            t1_ms = int(g.get("monoEndMs") or t0_ms)
            # report fields monoStartMs/monoEndMs are SystemClock.elapsedRealtime() ms
            g0, g1 = t0_ms * 1_000_000, t1_ms * 1_000_000
            rec = {
                "id": g.get("id", i), "tStartMs": g.get("tStartMs"), "tEndMs": g.get("tEndMs"),
                "durationMs": g.get("durationMs"), "minDbfs": g.get("minDbfs"),
                "phase": g.get("phaseKind"), "stressor": g.get("stepStressor"), "level": g.get("stepLevel"),
                "monoStartMs": t0_ms, "monoEndMs": t1_ms,
            }
            # plugin telemetry near gap
            near = [p for p in plugins if abs(int(p.get("tMs") or 0) - int(g.get("tStartMs") or 0)) <= 1500]
            if near:
                rec["pluginNear"] = {
                    "samples": len(near),
                    "playing": sorted({int(p.get("playing") or 0) for p in near}),
                    "state": sorted({str(p.get("state") or "") for p in near}),
                    "bufMinMs": min(int(p.get("bufMs") or 0) for p in near),
                    "bufMaxMs": max(int(p.get("bufMs") or 0) for p in near),
                    "underrunsMax": max(int(p.get("underruns") or 0) for p in near),
                    "sinkErrorsMax": max(int(p.get("sinkErrors") or 0) for p in near),
                    "events": [e for p in near for e in (p.get("newEvents") or [])],
                }
            nearos = [o for o in osc if abs(int(o.get("tMs") or 0) - int(g.get("tStartMs") or 0)) <= 4000]
            if nearos:
                rec["osNear"] = {
                    "samples": len(nearos),
                    "afPartial": [o.get("afPartial") for o in nearos if "afPartial" in o],
                    "afEmpty": [o.get("afEmpty") for o in nearos if "afEmpty" in o],
                    "mediaState": [o.get("mediaState") for o in nearos if o.get("mediaState")],
                    "focusApp": [o.get("focusApp") for o in nearos if o.get("focusApp")],
                }
            if not tp:
                rec["note"] = "no perfetto.pftrace in run dir"
                results.append(rec)
                continue
            if bounds and not (bounds[0] <= g0 and g1 <= bounds[1]):
                rec["coverage"] = "gap outside trace bounds (trace buffer wrapped or started too late)"
                coverage_ok = False
                results.append(rec)
                continue
            w0, w1 = g0 - 250_000_000, g1 + 250_000_000
            waits = tp.q(f"""
                select t.tid as tid, t.name as name,
                       round((ts.ts - {g0})/1e6, 1) as start_rel_ms,
                       round(ts.dur/1e6, 1) as dur_ms, ts.state as state,
                       round((min(ts.ts + ts.dur, {g1}) - max(ts.ts, {g0}))/1e6, 1) as overlap_gap_ms
                from thread_state ts join thread t using(utid)
                where ts.state in ('R', 'R+') and ts.dur >= 20000000
                  and ts.ts < {w1} and ts.ts + ts.dur > {w0}
                order by ts.dur desc limit 100
            """)
            # long non-running slices of audio output threads overlapping the gap
            stalls = tp.q(f"""
                select t.tid as tid, t.name as name, ts.state as state,
                       round((ts.ts - {g0})/1e6, 1) as start_rel_ms,
                       round(ts.dur/1e6, 1) as dur_ms,
                       round((min(ts.ts + ts.dur, {g1}) - max(ts.ts, {g0}))/1e6, 1) as overlap_gap_ms
                from thread_state ts join thread t using(utid)
                where ts.state in ('S', 'D') and ts.dur >= 30000000
                  and ts.ts < {g1} and ts.ts + ts.dur > {g0}
                  and (t.name in ('writer', 'reader') or t.name like 'AudioOut%' or t.name like 'AudioIn%'
                       or t.name like 'FastMixer%' or t.name like 'FastCapture%' or t.name like 'AudioFlinger%')
                order by overlap_gap_ms desc, ts.dur desc limit 30
            """)
            rec["runnableWaits"] = waits[:12]
            rec["audioOutputStalls"] = stalls[:12]
            # heuristic
            sys_wait = [w for w in waits if is_audio_sys(w["name"]) and float(w["dur_ms"]) >= 40.0]
            sys_stall = [s for s in stalls if float(s["overlap_gap_ms"]) >= 30.0]
            app_wait = [w for w in waits if name_matches(w["name"], PLAYER_HINTS)
                        and not is_audio_sys(w["name"])]
            cap_wait = [w for w in waits if name_matches(w["name"], CAPTURE_HINTS)
                        and float(w["dur_ms"]) >= 40.0]
            gs0 = int(g.get("tStartMs") or 0); ge0 = int(g.get("tEndMs") or gs0)
            # human reaction taps arrive ~0.3-1.2 s after the audible gap; include a generous
            # post-gap window and record the lag relative to gap start.
            taps_near = [e for e in report_events
                         if gs0 - 300 <= int(e.get("tMs") or 0) <= ge0 + 1500]
            if taps_near:
                rec["tapsNear"] = [{"tMs": e.get("tMs"), "source": e.get("source"), "phase": e.get("phaseKind"),
                                    "latencyMs": int(e.get("tMs") or 0) - gs0}
                                   for e in taps_near[:10]]
            pn = rec.get("pluginNear") or {}
            plugin_bad = bool(pn and (0 in pn.get("playing", [1]) or pn.get("underrunsMax", 0) > 0
                                      or pn.get("sinkErrorsMax", 0) > 0))
            # plugin events with timestamps inside/adjacent to the gap (underrun/sink/error/output_lost...)
            gs = int(g.get("tStartMs") or 0); ge = int(g.get("tEndMs") or gs)
            ev_near = []
            for e in (pn.get("events") or []):
                et = e.get("tMs")
                ty = str(e.get("type") or "")
                if et is None or int(et) < 0:
                    if ty in ("underrun", "sink_error", "codec_error", "player_error", "output_lost"):
                        ev_near.append(e)
                    continue
                if gs - 250 <= int(et) <= ge + 250:
                    ev_near.append(e)
            rec["pluginEventsNear"] = ev_near[:10]
            if any(str(e.get("type") or "") in ("underrun", "sink_error", "codec_error", "player_error", "output_lost")
                   for e in ev_near):
                plugin_bad = True
            app_stall = any(float(w["dur_ms"]) >= 40.0 for w in app_wait) or plugin_bad
            if sys_wait or sys_stall:
                hint = "system_layer"
            elif app_stall:
                hint = "app_layer"
            elif cap_wait:
                hint = "capture_layer"
            else:
                hint = "unclear"
            rec["hint"] = hint
            rec["evidence"] = {
                "audioInfraWait>=40ms": [f"{w['name']}(tid {w['tid']}) {w['dur_ms']}ms R @{w['start_rel_ms']}ms, overlap gap {w['overlap_gap_ms']}ms" for w in sys_wait[:5]],
                "audioOutputSleepOverlap>=30ms": [f"{s['name']}(tid {s['tid']}) {s['dur_ms']}ms S @{s['start_rel_ms']}ms, overlap gap {s['overlap_gap_ms']}ms" for s in sys_stall[:5]],
                "playerWaits>=40ms": [f"{w['name']}(tid {w['tid']}) {w['dur_ms']}ms R @{w['start_rel_ms']}ms" for w in app_wait if float(w["dur_ms"]) >= 40.0][:5],
                "pluginBad": plugin_bad,
                "pluginEventsNear": [f"{e.get('type')} t={e.get('tMs')}ms {e.get('detail')}" for e in rec.get("pluginEventsNear") or []][:5],
                "tapsNear": [f"tap t={e.get('tMs')}ms source={e.get('source')} lag={e.get('latencyMs')}ms" for e in rec.get("tapsNear") or []][:5],
                "captureWait>=40ms": [f"{w['name']}(tid {w['tid']}) {w['dur_ms']}ms R" for w in cap_wait][:5],
            }
            results.append(rec)
    finally:
        if tp:
            tp.close()

    click_list = report.get("clicks") or []
    taps = [e for e in report_events if str(e.get("source") or "") not in ("", "tone")]
    tap_click = []
    for t in taps:
        if not click_list:
            continue
        c = min(click_list, key=lambda x: abs(int(t.get("tMs") or 0) - int(x.get("tMs") or 0)))
        lag = int(t.get("tMs") or 0) - int(c.get("tMs") or 0)
        if -100 <= lag <= 1500:
            tap_click.append({"tapMs": t.get("tMs"), "clickMs": c.get("tMs"), "lagMs": lag,
                              "residual": c.get("residual")})
    summary = {
        "runId": report.get("runId"),
        "clickCount": len(click_list),
        "tapClickMatches": tap_click[:20],
        "durationMs": report.get("durationMs"),
        "gaps": len(gaps),
        "traceBounds": {"startNs": bounds[0], "endNs": bounds[1]} if bounds else None,
        "traceSpanS": round((bounds[1] - bounds[0]) / 1e9, 2) if bounds else None,
        "traceCoverageOk": bool(bounds and coverage_ok),
        "pluginAvailable": bool((report.get("pluginTelemetry") or {}).get("available")),
        "contentKind": (report.get("runContext") or {}).get("contentKind"),
        "results": results,
    }
    if args.json:
        print(json.dumps(summary, indent=1, ensure_ascii=False))
        return 0
    print(f"run {summary['runId']} · duration {summary['durationMs']} ms · content {summary['contentKind']} · gaps {summary['gaps']} · plugin {summary['pluginAvailable']}")
    if summary.get("clickCount"):
        print(f"clicks: {summary['clickCount']} · tap→click matches (0–1500 ms lag): {len(summary.get('tapClickMatches') or [])}")
    if bounds:
        print(f"trace span {summary['traceSpanS']} s · coverage ok: {summary['traceCoverageOk']}")
    elif os.path.isfile(trace) is False:
        print("trace: none")
    for r in results:
        print(f"\nGAP #{r['id']}  run t={r['tStartMs']}–{r['tEndMs']} ms  ({r['durationMs']} ms, {r['minDbfs']} dBFS)  phase {r['phase']} {r['stressor']} {r['level']}%  hint: {r.get('hint','?')}")
        if r.get("coverage"):
            print("  !", r["coverage"])
        if r.get("note"):
            print("  note:", r["note"])
        pn = r.get("pluginNear")
        if pn:
            ev = "; ".join(f"{e.get('type')}:{e.get('detail')}" for e in pn["events"][:4])
            print(f"  plugin: playing={pn['playing']} state={pn['state']} buffer {pn['bufMinMs']}–{pn['bufMaxMs']} ms underruns={pn['underrunsMax']} sinkErrors={pn['sinkErrorsMax']}" + (f" events[{ev}]" if ev else ""))
        evd = r.get("evidence")
        if evd:
            for k, vals in evd.items():
                if vals and vals is not True:
                    print(f"  {k}: " + "; ".join(vals))
            if evd.get("pluginBad"):
                print("  pluginBad: true")
        for s in r.get("audioOutputStalls") or []:
            pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
