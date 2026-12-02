# ScopeLink

Android app that shows a ZT703S running [OpenOSC](https://github.com/bve/OpenOSC) firmware on a
phone or tablet screen over a USB-C cable.

> This is an independent client app. It requires the open-source **OpenOSC** firmware by
> [bve/OpenOSC](https://github.com/bve/OpenOSC) on the instrument; it does not work with the stock
> firmware. Install OpenOSC by following its
> [installation guide](https://github.com/bve/OpenOSC#installation). This project is not affiliated
> with OpenOSC or the instrument's manufacturer.

- **Scope view**: both channels drawn full-screen on a 10 × 8 division graticule, with the trigger
  point, trigger level and channel grounds marked. Below the traces: per-division scales and
  frequency, Vpp, Vrms and mean for each channel. The side panel has Run/Stop, Single, Auto, Force,
  time/div, trigger position, per-channel on/off, V/div, offset and coupling, and trigger source,
  slope, sweep and level.
- **Mirror view**: the instrument's own 320 × 240 screen, scaled up with sharp pixels, plus a
  virtual keypad (F1–F4, arrows, MENU, MODE, HOLD, AUTO, REL). Works in every mode, including the
  multimeter and the generator.

## Requirements

- An Android device that supports USB host (OTG), Android 8.0 or later. A tablet in landscape works best.
- OpenOSC firmware on the instrument, with USB enabled (**Settings → Files & USB → USB controller**:
  Auto or On) and the 200/100 performance profile. OpenOSC turns USB off in the faster profiles.
- A USB-C cable. The phone supplies power, so the instrument may charge from the phone.

## Build and install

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
| USB | `usb/UsbTmcTransport.kt` | USBTMC on interface 0 (VID 0x0483, PID 0x572A) through Android's USB host API: no driver, no third-party library. Uses INITIATE_CLEAR to resynchronise after a timeout. |
| SCPI | `scpi/ScpiClient.kt` | One exchange at a time (mutex), IEEE 488.2 block parsing. |
| Protocol | `scpi/Waveform.kt`, `scpi/ScopeState.kt` | Parses `WAV:ENV?` frames, `ACQ:SETT?`, `ACQ:STAT?`, `WAV:MEAS?`, and holds the firmware's timebase and V/div step tables. |
| UI | `ui/ScopeViewModel.kt`, `ui/ScopeScreen.kt`, `ui/WaveformView.kt` | Compose. Polls `ACQ:SETT?`, `ACQ:STAT?` and `WAV:ENV? 2000` each frame, and measurements every fourth frame. Mirror mode polls `DISP:DATA?`. |

The commands are documented in [`docs/SCPI_DESKTOP.md`](https://github.com/bve/OpenOSC/blob/main/docs/SCPI_DESKTOP.md) in the OpenOSC repository.

## Not yet checked on hardware

The code follows the OpenOSC firmware sources, but it has not yet been run against a real instrument.
Check these first:

1. **Vertical position sign.** The trace is drawn at `(V + CHANn:OFFS) / V/div` divisions above
   the centre (Rigol convention). If the traces sit mirrored about the centre compared with the
   instrument, flip the sign in `WaveformView.yFor` and `drawTrace`.
2. **Untriggered records.** A record whose x-origin is 0 is drawn from the left edge.
3. **Frame rate.** USB is full-speed (12 Mbit/s). One frame is about 8 KB, so expect the
   instrument's own acquisition rate. Mirror mode moves a 150 KB 16-bit BMP per frame and runs at a
   few frames per second.

## Credits

The instrument side of this app is the [OpenOSC](https://github.com/bve/OpenOSC) firmware (GPL-3.0).
Its USB interface, SCPI commands, step tables and waveform block format are what this app is built on.
