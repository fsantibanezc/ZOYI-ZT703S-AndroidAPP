"""The window: the scope and mirror views of the Android app, plus screenshot and CSV buttons."""

from __future__ import annotations

import argparse
import math
import signal
import sys
from pathlib import Path

import numpy as np
from PySide6.QtCore import QPointF, Qt, QTimer, QUrl
from PySide6.QtGui import QColor, QDesktopServices, QImage, QPainter, QPen, QPolygonF
from PySide6.QtWidgets import (QApplication, QButtonGroup, QFrame, QGridLayout, QHBoxLayout, QLabel, QMainWindow,
                               QPushButton, QScrollArea, QStackedWidget, QVBoxLayout, QWidget)

from .device import Frame
from .settings import Settings, measure, si
from .worker import Worker

CHANNEL_COLORS = ["#ffd84d", "#4dd8ff"]
TRIGGER_COLOR = "#ff8a3d"
STYLE = """
* { color: #e8edf2; font-size: 14px; }
QMainWindow, QWidget#page, QStackedWidget { background: #0b0e12; }
QWidget#panel, QScrollArea#panel { background: #141a21; border: none; }
QLabel { background: transparent; }
QLabel#muted { color: #8a96a3; }
QLabel#mono { font-family: monospace; }
QLabel#badge { color: black; font-weight: bold; border-radius: 4px; padding: 3px 10px; }
QPushButton { background: #26303b; border: none; border-radius: 6px; padding: 7px 10px; }
QPushButton:hover { background: #32404e; }
QPushButton:pressed { background: #3f5163; }
QPushButton:checked { background: #2f6fab; }
QPushButton:disabled { color: #5d6873; }
QPushButton#run { color: black; font-weight: bold; }
QScrollBar:vertical { background: #141a21; width: 8px; }
QScrollBar::handle:vertical { background: #3c4a5a; border-radius: 4px; min-height: 30px; }
QScrollBar::add-line, QScrollBar::sub-line { height: 0; }
QScrollBar::add-page, QScrollBar::sub-page { background: none; }
"""


def label(text="", name="", color=None) -> QLabel:
    w = QLabel(text, objectName=name)
    if color:
        w.setStyleSheet(f"color: {color};")
    return w


def button(text, on_click, **properties) -> QPushButton:
    w = QPushButton(text, **properties)
    w.setFocusPolicy(Qt.NoFocus)
    w.clicked.connect(lambda: on_click())
    return w


class Choice(QWidget):
    """A row of buttons of which one is chosen."""

    def __init__(self, options, on_select):
        super().__init__()
        row = QHBoxLayout(self, spacing=2)
        row.setContentsMargins(0, 0, 0, 0)
        self.group = QButtonGroup(self)
        for i, text in enumerate(options):
            b = button(text, lambda i=i: on_select(i), checkable=True)
            self.group.addButton(b, i)
            row.addWidget(b)

    def select(self, i):
        if b := self.group.button(i):
            b.setChecked(True)


class Stepper(QWidget):
    def __init__(self, text, on_step, on_reset=None):
        super().__init__()
        row = QHBoxLayout(self, spacing=4)
        row.setContentsMargins(0, 0, 0, 0)
        name = label(text, "muted")
        name.setFixedWidth(62)
        self.value = label("", "mono")
        self.value.setAlignment(Qt.AlignCenter)
        row.addWidget(name)
        for w in (button("−", lambda: on_step(-1)), self.value, button("+", lambda: on_step(1))):
            row.addWidget(w, 1 if w is self.value else 0)
        if on_reset:
            row.addWidget(button("0", on_reset))


class Plot(QWidget):
    """A 10 x 8 division graticule with the traces, trigger point, trigger level and channel grounds."""

    def __init__(self):
        super().__init__()
        self.settings: Settings | None = None
        self.frame: Frame | None = None
        self.setMinimumSize(400, 300)

    def paintEvent(self, _):
        p = QPainter(self)
        w, h = self.width(), self.height()
        p.fillRect(self.rect(), QColor("#0b0e12"))
        for i in range(11):
            p.setPen(QColor("#3c4a5a" if i == 5 else "#26303b"))
            x = min(w - 1, w * i // 10)
            p.drawLine(x, 0, x, h)
        for i in range(9):
            p.setPen(QColor("#3c4a5a" if i == 4 else "#26303b"))
            y = min(h - 1, h * i // 8)
            p.drawLine(0, y, w, y)
        p.setPen(QColor("#3c4a5a"))
        for i in range(51):
            p.drawLine(w * i // 50, h // 2 - 4, w * i // 50, h // 2 + 4)
        for i in range(41):
            p.drawLine(w // 2 - 4, h * i // 40, w // 2 + 4, h * i // 40)
        s = self.settings
        if s is None or not s.time_scale > 0:
            return
        p.setRenderHint(QPainter.Antialiasing)
        fraction = s.trigger_position / 100 if math.isfinite(s.trigger_position) else 0.5

        def y_of(volts, c):
            return h / 2 - (volts + c.offset) / c.scale * h / 8

        span = s.time_scale * 10
        for t in self.frame.traces if self.frame else []:
            c = s.channels[t.channel - 1]
            if not c.enabled or not c.scale > 0:
                continue
            left = 0 if t.x_origin == 0 else -fraction * span  # x_origin 0: not triggered.
            x = (t.time - left) / span * w
            seen = np.flatnonzero((x >= -2) & (x <= w + 2))
            if not len(seen):
                continue
            # One point either side, so the line reaches the edges when samples are far apart.
            part = slice(max(0, seen[0] - 1), seen[-1] + 2)
            xs, ys = x[part], y_of(t.volts[part], c)
            if t.peak:
                xs = np.repeat(xs, 2)
            points = QPolygonF([QPointF(a, b) for a, b in zip(xs.tolist(), ys.ravel().tolist())])
            p.setPen(QPen(QColor(CHANNEL_COLORS[t.channel - 1]), 1.6))
            p.drawPolyline(points)

        def marker(color, *points):
            p.setPen(Qt.NoPen)
            p.setBrush(QColor(color))
            p.drawPolygon(QPolygonF([QPointF(*q) for q in points]))

        for c, color in zip(s.channels, CHANNEL_COLORS):
            if c.enabled and c.scale > 0:
                y = y_of(0, c)
                marker(color, (0, y - 7), (12, y), (0, y + 7))
        c = s.channels[s.source - 1]
        if c.enabled and c.scale > 0 and math.isfinite(s.level):
            y = y_of(s.level, c)
            line = QColor(TRIGGER_COLOR)
            line.setAlphaF(0.5)
            p.setPen(QPen(line, 1.5, Qt.DashLine))
            p.drawLine(QPointF(0, y), QPointF(w, y))
            marker(TRIGGER_COLOR, (w, y - 7), (w - 12, y), (w, y + 7))
        x = fraction * w
        marker(TRIGGER_COLOR, (x - 8, 0), (x + 8, 0), (x, 12))


class ScopeView(QWidget):
    def __init__(self, worker: Worker):
        super().__init__()
        self.worker = worker
        row = QHBoxLayout(self, spacing=0)
        row.setContentsMargins(0, 0, 0, 0)
        self.display = QWidget(objectName="page")  # What a screenshot shows.
        column = QVBoxLayout(self.display)
        self.plot = Plot()
        column.addWidget(self.plot, 1)
        scales, self.readouts = QHBoxLayout(spacing=20), []
        self.scales = [label("", "mono", c) for c in (*CHANNEL_COLORS, None, TRIGGER_COLOR)]
        for w in self.scales:
            scales.addWidget(w)
        scales.addStretch()
        column.addLayout(scales)
        for color in CHANNEL_COLORS:
            w = label("", "mono", color)
            self.readouts.append(w)
            column.addWidget(w)
        row.addWidget(self.display, 1)
        row.addWidget(self._controls())

    def _controls(self) -> QWidget:
        w = self.worker
        panel = QWidget(objectName="panel")
        column = QVBoxLayout(panel, spacing=7)

        def title(text, color=None):
            t = label(text)
            t.setStyleSheet(f"font-weight: bold; color: {color or '#ffffff'};")
            return t

        def add(*widgets):
            for x in widgets:
                column.addWidget(x)

        grid = QGridLayout(spacing=6)
        self.run = button("STOP", w.run_stop, objectName="run")
        grid.addWidget(self.run, 0, 0)
        grid.addWidget(button("SINGLE", lambda: w.command("SING")), 0, 1)
        grid.addWidget(button("AUTO", lambda: w.command("AUT")), 1, 0)
        grid.addWidget(button("FORCE", lambda: w.command("TFOR")), 1, 1)
        column.addLayout(grid)

        acquisition = Choice(["Fast", "Peak detect"], lambda i: setattr(w, "peak", i == 1))
        acquisition.select(0)
        self.time = Stepper("Time/div", lambda d: w.adjust("time", d))
        self.position = Stepper("Trig pos", lambda d: w.adjust("position", 5 * d))
        add(title("Acquisition"), acquisition, title("Horizontal"), self.time, self.position)

        self.channels = []
        for n, color in enumerate(CHANNEL_COLORS, 1):
            on = button("On", lambda n=n: w.command(f"CHAN{n}:DISP {int(self.channels[n - 1][0].isChecked())}"), checkable=True)
            head = QHBoxLayout()
            head.addWidget(title(f"CH{n}", color), 1)
            head.addWidget(on)
            column.addLayout(head)
            scale = Stepper("V/div", lambda d, n=n: w.adjust(f"scale{n}", d))
            offset = Stepper("Offset", lambda d, n=n: w.adjust(f"offset{n}", d / 2), lambda n=n: w.adjust(f"offset{n}", 0))
            coupling = Choice(["DC", "AC"], lambda i, n=n: w.command(f"CHAN{n}:COUP {('DC', 'AC')[i]}"))
            add(scale, offset, coupling)
            self.channels.append((on, scale, offset, coupling))

        self.source = Choice(["CH1", "CH2"], lambda i: w.command(f"TRIG:EDGE:SOUR CHAN{i + 1}"))
        self.slope = Choice(["Rising ↑", "Falling ↓"], lambda i: w.command(f"TRIG:EDGE:SLOP {('POS', 'NEG')[i]}"))
        self.sweeps = ["AUTO", "NORM", "SING"]
        self.sweep = Choice(self.sweeps, lambda i: w.command(f"TRIG:SWE {self.sweeps[i]}"))
        self.level = Stepper("Level", lambda d: w.adjust("level", d / 5))
        add(title("Trigger", TRIGGER_COLOR), self.source, self.slope, self.sweep, self.level)
        column.addStretch()

        scroll = QScrollArea(objectName="panel", widgetResizable=True)
        scroll.setWidget(panel)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        scroll.setFixedWidth(300)
        return scroll

    def set_settings(self, s: Settings):
        self.plot.settings = s
        self.plot.update()
        self.run.setText("RUN" if s.stopped else "STOP")
        self.run.setStyleSheet(f"background: {'#3ddc84' if s.stopped else '#ff5252'};")
        self.time.value.setText(si(s.time_scale, "s", 3, True))
        self.position.value.setText(f"{s.trigger_position:g}%")
        for i, (c, (on, scale, offset, coupling)) in enumerate(zip(s.channels, self.channels)):
            on.setChecked(c.enabled)
            for w in (scale, offset, coupling):
                w.setVisible(c.enabled)
            scale.value.setText(si(c.scale, "V", 3, True))
            offset.value.setText(si(c.offset, "V", 3, True))
            coupling.select(int(c.ac))
            self.scales[i].setVisible(c.enabled)
            self.scales[i].setText(f"CH{i + 1}  {si(c.scale, 'V', 3, True)}/div  {'AC' if c.ac else 'DC'}  ×{c.probe:g}")
            self.readouts[i].setVisible(c.enabled)
        self.scales[2].setText(f"H  {si(s.time_scale, 's', 3, True)}/div")
        self.scales[3].setText(f"T  CH{s.source} {'↑' if s.rising else '↓'} {si(s.level, 'V', 3)}")
        self.source.select(s.source - 1)
        self.slope.select(0 if s.rising else 1)
        if s.sweep in self.sweeps:
            self.sweep.select(self.sweeps.index(s.sweep))
        self.level.value.setText(si(s.level, "V", 3, True))

    def set_frame(self, frame: Frame):
        self.plot.frame = frame
        self.plot.update()
        for t in frame.traces:
            counter = self.plot.settings.channels[t.channel - 1].counter if self.plot.settings else math.nan
            m = measure(t, counter)
            self.readouts[t.channel - 1].setText(
                f"CH{t.channel}  f {si(m.frequency, 'Hz')}   Vpp {si(m.peak_to_peak, 'V')}   "
                f"Vrms {si(m.rms, 'V')}   Mean {si(m.mean, 'V')}")


class Screen(QWidget):
    """The instrument's 320 x 240 screen, scaled up with sharp pixels."""

    def __init__(self):
        super().__init__()
        self.image = QImage()

    def paintEvent(self, _):
        if self.image.isNull():
            return
        size = self.image.size().scaled(self.size(), Qt.KeepAspectRatio)
        p = QPainter(self)
        p.drawImage(self.rect().adjusted((self.width() - size.width()) // 2, (self.height() - size.height()) // 2,
                                         -((self.width() - size.width() + 1) // 2), -((self.height() - size.height() + 1) // 2)),
                    self.image)


class MirrorView(QWidget):
    def __init__(self, worker: Worker):
        super().__init__()
        row = QHBoxLayout(self, spacing=16)
        self.screen = Screen()
        row.addWidget(self.screen, 1)
        keys = QWidget()
        keys.setFixedWidth(280)
        grid = QGridLayout(keys, spacing=8)
        layout = [("F1", 1, 0, 3), ("F2", 1, 3, 3), ("F3", 1, 6, 3), ("F4", 1, 9, 3), ("UP", 3, 4, 4), ("LEFT", 4, 0, 4),
                  ("MENU", 4, 4, 4), ("RIGHT", 4, 8, 4), ("DOWN", 5, 4, 4), ("MODE", 7, 0, 6), ("HOLD", 7, 6, 6),
                  ("AUTO", 8, 0, 6), ("REL", 8, 6, 6)]
        symbols = {"UP": "▲", "DOWN": "▼", "LEFT": "◀", "RIGHT": "▶"}
        for name, r, c, width in layout:
            b = button(symbols.get(name, name), lambda name=name: worker.key(name))
            b.setMinimumHeight(46)
            grid.addWidget(b, r, c, 1, width)
        for c in range(12):
            grid.setColumnStretch(c, 1)
        for r in (0, 10):
            grid.setRowStretch(r, 1)
        for r in (2, 6):
            grid.setRowMinimumHeight(r, 8)
        note = label("MODE switches instrument and briefly reconnects USB.", "muted")
        note.setWordWrap(True)
        grid.addWidget(note, 9, 0, 1, 12)
        row.addWidget(keys)


class Window(QMainWindow):
    def __init__(self, worker: Worker):
        super().__init__()
        self.worker = worker
        self.meter = self.online = self.saving = False
        self.setWindowTitle("ScopeLink")
        self.resize(1280, 800)

        page = QWidget(objectName="page")
        column = QVBoxLayout(page, spacing=0)
        column.setContentsMargins(0, 0, 0, 0)
        column.addWidget(self._bar())
        self.stack = QStackedWidget()
        column.addWidget(self.stack, 1)
        self.setCentralWidget(page)

        self.scope = ScopeView(worker)
        self.mirror = MirrorView(worker)
        self.offline, self.offline_text = self._notice("Searching for the instrument…")
        self.wrong_mode, self.wrong_mode_text = self._notice("", button("Switch to oscilloscope", worker.scope_mode))
        for w in (self.offline, self.scope, self.mirror, self.wrong_mode):
            self.stack.addWidget(w)

        self.toast = label("", "", "#ffffff")
        self.toast.setParent(page)
        self.toast.setStyleSheet("background: #32404e; border-radius: 6px; padding: 10px 16px;")
        self.toast.hide()
        self.toast_timer = QTimer(self, singleShot=True)
        self.toast_timer.timeout.connect(self.toast.hide)

        worker.connected.connect(self._connected)
        worker.disconnected.connect(self._disconnected)
        worker.settings_changed.connect(self._settings)
        worker.frame_ready.connect(self.scope.set_frame)
        worker.screen_ready.connect(self._screen)
        worker.fps_changed.connect(lambda f: self.fps.setText(f"{f:.1f} fps"))
        worker.message.connect(self.notify)
        worker.saved.connect(lambda path: self.notify(f"Saved {path}"))
        worker.progress.connect(self._progress)
        self._show_view()

    def _bar(self) -> QWidget:
        bar = QWidget(objectName="panel")
        row = QHBoxLayout(bar, spacing=12)
        self.badge = label("", "badge")
        self.badge.hide()
        self.status = label("", "mono")
        self.fps = label("", "muted")
        self.version = label("", "muted")
        self.shot = button("Screenshot", self.save_screenshot)
        self.shot.setToolTip("Save the trace, or the instrument's screen in Mirror, as PNG")
        self.csv = button("Save CSV", self.worker.save_csv)
        self.csv.setToolTip("Save every sample of one acquisition as CSV")
        folder = button("Open folder", self.open_folder)
        folder.setToolTip(str(self.worker.folder))
        self.views = Choice(["Scope", "Mirror"], self._select_view)
        self.views.select(0)
        for w in (self.badge, self.status):
            row.addWidget(w)
        row.addStretch()
        for w in (self.fps, self.version, self.shot, self.csv, folder, self.views):
            row.addWidget(w)
        return bar

    @staticmethod
    def _notice(text, *widgets):
        page = QWidget()
        column = QVBoxLayout(page, spacing=16)
        message = label(text)
        message.setWordWrap(True)
        message.setAlignment(Qt.AlignCenter)
        column.addStretch()
        column.addWidget(message)
        for w in widgets:
            column.addWidget(w, 0, Qt.AlignCenter)
        column.addStretch()
        return page, message

    def _select_view(self, i):
        self.worker.mirror = i == 1
        self._show_view()

    def _show_view(self):
        mirror = self.worker.mirror
        self.stack.setCurrentWidget(self.offline if not self.online else self.mirror if mirror
                                    else self.wrong_mode if self.meter else self.scope)
        self.shot.setEnabled(self.online and (mirror or not self.meter))
        self.csv.setEnabled(self.online and not self.meter and not self.saving)

    # ---- From the worker

    def _connected(self, version, meter, screen):
        self.online, self.meter = True, meter
        self.version.setText(f"OpenOSC {version}")
        self.wrong_mode_text.setText(f"The instrument is in {'generator' if screen == 'GEN' else 'multimeter'} mode.")
        if meter:
            self.badge.hide()
            self.status.clear()
        self._show_view()

    def _disconnected(self, reason):
        self.online = False
        self.badge.hide()
        for w in (self.status, self.fps, self.version):
            w.clear()
        self.offline_text.setText(
            f"{reason}\n\nConnect the ZT703S with a USB cable. On the instrument, hold MENU for Settings:\n"
            "Files & USB → USB controller: Enabled.   Device → Performance → Run mode: 200 / 100.")
        self._show_view()

    def _settings(self, s: Settings):
        self.badge.setText(s.trigger)
        self.badge.setStyleSheet(f"background: {'#ff5252' if s.stopped else '#3ddc84'};")
        self.badge.show()
        self.status.setText(f"{si(s.sample_rate, 'Sa/s', 3)}   {si(s.depth, 'pts', 3)}")
        self.scope.set_settings(s)

    def _screen(self, bmp):
        image = QImage.fromData(bmp)
        if not image.isNull():
            self.mirror.screen.image = image
            self.mirror.screen.update()

    def _progress(self, part):
        self.saving = part >= 0
        self.csv.setText(f"Saving {part:.0%}" if self.saving else "Save CSV")
        self._show_view()

    # ---- Actions

    def save_screenshot(self):
        image = self.mirror.screen.image if self.worker.mirror else self.scope.display.grab()
        try:
            path = self.worker.path(".png")
        except OSError as e:
            return self.notify(f"Could not save: {e}")
        self.notify(f"Saved {path}" if image.save(str(path)) else f"Could not save {path}")

    def open_folder(self):
        self.worker.folder.mkdir(parents=True, exist_ok=True)
        QDesktopServices.openUrl(QUrl.fromLocalFile(str(self.worker.folder)))

    def notify(self, text):
        self.toast.setText(text)
        self.toast.adjustSize()
        self.toast.move(16, self.centralWidget().height() - self.toast.height() - 16)
        self.toast.show()
        self.toast.raise_()
        self.toast_timer.start(5000)

    def closeEvent(self, event):
        self.worker.stop()
        event.accept()


def main():
    parser = argparse.ArgumentParser(prog="scopelink", description="Desktop client for a ZT703S running OpenOSC")
    parser.add_argument("--port", help="serial port (default: found by its USB id)")
    parser.add_argument("--folder", type=Path, default=Path.home() / "ScopeLink",
                        help="where screenshots and CSV files are saved (default: %(default)s)")
    args = parser.parse_args()
    signal.signal(signal.SIGINT, signal.SIG_DFL)
    app = QApplication(sys.argv[:1])
    app.setStyleSheet(STYLE)
    worker = Worker(args.folder.expanduser().resolve(), args.port)
    window = Window(worker)
    window.show()
    worker.start()
    sys.exit(app.exec())
