# FireIME

Turn Android phones into wireless **gamepads, mice, PC keyboards and MIDI pad grids** for Amazon Fire TV
(and any Android TV), over **Wi‑Fi** or **Bluetooth LE**. Several phones can be connected at the same time:
each one becomes its own player with its own virtual devices, so RetroArch (or any app) sees real, separate
controllers.

One APK (`FireIME.apk`, package `com.fireime`) for both sides: on a TV it opens the receiver, on a phone the controller.

| Module   | Runs on        | What it does |
|----------|----------------|--------------|
| `app/native/fireimed.c` | Fire TV | The input engine: native daemon (~2 MB RAM, idle = 0% CPU) doing discovery, UDP input and virtual HID devices |
| `app` → `com.fireime.server` | Fire TV | Ships the daemon, status screen, on-demand MIDI device, optional Bluetooth LE bridge. Nothing runs in background by default |
| `app` → `com.fireime.client` | Phone | Finds TVs automatically, connects to one or more, and offers 4 touch-optimised input modes |
| `protocol` | shared       | Tiny binary datagram protocol used by both |

## How the input reaches other apps

Android does not let a normal app inject input into other apps. FireIME's engine, `fireimed`, is a native
single-threaded `epoll` daemon that runs as the ADB `shell` user (like scrcpy's server). Fire OS refuses ADB
connections coming from the TV itself, so the **phone** starts it over ADB on Wi‑Fi (port 5555) when it
connects, and again automatically after a TV reboot. The input path is as short as it gets:

```
phone touch ─UDP─▶ fireimed ─/dev/uhid─▶ kernel HID driver ─▶ Android input ─▶ RetroArch / any app
```

Packets carry a sequence number and session token: duplicates and late packets are dropped, releases are
sent twice, so a lost datagram never leaves a key stuck and never blocks later input (unlike TCP).
The phone holds a low-latency Wi‑Fi lock and reads touches unbuffered while an input screen is open.
The daemon creates kernel-level virtual HID devices through `/dev/uhid`:

* **Gamepad** – announced as an Xbox One S Bluetooth controller (`045e:02fd`): Android applies the stock
  Xbox mapping and the kernel's `hid-microsoft` driver provides **rumble**, which is forwarded to the phone's vibrator.
* **Keyboard** (+ consumer keys: Home, Back, media) and **mouse** (with wheel and horizontal scroll).
* **MIDI** goes through a regular `MidiDeviceService` ("FireIME Wireless MIDI"), no privileges needed.

Every phone gets its own devices (created on first use), and keeps the same player number across reconnections.

### One-time setup on the TV

1. *Settings → My Fire TV → Developer options*: enable **ADB debugging** (and *Apps from unknown sources*).
2. Install the same **FireIME** APK on the TV and open it once (on a TV it opens the receiver screen).
3. Open FireIME on the phone and tap the TV: the TV shows "Allow USB debugging?" for the phone's key.
   Tick *Always allow* and confirm. After a TV reboot, opening the app on the phone restarts the engine
   automatically, with no prompt and nothing to do on the TV.

Bluetooth LE (for phones that are not on the TV's Wi‑Fi) is off by default because it needs a background
service on the TV; turn it on from the TV app.

## Client modes

* **Joypad** (landscape): floating analog sticks, 8-way D-pad, ABXY with slide between buttons, L1/L2/R1/R2,
  Select/Home/Start, L3/R3, haptic ticks and game rumble.
* **Mouse**: touchpad with acceleration, tap = click, two-finger tap = right click, two-finger scroll,
  double-tap-and-drag, scroll strip, dedicated buttons and **air mouse** (gyroscope).
* **Keyboard** (landscape): full PC layout with F-keys, navigation keys, arrows, sticky/lockable modifiers,
  real multi-key rollover, plus a "type text" field that uses the phone's own keyboard.
* **MIDI**: 8×8 Launchpad-style grid (chromatic in fourths or C-major in-key), octave/channel, velocity
  from finger position, sustain, pitch bend and mod wheel.

The top bar of every mode switches TV (when connected to several), sends Back/Home, and jumps between modes.

## Building

CI builds the single APK (`FireIME.apk`, same file for phone and TV) on every push to `main` and publishes it in the rolling
[`latest` release](../../releases/tag/latest). APKs are signed with the shared debug key committed in
`debug.p12` (so updates install over previous builds) unless the `FIREIME_KEYSTORE_B64` /
`FIREIME_KS_PASS` secrets are configured.

```
gradle :app:assembleRelease
```
