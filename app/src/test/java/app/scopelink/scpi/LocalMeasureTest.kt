package app.scopelink.scpi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMeasureTest {
  /** A type 0 trace: one byte per point, 1 µs apart, 0.01 V per code, zero at code 0 (byte 128). */
  private fun trace(codes: IntArray) = ChannelTrace(
    channel = 1, peak = false, points = codes.size, xIncrement = 1e-6, xOrigin = 0.0,
    yIncrement = 0.01, yOrigin = 0.0, yReference = 128.0,
    data = ByteArray(codes.size) { (codes[it] + 128).toByte() },
  )

  @Test fun squareWaveFrequencyAmplitudeAndMean() {
    // 1 kHz square wave between -100 and +100 codes (-1 V..+1 V): 500 points low, 500 high, 1 µs each.
    val codes = IntArray(4000) { if ((it / 500) % 2 == 0) -100 else 100 }
    val m = LocalMeasure.of(trace(codes))!!
    assertEquals(1000.0, m.frequency, 1.0)
    assertEquals(2.0, m.peakToPeak, 1e-9)
    assertEquals(0.0, m.mean, 1e-9)
    assertEquals(1.0, m.rms, 1e-9)
  }

  @Test fun csvHasOneRowPerSample() {
    val out = StringBuilder()
    Csv.write(WaveFrame(1, listOf(trace(intArrayOf(-100, 0, 25)))), out)
    assertEquals("time_s,ch1_V\n0.000000000000,-1\n0.000001000000,0\n0.000002000000,0.25\n", out.toString())
  }

  @Test fun noFrequencyWithoutTwoEdges() {
    val codes = IntArray(1000) { if (it < 600) -50 else 50 } // One rising edge only.
    assertTrue(LocalMeasure.of(trace(codes))!!.frequency.isNaN())
    assertTrue(LocalMeasure.of(trace(IntArray(1000) { 20 }))!!.frequency.isNaN()) // Flat: no swing.
  }
}
