# heckler-tui (draft 0.1.0)

Three-pane terminal UI for the heckler package.

Target terminal: **200 columns × 70 rows** (the layout also works from 104 × 28
upward; resize at any time).

This first draft runs on **invented demo data only** — it does not talk to a
phone, to adb or to the heckler-agent yet. Everything is clearly marked
`DEMO DATA — FICTITIOUS` in the top bar.

## Run

```bash
# interactive demo (needs a real terminal, ~160x50)
python3 tui/heckler_tui.py --demo

# static plain-text preview, 200x70 default
python3 tui/heckler_tui.py --snapshot
python3 tui/heckler_tui.py --snapshot --width 200 --height 70
```

No third-party packages: Python 3.13 standard library + `curses`.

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

At 200x70: header 3 rows; status stream 200x15 on top; below, the left 150
columns stack ANALYSIS (22), EVENTS (16) and GAPS & READOUT (14); CONTROL
fills the right 50x52. Adding cutout or stop events scrolls inside the EVENTS
window only — the gaps/readout window stays pinned at the bottom-left.

## Look and theme

- Nerd Font icon glyphs throughout (requires a Nerd Font such as JetBrains
  Mono Nerd Font; layout still works without it, icons just show as boxes).
- Live telemetry curves use Unicode Braille dot cells (2 columns x 4 dot rows
  per terminal cell, two cells tall = 8 vertical levels, adjacent columns
  connected) instead of one-row block sparklines. Braille is standard Unicode,
  so it renders in JetBrains Mono NF and any other monospace font; Nerd Font is
  only used for the icons, not for the curves.
- **Kanagawa Wave** palette mapped to 256-colour curses pairs (sumiInk3
  background, fujiWhite text, crystalBlue accent, springGreen good, carpYellow
  warn, waveRed bad, crystalPurple memory, surimiOrange keys). Falls back to
  8-colour approximations on limited terminals; plain-text snapshot has no
  colour.

## Demo keys

| key | action |
|---|---|
| `space` | report a simulated cutout at the current moment (held-key auto-repeat is suppressed by arrival cadence; no timed lockout for deliberate presses) |
| `,` | audio has stopped — opens a silence interval at the current moment |
| `.` | audio has continued — closes the interval and records its duration (unrecovered at run end if never pressed) |
| `u` | undo the last active cutout |
| `s` `s` | stop the run (second press within 2 s confirms) |
| `r` | restart the demo after it has finished |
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
