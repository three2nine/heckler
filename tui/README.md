# heckler-tui (draft 0.1.0)

Three-pane terminal UI for the heckler package.

Target terminal: **220 columns × 70 rows** (wide two-column layout from
190 × 60 upward; below that a compact single-column layout is used; minimum
104 × 28; resize at any time).

This first draft runs on **invented demo data only** — it does not talk to a
phone, to adb or to the heckler-agent yet. Everything is clearly marked
`DEMO DATA — FICTITIOUS` in the top bar.

## Run

```bash
# live: connect to heckler-agent on the phone through adb on the iMac
# (default interactive mode; ssh host stefan@10.0.1.9, override --host / --serial)
~/dev/heckler/tui/heckler-tui --live
# or
python3 tui/heckler_tui.py --live --host stefan@10.0.1.9

# interactive demo with invented data (no device needed)
python3 tui/heckler_tui.py --demo

# static plain-text preview, 220x70 default (demo data)
python3 tui/heckler_tui.py --snapshot
python3 tui/heckler_tui.py --snapshot --width 220 --height 70
```

No third-party packages: Python 3.9+ standard library + `curses` (runs on macOS
system python3 3.9 and on the pi5's python 3.13).

### Install / uninstall (macOS / local machine)

Package layout: `heckler_tui.py`, `install.sh`, `uninstall.sh`,
`config.default.json`, `README.md`.

```bash
./install.sh      # installs ~/.local/bin/heckler-tui and ~/.config/heckler/config.json
./uninstall.sh    # removes ~/.local/bin/heckler-tui and ~/.config/heckler/config.json
```

Configuration lives in `~/.config/heckler/config.json` (override path with
`--config` or `HECKLER_CONFIG`):

```json
{
  "transport": "auto",
  "host": "stefan@10.0.1.9",
  "serial": "",
  "adb_path": "",
  "plugin_package": "dev.stefan.nocturne",
  "app_churn": {
    "enabled": false, "preset": "core", "targets": [],
    "hold_ms": 3000, "gap_ms": 1000, "cold_start": false, "reset": "home"
  }
}
```

`transport`: `local` runs `adb` directly on this machine (iMac with phone
attached), `ssh` runs adb on `host` over ssh (pi5 setup), `auto` picks local
when an adb binary is found, else ssh. `adb_path` can point at a specific adb;
otherwise `PATH`, `~/Library/Android/sdk/platform-tools/adb`,
`~/Android/Sdk/platform-tools/adb`, `/opt/homebrew/bin/adb` and
`/usr/local/bin/adb` are tried. CLI flags `--transport`, `--host`,
`--serial`, `--adb-path` override the config file.

`auto` is the profile sent by the TUI live key `a` (and `:start_auto`):

```json
"auto": {
  "enabled": true,
  "modules": "cpu,memory,storage",
  "budget_min": 15, "baseline": 20, "ramp": 5, "dwell": 20,
  "stair_hold": 20, "soak": 60, "screening": 50, "confirm": 2,
  "sham": true, "seed": 0
}
```

These are the full-quality timings. To shorten an auto session without
lowering per-stressor evidence quality, reduce `modules` (e.g.
`"cpu,memory"` or `"cpu"`): every tested stressor still gets the full
screening + 20 s staircase holds + 60 s soak. Cutting the timings/soak
instead trades away heat build-up and reproducibility and can cause false
`not_reproduced` results.

### Live path (local on iMac, or pi5 -> ssh -> iMac -> adb -> phone)

```
heckler-tui (iMac) --adb--> Samsung phone --> heckler-agent

heckler-tui (pi5) --ssh--> stefan@10.0.1.9 --adb--> Samsung phone --> heckler-agent
```

- polling: one `adb shell am broadcast … --es cmd snapshot` every ~0.7 s on a
  background thread (returns `{state, events}`); ssh ControlMaster keeps the
  round trip short and never blocks the UI
- actions: space = `tap --es source tui`, `,` = `audio_stop`, `.` =
  `audio_continue`, `u` = `undo`, `` ` `` = `delete_last`, `s s` = `stop`,
  `p` = toggle PROBE view, `b` = plugin prepare (play + background scans off),
  `e` = single-key toggle of heckler-agent on the phone (ON: launches
  MainActivity; OFF: refused during an active run, otherwise stops monitor
  churn/capture/loads, sends keep_awake_off + HOME and force-stops the agent;
  the connection watchdog does not relaunch it until `e`/test/capture turns it
  back on; TUI startup always auto-starts the agent),
  `o` = toggle objective gap capture in monitor mode via ADB (appops
  PROJECT_MEDIA allow + `AdbStartActivity cmd=capture_on` / `capture_stop`),
  `1` = toggle full monitor-mode CPU load 100%, `2` = toggle full
  monitor-mode memory load 100% (only while no run is active; starting any
  test disables both and they stay off afterwards until the user presses 1/2
  again; agent safety watchdogs remain active and stop them on a limit hit;
  toggle state is optimistically held until the agent snapshot confirms it to
  avoid stale-snapshot inversion; dashboard MONITOR LOAD section and CONTROL
  status show red/green control lights: green = load ON 100%, red = off; the CPU
  telemetry row shows the live worker count reported by the agent (8 workers with
  monitor CPU load, 0 when off); the Memory telemetry curve is drawn inverted
  (up = falling MemAvailable = more memory stress) while its numeric value stays
  the real MemAvailable in MB and the chart scale keeps the real MB range),
  `a` = preflight check then start auto via `AdbStartActivity`, `A` = auto
  with app churn, `m` = preflight check then start manual; every test start
  automatically enables objective gap capture via ADB first (and restores the
  previous monitor capture state when the run ends); a failed `a`/`m` on
  fixable preflight reasons sends plugin `prepare` automatically
- commands: `:tap`, `:undo`, `:delete_last`, `:stop`, `:audio_stop`,
  `:audio_continue`, `:start_auto [force]`, `:start_manual [force]`,
  `:preflight`, `:prepare`, `:plugin play|background_off|prepare`,
  `:capture [on|off]` / `:objective` (same as `o`), `:monitor_cpu` / `:monitor_mem` (same as 1/2),
  `:agent` (same as `e`),
  `:note <text>`, `:freeze`, `:follow`, `:clear`
- plugin control: `b` / `:prepare` broadcasts `dev.stefan.heckler.PLUGIN_CONTROL`
  `cmd=prepare` to the plugin app (`plugin_package` in config): it starts
  playback and turns off scanWhilePlaying, scanOthers, scanWhenIdle and song
  detection (persisted in the app's settings); `play` and `background_off` are
  available separately via `:plugin …`
- **app churn** (`c` / `:churn`): host-side adb orchestrator that launches
  configured apps, holds, resets to HOME/force-stop and repeats; each
  launch/HOME is sent to the agent as a timeline marker (recorded in
  `state.markers` and the report).
  - **Monitor mode**: `c` starts/stops app launches immediately, so app
    switching can be observed without a stress run. While churn is active
    (`c` in monitor mode, or a test with app churn), the TUI wakes the screen
    (`KEYCODE_WAKEUP` + dismiss-keyguard) and asks heckler-agent to hold a
    screen wake lock (`keep_awake_on`), so the display stays on and cannot
    sleep; `keep_awake_off` / run end / quit releases it.
  - **`a` (lowercase)** starts the Auto test **without app churn**; even if
    `c` was active in monitor mode, app launches are suspended for the whole
    run and restored to the previous monitor state when the run ends.
  - **`A` (uppercase)** starts the Auto test **with app churn** (regardless of
    the monitor `c` state); after the run the previous monitor state returns.
  - During a run churn runs in stress phases only (`screen`, `stair`, `soak`,
    `combo`, `manual`) and stays paused (app sent to HOME) during baseline,
    sham control, recovery and ramp-down.
  - Commands: `:start_auto [force]` = no churn, `:start_auto_churn [force]` or
    `:start_auto churn [force]` = with churn. Config section `app_churn`:
  `enabled` (start with app churn active in monitor mode, same as pressing `c`),
  `preset`: `core` (13 heavy non-audio-focus apps: ChatGPT, WhatsApp, Opera,
  Proton Mail, Google Photos/Maps/Earth, Chrome, Amazon Shopping, Dropbox,
  FairScan, Telegram, Signal), `observed` (the four user-observed non-camera
  apps), `camera` (Camera via `android.media.action.STILL_IMAGE_CAMERA` —
  separate ultimate test), or `custom` via `targets`
  (`[{"label": "...", "package": "..."} | {"intent": "..."}]`),
  `hold_ms`, `gap_ms`, `cold_start`, `reset` = `home|force_stop|none`.
- **lifecycle**: on start the TUI checks whether heckler-agent is running on
  the phone (`pidof`) and launches it (`am start …/.MainActivity`) if not;
  a proper quit (`q`) returns the phone to HOME if app churn was active, stops
  any running test gracefully, then force-stops heckler-agent on the phone.
- live mode never shows invented values; the Probe row and PROBE view (`p`)
  show the latest heckler-plugin packets received through the agent
  (source, seq, age, metrics curves, labels, events, preflight status)
- **preflight gate**: `a`/`m` are blocked unless the plugin reports that the
  player is playing/READY, background work is idle and its settings are off
  (`scanWhilePlaying`, `scanOthers`, song detection), and for Auto the track's
  remaining time covers the estimated test duration + crossfade + 15 s margin.
  Override with `:start_auto force` / `:start_manual force`.
- env overrides: `HECKLER_SSH_HOST` (default `stefan@10.0.1.9`),
  `HECKLER_ADB_SERIAL` (optional `adb -s`)

### Key repeat test

To check the auto-repeat filter on your actual terminal, press `t` in the demo
or start directly with:

```bash
python3 tui/heckler_tui.py --key-test
```

Hold `space` for ~3 s, release, wait ~0.5 s and press `space` once more. The
panel shows raw events, min/median/max intervals, how many would be accepted
or suppressed at the current 70 ms threshold, and a live interval list
(`rep` = below threshold, `ok` = accepted). `r` resets the data, `Esc` closes
the panel; no cutouts are logged while it is open.

## Layout

```
┌ header 1: identity ─ heckler-tui version · DEMO badge · heckler-agent · device ─────────┐
├ header 2: run id · mode · phase · dwell · elapsed/budget · cutouts · gaps · audio state ┤
├ header 3: SoC/battery · MemAvailable · app CPU · audio dBFS · capture · probe · safety ┤
│ STATUS — event stream (full width, one log line per row, follow/scroll)                 │
├──────────────────────────────────────────────────────────────┬───────────────────────────┤
│ ANALYSIS — telemetry / thresholds / combinations            │ CONTROL — keys           │
├──────────────────────────────────────────────────────────────┤ contextual hotkeys,      │
│ EVENTS — cutout events + audio stop records (own window,    │ command line, UP NEXT,   │
│ fixed height, scrolls/follows newest, never pushes below)   │ history, status           │
├──────────────────────────────────────────────────────────────┤                           │
│ GAPS & READOUT — objective gaps + provisional readout       │                           │
│ (own window, pinned to the bottom-left)                     │                           │
└──────────────────────────────────────────────────────────────┴───────────────────────────┘
```

Wide layout at 220x70 (>= 190x60):

- header 3 rows: identity / run+phase / compact global status (agent link,
  plugin summary, capture ON/OFF, safety)
- STATUS event stream 220x7 full width with a large three-row digital wall clock
  (HH:MM:SS block digits) in the top-right corner and hundredths `.cc` in normal
  text right-aligned; log lines, objective gaps and EVENTS timestamps use
  `HH:MM:SS.cc`
- middle row: **three side-by-side containers** (at 220 cols: AGENT ~90 |
  PLUGIN ~91 | DASHBOARD as narrow as its content needs, currently ~39; the
  DASHBOARD width is computed from its longest rendered line every frame, so
  it adapts automatically to text changes and leaves maximum room for the
  curves):
  - **AGENT**: capture banner below the curves (plain capture-coloured ON,
    OFF warning, red GAP ACTIVE suffix), CPU, memory, SoC zone, app audio,
    storage I/O curves, then **OBJECTIVE GAPS** (count + gaps from the agent recent list, deduped by id; recorded
    live in monitor mode with phase `monitor mode` as well as during runs),
    thresholds and combinations
  - **PLUGIN**: source/seq/age, state/title, two-line preflight (playing/bg +
    rem/xfade/repeat/queue), narrower metric curves, other metrics and events
  - **DASHBOARD** (vertical, Nerd Font icons, updated every snapshot):
    - each entry starts with a filled circle showing Go status: **green** =
      good for a test, **amber** = user decision / caveat, **red** = blocks a
      reasonable test
    - LINK & RADIOS: phone connected, Wi-Fi ON/OFF, mobile data ON/OFF
    - APPS: audio app (plugin app or plugin-less app + package), background
      activity reported by the plugin (green `off · quiet`; amber `ON · …`
      listing active flags such as scan/song/wave/ana/meta/search/cache;
      amber `n/a · no plugin` in plugin-less mode), agent app
    - PLAYBACK: player playing, track remaining vs auto-test requirement
      (`Xs / Ys`; plugin-less: yellow `n/a · no plugin`)
    - OPTIONS: mode C (churn) off / ON / ARMED or red for screen off, locked,
      no targets — active during monitor `c` and churn tests; option O
      (objective gap capture) off (amber) / not ready (red) / ready/on (green)
    - SAFETY: ok / limit hit
    - NOW PLAYING (bottom): song title/artist and remaining time from the
      plugin; for plugin-less players best-effort title from the Android media
      session, remaining time shown as unknown (no plugin)
- **plugin-less mode**: a background poller detects the actually playing app
  via `dumpsys media_session` (playing session) with a `dumpsys audio`
  AudioTrack/uid fallback. If it is not the configured plugin app (or plugin
  data is stale), PLUGIN shows a `no plugin` notice and preflight switches to
  generic checks: phone/agent connected, `audioMusicActive=true`, media volume
  > 0, safety OK; plugin-only checks (playReady, background scans/song
  detection, track remaining) are skipped and `b`/plugin prepare is skipped. Objective gap
  capture is auto-enabled at test start and is the only automatic dropout
  detection in that mode.
- bottom 220x25: left **EVENTS** (full height) for cutouts and audio stops;
  right **CONTROL** (two sub-columns) for keys, command, up-next, history,
  status (capture state, reproducible/in-progress readout)
- the separate GAPS & READOUT box is gone in the wide layout: objective gaps
  live in AGENT, cutouts/audio stops in EVENTS, threshold readout in CONTROL

Colour coding is by logical function across windows, not by decorative window
frames (all box borders stay neutral; focused box is white):
- **capture (dragonPink)**: header gap-capture status/dashboard `capture O`,
  AGENT capture banner and
  OBJECTIVE GAPS section/gap rows, CONTROL capture status, `o` key, capture log
  lines (GAP ACTIVE banner turns red as an alarm)
- **events (dragonOrange)**: header cutout count, EVENTS header/cutout rows,
  cutout/audio-stop/app-churn log lines, cutout keys `space , . u \`` and `c`
- **plugin (dragonPurple)**: header plugin status, PLUGIN content/curves and
  events, `b` (prepare player) and `p` (probe view) keys, probe log lines
- **agent (teal/blue)**: header agent link, AGENT telemetry labels/curves,
  start keys `a`/`A`/`m`, agent STEP log lines
- semantic green/yellow/red stay reserved for OK/warning/error states

The compact (pre-1.5) layout with `p` toggling ANALYSIS/PROBE is still used on
smaller terminals.

## Look and theme

- Nerd Font icon glyphs throughout (requires a Nerd Font such as JetBrains
  Mono Nerd Font; layout still works without it, icons just show as boxes).
- Live telemetry curves use Unicode Braille dot cells (2 columns x 4 dot rows
  per terminal cell, two cells tall = 8 vertical levels, adjacent columns
  connected) instead of one-row block sparklines. Each curve is isolated in
  its own cell of a thin-lined table (`│` / `─` / `┼`) with an explicit scale
  column (observed min–max + unit), current value and reference/limit note.
  Braille is standard Unicode, so it renders in JetBrains Mono NF and any other
  monospace font; Nerd Font is only used for the icons, not for the curves.
- **Kanagawa Dragon** palette mapped to 256-colour curses pairs (dragonBlack1
  background, dragonWhite text, dragonBlue/Teal accent, dragonGreen good,
  dragonYellow warn, dragonRed bad, dragonPurple memory, dragonOrange keys).
  Falls back to 8-colour approximations on limited terminals; plain-text
  snapshot has no colour.

## Demo keys

| key | action |
|---|---|
| `space` | report a simulated cutout at the current moment (held-key auto-repeat is suppressed by arrival cadence; no timed lockout for deliberate presses) |
| `,` | audio has stopped — opens a silence interval at the current moment |
| `.` | audio has continued — closes the interval and records its duration (unrecovered at run end if never pressed) |
| `u` | undo the last active cutout |
| `` ` `` | delete the chronologically last event — cutout tap or audio stop record (press repeatedly to walk back) |
| `s` `s` | stop the run (second press within 2 s confirms) |
| `a` / `m` | live only: start an auto / manual session on the agent |
| `r` | restart the demo after it has finished (demo only) |
| `p` | pause / resume the demo simulation |
| `f` | freeze / unfreeze the live view (demo keeps running underneath) |
| `n` | open the command line prefilled with `note ` |
| `:` or `/` | open the command line |
| `tab` | cycle focus status → analysis → events |
| arrows / PgUp / PgDn | scroll the focused pane |
| `g` / `G` | top / follow end (status, analysis, events) |
| `?` | full key reference overlay |
| `q` `q` | detach TUI while a run is active (agent keeps running) |

Command line: `tap`, `undo`, `stop`, `note <text>`, `pause`, `resume`,
`freeze`, `unfreeze`, `follow`, `clear`, `restart`, `help`, `quit`.

## Naming and structure of the package

Three components, all part of the heckler package:

- **heckler-agent** — Android app: executes runs, stress modules, watchdogs,
  overlay cutout/stop buttons, objective gap capture, local event log.
- **heckler-tui** — this host-side terminal dashboard/controller.
- **heckler-plugin** — optional in-app probe module for your own app
  (debug builds), reporting buffered/heartbeat/underrun data.

`heckler_tui.py` keeps the data model (`DemoState`), the pure frame renderer
(`compose_frame`) and the curses front end separate, so the demo state can be
replaced by a live ADB/socket backend without touching the layout.

## Phase 2 additions (TUI 2.9.5 / heckler-agent 1.5.1)

- `content music|tone|other|unknown [label]` — records what was playing as run context. `content tone`
  generates a loop-seamless 440 Hz WAV (`/sdcard/Music/heckler-440hz-tone.wav`), pushes it via adb,
  and starts it in the active player: through the Nocturne heckler-plugin (`cmd tone`) or a generic
  `ACTION_VIEW` intent on the MediaStore URI (e.g. AIMP). Manual fallback stays possible.
- OS counters — during a live run the TUI samples `dumpsys` every 2.5 s (`audio_flinger` underrun
  counters, Bluetooth state/name, `media_session` app/state/title, `dumpsys audio` focus holder and
  started playback configs) and pushes `os_sample` to the agent. Stored in `os_counters.jsonl` and
  summarised in the report (`osCounters`). If the media title changes mid-run, the report and
  `compare_runs.py` flag the run (`contentChanged`) as not comparable.
- Perfetto (opt-in) — command `trace on` before starting a run; the TUI starts the phone's stock
  `/system/bin/perfetto` in background mode (ftrace `sched/sched_switch` + `sched/sched_waking`,
  atrace category `audio`, 192 MB ring buffer, 180 s cap — an 8 MB buffer wrapped after ~2.7 s under
  CPU 100 % stress), stops it with SIGINT when the run ends and moves the trace to
  `runs/<id>/perfetto.pftrace`. The report lists it in `runContext.perfettoTrace` / `files.perfettoTrace`.
- Cross-run comparison — `compare_runs.py` (installed as `heckler-compare`) groups `report.json`
  files by protocol fingerprint (`summary.protocolId`) and prints gap metrics, taps, flinger
  underrun delta, plugin availability, verdict and threshold per run, plus per-app means.
  `heckler-compare --adb --serial <serial>` reads runs directly from the phone;
  `--dir <folder>` reads local pull copies; `--json` for machine-readable rows.

- Cross-layer gap attribution — `analyze_run.py <local run dir>` joins `report.json` objective gaps
  with the pulled `perfetto.pftrace` (via Perfetto `trace_processor_shell`), `probes.jsonl` and
  `os_counters.jsonl`. Per gap it lists audio-system thread wait/output stalls, player waits and
  plugin health, reports trace coverage, and prints a heuristic layer hint (`system_layer`,
  `app_layer`, `capture_layer`, `unclear`). Requires `trace_processor_shell` on the analysis host
  (auto-detected under `~/.local/share/perfetto/prebuilts/`, override with `--tp`).

- Dual clock (TUI 2.9.8) — the top-right large clock now shows wall time (white, label `WALL`)
  next to the run-relative clock (teal, label `RUN`, `HH:MM:SS.cc` since run start), matching the
  timestamps used in the status log, gaps and events.
- Redraw throttle (TUI 2.9.8) — full-screen frames are redrawn on key/state changes immediately,
  otherwise at most 4 fps during an active run / command mode and 2 fps in monitor/idle (previously
  every 60 ms unconditionally, which kept iTerm2's Metal renderer at high CPU).

- Fine-grained gap detector v3 (heckler-agent 1.6.0) — 0.25 ms hop / 0.5 ms peak envelope over
  48 kHz stereo capture, relative threshold 16 dB below a rolling reference, audio timestamps from
  `AudioRecord` frame position + BOOTTIME. Reports **micro-dropouts** (1–19 ms, `micro=true` in
  `objectiveGaps` / `monitor_log.jsonl`) separately from regular gaps (≥20 ms); both feed gap
  evaluation. Detector version is part of `summary.protocolProfile` / `protocolId`, so runs from
  different detector versions never group together. `gapDetector` in the report records parameters.
- `scripts/detector_selftest.py` (installed as `heckler-selftest`) — generates `heckler-calib.wav`
  with programmed 2/5/10/20/40/100/300 ms silences every 6 s, plays it via the active app, captures
  in monitor mode (no stress) and verifies all dropout classes are detected. Last check: PASS
  (11 cycles × 7 sizes, including 2 ms 12/12).

- Detector v5 (agent 1.6.2) — music/non-tone content now counts as quiet only near-digital silence
  (0.5 ms peak <= 16 = -66 dBFS): fixes the v3/v4 relative-envelope false micro-gaps on low-frequency
  ambient content (Ruhe/Defect 4 gave 238-250 false 1-2 ms gaps; v5 gives ~0-1 per 14 s). Tone mode
  keeps the 0.25 ms / 0.5 ms / 16 dB relative path and click/phase detection. Version inside
  protocol fingerprint: `tone-rel-music-silence16-v5`.
- Click / phase-glitch detection in tone mode (agent 1.6.1) — when a run's content kind is `tone`,
  the 0.25 ms detector also computes the 2nd-difference residual of the left channel and flags
  polarity/phase glitches (residual > max(900, 15% of local peak), steady tone, ≥2 ms away from
  gaps) as `clicks` (report JSON `clicks`, summary `clickCount` / `clickMaxResidual`, TXT/PDF).
  Broadcast `capture_tone_mode_on|off` toggles it for monitor-mode calibration runs. Calibration
  file now includes a 3-sample polarity glitch at +5 s per 6 s cycle; `heckler-selftest` validates
  both gaps and clicks (last check 4/4 glitches, 21/21 gap classes over 3 cycles).
- Plugin events in `probes.jsonl` now carry `monoNanos` and run-relative `tMs`; `analyze_run.py`
  checks plugin events within ±250 ms of each gap (underrun/sink_error/codec_error/player_error/
  output_lost) and turns them into app-layer evidence.
- `scripts/heckler_suite.py` (installed as `heckler-suite`) — autonomous test-plan orchestrator:
  built-in routine library (`detector-selftest`, `tone-threshold`, `tone-deep`, `ruhe-defect4`,
  `smoke`), JSON plan overrides, app adapters, content/capture/trace handling, artifact pulling,
  quality gates (target mismatch, content change, silent capture, missing plugin, trace coverage),
  bounded retries, automatic `analyze_run.py`, consolidated JSON + printed summary. Output dir works
  with `heckler-compare --dir`. Smoke plan (selftest + one Nocturne auto run) passed.

- Suite Nocturne crash/ANR gate (TUI 2.9.10+, suite patch) — `heckler-suite` snapshots existing
  Nocturne entries from Android dropbox (`data_app_crash` / `data_app_anr` / `data_app_native_crash`)
  at start, re-checks after every run, marks Nocturne runs invalid if a new crash/ANR appears during
  the suite and prints the list in the summary.

- D9 config migration (TUI 2.9.13) — churn presets (`churn_presets`) and `plugin_package` live in
  `config.default.json`; existing `config.json` files missing them get the packaged defaults filled
  in at load time (no app-specific packages in TUI code). Installer places `config.default.json`
  in `~/.local/share/heckler/`.
- `analyze_run.py` lists TUI tap ground truth (`space`) near each gap as `tapsNear` evidence.

- Reliable tap input (agent 1.6.5 / TUI 2.9.14) — `heckler-tap` (`scripts/tap_listener.py`, installed
  in `~/.local/bin`): run in its own terminal; SPACE = tap, q = quit. It bypasses the TUI's shared adb
  lock, timestamps the keypress immediately, calibrates the phone↔host clock offset via the agent
  `time` command, and sends `tap_wall_ms` with each tap. Agent maps it to the run clock for event
  tMs/wallMs, AutoController attribution and the 350 ms debounce (no arrival-time drift under CPU
  stress). Logs to `~/.local/share/heckler/taps-*.jsonl`. Use this instead of the TUI space key for
  accurate listening passes.

- Listening pass (2026-12-27): heckler-tap + timestamped taps verified (46/59 accepted, 9 correctly skipped,
  median RTT 211 ms; event wallMs == keypress phone time; human gap→tap lag 504–1060 ms). VLC tone runs
  showed 133–168 real click/phase glitches (fine crackles, ~149 ms spacing) with 0 silence gaps while
  AIMP/MusicPlayer/Nocturne had 5–14 clicks per run; compare_runs shows `clk`, analyze_run reports
  `tapClickMatches`. Phase 3 report: `~/Documents/AI_output/261227-heckler-phase3-report.pdf`.

- Tone file format (TUI 2.9.16): default test tone is now **48 kHz mono** (was 22.05 kHz). Reason:
  VLC produced 37 fine click events / 22 s (1.68/s) with the 22.05 kHz mono WAV, but only 3 / 22 s
  (44.1 kHz) and 4 / 22 s (48 kHz) — VLC's low-rate mono resampling crackles, while AIMP, MusicPlayer
  and Nocturne handled 22.05 kHz cleanly. `_ensure_tone_file` skips the push when the remote file
  size already matches.

- D8 (agent 1.6.6): exported control endpoints (AdbStartActivity, AdbCommandReceiver ACTION_CMD,
  ProbeReceiver) are debug-build only; release builds ignore them. Notification-stop/internal pings
  remain functional.

- Clock layout (TUI 2.9.18): the top-right large clock block now shows the **run-relative clock on
  the left** (teal, label RUN, HH:MM:SS) and the **wall clock on the right** (white, label WALL,
  HH:MM:SS). The hundredths (".cc") were removed from both large clocks; log/event/gap timestamps
  still keep centisecond precision.
