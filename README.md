# LaserDroid

Android application driving GRBL 1.1 laser CNCs (reference: Sculpfun S10)
over USB OTG, with a LaserGRBL Wi-Fi server and a web followup page.
Kotlin, Android 10+ (API 29). Current version: 0.17.9.

## Features

- **Machine**: connection over USB OTG, jog, home, unlock, framing,
  air assist, optional Z axis, realtime overrides (feed, power),
  GRBL error and alarm texts, machine limits check.
- **JOB**: open a G-code file (phone, received from LaserGRBL or from
  the browser), full-screen preview with zoom and mm grid, progress,
  elapsed / remaining time, end-of-job notification.
- **Streaming**: Send/Response or Character Counting; a lost `ok` is
  resynchronized instead of blocking the job. After a job ERROR, PLAY
  offers **RESUME** from the last acknowledged line (never automatic).
- **SERVER**
  - GRBL server for LaserGRBL / LightBurn (Telnet 2323, WebSocket 8181):
    RECEIVE (program stored, started on the phone) or BRIDGE mode.
  - **Live followup** (http 8080, access key): state, position,
    progress, times, preview, CNC counters, PAUSE / STOP. Camera:
    NONE, BACK or FRONT (the camera runs only while a browser watches).
    Options: send G-code files from the browser (loaded, never
    started), phone statistics (RAM, CPU, temperatures).
- **Statistics**: laser and job time, jobs completed, lens and belts
  maintenance reminders (phone and web page).
- **Dedicated phone**: kiosk mode (device owner, lock task), start on
  boot, automatic shutdown after the CNC is disconnected (root), QUIT
  button that shuts the phone down in kiosk mode (root), else quits.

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

## Kiosk mode (optional)

Once, from a PC, on a phone without any account:

```
adb shell dpm set-device-owner com.laserdroid/.kiosk.KioskAdminReceiver
```

Leave it from SETTINGS (switch, long press removes the device owner).

## Build and tests

```
./gradlew assembleDebug
./gradlew test          # JVM tests of every core module
```

Tests use the GRBL simulator: they never replace a validation on the
real machine.
