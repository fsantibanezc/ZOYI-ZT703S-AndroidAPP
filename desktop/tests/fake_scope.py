"""A pseudo-terminal that answers like OpenOSC 0.21.19. Run it to try the app without an instrument."""

import math
import os
import pty
import struct
import threading
import time
import tty

DEPTH = 65536
RATE = 12.5e6
ZERO = -10  # Codes.
GAIN = 0.02  # Volts per code.


class FakeScope(threading.Thread):
    def __init__(self, meter=False):
        super().__init__(daemon=True)
        self.master, slave = pty.openpty()
        tty.setraw(slave)
        self.slave = slave  # Kept open, so the app can disconnect.
        self.port = os.ttyname(slave)
        self.meter = meter
        self.points = self.sequence = 0
        self.star, self.stop, self.source = 1, 0, 1  # WAV:STAR, WAV:STOP (0: the record's end), WAV:SOUR.
        self.leased = self.peak = self.mute = False
        self.log = []
        self.values = {
            "TRIG:STAT": "TD", "TIM:SCAL": "0.0005", "TRIG:POS": "50", "TRIG:EDGE:SOUR": "CHAN1", "TRIG:EDGE:SLOP": "POS",
            "TRIG:EDGE:LEV": "0.5", "TRIG:SWE": "AUTO", "ACQ:SRAT": str(RATE), "ACQ:MDEP": str(DEPTH),
            "SYST:MODE": "DMM" if meter else "SCOP",
        }
        for n, scale in ((1, "1"), (2, "0.5")):
            self.values |= {f"CHAN{n}:DISP": "1", f"CHAN{n}:SCAL": scale, f"CHAN{n}:OFFS": "0", f"CHAN{n}:COUP": "DC",
                            f"CHAN{n}:PROB": "1", f"CHAN{n}:FCNT": "1000"}

    def code(self, channel, i):
        phase = (i - DEPTH // 2) / RATE * 1000
        value = (1.5 if phase % 1 < 0.5 else -1.5) if channel == 1 else math.sin(2 * math.pi * phase)
        return round(value / GAIN) + ZERO + 128

    def frame(self):
        """WAV:FRAM?: WAV:STAR..WAV:STOP, at most WAV:POIN points (or min/max buckets in PEAK mode)."""
        time.sleep(0.03)  # About the pace of the instrument.
        self.sequence += 1
        on = [n for n in (1, 2) if self.values[f"CHAN{n}:DISP"] == "1"]
        first, end = self.star - 1, self.stop or DEPTH
        if not on or not first < end <= DEPTH:
            return b"NAN\n"
        self.leased = True
        peak = self.peak and self.points > 0
        stride = -(-(end - first) // self.points) if self.points and end - first > self.points else 1
        head, data = f"{self.sequence},{len(on)}\n", b""
        for n in on:
            starts = range(first, end, stride)
            if peak:
                buckets = [[self.code(n, i) for i in range(a, min(a + stride, end))] for a in starts]
                codes = [c for b in buckets for c in (min(b), max(b))]
            else:
                codes = [self.code(n, i) for i in starts]
            # The trigger is in the middle of the record; the x-origin counts from it.
            head += f"CHAN{n},0,{int(peak)},{len(starts)},1,{stride / RATE},{(first - DEPTH // 2) / RATE},0,{GAIN},{ZERO},128\n"
            data += bytes(codes)
        payload = head.encode() + data
        return b"#9%09d" % len(payload) + payload + b"\n"

    def answer(self, command):
        self.log.append(command)
        name, _, value = command.partition(" ")
        if name == "*IDN?":
            return f"OpenOSC,{'XDM1041' if self.meter else 'ZT703S'},0,0.21.19\n".encode()
        if name == "WAV:SNAP":
            self.leased = False
        elif name == "WAV:FRAM?":
            return self.frame()
        elif name == "WAV:POIN":
            self.points = int(value)
        elif name == "WAV:POIN:MODE":
            self.peak = value.upper().startswith("PEAK")
        elif name in ("WAV:STAR", "WAV:STOP") and int(value) >= 1:  # 0 is refused: STOP can not be unset.
            setattr(self, "star" if name == "WAV:STAR" else "stop", int(value))
        elif name == "WAV:SOUR":
            self.source = int(value[-1])
        elif name == "WAV:PRE?":  # As the firmware's with WAV:POIN 0: the whole record.
            if self.values[f"CHAN{self.source}:DISP"] != "1":
                return b"NAN\n"
            return f"0,0,{DEPTH},1,{1 / RATE},{-DEPTH // 2 / RATE},0,{GAIN},{ZERO},128\n".encode()
        elif name == "DISP:DATA?":
            pixels = b"".join(struct.pack("<H", (x // 10) << 11 | (y // 4) << 5) for y in range(240) for x in range(320))
            bmp = struct.pack("<2sIHHIIiiHHIIiiII3I", b"BM", 66 + len(pixels), 0, 0, 66, 40, 320, -240, 1, 16, 3,
                              len(pixels), 0, 0, 0, 0, 0xF800, 0x07E0, 0x001F) + pixels
            return b"#6%06d" % len(bmp) + bmp + b"\n"
        elif name == "SYST:ERR?":
            return b'0,"No error"\n'
        elif name in ("RUN", "STOP"):
            self.values["TRIG:STAT"] = "STOP" if name == "STOP" else "TD"
        elif name.endswith("?"):
            return (self.values.get(name[:-1], "NAN") + "\n").encode()
        elif name in self.values:
            self.values[name] = value
        return b""

    def run(self):
        pending = b""
        while True:
            pending += os.read(self.master, 4096)
            while b"\n" in pending:
                line, pending = pending.split(b"\n", 1)
                for command in filter(None, line.decode().split(";")):
                    reply = self.answer(command.lstrip(":"))
                    if not self.mute:
                        while reply:
                            reply = reply[os.write(self.master, reply[:512]):]


if __name__ == "__main__":
    fake = FakeScope()
    fake.start()
    print(f"scopelink --port {fake.port}", flush=True)
    fake.join()
