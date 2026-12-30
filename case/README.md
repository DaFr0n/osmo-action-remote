# Snap case for the ESP32-C3 SuperMini

A two-part case for the wake relay ([firmware](../firmware/README.md)): a tray
and a lid that clicks on. 20.8 x 25.4 x 7.2 mm closed, about 3 g of PETG.

<p>
  <img src="case.png" alt="The closed case: USB-C at one end and a hole over each LED" width="420">
  <img src="lid.png" alt="Inside the lid: one lip all round, with a clip on each long side" width="420">
</p>

- USB-C open at one end
- A 2 mm hole over each LED: red (power) and blue (relay status)
- One lip around the whole lid, broken only at the USB-C socket
- A notch opposite the USB end to lift the lid with a fingernail
- BOOT and RST are covered. Take the lid off to reach BOOT.

**Not printed or tested yet.** The snap forces are simulated and can be off by
half. Have someone who knows 3D printing look the design over before you rely on it.

| File | Use |
| --- | --- |
| `esp32-c3-supermini-case.3mf` | Both parts laid out, with print settings |
| `tray.stl`, `lid.stl` | The parts on their own, lying the way they print |
| `esp32-c3-supermini-case.step` | The assembled model for CAD, with a stand-in for the board |
| `source/` | The parametric design as text (Partdown) |

## Which board

A bare ESP32-C3 SuperMini, 22.5 x 18 mm, **without header pins**. The LED holes
follow the maker's drawing and were compared with a photo of one real board; they
agree within about 0.4 mm. The "Plus" and other SuperMini versions are not checked.
The underside must be flat: there is 0.8 mm of room for solder.

## Printing

PETG, 0.4 mm nozzle, 0.2 mm layers, 3 walls, 100% infill, no supports. Laid out
for a Flashforge AD5X; choose the printer, filament and bed yourself.

1. Clear any strings from the two slots above the clips and from the LED holes.
2. Lay the board in the tray, USB-C in the opening. It must lie flat.
3. Press on the middle of both long sides until the lid clicks.

How far the clips reach in is `bite` in `source/lid.part.txt`, now 0.40 mm. Simulated:

| Printer runs | To close | To open | Peak stretch (PETG guide limit 2.5%) |
| --- | --- | --- | --- |
| loose | 7 N | 6 N | 1.0% |
| typical | 27 N | 21 N | 2.1% |
| tight | 49 N | 41 N | 2.7%, the clips may crack |

If the lid is stiff, do not force it: try 0.30 mm. Do not go above 0.40 mm, or the
clips no longer fit their pockets. After changing it, export the STL, 3MF and STEP again.

After an hour closed and powered, feel the case. If it is hot instead of warm,
unplug it. Heat has not been tested. The case is not waterproof.
