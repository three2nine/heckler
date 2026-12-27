#!/usr/bin/env python3
"""Cross-run / cross-app comparison for heckler reports.

Reads report.json files from a local directory tree (default: ./runs) or pulls them from the
phone over adb (--adb), groups runs by protocol fingerprint, and prints one table per protocol
with the comparison metrics: gap count, total gap ms, longest gap, gaps/min, taps, threshold per
stressor, conclusion, plugin availability and audio_flinger underrun delta (OS counters).

Usage:
  compare_runs.py --dir ~/heckler-runs          # local copies of report.json
  compare_runs.py --adb                         # adb shell cat runs/*/report.json
  compare_runs.py --adb --serial R7AXC0AQZCD
  compare_runs.py --adb --json                  # machine-readable rows
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

APP_NAMES = {
    "dev.stefan.nocturne": "nocturne",
    "com.aimp.player": "AIMP",
    "org.videolan.vlc": "VLC",
    "com.android.chrome": "Chrome",
    "com.google.android.youtube": "YouTube",
    "com.github.anrimian.musicplayer": "MusicPlayer",
    "com.bose.bosemusic": "Bose",
    "com.futo.platformplayer": "PlatformPlayer",
}

REMOTE_RUNS = "/sdcard/Android/data/dev.stefan.heckler/files/runs"


def app_name(pkg: str) -> str:
    if not pkg:
        return "unknown"
    short = APP_NAMES.get(pkg)
    if short:
        return short
    if pkg.startswith("plugin:"):
        name = pkg.split(":", 1)[1]
        return APP_NAMES.get(f"dev.stefan.{name}", name)
    return pkg.split(".")[-1] if "." in pkg else pkg


def plugin_app(r: dict) -> str:
    pt = r.get("pluginTelemetry") or {}
    if not pt.get("available"):
        return ""
    for s in pt.get("sources") or []:
        src = str(s.get("source") or "")
        if src:
            return src
    return ""


def fmt_num(v, digits: int = 1) -> str:
    try:
        f = float(v)
    except Exception:
        return "—"
    if digits == 0:
        return f"{f:.0f}"
    return f"{f:.{digits}f}".rstrip("0").rstrip(".")


def threshold_text(summary: dict) -> str:
    parts = []
    for t in summary.get("thresholds") or []:
        stressor = str(t.get("stressor") or "?")
        lvl = t.get("thresholdLevel")
        if isinstance(lvl, (int, float)):
            lvl_txt = f"{fmt_num(lvl)}%"
        elif isinstance(lvl, str) and lvl:
            lvl_txt = lvl
        else:
            lvl_txt = "none"
        basis = str(t.get("basis") or "none")
        if lvl_txt == "none" and basis == "none":
            continue
        suffix = f" [{basis}]" if basis != "none" else ""
        parts.append(f"{stressor} {lvl_txt}{suffix}")
    return "; ".join(parts) if parts else "—"


def protocol_fallback(r: dict) -> tuple[str, str]:
    cfg = ((r.get("config") or {}).get("auto")) or {}
    if not cfg:
        return "manual", "manual session"
    profile = (
        f"stressors={'+'.join(sorted(cfg.get('enabledStressors') or []))} "
        f"baseline={cfg.get('baselineSec')}s ramp={fmt_num(cfg.get('rampSec'))}s "
        f"dwell={cfg.get('dwellSec')}s hold={cfg.get('stairHoldSec')}s soak={cfg.get('soakSec')}s "
        f"budget={cfg.get('budgetMin')}min screen={fmt_num(cfg.get('screeningLevel'))}% "
        f"levels={'/'.join(fmt_num(x) for x in (cfg.get('stairLevels') or []))} "
        f"confirm={cfg.get('confirmHits')} sham={'on' if cfg.get('shamEnabled') else 'off'}"
    )
    pid = hashlib.sha1(profile.encode("utf-8")).hexdigest()[:8]
    return pid, profile


def row_from_report(r: dict) -> dict:
    run_id = str(r.get("runId") or "")
    rc = r.get("runContext") or {}
    summary = r.get("summary") or {}
    concl = r.get("conclusion") or {}
    pt = r.get("pluginTelemetry") or {}
    osc = r.get("osCounters") or {}
    p_app = plugin_app(r)
    target_pkg = str(rc.get("targetApp") or "")
    if not target_pkg and p_app:
        name = p_app.split(":", 1)[-1]
        target_pkg = f"dev.stefan.{name}" if p_app.startswith("plugin:") else p_app
    content_kind = str(rc.get("contentKind") or "") or ("plugin" if p_app else "unknown")
    content_label = str(rc.get("contentLabel") or "")
    if not content_label and pt.get("available"):
        for s in pt.get("sources") or []:
            lab = (s.get("labelsLast") or {}).get("title") or ""
            if lab:
                content_label = str(lab)
                break
    plugin_ok = bool(pt.get("available"))
    if plugin_ok and target_pkg:
        short = target_pkg.rsplit(".", 1)[-1]
        srcs = [str(x.get("source") or "") for x in (pt.get("sources") or [])]
        plugin_ok = any(src in (f"plugin:{short}", target_pkg) for src in srcs)
    content_changed = bool(
        osc.get("contentChanged")
        or summary.get("contentChanged")
        or len(osc.get("mediaTitleChanges") or []) > 1
    )
    protocol_id = str(summary.get("protocolId") or "")
    protocol_profile = str(summary.get("protocolProfile") or "")
    if not protocol_id:
        protocol_id, protocol_profile = protocol_fallback(r)
    af_partial = osc.get("afPartialDelta") if osc.get("available") else None
    af_empty = osc.get("afEmptyDelta") if osc.get("available") else None
    if af_partial is None and af_empty is None:
        af_txt = "—"
    else:
        af_txt = f"+{int(af_partial or 0)}/+{int(af_empty or 0)}"
    return {
        "runId": run_id,
        "finishedAt": str(r.get("finishedAtIso") or ""),
        "mode": str(r.get("mode") or ""),
        "app": str(rc.get("targetApp") or target_pkg or "unknown"),
        "appName": app_name(str(rc.get("targetApp") or target_pkg or "")),
        "contentKind": content_kind,
        "contentLabel": content_label,
        "protocolId": protocol_id,
        "protocolProfile": protocol_profile,
        "gaps": int(summary.get("gapCount") or 0),
        "gapTotalMs": int(summary.get("gapTotalMs") or 0),
        "gapLongestMs": int(summary.get("gapLongestMs") or 0),
        "gapsPerMin": float(summary.get("gapsPerMin") or 0.0),
        "taps": int(summary.get("taps") or 0),
        "clicks": int(summary.get("clickCount") or 0),
        "threshold": threshold_text(summary),
        "contentChanged": content_changed,
        "verdict": str(concl.get("label") or ("manual_session" if r.get("mode") == "manual" else "?")),
        "pluginAvailable": plugin_ok,
        "afUnderrun": af_txt,
        "afPartialDelta": af_partial,
        "afEmptyDelta": af_empty,
        "captureState": str(summary.get("captureState") or rc.get("captureState") or ""),
    }


def local_reports(root: Path) -> list[dict]:
    files: list[Path] = []
    if root.is_file():
        files = [root]
    elif root.exists():
        run_files = sorted(root.glob("runs/*/report.json"))
        root_file = root / "report.json"
        files = run_files if run_files else ([root_file] if root_file.exists() else [])
        if not files:
            files = sorted(root.rglob("report.json"))
    seen: dict[str, dict] = {}
    for f in files:
        try:
            r = json.loads(f.read_text())
        except Exception as e:
            print(f"skip {f}: {e}", file=sys.stderr)
            continue
        rid = str(r.get("runId") or f.parent.name)
        # prefer the immutable runs/<id>/ copy and the newest finish time
        prev = seen.get(rid)
        if prev is None or (r.get("finishedAtWallMs") or 0) >= (prev.get("finishedAtWallMs") or 0):
            seen[rid] = r
    return list(seen.values())


def adb_reports(serial: str) -> list[dict]:
    adb = ["adb"] + (["-s", serial] if serial else [])
    try:
        ls = subprocess.run(adb + ["shell", "ls", REMOTE_RUNS], capture_output=True, text=True, timeout=15)
    except FileNotFoundError:
        print("adb not found in PATH (run on the host that holds the phone, e.g. the iMac)", file=sys.stderr)
        return []
    ids = [x.strip() for x in (ls.stdout or "").splitlines() if re.match(r"^\d{8}-\d{6}(-\d+)?$", x.strip())]
    reports = []
    for rid in sorted(ids):
        p = subprocess.run(adb + ["shell", "cat", f"{REMOTE_RUNS}/{rid}/report.json"], capture_output=True, text=True, timeout=15)
        try:
            r = json.loads(p.stdout or "")
        except Exception:
            # older runs without a runs/<id> copy: fall back to the latest root report only once
            continue
        r.setdefault("runId", rid)
        reports.append(r)
    if not reports:
        p = subprocess.run(adb + ["shell", "cat", "/sdcard/Android/data/dev.stefan.heckler/files/report.json"],
                           capture_output=True, text=True, timeout=15)
        try:
            reports = [json.loads(p.stdout or "")]
        except Exception:
            reports = []
    return reports


def trunc(s: str, n: int) -> str:
    s = " ".join(str(s or "").split())
    return s if len(s) <= n else s[: max(1, n - 1)] + "…"


def print_table(rows: list[dict]) -> None:
    groups: dict[str, list[dict]] = {}
    for r in rows:
        groups.setdefault(r["protocolId"], []).append(r)
    for pid, grp in sorted(groups.items(), key=lambda kv: (-len(kv[1]), kv[0])):
        grp.sort(key=lambda r: (r["appName"].lower(), r["finishedAt"] or r["runId"]))
        print(f"\n== protocol {pid} · {len(grp)} run(s) ==")
        print(f"   {trunc(grp[0]['protocolProfile'], 160)}")
        cols = [
            ("run", 19), ("app", 16), ("content", 22), ("gaps", 5), ("ms", 7), ("long", 6),
            ("/min", 5), ("taps", 4), ("clk", 4), ("afΔ", 8), ("plugin", 7), ("verdict", 16), ("threshold", 28),
        ]
        header = "  ".join(f"{name:<{w}}" for name, w in cols)
        print(header)
        print("-" * min(len(header), 160))
        for r in grp:
            content = f"{r['contentKind']}: {r['contentLabel']}" if r["contentLabel"] else r["contentKind"]
            if r.get("contentChanged"):
                content = "⚠ " + content
            vals = [
                trunc(r["runId"], 19), trunc(r["appName"], 16), trunc(content, 24), str(r["gaps"]),
                str(r["gapTotalMs"]), str(r["gapLongestMs"]), fmt_num(r["gapsPerMin"], 1),
                str(r["taps"]), str(r.get("clicks", 0)), r["afUnderrun"], "yes" if r["pluginAvailable"] else "n/a",
                r["verdict"], r["threshold"],
            ]
            print("  ".join(f"{v:<{cols[i][1]}}" for i, v in enumerate(vals)))
        # per-app aggregate within this protocol
        print("  -- per app (same protocol) --")
        by_app: dict[str, list[dict]] = {}
        for r in grp:
            by_app.setdefault(r["appName"], []).append(r)
        for app, rs in sorted(by_app.items()):
            n = len(rs)
            mean_pm = sum(x["gapsPerMin"] for x in rs) / n
            mean_ms = sum(x["gapTotalMs"] for x in rs) / n
            max_long = max(x["gapLongestMs"] for x in rs)
            worst = "; ".join(sorted({x["verdict"] for x in rs}))
            print(f"     {app:<16} n={n}  gaps/min mean {mean_pm:6.1f}  gap ms mean {mean_ms:7.0f}  longest {max_long:5d} ms  verdict: {worst}")
        changed = [r["runId"] for r in grp if r.get("contentChanged")]
        if changed:
            print(f"  ⚠ content changed mid-run (title changed; results not comparable): {', '.join(changed)}")


def suite_run_status(root: Path) -> tuple[set[str], set[str]]:
    """Read suite-*.json files in root: (valid_run_ids, invalid_run_ids)."""
    valid: set[str] = set()
    invalid: set[str] = set()
    if not root.exists() or not root.is_dir():
        return valid, invalid
    for f in sorted(root.glob("suite-*.json")):
        try:
            d = json.loads(f.read_text())
        except Exception:
            continue
        for r in d.get("results") or []:
            rid = str(r.get("runId") or "")
            if not rid:
                continue
            if r.get("valid"):
                valid.add(rid)
                invalid.discard(rid)
            elif r.get("type") == "auto":
                invalid.add(rid)
    invalid -= valid
    return valid, invalid


def main() -> int:
    ap = argparse.ArgumentParser(description="Compare heckler runs per app and protocol")
    src = ap.add_mutually_exclusive_group()
    src.add_argument("--dir", type=Path, help="local directory with report.json files or runs/<id>/report.json")
    src.add_argument("--adb", action="store_true", help="read run reports from the phone via adb")
    ap.add_argument("--serial", default=os.environ.get("HECKLER_ADB_SERIAL", ""), help="adb serial (with --adb)")
    ap.add_argument("--json", action="store_true", help="print rows as JSON instead of tables")
    args = ap.parse_args()
    if args.adb:
        reports = adb_reports(args.serial)
    else:
        root = args.dir or Path.cwd()
        reports = local_reports(root)
    if not reports:
        print("no reports found", file=sys.stderr)
        return 1
    skipped_invalid = 0
    if not args.adb:
        root = args.dir or Path.cwd()
        valid_ids, invalid_ids = suite_run_status(root if root.is_dir() else root.parent)
        if invalid_ids:
            before_n = len(reports)
            reports = [r for r in reports if str(r.get("runId") or "") not in invalid_ids]
            skipped_invalid = before_n - len(reports)
    rows = [row_from_report(r) for r in reports]
    if skipped_invalid and not args.json:
        print(f"note: skipped {skipped_invalid} run(s) marked invalid by heckler-suite")
    if args.json:
        print(json.dumps(rows, indent=1))
    else:
        print_table(rows)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
