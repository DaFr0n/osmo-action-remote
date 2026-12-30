
## Install the app

1. Download `osmo-action-remote-<version>.apk` below on your Android phone (Android 12 or newer).
2. Open it. If Android asks, allow your browser or file manager to install unknown apps.
3. Optional: compare the file with `osmo-action-remote-<version>.apk.sha256`.

## Optional: ESP32 relay (needed to wake the camera)

| File | Board |
| --- | --- |
| `osmo-bridge-esp32c3.bin` | ESP32-C3 with built-in USB |
| `osmo-bridge-esp32s3.bin` | ESP32-S3 with built-in USB (not yet tested on hardware) |
| `osmo-bridge-esp32.bin` | original ESP32 with a CP210x or CH34x USB chip |

Each `.bin` is a complete image: write it at address **`0x0`** with any ESP
flasher, for example [esptool-js](https://espressif.github.io/esptool-js/) in
Chrome, an Android flasher app over USB OTG, or
`esptool write_flash 0x0 osmo-bridge-esp32c3.bin`. Checksums are in `SHA256SUMS`.

Then power the board from a battery or power bank, choose **ESP32 on battery** on
the Connect screen, and accept it once on the camera. On the camera, switch on
Settings > Bluetooth Remote Controller > **Wake Up Camera**. An Action 5 Pro needs
camera firmware 01.04.08.10 or later. Full guide:
[firmware/README.md](https://github.com/DaFr0n/osmo-action-remote/tree/main/firmware#flashing).

## Optional: case for the ESP32-C3 SuperMini

`esp32-c3-supermini-case.3mf` holds both parts, ready to slice.
[How to print it](https://github.com/DaFr0n/osmo-action-remote/tree/main/case).
