"""The thread that owns the instrument: polls it, and runs the window's requests between polls."""

from __future__ import annotations

import math
import queue
import time
from datetime import datetime
from pathlib import Path

from PySide6.QtCore import QThread, Signal

from .device import LinkError, Scope, find_port, save_csv
from .settings import QUERIES, TIMEBASES, VOLTS, Settings, plain, step, window

# Settings that do not change the frame, or that place its window in the record.
UNSEEN = ["TIM:SCAL?", "TRIG:POS?", "ACQ:SRAT?"]
RECORD = ["TIM:SCAL?", "ACQ:SRAT?", "ACQ:MDEP?", "CHAN1:DISP?", "CHAN2:DISP?"]  # Settings a record's length follows.


class Worker(QThread):
    connected = Signal(str, bool, str)  # Firmware version, multimeter profile, screen (SCOP, DMM, GEN).
    disconnected = Signal(str)
    settings_changed = Signal(object)
    frame_ready = Signal(object)
    screen_ready = Signal(bytes)
    fps_changed = Signal(float)
    message = Signal(str)
    saved = Signal(str)
    progress = Signal(float)  # Of a CSV capture: 0 to 1, or -1 when it ended.

    def __init__(self, folder: Path, port: str | None = None):
        super().__init__()
        self.folder, self.port = folder, port
        self.mirror = False
        self.peak = False
        self._running = True
        self._jobs: queue.SimpleQueue = queue.SimpleQueue()
        self._scope: Scope | None = None
        self._values: dict[str, str] = {}

    # ---- Called by the window

    def stop(self):
        self._running = False
        if scope := self._scope:
            scope.cancel()
        self.wait()

    def command(self, text: str):
        self._jobs.put(lambda: self._command(text))

    def key(self, name: str):
        # MODE re-enumerates USB, so its error can not be read.
        self._jobs.put(lambda: self._scope.send("SYST:KEY MODE") if name == "MODE" else self._command(f"SYST:KEY {name}"))

    def scope_mode(self):
        self._jobs.put(lambda: self._scope.send("SYST:MODE SCOP"))

    def adjust(self, what: str, direction: float):
        """Steps a setting from its value at the time the request runs, so quick clicks add up."""
        self._jobs.put(lambda: self._adjust(what, direction))

    def run_stop(self):
        self._jobs.put(lambda: self._command("RUN" if self._values.get("TRIG:STAT?") == "STOP" else "STOP"))

    def save_csv(self):
        self._jobs.put(self._save_csv)

    # ---- Thread

    def run(self):
        while self._running:
            try:
                self._scope = scope = Scope(self.port or find_port())
            except LinkError as e:
                self.disconnected.emit(str(e))
                self._idle(1)
                continue
            try:
                screen = scope.query("SYST:MODE?")
                self._begin()
                self.connected.emit(scope.version, scope.meter, screen)
                self._poll(scope)
            except LinkError as e:
                if self._running:
                    print(f"scopelink: {e}; reconnecting")
            finally:
                self._scope = None
                scope.close()

    def _begin(self):
        """Forgets the last connection's state."""
        self._jobs = queue.SimpleQueue()  # Requests for the old connection.
        self._values = {}
        self._pending = list(QUERIES)
        self._rotation = 0
        self._signature = self._sequence = None
        self._trigger: float | None = None  # The last frame's trigger sample.
        self._record: list | None = None  # RECORD's values when the record's length was last asked for.
        self._ask_length = 0  # Frames that still ask for it.

    def _idle(self, seconds: float):
        end = time.monotonic() + seconds
        while self._running and time.monotonic() < end:
            time.sleep(0.05)

    def _poll(self, scope: Scope):
        count, since = 0, time.monotonic()
        while self._running:
            while not self._jobs.empty():
                self._jobs.get()()
            if self.mirror:
                scope.release()
                if bmp := scope.screen():
                    self.screen_ready.emit(bmp)
            elif scope.meter:
                scope.query("SYST:MODE?")  # Notices a lost link.
                time.sleep(0.3)
            else:
                self._poll_scope(scope)
            count += 1
            if (elapsed := time.monotonic() - since) >= 1:
                self.fps_changed.emit(count / elapsed)
                count, since = 0, time.monotonic()

    def _poll_scope(self, scope: Scope):
        # Each exchange waits for a pass of the instrument's main loop, which is slow while it draws
        # its own trace, so settings are read in the frame's own message. Those a frame shows are
        # read when it, or a command, shows they may have changed; those it can not show (the
        # timebase and trigger position change the screen, not the record) with every frame; and
        # one more in turn, so that the rest follow too.
        unseen = [*UNSEEN, QUERIES[self._rotation]] if len(self._values) == len(QUERIES) else []
        self._rotation = (self._rotation + 1) % len(QUERIES)
        batch = self._pending + [q for q in unseen if q not in self._pending]
        self._pending = []
        known = Settings.parse(self._values) if len(self._values) == len(QUERIES) else None
        # Only the part of the record on the instrument's screen: spread over the whole record, the
        # points would be far apart at short timebases (2 us/div: 12 of 1200 on screen).
        span = window(known, scope.samples, self._trigger) if known else None
        # The record's length (for the window) costs another pass: asked for only while it may change.
        record = [self._values.get(q) for q in RECORD]
        if record != self._record:
            self._record, self._ask_length = record, 3  # A frame or two may still be the last setting's.
        source = None
        if self._ask_length or not scope.samples:
            source = next((n for n, c in enumerate(known.channels, 1) if c.enabled), None) if known else 1
        length = scope.samples
        replies, frame = scope.poll(batch, peak=self.peak, timeout=self._timeout(known) if known else 4,
                                    window=span, source=source)
        if source:
            # Again while it changes (a Roll record grows) or the frame failed (a window past its end).
            self._ask_length = max(self._ask_length - 1, int(scope.samples != length))
        if frame is None:
            self._ask_length = max(self._ask_length, 1)
        before = dict(self._values)
        self._values.update(zip(batch, replies))
        settings = Settings.parse(self._values)
        if self._values != before:
            self.settings_changed.emit(settings)
        if frame:
            self._trigger = frame.trigger_index(settings.sample_rate)
            self._notice(frame, settings)
            self.frame_ready.emit(frame)
        if settings.stopped:
            scope.release()  # Not held while idle: the instrument's keys stay usable.
            time.sleep(0.15)

    @staticmethod
    def _timeout(s: Settings) -> float:
        """A frame in RUN waits for a new acquisition: the firmware allows 1 s plus the record."""
        record = s.depth / s.sample_rate if s.sample_rate > 0 else 0
        spans = [x for x in (record, s.time_scale * 10) if math.isfinite(x)]
        return 4 + 1.2 * max(spans, default=0)

    def _refresh(self, *prefixes: str):
        self._pending += [q for q in QUERIES if q.startswith(prefixes) and q not in self._pending]

    def _notice(self, frame, settings: Settings):
        """Queues the settings behind whatever changed in the frame since the last one."""
        if frame.sequence == self._sequence or settings.stopped:
            self._refresh("TRIG:STAT?")
        self._sequence = frame.sequence
        signature = {t.channel: (t.x_increment, len(t.volts), t.y_increment, t.zero) for t in frame.traces}
        before, self._signature = self._signature, signature
        if before is None or before == signature:
            return
        if before.keys() != signature.keys():
            self._refresh("CHAN1:DISP?", "CHAN2:DISP?")
        for ch in before.keys() & signature.keys():
            if before[ch][:2] != signature[ch][:2]:
                self._refresh("TIM:", "TRIG:POS?", "ACQ:")
            if before[ch][2:] != signature[ch][2:]:
                self._refresh(f"CHAN{ch}:", "TRIG:EDGE:LEV?")  # As for a command to the channel.

    # ---- Requests

    def _command(self, text: str):
        error = self._scope.command(text)
        if error:
            self.message.emit(f"{text}: {error}")
        header, _, value = text.partition(" ")
        if not error and f"{header}?" in self._values:
            self._values[f"{header}?"] = value  # Until it is read back.
        if header.startswith("SYST:"):
            self._refresh("TRIG:STAT?")  # A key: the frames show what else it changed.
        elif header.startswith("CHAN"):
            self._refresh(header[:6], "TRIG:EDGE:LEV?")
        elif header.startswith("TIM:"):
            self._refresh("TIM:", "TRIG:POS?", "ACQ:")
        elif header.startswith("TRIG:"):
            self._refresh("TRIG:")
        elif header in ("RUN", "STOP", "SING", "TFOR"):
            self._refresh("TRIG:STAT?", "TRIG:SWE?")
        else:
            self._refresh("")
        if len(self._values) == len(QUERIES):
            self.settings_changed.emit(Settings.parse(self._values))

    def _adjust(self, what: str, direction: float):
        if len(self._values) < len(QUERIES):
            return
        s = Settings.parse(self._values)
        if what == "time":
            self._command(f"TIM:SCAL {plain(step(TIMEBASES, s.time_scale, direction))}")
        elif what == "position":
            self._command(f"TRIG:POS {plain(min(100, max(0, s.trigger_position + direction)))}")
        elif what == "level":
            self._command(f"TRIG:EDGE:LEV {plain(s.level + direction * s.channels[s.source - 1].scale)}")
        else:
            n = int(what[-1])
            c = s.channels[n - 1]
            if what.startswith("scale"):
                probe = c.probe if c.probe > 0 else 1
                self._command(f"CHAN{n}:SCAL {plain(step(VOLTS, c.scale / probe, direction) * probe)}")
            else:  # The firmware allows 4 divisions either way.
                value = c.offset + direction * c.scale if direction else 0
                self._command(f"CHAN{n}:OFFS {plain(min(4 * c.scale, max(-4 * c.scale, value)))}")

    def path(self, suffix: str) -> Path:
        self.folder.mkdir(parents=True, exist_ok=True)
        stamp = f"{datetime.now():%Y-%m-%d_%H-%M-%S-%f}"[:-3]  # To the millisecond.
        return self.folder / f"scope-{stamp}{suffix}"

    def _save_csv(self):
        if self._scope.meter:
            self.message.emit("No waveform: the instrument is not in oscilloscope mode")
            return
        for q in QUERIES:  # Missing when only the mirror has been shown.
            if q not in self._values:
                self._values[q] = self._scope.query(q)
        self.progress.emit(0)
        try:
            frame = self._scope.capture(self._timeout(Settings.parse(self._values)), self.progress.emit)
            if frame is None:
                self.message.emit("No acquisition arrived. Waiting for a trigger?")
                return
            path = self.path(".csv")
            save_csv(path, frame)
            self.saved.emit(str(path))
        except OSError as e:
            self.message.emit(f"Could not save: {e}")
        finally:
            self.progress.emit(-1)
