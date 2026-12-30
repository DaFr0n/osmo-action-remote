# DJI Osmo Action BLE protocol notes

Everything here was verified on an Osmo Action 5 Pro (device id `0xFF44`)
unless marked otherwise. Camera firmware matters for wake; see below. Frame layouts and CRC parameters come from DJI's
[Osmo-GPS-Controller-Demo](https://github.com/dji-sdk/Osmo-GPS-Controller-Demo);
behaviour notes come from testing with `tools/mac-probe` and the Android app.

## Two protocols on one link

| Protocol | First byte | Used for |
| --- | --- | --- |
| DJI R SDK | `0xAA` | Control and status: pairing, record, mode, keys, status push |
| DUML | `0x55` | Unsolicited battery/power telemetry (`0x0D/0x02`), not needed by the app |

Sending control commands as DUML does nothing; the camera only acts on R SDK
frames. Both arrive interleaved on the same notify characteristic.

## GATT

Service `fff0`. Enable notifications on `fff4` (camera to phone). Write to
`fff5` with write-without-response (phone to camera). With a small MTU a frame
can be split across writes and notifications; the camera reassembles writes,
and the app reassembles notifications.

## R SDK frame

Little-endian throughout.

```
[0xAA][Ver/Len:2][CmdType:1][Enc:1][Res:3][Seq:2][CRC16:2][CmdSet:1][CmdId:1][payload][CRC32:4]
```

| Field | Notes |
| --- | --- |
| Ver/Len | bits 9..0 = total frame length, bits 15..10 = version (0) |
| CmdType | bits 4..0 = response wanted (0 none, 1 optional, 2 required); bit 5 = this is a response |
| Seq | chosen by the sender; a response echoes it |
| CRC16 | over bytes 0..9. ARC table (reflected poly `0xA001`), init `0x3AA3`, no final xor |
| CRC32 | over everything before it. Reflected poly `0xEDB88320`, init `0x00003AA3`, no final xor |

Both CRCs are checked against DJI's golden frames in the unit tests.

## Pairing handshake

```
phone  -> Connection Request 0x00/0x19   verify_mode 1 = first pairing (camera asks the user)
                                         verify_mode 0 = already paired (no prompt)
camera -> response, ret 0, payload starts with device id (44 FF = Action 5 Pro)
camera -> its own Connection Request with verify_mode 2 and result 0 (allow) or 1 (reject)
phone  -> Connection Response echoing that request's seq
          payload: device id (4) + ret 0 (1) + camera number 0 (4)
phone  -> Status Subscribe 0x1D/0x05     push_mode 3 (periodic + on change), push_freq 20 (2 Hz)
camera -> Status Push 0x1D/0x02 about twice a second from now on
```

Without the phone's Connection Response the camera resends its request
continuously and the session never settles.

Connection Request payload (33 bytes): sender device id (4), MAC length (1),
MAC (16), firmware version 0 (4), reserved (1), verify_mode (1), verify code (2),
reserved (4).

## Commands

| Action | Frame | Payload | Notes |
| --- | --- | --- | --- |
| Start recording | `0x1D/0x03` | device id (4) + `00` + 4 reserved | |
| Stop recording | `0x1D/0x03` | device id (4) + `01` + 4 reserved | |
| Take photo | `0x1D/0x03` start, in Photo mode | as start recording | |
| Switch mode | `0x1D/0x04` | device id (4) + mode (1) + 4 reserved | mode values below |
| Highlight | `0x00/0x11` | key `02`, mode `01`, value `0000` | only while recording; never acknowledged |
| Snapshot key | `0x00/0x11` | key `03`, mode `01`, value `0000` | |
| Record key | `0x00/0x11` | key `01`, mode `01`, value `0000` | toggles; the app uses `0x1D/0x03` instead |
| Sleep | `0x00/0x1A` | `03` | see below |

Command responses start with a return code (0 = success). Record and photo
commands are ignored while the camera is in playback.

An Action 4 answered `0xE4` to the mode switch or recording that followed a photo
in the "Photo + 2s clip" workflow. DJI does not document that code. The app treats
it as "busy", waits for the photo to finish and retries for a few seconds.

## Status push `0x1D/0x02`

| Offset | Field | Values |
| --- | --- | --- |
| 0 | camera mode | `00` Slow Motion, `01` Video, `02` Timelapse, `05` Photo, `0A` Hyperlapse, `28` SuperNight |
| 1 | camera status | `00` screen off, `01` idle, `02` playback, `03` recording or taking a photo, `05` pre-recording |
| 2 | resolution | e.g. 95 = 2.7K 4:3; photo sizes 3/4 in Photo mode |
| 3 | fps index | e.g. 2 = 25 fps; burst count in Photo mode |
| 4 | stabilisation | `0` off, `1` RockSteady, `2` HorizonSteady, `3` RockSteady+, `4` HorizonBalancing (DJI docs) |
| 5 | record time (u16, s) | counts up while recording |
| 11 | timelapse interval (u16) | tenths of a second (DJI docs) |
| 13 | timelapse duration (u16, s) | (DJI docs) |
| 15 | free SD (u32, MB) | |
| 19 | photos left (u32) | |
| 23 | record time left (u32, s) | |
| 27 | custom mode | `1`-`5` = C1-C5, `0` = none (DJI docs) |
| 28 | power mode | `00` normal, `03` asleep |
| 37 | battery % | |

DJI's [`protocol_data_segment.md`](https://github.com/dji-sdk/Osmo-GPS-Controller-Demo/blob/main/docs/protocol_data_segment.md)
has the full field list, including `0x1D/0x06` (mode name and parameters as text).

## App protocol (DUML): settings, custom modes and clock

R SDK cannot change exposure settings, write custom modes or set the clock. The
DUML session DJI Mimo uses can, but not on a link that has carried R SDK: an
Action 4 left the pairing request there unanswered. The app closes the R SDK link
and opens another the way Osmosis does for the Action 4: MTU 517, notifications on
both `fff4` and `fff5`, `01 00` written to `fff4`, then `00/2B` `04 00` and
pairing (`07/45`, token `osmo`, approved once on the camera).

Seen on an Action 4 over Bluetooth: pairing and `02/8E` parameters work (max ISO
was written and read back), `00/6A` answers `E0`, and `02/18`, `1E`, `2A`, `2C`,
`2E`, `38`, `42` and `44` get no reply. The app therefore keeps Bluetooth
connected, reads the Wi-Fi name and password (`07/07`, `07/0E`), joins the
camera's network and sends everything there: a knock on TCP 7001, then DUML in
sequenced packets on UDP 9004 (`Datalink`, `UdpPacket`). Storing a custom mode is
a `02/8E` parameter and stays on Bluetooth.

Over Wi-Fi an Action 4 accepted every setting in the five default presets except:
sharpness -1 and noise reduction +1 while Image Adjustment is on Default (`E3`), Ultra Wide in timelapse
(`E3`), photo size `04` (`E3`), EV once in timelapse and colour when already Normal (`E1`), and `00/6A`
(`E0`). White balance (`cam_image_effect`) matched what was sent. `02/55` reads the clock
back. `02/54` answers `00` but leaves the clock alone; `00/4A` with the local time
moves it. Not yet tried from a clock that is far off. The commands were captured on other Osmo cameras,
mainly an Action 6. The app reads a parameter before writing
it, reads it again afterwards, and skips parameters the camera does not report.

| Setting | Command | Payload |
| --- | --- | --- |
| Parameter read / write | `02/8E` | `00 01 pid:2` / `01 01 pid:2 len value` |
| Stabilisation, FOV | pid `0008`, `0009` | same codes as status; `00` Ultra Wide, `01` Wide, `02` Standard |
| Max ISO | pid `000F` | `04` = 800, each step doubles |
| Slowest auto shutter | pid `0034` | `01`-`05` = 1/100 to 1/1600 |
| Custom mode | pid `002F` | slot, then `00` save current settings, `03` load or `02` delete. `01` overwrites. An Action 4 accepts all four, but refuses to save over a slot in use (`E4`), and `cam_custom_mode_params` then lists the slot: an empty one reads `01 03 <slot> FF 00` |
| Shooting mode | `02/E1` | 1 video, 2 timelapse, 5 photo. An Action 4 accepts 1 and 2 |
| Quick Switch list | unknown | Not in any readable parameter up to `00FF` or subscribed value tried. Deleting a slot removes it. Overwriting one keeps it |
| Image adjustment | pid `0033` | `00` Default, `01` Custom, on an Action 4. On Default it refuses sharpness and noise reduction other than 0 with `E3` |
| Format | `02/18` | resolution, fps, `00 00 00` |
| Exposure mode | `02/1E` | `01 00` auto, `04 00` manual |
| Shutter | `02/28` | `01`, whole:2 (bit 15 = reciprocal), decimals, `00 00 40` |
| ISO | `02/2A` | `00` auto, `03` = 100, each step doubles |
| EV | `02/2E` | 16 + thirds of a stop |
| White balance | `02/2C` | `06`, kelvin/100:2, `00 00`; all zero for auto |
| Sharpness, noise reduction | `02/38`, `02/44` | signed byte |
| Timelapse | `02/6C` | `04 00 00`, interval in 0.1 s:2, duration in s:4, seven zeros |
| Clock | `00/6A` to receiver `28` | `01 00`, unix seconds:8, UTC offset minutes:2, zone name |
| Clock, older cameras | `02/54` (Pocket 2) or `00/4A` | year:2, month, day, hour, minute, second in local time; `02/54` adds UTC offset minutes:2. An Action 4 accepts it |

Replies start with `00` for success; `D9` wrong state, `DF`/`E3` bad value, `E0`
not supported. Sources:
[Osmosis](https://github.com/KonradIT/osmosis) and
[OpenPocketCine](https://github.com/erik-sutton95/OpenPocketCine).

## Sleep and wake

**Sleep works on every route.** After `0x00/0x1A` with `03` the camera sleeps
and answers `ret 0`. The BLE link stays up, status pushes report power mode
`03` (then stop), and the camera answers no further commands, including power
mode `00`.

### Waking: the wake advertisement

The camera wakes when it hears, for about 2-3 s, an advertisement holding only
`0A FF 57 4B 50 <camera address reversed>` ("WKP"). For a camera at
`AA:BB:CC:DD:EE:FF` that is `0A FF 57 4B 50 FF EE DD CC BB AA`, sent as a
connectable undirected advert (`ADV_IND`). The camera answers on the existing
link with a status push showing power mode `00`.

Verified on an Action 5 Pro with the ESP32 relay (`firmware/osmo-bridge`):

| Camera firmware | Advertiser address | Result |
| --- | --- | --- |
| 01.02.03.40 | public (ESP32-C3, original ESP32, DJI's demo, the M5Stick remote's code) | never wakes |
| 01.06.01.04 | public, ESP32-C3 and original ESP32 | **wakes on the first advert**, link kept or dropped |
| 01.06.01.04 | random static, same ESP32-C3 | never wakes |

So two things are needed:

1. **Camera firmware 01.04.08.10 or later.** That release added wake-up for
   DJI's Avinox system. On older firmware no third-party remote we tried could
   wake it.
2. **A public advertiser address.** Same board, same pairing, same packet: only
   the address type decided the outcome.

What did not matter in our tests: the identity sent in the Connection Request
(DJI's sample MAC with a random device id, or an empty identity as the app
sends) and whether the GATT link was still up.

### Why a phone cannot do it alone

Android advertises from a random address. Choosing the address type
(`setOwnAddressType`) is a hidden system API that needs
`BLUETOOTH_PRIVILEGED`, so normal apps cannot pick the public address. The app
still sends the wake advert on the phone route, in case some phone's stack
advertises from its public address, and reports "camera did not wake up"
otherwise. On the ESP32 route the relay sends the same payload from its public
address.

Phone attempts on firmware 01.02.03.40 (all ignored; that firmware ignored the
ESP32 too): non-connectable advert, connectable advert, an advertising set
byte-identical to DJI's packet, with and without the GATT link.
`tools/mac-probe/sniff_wake.py` confirmed the bytes on air. The phone route has
not been re-tested on 01.06.01.04; the random-address result above predicts it
will not wake the camera.

Related discussion: [DJI issue #24](https://github.com/dji-sdk/Osmo-GPS-Controller-Demo/issues/24).

### Which remote the camera listens to

Action 4, ESP32-C3, public address, identical adverts: it woke both times while
linked to the ESP32, and ignored all four adverts while linked to the phone. The
link itself is not needed: after the ESP32 had put the camera to sleep and then
lost power, it still woke the camera once powered again. So what counts is which
remote the camera was last linked to. The app therefore has the ESP32 connect and
put the camera to sleep.

Sleeping with the camera's own button is no different: the link stays up and the
status push reports power mode `03`. If the phone was the last remote, the ESP32
cannot take over any more, because a sleeping camera does not accept new
connections (seen twice). The "ESP32 on battery" route avoids that by keeping the
ESP32 linked all the time, with the phone stepping in for DUML settings only.

With the ESP32 linked, a camera put to sleep with its button ignored the first
3 s broadcast (16 s or less after going to sleep, and 22 s or less) and woke on an
identical one 46 s and 68 s later. After `0x00/0x1A` it woke at once. Whether it needs time or
a second broadcast is not known, so the app repeats until the camera reacts.

### Not a wake method

- `0x00/0x1A` with `00` over the link while asleep: no reply.
- DUML commands over the link (the camera accepts a DJI Mimo style DUML
  session, but the Osmo Nano's wake command `0x53/0x10` wakes neither the
  Action 5 Pro nor the Action 4).

## Sources

- [dji-sdk/Osmo-GPS-Controller-Demo](https://github.com/dji-sdk/Osmo-GPS-Controller-Demo): R SDK frame, CRCs, command payloads, golden test frames
- [rhoenschrat/DJI-Remote](https://github.com/rhoenschrat/DJI-Remote): highlight via the QS key, connectable wake advertising, Action 5 Pro behaviour
- [theserialhobbyist/M5StickCPlus2_Remote_For_DJI_Osmo](https://github.com/theserialhobbyist/M5StickCPlus2_Remote_For_DJI_Osmo): ESP32 remote with sleep and wake for the Action 5 Pro
- [DJI Osmo Action 5 Pro release notes](https://www.dji.com/downloads/products/osmo-action-5-pro): firmware 01.04.08.10 adds wake-up for Avinox
- [dstrat28/action-multicam-remote](https://github.com/dstrat28/action-multicam-remote): independent Action 5 Pro client and its list of BLE limits
- [yigitkonur/lib-osmo-ble](https://github.com/yigitkonur/lib-osmo-ble), [xaionaro-go/djictl](https://github.com/xaionaro-go/djictl), [datagutt/node-osmo](https://github.com/datagutt/node-osmo): DUML framing and Pocket 3 research
