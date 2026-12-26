# heckler

Android stress-testing companion for audio playback apps. You listen to the **target audio app**, tap the big cutout button the moment the sound breaks, and heckler isolates stressors, walks adaptive staircases, checks control steps, combines stressors near thresholds and writes a full evidence report.

Standalone, universal, non-root. Name always lowercase: **heckler**.

| | |
|---|---|
| applicationId / package | `dev.stefan.heckler` |
| label | `heckler-agent` |
| minSdk / targetSdk / compileSdk | 29 (Android 10) / 35 / 35 |
| stack | Kotlin 2.0.21, Jetpack Compose (BOM 2024.12.01), Material3, AGP 8.7.3, Gradle 8.9, JDK 21 |
| root | not required; no optional extra needs root |

## Package components

- **heckler-agent** — the Android app in `app/` (executes runs, stress modules, watchdogs, overlay buttons, gap capture, local log).
- **heckler-tui** — host-side terminal dashboard/controller in `tui/` (draft with demo data; see `tui/README.md`).
- **heckler-plugin** — optional in-app telemetry probe for your own audio app (implemented in nocturne debug builds; sends 1 Hz packets to the agent via broadcast action `dev.stefan.heckler.PROBE` with extras `source` and `payload`, included in agent `snapshot` under `probes`).

---

## Build, install, verify

All build tools live on the build host (`stefan@10.0.1.9`, iMac, existing toolchain only); the phone is attached there and controlled with `adb` from there.

```bash
# 1) remote build (rsync → imac ~/dev/build/heckler → gradle assembleDebug → copy APK to dist/)
cd ~/dev/heckler && ./scripts/build.sh assembleDebug
#    manual equivalent:
rsync -az --delete --exclude .git --exclude build --exclude app/build --exclude .gradle --exclude dist \
  ~/dev/heckler/ stefan@10.0.1.9:~/dev/build/heckler/
ssh stefan@10.0.1.9 'source ~/dev/toolchain/env.sh && cd ~/dev/build/heckler && ~/dev/toolchain/gradle-8.9/bin/gradle --console=plain assembleDebug'

# 2) install + launch on the phone (adb runs on the imac)
./scripts/adb.sh install            # or install-clean
./scripts/adb.sh launch             # force-stop + launcher intent, prints pid
./scripts/adb.sh logcat 80          # heckler / crash lines from logcat

# 3) results back on the pi5 (adb pull runs on the imac, then scp to dist/)
./scripts/adb.sh pull                      # whole files dir -> dist/device-files
./scripts/adb.sh pull 20261226-150710      # one run -> dist/run-20261226-150710
./scripts/adb.sh shot run.png              # screenshot -> run.png
# on the imac directly: adb pull /sdcard/Android/data/dev.stefan.heckler/files /tmp/heckler-files
```

`./scripts/adb.sh <anything>` runs `adb <anything>` on the imac (`./scripts/adb.sh shell "..."` runs an adb shell command).

---

## Results: adb-extractable in real time and after the run

Everything heckler produces lives in the app's external files directory (no root, no storage permission needed):

```
/sdcard/Android/data/dev.stefan.heckler/files/
  state.json          live state, rewritten ~1x/s during a run and kept after finish
                      (phase, level, next step, dwell seconds, intensities, module details,
                       last telemetry, event count/last event, thresholds, combos, safety,
                       capture state, button mode, last clipboard copy)
  telemetry.jsonl     raw telemetry, one JSON object per line, 1 Hz (appended during the run)
  events.jsonl        cutout events incl. 25 s pre-snapshot + 5 s post-snapshot (rewritten)
  report.json         latest finished run (complete report incl. event snapshots)
  report.pdf          latest report as PDF (timeline chart, tables, events, gaps, safety)
  report.txt          latest report as plain self-contained text (what "copy report" copies)
  telemetry.csv       telemetry table for spreadsheets
  events.csv          event table
  thresholds.csv      threshold table
  stress_io/          heckler's dedicated storage-io scratch directory (payload removed on stop)
  runs/<runId>/       immutable copy of every artifact of that run
```

### Query commands (real time during a run and after it)

```bash
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd state       # live state JSON (single line)
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd report      # latest report.json
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd thresholds  # per-stressor threshold estimates
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd events      # events without heavy snapshots
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd telemetry --ei n 5   # last N telemetry samples
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd ping        # -> pong

adb pull /sdcard/Android/data/dev.stefan.heckler/files/runs/<runId> ./heckler-<runId>        # whole run incl. raw jsonl
adb pull /sdcard/Android/data/dev.stefan.heckler/files/report.pdf .                          # latest PDF
```

From the pi5 without an attached phone use `./scripts/adb.sh pull [runId] [dest]` (or `ssh stefan@10.0.1.9 'source ~/dev/toolchain/env.sh; adb pull …'`).

`am broadcast` prints the result inline: `Broadcast completed: result=0, data="{...}"`.

### Optional adb control

```bash
# start from a cold background (recommended): invisible trampoline activity, works even when heckler is not open
adb shell am start -n dev.stefan.heckler/.AdbStartActivity --es cmd start_auto \
  --es modules cpu,memory --ei budget_min 7 --ei baseline 10 --ei ramp 2 --ei dwell 12 \
  --ei confirm 2 --ez sham true --el seed 4242
adb shell am start -n dev.stefan.heckler/.AdbStartActivity --es cmd start_manual \
  --es modules cpu,memory,storage --ei cpu 50 --ei memory 40 --ei storage 30 --ei duration 25 --ef ramp 3

# or (only while heckler is in the foreground / holds overlay permission — Android 14 blocks
# foreground-service starts from the background otherwise):
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd start_manual \
  --es modules cpu,memory --ei cpu 60 --ei memory 45 --ei duration 0

adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd tap     # log a cutout (same 350 ms double-tap debounce)
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd audio_stop      # ',' audio has stopped (opens silence interval)
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd audio_continue  # '.' audio has continued (closes interval, returns durationMs)
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd undo    # undo last cutout (auto restores controller state)
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd delete_last  # delete last event (cutout or audio stop), repeatable
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd marker --es type app_launch --es detail "Camera"  # external timeline marker
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd keep_awake_on  # wake screen + hold screen wake lock (off: keep_awake_off)
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd stop    # smooth stop + report
adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd capture_stop

# enable objective gap capture via adb without touching the phone UI:
adb shell appops set dev.stefan.heckler PROJECT_MEDIA allow
adb shell am start -n dev.stefan.heckler/.AdbStartActivity --es cmd capture_on
```

Extras: `modules` (comma list of `cpu,memory,storage,system,audio,network,gpu`), per-stressor intensity extras (`--ei cpu 60`, `--ef memory 45.5`), `ramp` (s), `duration` (s, 0 = hold), auto: `budget_min`, `baseline`, `ramp`, `dwell`, `screening`, `confirm` (2|3), `stair_hold` (s), `soak` (s, 0 = off), `sham` (`--ez`), `seed` (`--el`), `cpu_workers`, `cpu_cluster`, `cpu_load`, `memory_floor`, `storage_size`. Network URLs come from the manual module options (`network` → urls).

---

## Clipboard

When a session finishes, the run screen offers **copy report**; the report screen offers **copy report text** (plain self-contained text, the same as `report.txt`) and **copy json** (`report.json`). Both use `ClipboardManager.setPrimaryClip`, show an in-app confirmation banner (`copied report text to clipboard ✓ (1521 chars) — available in any app`), a toast, and record the copy in `state.json` (`lastClipboardCopy`). Works without adb.

---

## Modes

### Manual
Each module card: enable, intensity 0–100 %, ramp, duration (0 = hold until STOP; when every active module has a finite duration the session ends by itself after the last ramp-down), module options. Start any combination. Big cutout button, undo, events, live telemetry, safety watchdogs, STOP, report.

Manual events are attributed only to the observed intensities at tap time (`manual session — cutout at CPU 70%, memory 50% …`); manual mode does not estimate thresholds.

### Auto (adaptive protocol, deterministic)

1. **Baseline** 10–40 s (default 20 s), no stress.
2. **Screening**: each enabled stressor alone at the screening preset (default 50 %), ramp + dwell (default 5 s + 20 s). Randomised order.
3. **Threshold staircase** per stressor (randomised block order, starts one level above the screening preset; default levels 30/50/70/85/100 %):
   - trial = 4 s ramp + 20 s hold (hold configurable 10–30 s); a clean pass steps one level up;
   - a cutout immediately steps **down** to a 2 s ramp + 7 s recovery hold at the previous level, then repeats the same level (up/down with recovery, reversals counted when direction changes);
   - level confirmed when cutouts reach `confirmHits` (2 or 3) within at most 3 trials; 1 hit in 3 trials = borderline (not reproducible);
   - one **control (sham) step** per stressor (2 s ramp + 12 s hold at 0 %) at a seeded random slot: taps there are false positives and are never attributed;
   - after a clean pass at the top level the stressor is held there for a **sustained soak** (default 60 s, configurable 0–120 s on / off). The soak counts as a trial at 100 %: a cutout during the soak is followed by recovery and repeat/confirmation exactly like a staircase hit; a clean soak closes the stressor as not reproduced. This is the part that actually builds heat (SoC zone well above 70 °C, kernel frequency throttling) instead of 15 s bursts;
   - passing the top level without confirmation = not reproduced up to max safe level (incl. soak).
4. **Combinations**: adjacent pairs, sorted by level then id, are combined. With at least two confirmed thresholds they run at their confirmed levels (5 s ramp + 20 s hold). If fewer than two stressors have a confirmed threshold, the combinations fall back to the tested stressors at their **highest tested level** (max safe level, e.g. CPU 100 % + memory 100 %) with a **sustained hold** equal to the soak duration, so a cutout that only appears under combined load is still found. A cutout there is attributed to the **combination**; if another eligible stressor exists, a triple with the nearest remaining stressor runs next. No tested stressor → combinations are skipped and the reason is recorded.
5. **End**: budget end, STOP/notification STOP, safety limit or protocol completion → smooth ramp-down (2 s protocol / 1.5 s STOP / 0.8 s safety) → report. “Not reproduced” is reported when nothing breaks at the tested safe levels.

Each step is clamped to the remaining budget at start; escalation is fully deterministic. The run seed is stored in the report (`seed 0` = fresh random seed each run; pass a fixed seed via settings/adb to replay order and sham slots).

**Attribution rule**: a tap only means “cutout at time T”. Labels come from phase isolation + known active stressor/level + repetition (2–3 trials) + combinations, never from a single tap outside a confirmed context. Every event records active stressors, targets, phase, step, trial, RP/level, audio route, volume, screen state, button mode, capture state and the last 25 s of telemetry; the following 5 s are attached when available.

---

## Listening setup & cutout button

- **Floating overlay** (default, needs “draw over other apps” consent): the big flat dark **cutout** button and a smaller red **STOP** button (two taps within 1.5 s to confirm) float over the target audio app, starting in the lower-left corner. Drag either anywhere; both positions are saved on drop and restored on the next run and after app restarts. The cutout button vibrates + shows “logged” on every accepted tap; a drag never logs a cutout. While heckler-agent’s own minimal screen is in front, matching draggable fallback buttons appear in-app instead.
- **In-app floating button** (while heckler's own run screen is in front, the overlay is hidden): the same button floats over the run screen, so the rest of the run screen scrolls freely underneath. It is draggable too — tap and drag are separated by touch slop in one gesture detector, so a drag moves the button and never logs a cutout. Its dropped position is stored as `appButtonX/appButtonY` in settings and restored on the next run and after app restarts.
- **Tap feedback & debounce:** an accepted tap vibrates and shows “logged / cutout saved” for ~0.9 s and updates the count badge. There is only a **350 ms** double-tap debounce (earlier versions blocked taps for 2.5 s with a “wait…” ring, which felt like the button stopped working); after 350 ms new taps are accepted again even while “logged” is still showing. The overlay shows “wait…” only for that 350 ms debounce ring.
- **Heckler foreground mode** (fallback when overlay permission is missing, recorded as such in the report): heckler stays on screen, audio app keeps playing in the background.
- **Hardware trigger** (optional, settings): volume up/down logs a cutout while heckler is in the foreground and button mode is foreground. Screen-off volume interception would need an accessibility service and is not implemented.
- 350 ms double-tap debounce, optional **undo last** (manual mode any time during the active run; in auto mode the controller state is snapshotted before each tap and restored on undo, including the remaining step time, until the protocol moves on to the next step), monotonic timestamps (`elapsedRealtimeNanos` + run-relative ms).
- **Objective gap detection** (optional, consent based): settings → enable capture → RECORD_AUDIO + MediaProjection consent. `AudioPlaybackCapture` (API 29+) monitors generic media output (USAGE_MEDIA/GAME/UNKNOWN) and reports silence gaps ≥ 40 ms starting after ≥ 60 ms below −45 dBFS (20 ms frames) on the same monotonic clock, while a `mediaProjection` foreground service is active. Gaps are recorded live in monitor mode (`phaseText: monitor mode`) as well as during runs. If unavailable/refused/silent, state says so and heckler stays in tap-only detection.

---

## Stress modules

| id | what it does | options / notes |
|---|---|---|
| `cpu` | 1…2×cores worker threads, 20 ms duty-cycle loops scaled by intensity; load types `mixed`, `int`, `float`, `branch`, `cache` (2 MB working set/worker); cluster `any/little/big` steers worker count and thread priority | workers (0 = cluster size), cluster, load. **Non-root limit:** hard CPU affinity is not set from a normal app; this is stated in every report (`cpuAffinityNote`). |
| `memory` | ramps dirty memory to `(MemAvailable_at_start − floor − 64 MB guard) × intensity %` and holds it; direct/native buffers in the app process + a bound helper service in `:memhelp` (Android counts direct buffers against the per-process heap limit); `largeHeap`; never allocates past target, frees at 0/stop | floor = auto memory floor override or safety `minMemAvailableMb`. |
| `storage` | own directory `files/stress_io` only: sequential 128 KB r/w, random 4k r/w, fsync storms, small-file churn; payload preallocated to size; cleanup on stop | payload size 16–256 MB; refuses to start payload if `free − size < reserve`; reserve = safety free-storage limit. |
| `system` | notification storm (needs notification permission), JobScheduler schedule/cancel, inexact alarm set/cancel, self-broadcasts, Settings queries, short-lived thread churn, light vibration; everything cancelled on stop | optional: notification part says “blocked” without POST_NOTIFICATIONS. |
| `audio` | heckler's own two quiet 48 kHz mono AudioTrack tones/noise (≤ ~9 % full scale, second track above 60 %), separate default-off **focus churn** toggle (request/abandon can interrupt the target audio app — warned in UI) | focusChurn. |
| `network` | parallel HTTP(S) GETs (1–4 workers by intensity), `Connection: close` churn, periodic DNS lookups, streamed bodies (≤ 512 KB/request) against the configured URLs only | `urls` (comma/space separated http/https). |
| `gpu` | GLES 2.0 fragment shader load (140-iteration loop scaled by intensity) on a `GLSurfaceView` hosted by the run screen + `PARTIAL_WAKE_LOCK` | GPU part is only active while the run screen/GL surface is visible (live detail and report say so); wakelock follows intensity. |

**Safety watchdogs** (`safety.enabled`, on by default): battery temperature limit (42 °C default, from `ACTION_BATTERY_CHANGED`), SoC thermal-zone temperature limit (80 °C default, max readable `thermal_zone*/temp`), battery % floor (15 %), free-storage reserve while storage is active (1500 MB), MemAvailable floor (450 MB), Android thermal status ≥ severe. On breach: all stressors ramp to 0 in 0.8 s, run finishes with `safety: …`, violation is listed in the report. The foreground notification always carries a **STOP** action; the run screen has STOP in the header and as a full-width button.

**Telemetry @ 1 Hz** (monotonic + wall clock): CPU busy % (+ per-core, freqs, `appCpuPct` of heckler's own process, `cpuSource`), memory (MemAvailable/Total, swap used, ActivityManager low-memory flag), storage free, battery temp/%/charging, thermal zone max, thermal status, audio music-active/route/volume, screen state, keyguard locked, Wi-Fi enabled, mobile data enabled, capture dBFS/gap flag, intensities, module counters, `onTrimMemory` events. On builds where `/proc/stat` is blocked for apps (the test device does), `cpuPct` is `-1` and per-core values come from `scaling_cur_freq` ratios (`cpuSource: freq_estimate`); `appCpuPct` from `/proc/self/stat` is always the real heckler process CPU usage.

**Report** (`report.json/.pdf/.txt` + csv): config/seed, device/env metadata (model, Android, heckler version, audio route/volume start→end, button/capture mode, battery/temperature start→end, reduce-effects flag), timeline chart (intensity lines vs cutouts vs objective gaps vs thermal ≥ moderate), threshold table (levels, cutouts/trials, confirmed/borderline, reversals, control taps), combinations, event table with attribution, objective gaps, safety status, conclusion, notes on limits, raw telemetry files.

---

## UI

Dark-first **flat liquid glass** — strictly no color gradients, no blur passes, no animated background: plain `#05070D` background, flat navy panels (`#0E1628`) with hairline borders tinted per section, flat accent fills (accent `#8FD3FF`), continuous rounded corners, large numeric readouts, lowercase labels, spring micro-interactions.

- **Home**: auto/manual cards, live status chips, listening-setup state, last report card, bottom nav.
- **Manual**: module cards with sliders/chips/options, start, reset.
- **Run**: phase title + dwell/step progress + next step, cutout count/last event/undo, STOP, active stressors with intensity→target bars, live metrics grid, safety/capture card, events with snapshots hint, GPU host card when GPU is active, draggable floating cutout button (remembers its position); finished panel with conclusion + open/copy report.
- **Settings**: listening setup (button mode, overlay permission, reset cutout positions, hardware trigger), objective gap detection, auto protocol (incl. staircase hold and soak at max level), auto module options, safety limits, reduce visual effects, adb/data, about.
- **Report**: latest/history selector, conclusion, copy buttons with confirmation, thresholds, combinations, Compose timeline chart, event table, gaps, safety, environment, file paths.
- **Splash**: only one visible splash — the Android 12+ system splash is just the plain dark background (transparent icon), then the in-app wordmark screen shows only `heckler` (72 sp light) for ~1.25 s. **Icon**: plain `#05070D` background with a single, small, flat lowercase `h` in the accent color `#8FD3FF` (no gradient, no disc, no glow).

`reduce visual effects during tests` keeps the flat theme even more minimal (dimmer card borders), flags the run in the report, and is recorded as part of the environment. The UI itself never uses color gradients or blur layers, so heckler's own GPU overhead stays low.

---

## Device verification (real adb output, 2026-12-26)

Device: Samsung SM-A057G (Galaxy A05s), Android 14 (SDK 34), 8 cores, 3.6 GB RAM, attached to the imac; installed from `dist/heckler-debug.apk`.

- **Build/install/launch**: `BUILD SUCCESSFUL`, `Performing Streamed Install / Success`, launcher start → `topResumedActivity=dev.stefan.heckler/.MainActivity`; logcat shows no crash/ANR for heckler.
- **adb query**: `am broadcast … --es cmd state` returns `Broadcast completed: result=0, data="{…"running":false,"phase":{"kind":"idle"…}"`.
- **Manual (adb)**: `start_manual --es modules cpu,memory,storage --ei cpu 70 --ei memory 100 --ei storage 50 --ei duration 25` → state: `"activeStressors":["cpu","memory","storage"]`, `"intensities":{…"cpu":70,"memory":100,"storage":50…}`, telemetry: `appCpuPct 560 %`, `memAvailableMb` 1075→797, `ioWriteMb/ioReadMb` 513/513, `batteryTempC 36–37`, `thermalZoneMaxC 76.6`. Run auto-finished → `finishReasonText:"all manual modules finished their set duration"`; report files present (`report.json`, `report.pdf` 88 KB 2 pages, `report.txt`, `telemetry.csv`, `events.csv`, `thresholds.csv` in files root and `runs/<runId>/`).
- **Memory at 100 %**: module detail `held 674 MB (app 416 + helper 258) · target 674 MB · floor 450 MB · caps app 416 / helper 512 MB` (helper process `dev.stefan.heckler:memhelp` running), MemAvailable bottomed at 622 MB without touching the 450 MB floor.
- **Tap via adb + snapshot**: `tap` → `accepted`; event #1 had `preSnapshotSamples` + `postSnapshotSamples` (25 s before, 5 s after) in `report.json`.
- **Overlay button**: overlay permission granted, `buttonMode:"overlay"`, `overlayActive:true` when heckler is in background; tap at the overlay's lower-left position logged `source:"overlay"`; immediate second tap ignored by the debounce (back then 2.5 s; now 350 ms); another tap logged #2 and `undo` → `undone`, active count back to 1.
- **Objective detection**: consent flow via settings → state `capture: {"state":"listening","listening":true,…}`, service `types=0x40000020` (specialUse|mediaProjection). With media playing: `dbfs -35.9`; paused: `gapActive:true`, `dbfs -120`; resumed: gap closed; during a run a 2645 ms gap at 4556 ms was recorded (`objective gap #1 at 4556ms lasting 2645ms`) and appeared in `report.json` → `objectiveGaps`.
- **Auto protocol (adb-driven with simulated taps, seed 4242, cpu+memory, budget 7 min, confirm 2 hits, sham on; earlier defaults, before soak/pairs were added)**: steps observed in order: baseline → memory screening 50 % → CPU screening 50 % → memory staircase 70 % (pass) → 85 % trial 1 tap → recovery 70 % → 85 % trial 2 tap → recovery (confirmation) → control check → CPU staircase 70 % trial 1 tap → recovery 50 % → trial 2 tap → recovery → control check → combo CPU 70 % + memory 85 % tap → recovery 0 % → ramp-down → finished. Result: `finishReason auto_protocol_complete`, 187 s, 186 samples; thresholds `cpu 70 % 2/2`, `memory 85 % 2/2` (reversals 1, sham taps 0), combo cutout attributed to `combo: cpu + memory (CPU 70 % + memory 85 %)`; conclusion label `likely_cause`; PDF 2 pages with timeline chart. A previous run without taps finished as `not_reproduced` (“No cutouts were reported at any tested level (up to 100 %) for: CPU, memory”).
- **Clipboard**: tap “copy report text” on the report screen → banner `copied report text to clipboard ✓ (1521 chars) — available in any app`, toast, `state.json` → `"lastClipboardCopy":{"kind":"report text","chars":1521}`. (Android 14 does not let adb read the clipboard back, so verification is the in-app confirmation + state record.)
- **UI-driven start**: home → “start auto session” → `running:true, mode:auto, phase baseline, buttonMode overlay, overlayActive:false` while heckler is in front (single in-app floating button); pressing HOME → `overlayActive:true` (overlay appears over the launcher, at the saved position); `stop` → `finished:true`.
- **Does it really generate stress? (measured)**: sustained manual run `cpu=100, memory=100, storage=100` for 155 s (`runs/20261226-160512`, 153 samples): `appCpuPct` (heckler process from `/proc/self/stat`) avg 502 %, max 708 %; kernel load average read from `adb shell cat /proc/loadavg` = 18.05 (independent of heckler telemetry); CPU frequencies throttled by the kernel from 1900/2400 MHz to 1190/1344 MHz (`freqLoadPct` 100 → 59 %) after 60–90 s; SoC thermal zone 46 → 77.8 °C; battery 34 → 37 °C; MemAvailable min 595 MB with 622 MB held (app 416 + helper 206); storage wrote/read 9.5 GB; 4 taps during that run were logged. Your earlier auto run `runs/20261226-155215` (311 s, no taps) shows app CPU up to 706 %, zone 46.5 → 78.6 °C, battery 34 → 37 °C, MemAvailable 1016 → 707 MB — stress was active, but each stressor only got one ~19 s trial at 100 %.
- **Soak + fallback combos (new auto protocol)**: `start_auto --es modules cpu,memory --ei budget_min 8 --ei baseline 10 --ei ramp 2 --ei dwell 12 --ei stair_hold 8 --ei soak 20 --ei confirm 2 --ez sham true --el seed 4242` → 179 s, steps observed: baseline → memory screening 50 % → CPU screening 50 % → memory staircase 70 % → (overlay tap) recovery 50 % → 70 % trial 2 (2/2 → confirmed at 70 %) → control check → CPU staircase 70/85/100 % → **CPU soak at 100 % for 20 s** → control check → **combo memory 70 % + CPU 100 % — sustained** → ramp-down. Threshold row: `CPU: not reproduced up to 100 % incl. 20 s soak at max`; report protocol line includes `(4 s ramp + 8 s hold) · soak at max 20 s`.
- **In-app button drag + remembered position + tap fix**: saved position in prefs before test `appButtonX=63, appButtonY=1379`; `input swipe 237 1553 700 800 700` → prefs `appButtonX=525, appButtonY=628`, cutout count stayed 0 (drag never logs a cutout). Tap at the new centre → event #1 `in_app`, UI showed “logged / cutout saved”; second tap after ~1.2 s → event #2 (accepted, no “wait…” block). After `am force-stop` + relaunch + new run the button was restored at (525, 628) (screenshot). A drag from (699, 802) to (237, 1553) moved it back to `appButtonX=68, appButtonY=1370` with 0 cutouts logged, and left `overlayX/overlayY` untouched.
- **Live temperature tile**: the run screen now leads with `device temp (soc zone)` (e.g. `66.1°C`) and shows battery temperature as secondary (`battery 37.0°C`), because the battery creeps up only 2–3 °C while the SoC zone reacts within seconds.
- **Overlay drag + persistent position (flat redesign)**: overlay shown at `{"x":552,"y":582}` after a restart; `input swipe 717 747 260 1500 700` → log `overlay cutout button dragged to x=123 y=1300 (saved)`, `state.json` → `"overlayPosition":{"x":123,"y":1300}`; after force-stop and a cold start via the adb trampoline the overlay came back at `x=552 y=582` (the saved position at that time) and after another drag to `x=123 y=1300` a tap at its new center logged `source:"overlay"` without triggering during drags. Flat UI, single visible splash and the smaller flat `h` icon checked via screenshots.

Not exercised end-to-end on the device: GPU shader load visual performance, network/system/audio stress modules in long runs, hardware volume-key trigger, Android 10–11 rendering (device is Android 14), triple combinations (requires three confirmed thresholds). These are implemented but should be treated as less-verified than the paths above.

---

## Known limits (honest notes)

- Non-root app: no CPU affinity pinning, no direct kernel/thermal writes, no `/proc/stat` on this Samsung build (fallback described above).
- Memory stress is native leak-and-hold (direct buffers in app + helper process): no Java-heap churn, fragmentation/small-vs-large block mode, alloc/free churn or spike mode yet; it is capped by Android's per-process heap budgets even with a helper process, and if the required target exceeds combined budgets the module says so in its live detail.
- Stress worker threads exit cleanly on stop (v1.1.0); earlier builds leaked one set of module threads per run, so repeated runs in one app process stacked load.
- GPU shader load only runs while heckler's run screen (GL surface) is visible; in pure overlay listening the GPU part is idle (wakelock part still applies).
- Focus churn and notification storms intentionally disturb the device/app; both are clearly marked, focus churn defaults off, and everything is torn down on stop.
- `/proc/meminfo`-style telemetry and thermal zones depend on what the device exposes to apps; unavailable values are `null`/`-1`, never invented.
- Starting a run from a plain background broadcast is blocked by Android 14 for FGS; use `am start -n dev.stefan.heckler/.AdbStartActivity` (documented above).

## Project layout

```
app/src/main/java/dev/stefan/heckler/
  MainActivity.kt, HecklerApp.kt, AdbStartActivity.kt
  engine/      Engine.kt, AutoController.kt, ReportWriter.kt, Telemetry.kt, Model.kt, Settings.kt, Paths.kt, RunArtifacts.kt
  engine/modules/  CpuStress, MemoryStress (+ MemAllocator, MemoryHelperService :memhelp), StorageStress,
                   SystemStress, AudioStress, NetworkStress, GpuStress, StressModule, Modules
  capture/     AudioGapDetector.kt (MediaProjection + AudioPlaybackCapture)
  service/     HecklerService.kt, CutoutOverlayView.kt, Control.kt, AdbCommandReceiver.kt, AdbStarter.kt
  ui/          Theme.kt (glass components), HomeScreen, ManualScreen, RunScreen, SettingsScreen, ReportScreen, HecklerApp.kt
scripts/       build.sh (remote build), adb.sh (adb via imac)
```
