# LaserDroid

LaserDroid turns an Android phone into the controller of a GRBL 1.1
laser engraver (reference: Sculpfun S10). The phone is plugged into
the CNC over USB OTG and drives it alone: no PC is needed during a
job. It can also receive programs from LaserGRBL / LightBurn over
Wi-Fi, and let you follow the engraving from any browser.

Kotlin, Android 10+ (API 29). Current version: 0.18.1.

## Screens

The app has five tabs. A status bar on top always shows the machine
state (OFFLINE, IDLE, RUN, HOLD, ALARM…), the X / Y (Z) work position
and a PC badge when LaserGRBL is connected. An alarm shows a red banner
with the GRBL alarm text and the way out (HOME or UNLOCK).

### JOG

- Arrows X / Y (and Z+ / Z- when the Z axis is enabled), with a step
  (mm) and a speed (mm/min) to choose.
- HOME, UNLOCK, RESET, STOP JOG.
- SET ZERO: the current position becomes the work origin.
- LASER 2 %: low-power pointer to place the material (power set in
  SETTINGS).

### JOB

- MENU: Library (programs stored on the phone), Import from phone
  (file picker), Received from remote (LaserGRBL or browser), Recent
  files. Accepted: .nc, .gcode, .gc, .ngc, .g, .tap, .cnc, .txt.
- Program analysis: bounds, estimated time, warnings (unknown
  commands, out of travel…).
- Preview: full-screen in landscape, zoom, mm grid, engraved part
  drawn as the job runs, laser head position.
- FRAME: traces the program outline at low power. CENTER: moves the
  head to the center of the program.
- Air (M8) and Dry run (laser off) options.
- START / PAUSE / RESUME / STOP, progress, elapsed and remaining time.
- Realtime overrides: SPEED and POWER -10 % / 100 % / +10 %.
- Recovery: after a USB disconnection or a lost `ok` (job ERROR), PLAY
  offers RESUME from the last acknowledged line, Restart or Cancel.
  A job is never resumed automatically.
- End of job notification and sound.

### REMOTE

**GRBL server (LaserGRBL, LightBurn)**: Telnet 2323, and optionally
WebSocket 8181 (LaserGRBL "LaserWebESP8266"). Any GRBL sender with a raw
TCP or WebSocket connection works.

- RECEIVE mode: the PC sends the program, LaserDroid stores it (JOB,
  Received from remote) and loads it; you start and follow the job on
  the phone. Jog / Unlock from the PC can be relayed.
- BRIDGE mode: the PC drives the machine through the phone; phone
  controls are locked meanwhile. Feed hold if the PC is lost while
  moving (option). DISCONNECT PC button.

**Live followup (browser)**: web page on `http://<phone>:8080`, protected
by a 6-digit access key (NEW ACCESS KEY to change it). The address and
key are shown at the top of REMOTE.

- Page: machine state, position, job name, progress bar, elapsed and
  remaining time, live preview of the program with the engraved part,
  machine usage and maintenance counters, PAUSE and STOP (resume stays
  on the phone).
- Live followup off: all its options are greyed out (same for the GRBL
  server).
- Camera: NONE (followup without camera, camera settings greyed out),
  BACK or FRONT; resolution
  640x480 / 1280x720, 5 / 10 / 15 fps, rotation in the browser,
  exposure (-2..+2 EV, less laser glare). The camera runs only while a
  browser watches.
- Option: send G-code files from the browser (button or drag and drop).
  The file is stored and loaded (READY), never started.
- Option: phone statistics on the page: RAM, CPU and memory of
  LaserDroid, battery level and temperature, camera resolution and
  frame rate. Phone CPU load and SoC temperature need root (see below).

Never point the camera at the laser beam or its direct reflection.

### MACHINE

- GRBL console: DETECT, STATUS (`?`), `$$` (settings), `$I` (build
  info), free commands, CLEAR. GRBL error and alarm codes are shown with
  their text.
- STATS: laser time, job time, jobs completed, lens cleaning and belts
  check reminders (confirmed once serviced).
- Log of the app (level set in SETTINGS). Results of the buttons and commands of this tab are always shown, whatever the level.

### SETTINGS

- Low laser power for FRAME and the LASER button (% of `$30`), FRAME /
  CENTER speed.
- Connect to the CNC at launch: one attempt when LaserDroid opens (waits
  up to 15 s for the USB adapter). Never starts or resumes a job.
- Z axis (Z+ / Z- in JOG, Z in SET ZERO).
- Fast streaming (character counting): fills the GRBL buffer, smoother
  raster engraving. Off: send/response, one line at a time.
- Check machine limits (`$130` / `$131`): START, FRAME and CENTER are
  refused when the program leaves the machine travel.
- Icons only on buttons (smaller buttons).
- Start LaserDroid when the phone starts; use LaserDroid as home screen.
- Dedicated mode (kiosk): the phone stays locked on LaserDroid (no
  status bar, no lock screen, no other app; power menu kept). Needs a
  PC once, on a phone without account:
  `adb shell dpm set-device-owner com.laserdroid/.kiosk.KioskAdminReceiver`.
  Long press on the switch removes the dedicated mode.
- Shut down the phone after the CNC is disconnected for N minutes
  (root; warning 1 min before, cancelled if the CNC comes back or a job
  is active).
- Log level, notification sounds (TEST).
- QUIT: in kiosk mode, shuts the phone down (root; otherwise hold the
  power button); else stops the service and closes the app.

## What needs root

LaserDroid works without root. Root (`su`, e.g. Magisk) is used only for:

| Function | Without root |
|---|---|
| Automatic shutdown after the CNC is disconnected (SETTINGS) | Not available: an error is logged at the end of the countdown |
| QUIT in kiosk mode: shut the phone down | Message: hold the power button |
| Web page statistics: phone CPU load and SoC temperature | Shown as unavailable; the other values work |

Root access is asked when the automatic shutdown is chosen, so that the
grant prompt is answered at that moment. Kiosk mode does not need root
(device owner, set once with adb).

## Modules

| Module | Role | Android |
|---|---|---|
| `communication-api` | `SerialTransport`: byte link, independent of the CNC protocol | no |
| `communication-usb` | USB serial transport (usb-serial-for-android, 115200 8N1) | yes |
| `communication-network` | Telnet / WebSocket servers (LaserGRBL), HTTP followup page | no |
| `controllers-api` | `CncController` abstraction, states, results, events | no |
| `controllers-grbl` | GRBL 1.1 driver: parser, line buffer, jog builder | no |
| `simulator` | GRBL simulator and fake transport (tests) | no |
| `core-gcode` | Normalizer, analyzer (bounds, duration, preview), modal tracker | no |
| `core-streaming` | Send/Response streaming engine (critical module) | no |
| `core-machine` | `MachineManager`: machine arbiter, jog, workshop functions | no |
| `core-jobs` | `JobManager`: job lifecycle, recovery, workshop G-code | no |
| `core-remote` | LaserGRBL reception (virtual GRBL) and bridge modes | no |
| `app` | Foreground service, UI (Views), settings, logs, history | yes |

Dependencies go from `app` towards the core; the core never depends on
Android, the UI never writes to the USB link directly.

## Safety rules

- A job is never started or resumed automatically (reconnection,
  program received from LaserGRBL, boot).
- A job owns the machine (`MachineManager.beginJob`): manual commands
  are refused meanwhile.
- An `ok` is not the end of a motion: a job is completed when the
  controller reports Idle after the last acknowledgement.
- Any change to `core-streaming` must pass its regression tests.

## Build and tests

```
./gradlew assembleDebug
./gradlew test          # JVM tests of every core module
```

Tests use the GRBL simulator: they never replace a validation on the
real machine.
