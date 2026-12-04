import math
import sys
from pathlib import Path

import numpy as np
import pytest

sys.path.insert(0, str(Path(__file__).parent))
from fake_scope import DEPTH, RATE, FakeScope

from scopelink import LinkError, Scope, save_csv
from scopelink.settings import TIMEBASES, VOLTS, measure, plain, si, step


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


def test_steps_and_text():
    assert plain(step(TIMEBASES, 1e-6, 1)) == "0.000002"
    assert plain(step(TIMEBASES, 1e-8, -1)) == "0.00000001"
    assert step(VOLTS, 2, 1) == 2.5
    assert (si(0.0005, "s", 3, True), si(1000, "Hz"), si(math.nan, "V")) == ("500 µs", "1.000 kHz", "--- V")
