"""The thread that owns the instrument: polls it, and runs the window's requests between polls."""

from __future__ import annotations

import math
import queue
import time
from datetime import datetime
from pathlib import Path

from PySide6.QtCore import QThread, Signal

from .device import LinkError, Scope, find_port, save_csv
from .settings import QUERIES, TIMEBASES, VOLTS, Settings, plain, step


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
                self._jobs = queue.SimpleQueue()  # Requests for the old connection.
                self._values = {}
                self._pending = list(QUERIES)
                self._rotation = self._frames = 0
                self._signature = self._sequence = None
                self.connected.emit(scope.version, scope.meter, screen)
                self._poll(scope)
            except LinkError as e:
                if self._running:
                    print(f"scopelink: {e}; reconnecting")
            finally:
                self._scope = None
                scope.close()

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
        # its own trace. So settings are read when a frame or a command shows they may have changed,
        # and otherwise one every third frame.
        if len(self._values) < len(QUERIES):
            batch, self._pending = self._pending, []
        elif self._pending:
            batch, self._pending = self._pending[:4], self._pending[4:]
        elif self._frames % 3 == 0:
            batch, self._rotation = [QUERIES[self._rotation]], (self._rotation + 1) % len(QUERIES)
        else:
            batch = []
        for q in batch:
            self._values[q] = scope.query(q)
        settings = Settings.parse(self._values)
        if batch:
            self.settings_changed.emit(settings)
        frame = scope.frame(peak=self.peak, timeout=self._timeout(settings))
        self._frames += 1
        if frame:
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
                self._refresh(f"CHAN{ch}:")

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
