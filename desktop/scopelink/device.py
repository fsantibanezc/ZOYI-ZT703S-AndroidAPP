"""SCPI over the instrument's USB serial port, and the waveform format."""

from __future__ import annotations

import errno
import threading
import time
from dataclasses import dataclass

import numpy as np
import serial
from serial.tools import list_ports

USB_ID = (0x0483, 0x572A)
FAST_POINTS = 1200
PEAK_BUCKETS = 600

# A window of the record: samples [first, end). None is the whole record.
Window = tuple[int, int]


class LinkError(Exception):
    """The link is lost or out of step: close the scope and open it again."""


@dataclass
class Trace:
    channel: int
    peak: bool  # Two samples (minimum, maximum) per point.
    x_increment: float
    x_origin: float  # Seconds from the trigger; 0 for an untriggered record.
    y_increment: float
    volts: np.ndarray  # At the probe tip. Shape (points,), or (points, 2) when `peak`.
    zero: float

    @property
    def time(self) -> np.ndarray:
        return self.x_origin + np.arange(len(self.volts)) * self.x_increment


@dataclass
class Frame:
    sequence: int
    traces: list[Trace]
    first: int = 0  # The record sample the traces start at.
    samples: int = 0  # The record's length; 0 when not known.

    def trigger_index(self, sample_rate: float) -> float | None:
        """The trigger's record sample, or None for an untriggered record (its x-origin counts
        from the record's start instead of from the trigger)."""
        if not self.traces or not sample_rate > 0:
            return None
        index = self.first - self.traces[0].x_origin * sample_rate
        return None if abs(index) < 0.5 else index


def parse_frame(payload: bytes) -> Frame:
    """`sequence,channels`, one `CHANn,<preamble>` line per channel, then the samples in that order."""
    head, rest = payload.split(b"\n", 1)
    sequence, count = (int(x) for x in head.split(b","))
    preambles = []
    for _ in range(count):
        line, rest = rest.split(b"\n", 1)
        preambles.append(line.decode("ascii").split(","))
    traces = []
    for f in preambles:
        # CHANn, format, type, points, count, x-increment, x-origin, x-ref, y-increment, y-origin, y-ref
        peak, points = f[2] == "1", int(f[3])
        size = points * (2 if peak else 1)
        if len(rest) < size:
            raise LinkError("waveform data shorter than its preamble")
        codes = np.frombuffer(rest, np.uint8, size)
        rest = rest[size:]
        zero = float(f[9])
        volts = (codes - float(f[10]) - zero) * float(f[8])
        traces.append(Trace(int(f[0][4:]), peak, float(f[5]), float(f[6]), float(f[8]),
                            volts.reshape(-1, 2) if peak else volts, zero))
    return Frame(sequence, traces)


def save_csv(path, frame: Frame) -> int:
    """Writes `time_s,ch1_V,ch2_V` (the channels that are on); returns the number of rows."""
    first = frame.traces[0]
    columns, names, formats = [first.time], ["time_s"], ["%.10g"]
    for t in frame.traces:
        columns.append(t.volts)
        names.append(f"ch{t.channel}_V")
        formats.append("%.6g")
    np.savetxt(path, np.column_stack(columns), fmt=formats, delimiter=",", header=",".join(names), comments="")
    return len(first.volts)


def find_port() -> str | None:
    return next((p.device for p in list_ports.comports() if (p.vid, p.pid) == USB_ID), None)


class Scope:
    """One SCPI session. Not thread-safe, except `cancel`."""

    def __init__(self, port: str | None = None):
        port = port or find_port()
        if port is None:
            raise LinkError("No instrument found")
        self.port = port
        self._cancelled = threading.Event()
        self._buffer = bytearray()
        self._leased = False
        self._windowed = False  # Whether this session set WAV:STAR/STOP: they can not be unset.
        self._first = 0  # WAV:STAR - 1.
        self._applied: tuple | None = None  # WAV:POIN:MODE, WAV:POIN and the window in force.
        self.samples = 0  # The length of the last frame's record; 0 when not known.
        try:
            self._serial = serial.Serial(port, timeout=0.05, write_timeout=2, exclusive=True)
        except OSError as e:
            reason = {
                errno.EACCES: "no permission. Install 70-scopelink.rules or join the 'dialout' group.",
                errno.EBUSY: "in use by another program. Just after plugging in, this is usually "
                             "ModemManager probing it: wait, or install 70-scopelink.rules.",
                errno.EAGAIN: "in use by another ScopeLink.",
            }.get(e.errno, str(e))
            raise LinkError(f"{port}: {reason}") from e
        try:
            self.identity = self._synchronise()
        except BaseException:
            self.close()
            raise
        self.version = self.identity[3]
        self.meter = self.identity[1] == "XDM1041"  # Multimeter: no scope commands.

    def _synchronise(self) -> list[str]:
        # Opening the port raises DTR, which resets the firmware's session. One packet of an old
        # reply can still be on its way, so the first exchange skips lines until the identification.
        self._write("\n*CLS\n*IDN?\n")
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            line = self._line(deadline - time.monotonic())
            start = line.find(b"OpenOSC,")
            if start >= 0:
                fields = line[start:].decode("ascii", "replace").strip().split(",")
                if len(fields) >= 4:
                    return fields
        raise LinkError(f"{self.port}: not an OpenOSC instrument")

    def close(self):
        self._serial.close()  # Drops DTR: the firmware ends the session and frees its record.

    def cancel(self):
        """Makes a running exchange fail now; may be called from another thread."""
        self._cancelled.set()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    # ---- Exchanges

    def _write(self, text: str):
        try:
            self._serial.write(text.encode("ascii"))
        except OSError as e:
            raise LinkError(f"write failed: {e}") from e

    def _fill(self, deadline: float):
        """Waits for more bytes, until the deadline."""
        while True:
            if self._cancelled.is_set():
                raise LinkError("cancelled")
            try:
                data = self._serial.read(max(1, self._serial.in_waiting))
            except (OSError, TypeError) as e:
                raise LinkError(f"read failed: {e}") from e
            if data:
                self._buffer += data
                return
            if time.monotonic() >= deadline:
                raise LinkError("timed out waiting for the instrument")

    def _take(self, size: int) -> bytes:
        data = bytes(self._buffer[:size])
        del self._buffer[:size]
        return data

    def _line(self, timeout: float) -> bytes:
        deadline = time.monotonic() + timeout
        while (end := self._buffer.find(b"\n")) < 0:
            self._fill(deadline)
        return self._take(end + 1)

    def _release(self) -> str:
        # While a session holds a record, the instrument refuses its own keys ("Finish data transfer
        # first"), so the next message gives it back.
        if not self._leased:
            return ""
        self._leased = False
        return "WAV:SNAP;:"

    def send(self, command: str):
        self._write(f"{self._release()}{command}\n")

    def query(self, command: str, timeout: float = 3) -> str:
        self.send(command)
        return self._line(timeout).decode("ascii", "replace").strip()

    def query_block(self, command: str, timeout: float = 4, progress=None) -> bytes | None:
        """A definite-length block, or None when the instrument answers NAN."""
        self.send(command)
        return self._block(timeout, progress)

    def _block(self, timeout: float, progress=None) -> bytes | None:
        deadline = time.monotonic() + timeout
        while len(self._buffer) < 2:
            self._fill(deadline)
        if self._buffer[:1] != b"#":
            self._line(1)
            return None
        digits = int(chr(self._buffer[1]))
        while len(self._buffer) < 2 + digits:
            self._fill(time.monotonic() + 3)
        size = int(self._take(2 + digits)[2:])
        while len(self._buffer) < size + 1:  # The block and its LF.
            self._fill(time.monotonic() + 3)
            if progress:
                progress(min(1.0, len(self._buffer) / size))
        return self._take(size + 1)[:size]

    def command(self, command: str) -> str | None:
        """Sends a command; returns the instrument's error, or None."""
        self._write("*CLS\n")  # Errors left by earlier queries are not this command's.
        self.send(command)
        error = self.query("SYST:ERR?")
        return None if error.startswith("0") else error

    # ---- Data

    def release(self):
        """Gives back the record held by the last frame, so the instrument's keys work."""
        if self._leased:
            self._leased = False
            self._write("WAV:SNAP\n")

    def frame(self, points: int = FAST_POINTS, peak: bool = False, timeout: float = 4, progress=None,
              window: Window | None = None) -> Frame | None:
        """The next acquisition (or the held one): `points` evenly spaced samples per channel of
        `window`, 0 for all of them, or as many min/max pairs when `peak`. None when no acquisition arrived."""
        return self.poll((), points, peak, timeout, progress, window, ahead=False)[1]

    def _setup(self, points: int, peak: bool, window: Window | None) -> tuple[list[str], tuple]:
        if window is None and self._windowed and self.samples:
            window = (0, self.samples)  # STAR/STOP can not be unset.
        peak = peak and points > 0
        wanted = (peak, PEAK_BUCKETS if peak else points, window)
        commands = [f"WAV:POIN:MODE {'PEAK' if peak else 'STR'}", f"WAV:POIN {wanted[1]}"]
        if window is not None:
            commands += [f"WAV:STAR {window[0] + 1}", f"WAV:STOP {window[1]}"]
        return commands, wanted

    def _apply(self, wanted: tuple):
        self._applied = wanted
        if wanted[2] is not None:
            self._first, self._windowed = wanted[2][0], True

    def poll(self, queries=(), points: int = FAST_POINTS, peak: bool = False, timeout: float = 4, progress=None,
             window: Window | None = None, source: int | None = None, ahead: bool = True) -> tuple[list[str], Frame | None]:
        """A frame, and in the same message setting queries, and with `source` (a channel that is on)
        the record's length (`samples`). With `ahead`, a changed `points`, `peak` or `window` is set
        after the frame, for the next one.

        The instrument answers once per pass of its main loop, so a message costs a pass, but at
        timebases from about 100 us/div anything before WAV:FRAM? in it makes the frame wait
        (28 fps to 8): the queries and settings go after it."""
        commands, wanted = self._setup(points, peak, window)
        if wanted == self._applied:
            commands = []
        elif not ahead or self._applied is None or self._applied[1] == 0:  # Not after a frame of every sample.
            self.send(";:".join(commands))
            self._apply(wanted)
            commands = []
        first = self._first  # The frame is taken with the settings in force now.
        # With WAV:POIN 0 the preamble gives the record's length, and it describes the record the
        # frame was taken from: unchecked against STAR/STOP, it also gives it when they are outside it.
        length = [f"WAV:SOUR CHAN{source}", "WAV:POIN 0", "WAV:PRE?"] if source else []
        if length and not commands:
            commands = [f"WAV:POIN {self._applied[1]}"]
        self.send(";:".join(["WAV:FRAM?", *queries, *length, *commands]))
        payload = self._block(timeout, progress)
        if payload is not None:
            self._leased = True
        replies = [self._line(timeout).decode("ascii", "replace").strip() for _ in queries]
        if length:
            fields = self._line(timeout).decode("ascii", "replace").split(",")
            if len(fields) > 2 and fields[2].strip().isdigit():
                self.samples = int(fields[2])
        self._apply(wanted)
        if payload is None:
            return replies, None
        frame = parse_frame(payload)
        frame.first, frame.samples = first, self.samples
        return replies, frame

    def capture(self, timeout: float = 4, progress=None) -> Frame | None:
        """Every sample of one acquisition, all channels that are on."""
        if self._windowed and not self.samples:
            self.poll((), timeout=timeout, source=1, ahead=False)  # Learns the record's length.
        frame = self.frame(0, timeout=timeout, progress=progress)
        self.release()
        return frame

    def screen(self) -> bytes | None:
        """The instrument's screen as a BMP file."""
        return self.query_block("DISP:DATA?")
