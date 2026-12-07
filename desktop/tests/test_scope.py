import math
import sys
from pathlib import Path

import numpy as np
import pytest

sys.path.insert(0, str(Path(__file__).parent))
from fake_scope import DEPTH, RATE, FakeScope

from scopelink import LinkError, Scope, save_csv
from scopelink.device import Frame, Trace
from scopelink.settings import (QUERIES, TIMEBASES, VOLTS, Settings, measure, plain, screen_left, screen_start, si,
                                step, window)
from scopelink.worker import Worker


@pytest.fixture
def fake():
    f = FakeScope()
    f.start()
    return f


def test_frame_is_in_volts_and_measures(fake):
    with Scope(fake.port) as scope:
        frame = scope.frame()
        assert [t.channel for t in frame.traces] == [1, 2]
        m = measure(frame.traces[0])
        assert m.peak_to_peak == pytest.approx(3, abs=0.02)
        assert m.mean == pytest.approx(0, abs=0.2)
        assert m.frequency == pytest.approx(1000, rel=0.01)
        assert measure(scope.frame(peak=True).traces[1]).peak_to_peak == pytest.approx(2, abs=0.02)


def test_capture_has_every_sample_and_frees_the_record(fake, tmp_path):
    with Scope(fake.port) as scope:
        frame = scope.capture()
        assert scope.query("TRIG:STAT?") == "TD"
        assert not fake.leased
        assert save_csv(tmp_path / "a.csv", frame) == DEPTH
        assert len(scope.frame().traces[0].volts) < 1300  # The live view goes back to few points.
    with open(tmp_path / "a.csv") as f:
        assert f.readline() == "time_s,ch1_V,ch2_V\n"
        data = np.loadtxt(f, delimiter=",")
    assert data.shape == (DEPTH, 3)
    assert np.diff(data[:, 0]) == pytest.approx(1 / RATE, rel=1e-2)
    assert data[DEPTH // 2] == pytest.approx([0, 1.5, 0], abs=0.01)


def test_next_message_returns_the_record(fake):
    with Scope(fake.port) as scope:
        scope.frame()
        assert fake.leased
        assert scope.command("CHAN1:SCAL 2") is None
        assert not fake.leased and fake.values["CHAN1:SCAL"] == "2"


def test_silence_is_a_link_error_and_reopening_recovers(fake):
    with Scope(fake.port) as scope:
        fake.mute = True
        with pytest.raises(LinkError):
            scope.query("TRIG:STAT?", timeout=0.2)
    fake.mute = False
    with Scope(fake.port) as scope:
        assert scope.query("TRIG:STAT?") == "TD"


def test_frequency_of_an_undersampled_signal_is_the_counters(fake):
    with Scope(fake.port) as scope:
        assert measure(scope.frame().traces[0], counter=5e6).frequency == 5e6


def test_settings_and_frame_in_one_message(fake):
    with Scope(fake.port) as scope:
        scope.frame()  # Holds a record, and sets the points.
        replies, frame = scope.poll(["TIM:SCAL?", "CHAN2:SCAL?"], source=1)
        assert replies == ["0.0005", "0.5"]
        assert [t.channel for t in frame.traces] == [1, 2]
        # Nothing between the record's release and the frame: it would make the frame wait.
        assert fake.log[-8:] == ["WAV:SNAP", "WAV:FRAM?", "TIM:SCAL?", "CHAN2:SCAL?", "WAV:SOUR CHAN1", "WAV:POIN 0",
                                 "WAV:PRE?", "WAV:POIN 1200"]
        assert scope.samples == frame.samples == DEPTH  # From the same exchange.


def test_settings_changed_on_the_instrument_reach_the_window(fake, tmp_path):
    """Its keys can change the timebase and trigger position, which leave the frame as it was."""
    seen = []
    worker = Worker(tmp_path, fake.port)
    worker.settings_changed.connect(seen.append)
    with Scope(fake.port) as scope:
        worker._begin()
        worker._poll_scope(scope)
        assert (seen[-1].time_scale, seen[-1].trigger_position) == (0.0005, 50)
        fake.values |= {"TIM:SCAL": "0.001", "TRIG:POS": "30"}
        worker._poll_scope(scope)
        assert (seen[-1].time_scale, seen[-1].trigger_position) == (0.001, 30)
        fake.values["CHAN2:COUP"] = "AC"  # Read in turn, with every frame.
        for _ in range(len(QUERIES)):
            worker._poll_scope(scope)
        assert seen[-1].channels[1].ac


def test_frames_hold_the_screen_not_the_whole_record(fake, tmp_path):
    """At a short timebase the instrument's screen is a small part of the record."""
    fake.values["TIM:SCAL"] = "0.00002"  # Ten divisions: 2500 of the record's 65536 samples.
    frames = []
    worker = Worker(tmp_path, fake.port)
    worker.frame_ready.connect(frames.append)
    with Scope(fake.port) as scope:
        worker._begin()
        for _ in range(3):  # Settings and the record's length first, then the screen's window.
            worker._poll_scope(scope)
        frame, s = frames[-1], Settings.parse(worker._values)
        assert frame.samples == DEPTH and frame.trigger_index(RATE) == DEPTH // 2
        trace = frame.traces[0]
        index = frame.first + np.arange(len(trace.volts)) * round(trace.x_increment * RATE)
        start = screen_start(s, DEPTH, DEPTH // 2)
        assert start == pytest.approx(DEPTH // 2 - 1250)  # The trigger in the middle, as on the screen.
        on_screen = (index >= start) & (index <= start + 2500)
        assert on_screen.sum() >= 800  # Every 3rd sample, not every 55th of the record: 45 points on screen.
        whole = scope.capture()  # The CSV's every sample, though STAR/STOP can not be unset.
        assert len(whole.traces[0].volts) == DEPTH
        assert trace.volts == pytest.approx(whole.traces[0].volts[index], abs=1e-9)
        assert screen_left(s, frame) == pytest.approx(-25e-6 * 4, rel=1e-4)  # Half the screen: 5 divisions.
        worker.peak = True
        worker._poll_scope(scope)
        assert frames[-1].traces[0].peak and frames[-1].first == frame.first
        asked = fake.log.count("WAV:PRE?")
        for _ in range(5):  # It costs a pass of the instrument's loop: not asked again while nothing changes.
            worker._poll_scope(scope)
        assert fake.log.count("WAV:PRE?") == asked


def test_untriggered_record_is_placed_by_the_trigger_position():
    s = Settings("AUTO", "AUTO", 1e-6, 25, 1, True, 0, 1e8, 100001, [])
    trace = Trace(1, False, 1e-8, 0.0004, 0.01, np.zeros(10), 0)  # x-origin: 40000 samples from the start.
    frame = Frame(1, [trace], first=40000, samples=100001)
    assert frame.trigger_index(1e8) is None
    assert screen_left(s, frame) == pytest.approx((25000 - 1000 * 0.25) / 1e8)
    assert window(s, 100001, None) == (24700, 25802)
    assert window(s, 1000, None) is None  # The screen holds the whole record.


def test_steps_and_text():
    assert plain(step(TIMEBASES, 1e-6, 1)) == "0.000002"
    assert plain(step(TIMEBASES, 1e-8, -1)) == "0.00000001"
    assert step(VOLTS, 2, 1) == 2.5
    assert (si(0.0005, "s", 3, True), si(1000, "Hz"), si(math.nan, "V")) == ("500 µs", "1.000 kHz", "--- V")
