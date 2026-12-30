# OsmoActionRemote

A free, open-source **Android** remote for **DJI Osmo Action** cameras. It
controls the camera, sends your own presets straight into **C1-C5**, sets the
camera's clock, and with a small **ESP32 on a battery** wakes it from sleep. No
DJI Mimo, no account, no cloud.

This is a fork of
[retweakeverything/osmo-action-remote](https://github.com/retweakeverything/osmo-action-remote),
which was made for the Osmo Action 5 Pro. The presets, clock, spoken names, battery
relay and case were added here and tested on an **Osmo Action 4** with a Pixel 9 Pro.

<p>
  <img src="docs/screenshots/remote.jpg" alt="Remote: battery, mode, SD space, photos left and the shutter button" width="230">
  <img src="docs/screenshots/workflows.jpg" alt="Workflows: built-in templates and saved workflows" width="230">
  <img src="docs/screenshots/builder.jpg" alt="Workflow builder with a Repeat block and its contents" width="230">
</p>

## Features

### Presets in C1-C5

Set up a preset in the app and save it to a C slot. Nothing has to be created on
the camera first. Six are included, made for hiking, scrambling and night skies:

| Slot | Name | What it is |
| --- | --- | --- |
| C1 | Everyday | Video 4K 16:9 30 fps, RockSteady, Wide, EV -0.3, ISO up to 1600, 5500 K |
| C2 | Scramble | Video 4K 4:3 60 fps, RockSteady, Wide, slowest shutter 1/200, otherwise like C1 |
| C3 | Dusk | Video 4K 16:9 30 fps, RockSteady, Wide, slowest shutter 1/100, ISO up to 3200, 4200 K, noise reduction +1 |
| C4 | Sunset | Timelapse 4K 30 fps, Wide, EV -0.7, ISO up to 800, 5500 K, every 3 s for 1 hour |
| C5 | Astro | Timelapse 4K 30 fps, Ultra Wide, manual 20 s at ISO 3200, 4000 K, every 25 s, unlimited |
| none | Summit photos | Photo 4:3 JPEG + RAW, EV -0.3, ISO up to 800, auto white balance |

- **Edit, add or reset**: mode, resolution, frame rate, stabilisation, field of
  view, exposure, white balance, sharpness, noise reduction, and timelapse interval
  and length. Presets are kept on the phone.
- **Save all to the camera** stores every slot over one connection. A slot that
  already matches is left alone.
- **Overwrites in place**, so slots stay ticked in the camera's Quick Switch list.
  Tick them once on the camera; the app cannot do that.
- **Apply** sends a preset without storing it.
- **Every setting is reported** as accepted or refused, and slots are read back
  after saving. Image Adjustment is set to Custom first, which sharpness and noise
  reduction need on an Action 4.
- **Say preset names** (off by default): the phone says "Everyday" when the camera
  switches to C1. The camera's own voice only says the slot.

The first time after opening the app, the camera asks you to accept it. Sending
uses the camera's own Wi-Fi for a short while. Android calls that permission
"internet"; the app only opens connections to the camera.

### Camera clock

Copies the phone's date, time and time zone with each preset and once a day on
connecting, once it has worked the first time. You can also set it now or pick a time.

### Sleep and wake

A phone cannot wake the camera ([why](docs/PROTOCOL.md#why-a-phone-cannot-do-it-alone)).
An ESP32 can, on a battery and with no cable. Choose how on the Connect screen:

| Connection | ESP32 | Wakes after the app's Sleep | Wakes after the camera's own button |
| --- | --- | --- | --- |
| **Phone Bluetooth** | nearby on a battery, only used for Sleep and Wake | yes | no |
| **ESP32 on battery** | holds the camera; the phone steps in for presets | yes | yes |
| **ESP32 on USB** | plugged into the phone, relays everything; no presets or clock | yes | should, not tested |

The camera only wakes for the remote it was last connected to, so the ESP32 has to
be that remote. After its own button it can ignore the first call; the app keeps
calling for up to a minute.

### Remote and workflows

- **Pairing**: confirm once on the camera, then it reconnects by itself.
- **Live status**: battery, mode, C slot, SD space, recording time, photos left.
- **Remote**: record, take a photo, tag a highlight while recording, switch mode.
- **Workflows**: build capture sequences from blocks (set mode, photo, record for N
  seconds, wait, highlight, repeat, sleep, wake). Pause or stop at any time. Photo
  steps wait until a long exposure is finished and saved.
- **Share workflows** as JSON, from a file or by pasting.
- **Runs in the background** with a notification.
- **Connection log** to share when something goes wrong, and a button that reads the
  camera's settings into it.

### ESP32 firmware and case

- [`firmware/`](firmware/README.md): **osmo-bridge 6** for ESP32-C3, S3 and the
  original ESP32. On a battery it talks to the app over Bluetooth. On a C3 SuperMini
  the blue LED blinks every 3 seconds when it is ready.
- [`case/`](case/README.md): a 20.8 x 25.4 x 7.2 mm **3D printable snap case** for a
  C3 SuperMini, with holes for both LEDs. 3MF, STL, STEP and source. Not printed yet.

## Screenshots

From the original app; the preset screens are not shown.

| Connect | Pairing (phone) | Pairing (camera) |
| --- | --- | --- |
| <img src="docs/screenshots/connect.jpg" alt="Scanning and the list of nearby cameras" width="230"> | <img src="docs/screenshots/pairing.jpg" alt="Phone waiting for confirmation, showing the code" width="230"> | <img src="docs/screenshots/camera-prompt.jpg" alt="Camera showing the same code with Accept and Reject" width="230"> |

| Mode picker | Running workflow | Camera page |
| --- | --- | --- |
| <img src="docs/screenshots/mode.jpg" alt="Mode picker sheet" width="230"> | <img src="docs/screenshots/running.jpg" alt="Workflow running with pause and stop" width="230"> | <img src="docs/screenshots/camera.jpg" alt="Camera page with reconnect, keep-alive, sleep, disconnect and forget" width="230"> |

The Remote also warns when the camera is in playback, where it ignores
commands ([screenshot](docs/screenshots/playback.jpg)).

## Known limitations

- **Waking needs an ESP32** and **Wake Up Camera** switched on, on the camera under
  Settings > Bluetooth Remote Controller. An Action 5 Pro also needs firmware
  01.04.08.10 or later. A camera that is switched off completely is not expected to wake.
- **The ESP32 has to stay powered and in range** of both the phone and the camera in
  the ESP32 on battery mode. It uses power all the time.
- **Quick Switch**: the app cannot read or change which slots are ticked.
- **Low-light enhancement** has to be set on the camera.
- **No live preview or media download.**
- **Screen brightness, screen-off and auto power-off** are not in DJI's
  Bluetooth protocol. Set them on the camera. For long workflows, set auto
  power-off to the longest option, because the app cannot turn the camera back on.
- **Commands are ignored in playback.** Leave playback on the camera first.
- **Tested**: presets, clock and battery relay on an Action 4 only; the remote and
  workflows on an Action 5 Pro by the original author. Action 6 and Osmo 360 use the
  same protocol but are untested.

## Install

1. Download `osmo-action-remote-<version>.apk` from the
   [latest release](https://github.com/DaFr0n/osmo-action-remote/releases/latest) on your phone.
2. Open it. If Android asks, allow your browser or file manager to install
   unknown apps.

If the original project's app is installed, uninstall it first: it is signed with a
different key. Test builds of every change are under
[Actions](https://github.com/DaFr0n/osmo-action-remote/actions/workflows/ci.yml?query=branch%3Amain)
(GitHub sign-in needed); they install as a separate app.

Requires Android 12 or newer with Bluetooth LE. The app asks for Bluetooth
(nearby devices) and notification permissions, and never uses location. The
ESP32 on USB route also needs USB host (OTG) support, which almost every phone has.

To build it yourself, see [`android/README.md`](android/README.md).

## Using it

1. Turn on the camera and open the app. It scans automatically.
2. Tap your camera. The first time, confirm the pairing prompt on the camera.
3. The **Remote** tab opens. The big button records, or takes a photo in Photo
   mode. Use **Mode** to switch modes and **Highlight** while recording.
4. **Presets**: check them, then **Save all to the camera**. The first time, tick
   C1-C5 in the camera's Quick Switch settings afterwards.
5. **Workflows**: run a template, or build your own. A Repeat block shows its
   contents indented underneath; use **Add block inside repeat** to fill it.
   Blocks run exactly as ordered, so set the right mode before capturing.
6. Tap the bar at the top to manage the camera: sleep, wake, disconnect,
   forget, background keep-alive, and the connection log.

## ESP32 relay (optional)

1. **Get a board.** Tested on a battery with an ESP32-C3 SuperMini. ESP32-S3 and
   original ESP32 boards get the same firmware.
2. **Flash it**: [get the firmware](firmware/README.md#get-the-firmware) and write it
   at address `0x0`. Firmware from the original project does not have the battery mode.
3. **Print the [case](case/README.md)** if you like.
4. **Power it** from a battery or power bank. Some power banks switch off when so
   little current is drawn.
5. On the camera, switch on **Settings > Bluetooth Remote Controller > Wake Up Camera**.
6. In the app, choose **ESP32 on battery** and connect. The camera asks you to accept
   the ESP32 once.

Boards, flashing options, building from source and the serial protocol are in
[`firmware/README.md`](firmware/README.md).

## Project layout

| Path | What it is |
| --- | --- |
| [`android/`](android/README.md) | The app: `:protocol` (codec), `:core` (session, reconnect, workflow engine, ESP32 bridge client), `:app` (Bluetooth, USB, UI) |
| [`firmware/`](firmware/README.md) | ESP32 relay firmware (osmo-bridge) and the build script for the release images |
| [`case/`](case/README.md) | 3D printable case for the ESP32-C3 SuperMini |
| [`tools/mac-probe/`](tools/mac-probe/README.md) | Python tools used to reverse-engineer and verify the protocol from a Mac, directly or through the ESP32 relay |
| [`docs/PROTOCOL.md`](docs/PROTOCOL.md) | Verified protocol notes: frame format, CRCs, handshake, commands, status fields |

## Roadmap

- Flash the ESP32 relay from inside the app
- GPS injection from the phone into recordings
- QR code sharing for workflows
- Show the camera's mode details (for example "4K 60fps")
- Test Action 6 and Osmo 360
- Multi-camera control

## Credits

Forked from
[retweakeverything/osmo-action-remote](https://github.com/retweakeverything/osmo-action-remote),
which made the app, the workflows and the USB relay. Built on public reverse-engineering work, especially DJI's own
[Osmo-GPS-Controller-Demo](https://github.com/dji-sdk/Osmo-GPS-Controller-Demo)
(R SDK protocol and CRC parameters),
[rhoenschrat/DJI-Remote](https://github.com/rhoenschrat/DJI-Remote),
[theserialhobbyist/M5StickCPlus2_Remote_For_DJI_Osmo](https://github.com/theserialhobbyist/M5StickCPlus2_Remote_For_DJI_Osmo),
[dstrat28/action-multicam-remote](https://github.com/dstrat28/action-multicam-remote),
[Osmosis](https://github.com/KonradIT/osmosis) and
[OpenPocketCine](https://github.com/erik-sutton95/OpenPocketCine).
Full list in [`docs/PROTOCOL.md`](docs/PROTOCOL.md#sources).

## Disclaimer

Independent project, **not affiliated with, endorsed by, or sponsored by
DJI**. "DJI", "Osmo", and "Osmo Action" are trademarks of their owners, used
only to describe compatibility. Use at your own risk; see [`NOTICE.md`](NOTICE.md).

## License

[MIT](LICENSE).
