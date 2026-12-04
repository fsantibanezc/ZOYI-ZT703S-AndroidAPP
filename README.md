# ScopeLink

Shows and controls a ZT703S running [OpenOSC](https://github.com/bve/OpenOSC) firmware on a bigger
screen over a USB-C cable. There is an [Android app](#android-app) for phones and tablets and a
[desktop app](#desktop-app) for Linux.

> This is an independent client. It requires the open-source **OpenOSC** firmware by
> [bve/OpenOSC](https://github.com/bve/OpenOSC) on the instrument; it does not work with the stock
> firmware. Install OpenOSC by following its
> [installation guide](https://github.com/bve/OpenOSC#installation). This project is not affiliated
> with OpenOSC or the instrument's manufacturer.

## Android app

![ScopeLink on a tablet: a 1 kHz square wave on CH1 at 500 mV/div and 1 ms/div, with frequency, Vpp, Vrms and mean below the trace and the control panel on the right](docs/images/scope-view.png)

*ScopeLink on a tablet, connected to a ZT703S running OpenOSC 0.21.19: a 1 kHz square wave on CH1.*

- **Scope view**: both channels drawn full-screen on a 10 × 8 division graticule, with the trigger
  point, trigger level and channel grounds marked. Below the traces: per-division scales and
  frequency, Vpp, Vrms and mean for each channel. The side panel has Run/Stop, Single, Auto, Force,
  time/div, trigger position, per-channel on/off, V/div, offset and coupling, and trigger source,
  slope, sweep and level.
- **Mirror view**: the instrument's own 320 × 240 screen, scaled up with sharp pixels, plus a
  virtual keypad (F1–F4, arrows, MENU, MODE, HOLD, AUTO, REL). Works in every mode, including the
  multimeter and the generator.
- **Screenshot** saves the trace and its readouts (or the mirrored screen) to Pictures/ScopeLink.
  **Save CSV** saves every sample of one acquisition to Download/ScopeLink. On Android 8 and 9, both go
  to the app's own folder.

Download the APK from the [latest release](https://github.com/fsantibanezc/ZOYI-ZT703S-AndroidAPP/releases/latest).

## Desktop app

![The desktop app's window: a square wave on CH1 above a sine wave on CH2, readouts below, the control panel on the right, and Screenshot, Save CSV and Open folder buttons at the top](docs/images/desktop-scope.png)

*The desktop app on Linux, here showing the simulated instrument that comes with it.*

A Python app with the same Scope and Mirror views and the same controls as on Android. With
[uv](https://docs.astral.sh/uv/) installed, plug the instrument in and run:

```sh
cd desktop
uv run scopelink
```

- **Screenshot** saves a PNG of the trace and its readouts, as below, or of the instrument's own
  screen in Mirror view.
- **Save CSV** saves every sample of one acquisition: time, and volts for each channel that is on.
- Files go to `~/ScopeLink`, named by date and time.
- The same code works from your own Python scripts, to change settings and read waveforms as NumPy arrays.

<img src="docs/images/desktop-saved.png" width="600" alt="A saved screenshot: the two traces on the graticule with the scales and readouts below, without the window's buttons">

*A picture saved with the Screenshot button (simulated signals).*

The [desktop README](desktop/README.md) covers serial port access, options and a script example.

## Requirements

- For the Android app: a device that supports USB host (OTG), Android 8.0 or later. A tablet in landscape works best.
- OpenOSC firmware on the instrument, 0.21.19 or later (tested on 0.21.19). Hold **MENU** to open
  Settings, then:
  - **Files & USB → USB controller**: Enabled (or Auto);
  - **Device → Performance → Run mode**: 200 / 100. OpenOSC turns USB off in the faster profiles.
- A USB-C cable. The phone or computer supplies power, so the instrument may charge from it.

## Build the Android app

```sh
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or open the folder in Android Studio. Plug the instrument in and Android offers to open
ScopeLink. Tick "always open" and the app also gets USB permission again after the instrument
re-enumerates (MODE key, mode switch).

## Design

| Layer | File | Notes |
| --- | --- | --- |
| USB | `usb/UsbTmcTransport.kt` | Finds the instrument (VID 0x0483, PID 0x572A) and maps USBTMC interface 0 to Android's USB host API: no driver, no third-party library. |
| USBTMC | `scpi/UsbTmc.kt` | The message layer, independent of Android and unit-tested against a fake device. Never has two read requests open (the firmware halts Bulk-OUT for that): a late reply to a timed-out query is read and dropped. USBTMC CLEAR only as recovery after a failed write. |
| SCPI | `scpi/ScpiClient.kt` | One exchange at a time (mutex), IEEE 488.2 blocks, the connection log. |
| Protocol | `scpi/Waveform.kt`, `scpi/ScopeState.kt`, `scpi/LocalMeasure.kt` | Frames of `WAV:FRAM?` / `WAV:ENV?` (volts = (byte − 128 − y-origin) × y-increment), `ACQ:SETT?` / `ACQ:STAT?`, the firmware's step tables, and readouts computed from the frame. |
| UI | `ui/ScopeViewModel.kt`, `ui/ScopeScreen.kt`, `ui/WaveformView.kt` | Compose: polling, controls, the scope and mirror views. |

The commands are documented in [`docs/SCPI_DESKTOP.md`](https://github.com/bve/OpenOSC/blob/main/docs/SCPI_DESKTOP.md) in the OpenOSC repository.

### Frame rate

The instrument answers USB once per pass of its main loop, and a pass is slow while it draws the
trace on its own screen. So a frame is one exchange whenever possible:

- `WAV:SNAP;:WAV:FRAM?` returns the previous record and fetches the next: 1200 points per channel,
  every Nth sample (`WAV:POIN:MODE STR`), which the firmware streams straight from the record.
  Returning the record matters: while a USB session holds one, the instrument refuses its own keys
  ("Finish data transfer first").
- **Peak detect** uses `WAV:ENV? 600` (min/max pairs) instead. It keeps narrow pulses, but the
  firmware stages those pairs 512 bytes per main-loop pass, so it is slower.
- Settings are read when the frame shows a change (sample spacing, points, a channel's scale or
  zero), after a command from the app, and otherwise one field every third frame. OpenOSC 0.22+
  answers the grouped `ACQ:SETT?` / `ACQ:STAT?`; on 0.21.x the app reads the same fields one by one.
- Readouts (frequency, Vpp, Vrms, mean) come from the frame, not from `WAV:MEAS?`, which scans the
  whole record on the instrument. The hardware counter supplies the frequency when the frame cannot.

Measured on a ZT703S with OpenOSC 0.21.19: about 6–9 frames per second with the trace on the
instrument's screen, about 35 with one of its menus open. Tap the fps counter to see the
connection log, with a timing line every 5 s.

## Limits

- A display-only shift or zoom of a trace on the instrument is not visible over USB: the app draws
  at the V/div and offset the instrument reports.
- In Fast mode, readouts are estimates from 1200 points per channel; Vpp can miss narrow peaks.
- A record whose x-origin is 0 (untriggered) is drawn from the left edge.

## License

ScopeLink is licensed under the [GNU General Public License v3.0](LICENSE), the same license as
[OpenOSC](https://github.com/bve/OpenOSC).

All product names and trademarks belong to their respective owners. This project is not
affiliated with or endorsed by the instrument's manufacturer or the OpenOSC project.

## Credits

The instrument side of this app is the [OpenOSC](https://github.com/bve/OpenOSC) firmware (GPL-3.0).
Its USB interface, SCPI commands, step tables and waveform block format are what this app is built on.
