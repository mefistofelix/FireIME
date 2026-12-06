# FireIME

Turn Android phones into wireless **gamepads, mice, PC keyboards and MIDI pad grids** for Amazon Fire TV
(and any Android TV), over **Wi‑Fi** or **Bluetooth LE**. Several phones can be connected at the same time:
each one becomes its own player with its own virtual devices, so RetroArch (or any app) sees real, separate
controllers.

| Module   | Runs on        | What it does |
|----------|----------------|--------------|
| `server` | Fire TV        | Advertises itself (UDP discovery + BLE), accepts phones, creates virtual HID devices, exposes a virtual MIDI port |
| `client` | Phone          | Finds TVs automatically, connects to one or more, and offers 4 touch-optimised input modes |
| `protocol` | shared       | Tiny binary protocol used by both |

## How the input reaches other apps

Android does not let a normal app inject input into other apps. FireIME uses a small helper that runs as
the ADB `shell` user (like scrcpy does). Fire OS refuses ADB connections coming from the TV itself, so the
**phone** starts the helper over ADB on Wi‑Fi (port 5555) the first time it connects; the server app then talks
to the helper over loopback TCP (the connecting uid is verified, only the server app is accepted).
The helper creates kernel-level virtual HID devices through `/dev/uhid`:

* **Gamepad** – announced as an Xbox One S Bluetooth controller (`045e:02fd`): Android applies the stock
  Xbox mapping and the kernel's `hid-microsoft` driver provides **rumble**, which is forwarded to the phone's vibrator.
* **Keyboard** (+ consumer keys: Home, Back, media) and **mouse** (with wheel and horizontal scroll).
* **MIDI** goes through a regular `MidiDeviceService` ("FireIME Wireless MIDI"), no privileges needed.

Every phone gets its own devices (created on first use), and keeps the same player number across reconnections.

### One-time setup on the TV

1. *Settings → My Fire TV → Developer options*: enable **ADB debugging** (and *Apps from unknown sources*).
2. Install and open **FireIME Server** once (it then starts by itself at boot).
3. Connect a phone with the FireIME app: the TV shows "Allow USB debugging?" for the phone's key.
   Tick *Always allow* and confirm. After a TV reboot the first phone that connects restarts the helper
   automatically, with no prompt.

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

CI builds both APKs on every push to `main` and publishes them in the rolling
[`latest` release](../../releases/tag/latest). APKs are signed with the shared debug key committed in
`debug.p12` (so updates install over previous builds) unless the `FIREIME_KEYSTORE_B64` /
`FIREIME_KS_PASS` secrets are configured.

```
gradle :server:assembleRelease :client:assembleRelease
```
