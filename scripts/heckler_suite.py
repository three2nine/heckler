#!/usr/bin/env python3
"""heckler-suite: autonomous test-plan orchestrator for heckler.

Runs named test routines (built-in library or a JSON plan) unattended over adb:
pause/start content, capture/OS counters/optional Perfetto trace, auto protocol run, wait for
finish, pull artifacts into <out>/runs/<runId>/, quality-gate invalid runs (content changed,
silent capture, missing plugin, trace coverage), retry bounded, run cross-layer gap analysis and
print a consolidated result table. The output directory can be fed to heckler-compare --dir.

Usage:
  heckler-suite --list
  heckler-suite --plan plan.json [--out DIR] [--tui PATH]
Plan format:
  {"name": "overnight", "routines": [
     {"routine": "detector-selftest", "duration": 66},
     {"routine": "tone-threshold", "apps": ["com.aimp.player", "dev.stefan.nocturne"], "repeats": 3},
     {"routine": "tone-deep", "apps": ["dev.stefan.nocturne"], "repeats": 1, "trace": true},
     {"routine": "ruhe-defect4", "apps": ["com.aimp.player"], "repeats": 2, "trace": false}
  ]}
Any routine field can be overridden per entry; an inline {"type": "auto", ...} routine is also allowed.
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

NAVY = ""
ALL_APPS = [
    "dev.stefan.nocturne",
    "com.aimp.player",
    "com.github.anrimian.musicplayer",
    "org.videolan.vlc",
]
AUTO_PROFILE = {
    "enabled": True, "modules": "cpu", "budget_min": 2, "baseline": 10, "dwell": 10,
    "stair_hold": 5, "soak": 10, "screening": 30, "ramp": 1, "confirm": 2, "sham": False,
}
BUILTIN_ROUTINES = {
    "detector-selftest": {
        "type": "selftest", "app": "dev.stefan.nocturne", "duration": 66, "repeats": 1,
        "description": "calibration tone (2/5/10/20/40/100/300 ms silences), monitor mode, validates detector",
    },
    "tone-threshold": {
        "type": "auto", "apps": ALL_APPS, "content": "tone", "repeats": 3, "trace": False,
        "max_retries": 1, "description": "440 Hz tone, CPU staircase protocol, detect threshold per app",
    },
    "tone-deep": {
        "type": "auto", "apps": ALL_APPS, "content": "tone", "repeats": 1, "trace": True,
        "max_retries": 1, "description": "440 Hz tone with Perfetto trace + cross-layer gap analysis",
    },
    "ruhe-defect4": {
        "type": "auto", "apps": ALL_APPS, "content": "file ruhe/defect 4", "repeats": 3, "trace": False,
        "max_retries": 1, "description": "real ambient track (Ruhe/Defect 4) under the same CPU protocol",
    },
    "smoke": {
        "type": "auto", "apps": ["dev.stefan.nocturne"], "content": "tone", "repeats": 1, "trace": False,
        "max_retries": 0, "description": "single quick auto run on Nocturne (plugin) for validation",
    },
}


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
            return ht, c
    raise SystemExit("heckler_tui.py not found (pass --tui PATH)")


def resolve_entry(entry: dict) -> dict:
    base = {}
    if "routine" in entry:
        name = entry["routine"]
        if name not in BUILTIN_ROUTINES:
            raise SystemExit(f"unknown routine '{name}'")
        base = dict(BUILTIN_ROUTINES[name])
        base["routine"] = name
    base.update({k: v for k, v in entry.items() if k != "routine"})
    base.setdefault("routine", base.get("type", "auto"))
    return base


class Suite:
    def __init__(self, out_dir: Path, ht, tui_path: str) -> None:
        self.out = out_dir
        self.runs_dir = out_dir / "runs"
        self.runs_dir.mkdir(parents=True, exist_ok=True)
        self.ht = ht
        self.tui_path = tui_path
        self.backend = ht.SshAdbBackend()
        self.results: list[dict] = []
        self.nocturne_baseline = self.nocturne_health()
        if self.nocturne_baseline:
            print(f"health baseline: {len(self.nocturne_baseline)} existing Nocturne crash/ANR dropbox entr(y/ies) ignored", flush=True)
        # Keep the phone screen awake for the whole unattended suite: VLC (and some players) pause
        # when the screen times out, which otherwise makes later runs invalid ("media output silent").
        try:
            res = self.backend.broadcast("keep_awake_on", timeout=6.0)
            print(f"keep awake: {res}", flush=True)
        except Exception as e:
            print(f"keep awake failed: {e}", flush=True)

    # ---- helpers -------------------------------------------------------
    def finish(self) -> None:
        try:
            self.backend.broadcast("keep_awake_off", timeout=6.0)
        except Exception:
            pass
        self.pause_all()

    def pause_all(self) -> None:
        try:
            self.backend.shell(["input", "keyevent", "KEYCODE_MEDIA_PAUSE"], timeout=5.0)
        except Exception:
            pass
        time.sleep(1.0)

    def pull_file(self, run_id: str, name: str, local: Path) -> bool:
        remote = f"/sdcard/Android/data/dev.stefan.heckler/files/runs/{run_id}/{name}"
        tmp = f"/tmp/hk_suite_{run_id}_{name}"
        r = subprocess.run(["ssh", "stefan@10.0.1.9",
                            f"source ~/dev/toolchain/env.sh >/dev/null 2>&1; adb -s R7AXC0AQZCD shell cat {remote} > {tmp}"],
                           capture_output=True, text=True, timeout=60)
        if r.returncode != 0:
            return False
        r = subprocess.run(["scp", "-q", f"stefan@10.0.1.9:{tmp}", str(local)], capture_output=True, text=True, timeout=60)
        return r.returncode == 0 and local.is_file() and local.stat().st_size > 0

    def pull_trace(self, run_id: str, dest: Path) -> bool:
        tmp = f"/tmp/hk_suite_{run_id}.pftrace"
        remote = f"/sdcard/Android/data/dev.stefan.heckler/files/runs/{run_id}/perfetto.pftrace"
        r = subprocess.run(["ssh", "stefan@10.0.1.9",
                            f"source ~/dev/toolchain/env.sh >/dev/null 2>&1; adb -s R7AXC0AQZCD pull {remote} {tmp} >/dev/null 2>&1"],
                           capture_output=True, text=True, timeout=300)
        if r.returncode != 0:
            return False
        r = subprocess.run(["scp", "-q", f"stefan@10.0.1.9:{tmp}", str(dest)], capture_output=True, text=True, timeout=300)
        return r.returncode == 0 and dest.is_file() and dest.stat().st_size > 0

    def analyzer(self, run_dir: Path) -> dict:
        script = Path(__file__).resolve().parent / "analyze_run.py"
        if not script.is_file():
            script = Path(os.path.expanduser("~/.local/bin/heckler-analyze"))
        if not script.is_file():
            return {}
        r = subprocess.run([sys.executable, str(script), str(run_dir), "--json"],
                           capture_output=True, text=True, timeout=300)
        try:
            return json.loads(r.stdout)
        except Exception:
            return {"error": (r.stderr or r.stdout)[-300:]}

    def nocturne_health(self) -> set:
        """Return {(timestamp, tag, packageVersion)} for Nocturne crash/ANR dropbox entries."""
        cmd = ("for tag in data_app_crash data_app_anr data_app_native_crash; do "
               "dumpsys dropbox --print $tag 2>/dev/null; done")
        try:
            out = self.backend.shell(["sh", "-c", cmd], timeout=25.0)
        except Exception:
            return set()
        entries = set()
        lines = (out or "").splitlines()
        cur = None
        for ln in lines:
            m = re.match(r"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (data_app_\w+) \(([^)]*)\)", ln)
            if m:
                cur = [m.group(1), m.group(2), ""]
                continue
            if cur is not None:
                pm = re.match(r"^Process: (\S+)", ln)
                if pm:
                    if pm.group(1) == "dev.stefan.nocturne":
                        entries.add((cur[0], cur[1], ""))
                    cur = None
                    continue
                pk = re.match(r"^Package: (\S+ v\d+ \([^)]*\))", ln)
                if pk:
                    cur[2] = pk.group(1)
        # include version from Package line by rescanning keyed entries
        if entries:
            keys = {(e[0], e[1]) for e in entries}
            cur_key = None
            for ln in lines:
                m = re.match(r"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (data_app_\w+) \(([^)]*)\)", ln)
                if m:
                    cur_key = (m.group(1), m.group(2))
                    continue
                if cur_key in keys:
                    pk = re.search(r"\bv\d+ \([^)]*\)", ln)
                    if ln.startswith("Package: ") and pk:
                        entries.discard((cur_key[0], cur_key[1], ""))
                        entries.add((cur_key[0], cur_key[1], pk.group(0)))
                        cur_key = None
        return entries

    # ---- runners -------------------------------------------------------
    def run_selftest(self, entry: dict) -> dict:
        ht = self.ht
        dur = float(entry.get("duration", 66))
        app = entry.get("app", "dev.stefan.nocturne")
        script = Path(__file__).resolve().parent / "detector_selftest.py"
        if not script.is_file():
            script = Path(os.path.expanduser("~/.local/bin/heckler-selftest"))
        cmd = [sys.executable, str(script), "--duration", str(dur), "--app", app]
        if self.tui_path:
            cmd += ["--tui", self.tui_path]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=dur + 180)
        passed = r.returncode == 0 and "PASS:" in (r.stdout or "")
        tail = "\n".join((r.stdout or "").strip().splitlines()[-8:])
        return {"ok": passed, "valid": passed, "output": tail, "invalidReasons": [] if passed else ["selftest failed"]}

    def run_auto_once(self, app: str, entry: dict) -> dict:
        ht = self.ht
        backend = self.backend
        content = str(entry.get("content", "tone")).strip()
        content_cmd = "content tone" if content == "tone" else ("content " + content if content.startswith("file ") else f"content {content}")
        is_plugin_app = app == "dev.stefan.nocturne"
        trace_on = bool(entry.get("trace", False))
        self.pause_all()
        demo = ht.DemoState()
        demo.is_live = True; demo.phone_connected = True; demo.agent_running = True; demo.safety_ok = True
        demo.audio_music_active = True; demo.audio_volume_music = 8
        demo.active_audio_pkg = app
        demo.audio_mode = "plugin" if is_plugin_app else "pluginless"
        if is_plugin_app:
            try:
                backend.shell(["am", "start", "-n", "dev.stefan.nocturne/.MainActivity"], timeout=8.0)
            except Exception:
                pass
            time.sleep(2.5)
            print("    plugin prepare:", backend.plugin_control("prepare"), flush=True)
            time.sleep(2.0)
        appstate = ht.AppState(demo, backend=backend)
        appstate.live = True
        profile = dict(AUTO_PROFILE)
        if isinstance(entry.get("profile"), dict):
            profile.update(entry["profile"])
        appstate.auto_args = ht.build_auto_args(profile)
        appstate._probe_metrics = lambda: ("nocturne", {"playReady": 1, "ready": 1, "underruns": 0, "bufferMs": 50000}, 0.2)
        if trace_on:
            appstate._run_command("trace on")
        appstate._run_command(content_cmd)
        print("    content:", appstate.message, flush=True)
        time.sleep(2.0)
        ai = backend.active_audio_app()
        if ai.get("package"):
            demo.active_audio_pkg = str(ai["package"])
            demo.active_audio_title = str(ai.get("title") or "")
            demo.active_audio_artist = str(ai.get("subtitle") or "")
            demo.active_audio_playing = True
        os_poller = ht.OsCounterPoller(backend, lambda: bool(demo.running), interval=2.5)
        os_poller.start()
        appstate._run_command("start_auto force")
        deadline = time.time() + 25
        run_id = ""; started = False
        while time.time() < deadline:
            try:
                st = backend.snapshot().get("state") or {}
            except Exception:
                time.sleep(1); continue
            demo.running = bool(st.get("running"))
            if demo.running:
                started = True; run_id = str(st.get("runId") or ""); break
            time.sleep(0.7)
        if not started:
            os_poller.stop()
            return {"ok": False, "valid": False, "invalidReasons": ["run did not start"], "contentMsg": appstate.message}
        demo.run_id = run_id
        prev = False
        appstate.sync_perfetto(True, prev); prev = True
        t0 = time.time(); timed_out = True
        while time.time() - t0 < 300:
            try:
                st = backend.snapshot().get("state") or {}
            except Exception:
                time.sleep(1); continue
            demo.running = bool(st.get("running"))
            if not demo.running:
                timed_out = False; break
            time.sleep(2)
        appstate.sync_perfetto(False, prev)
        os_poller.stop()
        time.sleep(4.5)
        if timed_out:
            try:
                backend.broadcast("stop", timeout=5.0)
            except Exception:
                pass
        rdir = self.runs_dir / run_id
        rdir.mkdir(parents=True, exist_ok=True)
        if not self.pull_file(run_id, "report.json", rdir / "report.json"):
            return {"ok": False, "runId": run_id, "valid": False, "invalidReasons": ["report.json pull failed"]}
        self.pull_file(run_id, "probes.jsonl", rdir / "probes.jsonl")
        self.pull_file(run_id, "os_counters.jsonl", rdir / "os_counters.jsonl")
        self.pull_file(run_id, "report.txt", rdir / "report.txt")
        r = json.load(open(rdir / "report.json"))
        s = r.get("summary") or {}
        c = r.get("conclusion") or {}
        rc = r.get("runContext") or {}
        pt = r.get("pluginTelemetry") or {}
        osc = r.get("osCounters") or {}
        gaps = int(s.get("gapCount") or 0)
        invalid: list[str] = []
        if rc.get("targetApp") != app:
            invalid.append(f"targetApp mismatch ({rc.get('targetApp')})")
        if s.get("contentChanged") or osc.get("contentChanged"):
            invalid.append("content changed mid-run")
        cap = str(rc.get("captureState") or s.get("captureState") or "")
        if not cap.startswith("listening") or "silent" in cap:
            invalid.append(f"capture not clean ({cap})")
        if is_plugin_app and not pt.get("available"):
            invalid.append("plugin telemetry missing for plugin app")
        rec = {
            "type": "auto", "app": app, "runId": run_id, "finishedAfterS": round(time.time() - t0),
            "contentKind": rc.get("contentKind"), "contentLabel": rc.get("contentLabel"),
            "gaps": gaps, "microGaps": int(s.get("microGapCount") or 0),
            "gapTotalMs": s.get("gapTotalMs"), "gapLongestMs": s.get("gapLongestMs"),
            "gapsPerMin": s.get("gapsPerMin"), "verdict": c.get("label"),
            "threshold": [f"{t.get('stressor')} {t.get('thresholdLevel')} [{t.get('basis')}]"
                          for t in (s.get("thresholds") or []) if t.get("thresholdLevel") is not None],
            "pluginAvailable": bool(pt.get("available")),
            "protocolId": s.get("protocolId"), "detector": (r.get("gapDetector") or {}).get("version"),
            "contentChanged": bool(s.get("contentChanged") or osc.get("contentChanged")),
            "invalidReasons": invalid, "valid": len(invalid) == 0, "ok": True,
            "runDir": str(rdir),
        }
        new_crashes = sorted(self.nocturne_health() - self.nocturne_baseline)
        if new_crashes:
            rec["nocturneCrashAnr"] = [f"{a} {b} {c}".strip() for a, b, c in new_crashes]
            if app == "dev.stefan.nocturne":
                rec["invalidReasons"].append("Nocturne crash/ANR recorded during suite")
                rec["valid"] = False
        need_trace = trace_on or bool(entry.get("analyze", False)) or (gaps > 0 and trace_on)
        if need_trace and (self.pull_trace(run_id, rdir / "perfetto.pftrace") or (rdir / "perfetto.pftrace").is_file()):
            an = self.analyzer(rdir)
            rec["analysis"] = {
                "traceCoverageOk": an.get("traceCoverageOk"),
                "hints": [r2.get("hint") for r2 in (an.get("results") or [])],
                "traceSpanS": an.get("traceSpanS"),
            }
            if trace_on and an and not an.get("traceCoverageOk"):
                rec["invalidReasons"].append("trace coverage incomplete")
                rec["valid"] = False
        elif trace_on:
            rec["invalidReasons"].append("trace missing")
            rec["valid"] = False
        return rec

    # ---- routine driver ------------------------------------------------
    def run_routine(self, entry: dict) -> None:
        name = str(entry.get("routine") or entry.get("type") or "routine")
        rtype = str(entry.get("type") or "auto")
        repeats = int(entry.get("repeats", 1))
        print(f"\n=== routine '{name}' ({rtype}) repeats={repeats} ===", flush=True)
        if rtype == "selftest":
            for i in range(repeats):
                print(f"  selftest {i+1}/{repeats} duration={entry.get('duration')}s", flush=True)
                t0 = time.time()
                res = self.run_selftest(entry)
                res.update({"routine": name, "target": entry.get("app"), "type": "selftest", "i": i + 1, "elapsedS": round(time.time() - t0)})
                self.results.append(res)
                print(f"  -> selftest {'PASS' if res.get('ok') else 'FAIL'} ({res['elapsedS']}s)", flush=True)
            return
        apps = entry.get("apps") or ([entry["app"]] if entry.get("app") else [])
        if not apps:
            print("  ! routine has no apps, skipping", flush=True)
            return
        retries = int(entry.get("max_retries", 1))
        for app in apps:
            for i in range(repeats):
                attempt = 0
                while True:
                    print(f"  {app} run {i+1}/{repeats}" + (f" retry {attempt}" if attempt else ""), flush=True)
                    t0 = time.time()
                    res = self.run_auto_once(app, entry)
                    res.update({"routine": name, "target": app, "i": i + 1, "attempt": attempt,
                                "elapsedS": round(time.time() - t0), "trace": bool(entry.get("trace", False))})
                    if res.get("valid") or attempt >= retries:
                        self.results.append(res)
                        break
                    print("    invalid:", "; ".join(res.get("invalidReasons") or []), "→ retry", flush=True)
                    self.results.append({**res, "retried": True})
                    attempt += 1
                    time.sleep(2.0)
                tag = "VALID" if res.get("valid") else "INVALID (" + "; ".join(res.get("invalidReasons") or []) + ")"
                print(f"  -> {res.get('runId')} gaps={res.get('gaps')} micro={res.get('microGaps')} ms={res.get('gapTotalMs')} "
                      f"verdict={res.get('verdict')} thr={res.get('threshold')} {tag}", flush=True)
                if res.get("analysis"):
                    print(f"     trace span {res['analysis'].get('traceSpanS')}s coverage={res['analysis'].get('traceCoverageOk')} hints={res['analysis'].get('hints')}", flush=True)

    def save(self, plan_name: str) -> Path:
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
        out = self.out / f"suite-{plan_name}-{stamp}.json"
        payload = {"plan": plan_name, "finishedAt": datetime.now().isoformat(timespec="seconds"),
                   "outDir": str(self.out), "results": self.results}
        out.write_text(json.dumps(payload, indent=1, ensure_ascii=False))
        return out

    def print_summary(self) -> None:
        print("\n===== SUITE SUMMARY =====")
        for r in self.results:
            if r.get("type") == "selftest":
                print(f"  selftest             {'PASS' if r.get('ok') else 'FAIL'}  ({r.get('elapsedS')}s)")
                continue
            tag = "valid" if r.get("valid") else "INVALID"
            an = r.get("analysis") or {}
            hints = ",".join(str(h) for h in (an.get("hints") or []) if h) or "-"
            print(f"  {str(r.get('routine'))[:18]:<18} {str(r.get('target')).split('.')[-1]:<14} {r.get('runId','')} "
                  f"gaps={r.get('gaps')} micro={r.get('microGaps')} ms={r.get('gapTotalMs')} verdict={r.get('verdict')} "
                  f"thr={r.get('threshold')} hint={hints} {tag}")
            if not r.get("valid"):
                print("      reasons:", "; ".join(r.get("invalidReasons") or []))
        new_crashes = sorted(self.nocturne_health() - self.nocturne_baseline)
        print(f"  Nocturne crash/ANR dropbox since baseline: {len(new_crashes)}" +
              (" — " + "; ".join(f"{a} {b} {c}".strip() for a, b, c in new_crashes) if new_crashes else ""))
        valid = [r for r in self.results if r.get("type") != "selftest" and r.get("valid")]
        print(f"  totals: {len(valid)} valid auto runs, "
              f"{len([r for r in self.results if r.get('type') != 'selftest' and not r.get('valid')])} invalid, "
              f"{len([r for r in self.results if r.get('type') == 'selftest' and r.get('ok')])} selftest pass")


def main() -> int:
    ap = argparse.ArgumentParser(description="heckler-suite autonomous test-plan orchestrator")
    ap.add_argument("--plan", help="JSON plan file")
    ap.add_argument("--out", default="", help="output directory (default ~/heckler-suite/<plan>-<timestamp>)")
    ap.add_argument("--tui", default="", help="path to heckler_tui.py")
    ap.add_argument("--list", action="store_true", help="list built-in routines and exit")
    args = ap.parse_args()
    if args.list:
        for k, v in BUILTIN_ROUTINES.items():
            print(f"{k:<18} {v.get('description','')}")
            print(f"{'':<18} apps={len(v.get('apps', []))} content={v.get('content','-')} repeats={v.get('repeats')} trace={v.get('trace', '-')}")
        return 0
    if not args.plan:
        ap.error("--plan required (or use --list)")
    plan = json.load(open(args.plan))
    name = str(plan.get("name") or Path(args.plan).stem)
    out = Path(args.out) if args.out else Path.home() / "heckler-suite" / f"{name}-{datetime.now().strftime('%Y%m%d-%H%M%S')}"
    out.mkdir(parents=True, exist_ok=True)
    ht, tui_path = load_tui(args.tui)
    suite = Suite(out, ht, tui_path)
    print(f"heckler-suite plan '{name}' · out {out}", flush=True)
    for entry in plan.get("routines") or []:
        try:
            suite.run_routine(resolve_entry(entry))
        except KeyboardInterrupt:
            print("\ninterrupted by user", flush=True)
            break
        except Exception as e:
            print(f"  ! routine failed: {type(e).__name__}: {e}", flush=True)
            suite.results.append({"routine": entry.get("routine", "?"), "type": "error", "valid": False,
                                  "invalidReasons": [f"{type(e).__name__}: {e}"]})
        suite.save(name)
    suite.print_summary()
    saved = suite.save(name)
    print(f"\nresults: {saved}")
    print(f"compare: heckler-compare --dir {out}")
    try:
        suite.finish()
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
