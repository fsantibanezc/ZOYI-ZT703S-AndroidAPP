"""Scope settings as the instrument reports them, its step tables, and readouts from a frame."""

from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np

from .device import Trace

# Read one by one: the grouped ACQ:SETT? needs OpenOSC 0.22, these work on every version.
QUERIES = [
    "TRIG:STAT?", "TIM:SCAL?", "TRIG:POS?", "CHAN1:DISP?", "CHAN1:SCAL?", "CHAN1:OFFS?", "CHAN2:DISP?",
    "CHAN2:SCAL?", "CHAN2:OFFS?", "CHAN1:COUP?", "CHAN1:PROB?", "CHAN2:COUP?", "CHAN2:PROB?",
    "TRIG:EDGE:SOUR?", "TRIG:EDGE:SLOP?", "TRIG:EDGE:LEV?", "TRIG:SWE?", "ACQ:SRAT?", "ACQ:MDEP?",
    "CHAN1:FCNT?", "CHAN2:FCNT?",
]

TIMEBASES = [m * 10.0**e for e, ms in (
    (-9, (10, 25, 50, 100, 250, 500)), (-6, (1, 2, 5, 10, 20, 50, 100, 200, 500)),
    (-3, (1, 2, 5, 10, 20, 50, 100, 200, 500)), (0, (1, 2, 5, 10, 20))) for m in ms]
VOLTS = [0.02, 0.04, 0.05, 0.1, 0.2, 0.5, 1, 2, 2.5, 5, 10]  # At the input: times the probe factor.


def step(table: list[float], current: float, direction: int) -> float:
    if direction > 0:
        return next((v for v in table if v > current * 1.001), current)
    return next((v for v in reversed(table) if v < current * 0.999), current)


def number(text: str) -> float:
    try:
        return float(text)
    except ValueError:
        return math.nan


def plain(value: float) -> str:
    """Decimal text without an exponent."""
    return np.format_float_positional(value, precision=9, fractional=False, trim="-")


@dataclass
class Channel:
    enabled: bool
    ac: bool
    probe: float
    scale: float  # Volts per division at the probe tip.
    offset: float  # Volts: a trace sits (v + offset) / scale divisions above the centre.
    counter: float


@dataclass
class Settings:
    trigger: str  # TD, WAIT, RUN, AUTO or STOP
    sweep: str
    time_scale: float
    trigger_position: float  # Percent of the screen's width.
    source: int
    rising: bool
    level: float
    sample_rate: float
    depth: float
    channels: list[Channel]

    @property
    def stopped(self) -> bool:
        return self.trigger == "STOP"

    @classmethod
    def parse(cls, v: dict[str, str]) -> Settings:
        def channel(n):
            return Channel(v[f"CHAN{n}:DISP?"] == "1", v[f"CHAN{n}:COUP?"].upper() == "AC",
                           *(number(v[f"CHAN{n}:{k}?"]) for k in ("PROB", "SCAL", "OFFS", "FCNT")))
        return cls(v["TRIG:STAT?"], v["TRIG:SWE?"], number(v["TIM:SCAL?"]), number(v["TRIG:POS?"]),
                   2 if v["TRIG:EDGE:SOUR?"].endswith("2") else 1, not v["TRIG:EDGE:SLOP?"].upper().startswith("NEG"),
                   number(v["TRIG:EDGE:LEV?"]), number(v["ACQ:SRAT?"]), number(v["ACQ:MDEP?"]),
                   [channel(1), channel(2)])


@dataclass
class Readouts:
    frequency: float
    peak_to_peak: float
    rms: float
    mean: float


def measure(trace: Trace, counter: float = math.nan) -> Readouts:
    """Readouts from the frame itself: WAV:MEAS? would make the instrument scan its whole record."""
    v = trace.volts
    mid = v.mean(axis=1) if trace.peak else v
    low, high = float(v.min()), float(v.max())
    frequency = math.nan
    if high > low:
        centre, band = (high + low) / 2, (high - low) * 0.1
        index = np.flatnonzero(np.abs(mid - centre) > band)  # Hysteresis: the points clearly high or low.
        above = mid[index] > centre
        edges = index[1:][above[1:] & ~above[:-1]]
        if len(edges) >= 2:
            frequency = (len(edges) - 1) / ((edges[-1] - edges[0]) * trace.x_increment)
    # Every Nth sample aliases a fast signal: the hardware counter does not.
    if math.isfinite(counter) and (math.isnan(frequency) or counter * trace.x_increment > 0.25):
        frequency = counter
    return Readouts(frequency, high - low, float(np.sqrt(np.mean(mid**2))), float(mid.mean()))


def si(value: float, unit: str, digits: int = 4, trim: bool = False) -> str:
    """Engineering notation: 0.0005 s is "500.0 µs", or "500 µs" trimmed."""
    if not math.isfinite(value):
        return f"--- {unit}"
    if value == 0:
        return f"0 {unit}"
    scale, prefix = next(((s, p) for s, p in ((1e9, "G"), (1e6, "M"), (1e3, "k"), (1, ""), (1e-3, "m"), (1e-6, "µ"))
                          if abs(value) >= s * 0.9995), (1e-9, "n"))
    scaled = value / scale
    decimals = min(6, max(0, digits - 1 - math.floor(math.log10(abs(scaled)))))
    text = f"{scaled:.{decimals}f}"
    if trim and "." in text:
        text = text.rstrip("0").rstrip(".")
    return f"{text} {prefix}{unit}"
