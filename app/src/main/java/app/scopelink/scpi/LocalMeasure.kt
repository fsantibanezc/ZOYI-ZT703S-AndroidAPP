package app.scopelink.scpi

import kotlin.math.sqrt

/**
 * Readouts computed from a frame the app already has, so the instrument spends no time on
 * WAV:MEAS? (which scans the whole record, 32768 points per main-loop pass on OpenOSC 0.21.x).
 * With a decimated frame these are estimates: Vpp from every point the frame carries (exact in
 * Peak detect mode), mean and RMS over those points, frequency from mid-level crossings.
 */
object LocalMeasure {
  fun of(t: ChannelTrace): Measurements? {
    if (t.points < 2) return null
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    var sum = 0.0
    var squares = 0.0
    for (i in 0 until t.points) {
      val a = t.min(i)
      val b = t.max(i)
      if (a < lo) lo = a
      if (b > hi) hi = b
      val mid = (a + b) / 2
      sum += mid
      squares += mid * mid
    }
    val mean = sum / t.points
    val rms = sqrt(squares / t.points)
    val frequency = frequency(t, lo, hi)
    val nan = Double.NaN
    return Measurements(
      frequency = frequency,
      peakToPeak = hi - lo,
      rms = rms,
      period = if (frequency > 0) 1 / frequency else nan,
      mean = mean,
      min = lo,
      max = hi,
      duty = nan,
      amplitude = nan,
    )
  }

  /** Rising crossings of the mid level with 10 % hysteresis; NaN with fewer than two. */
  fun frequency(t: ChannelTrace, lo: Double, hi: Double): Double {
    val swing = hi - lo
    if (!(swing > 0)) return Double.NaN
    val mid = (hi + lo) / 2
    val band = swing * 0.1
    var armed = false
    var first = -1
    var last = -1
    var edges = 0
    for (i in 0 until t.points) {
      val v = (t.min(i) + t.max(i)) / 2
      if (v < mid - band) armed = true
      else if (armed && v > mid + band) {
        armed = false
        if (first < 0) first = i
        last = i
        edges++
      }
    }
    if (edges < 2) return Double.NaN
    val span = (last - first) * t.xIncrement
    return if (span > 0) (edges - 1) / span else Double.NaN
  }
}
