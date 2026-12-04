# ScopeLink for Linux

The desktop version of the ScopeLink Android app: shows and controls a ZT703S running
[OpenOSC](https://github.com/bve/OpenOSC) over USB.

## Run

With [uv](https://docs.astral.sh/uv/), from this folder:

```sh
uv run scopelink
```

Plug the instrument in before or after. It needs the same settings as for the Android app (hold
**MENU**): **Files & USB → USB controller** Enabled and **Device → Performance → Run mode** 200 / 100.

Your user needs access to the serial port: be in the `dialout` group, or install the udev rule. The rule
also stops ModemManager from probing the instrument, which keeps the port busy for a while after
every connection:

```sh
sudo cp 70-scopelink.rules /etc/udev/rules.d/
sudo udevadm control --reload
```

Then replug the instrument.

## Screenshots and waveforms

Files go straight to `~/ScopeLink` (change it with `--folder`), named by date and time.

- **Screenshot** saves a PNG of the trace and its readouts, or of the instrument's own screen in **Mirror**.
- **Save CSV** saves every sample of one acquisition, not only the points on screen: `time_s,ch1_V,ch2_V`,
  with time 0 at the trigger and volts at the probe tip. While running it takes the next acquisition;
  while stopped, the one on screen.

## From Python

```python
from scopelink import Scope, save_csv

with Scope() as scope:
    scope.command("CHAN1:SCAL 0.5")
    frame = scope.capture()          # Every sample; scope.frame() is quicker, with 1200 points.
    ch1 = frame.traces[0]
    print(ch1.time, ch1.volts)       # NumPy arrays.
    save_csv("wave.csv", frame)
```

Close the app first: the port takes one program at a time.

## Develop

`uv run pytest` runs the tests against a simulated instrument. `uv run tests/fake_scope.py` starts one
and prints the command that connects the app to it.
