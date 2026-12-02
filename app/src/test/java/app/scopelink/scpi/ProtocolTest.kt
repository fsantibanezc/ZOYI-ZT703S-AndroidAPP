package app.scopelink.scpi

import app.scopelink.ui.perDiv
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
  private fun block(payload: ByteArray): ByteArray {
    val len = payload.size.toString().padStart(9, '0')
    return "#9$len".toByteArray() + payload + byteArrayOf(10)
  }

  @Test fun blockPayloadIsExtracted() {
    val payload = byteArrayOf(1, 2, 3, 10, 0)
    assertArrayEquals(payload, Ieee488.block(block(payload)))
  }

  @Test fun nanReplyIsNoBlock() {
    assertNull(Ieee488.block("NAN\n".toByteArray()))
  }

  @Test fun envelopeFrameParses() {
    // Two channels, type 1 (min/max), 3 buckets each: the layout WAV:ENV? sends. Bytes are the signed
    // ADC code + 128; yOrigin is the record's zero in signed codes (CH1 0, CH2 -28).
    val header = "42,2\n" +
      "CHAN1,0,1,3,1,0.000001,-0.0000015,0,0.04,0,128\n" +
      "CHAN2,0,1,3,1,0.000001,-0.0000015,0,0.08,-28,128\n"
    val data = byteArrayOf(118, 138.toByte(), 128.toByte(), 128.toByte(), 0, 255.toByte()) +
      byteArrayOf(100, 110, 90, 100, 100, 100)
    val frame = FrameParser.parse(header.toByteArray() + data)
    assertEquals(42L, frame.sequence)
    assertEquals(2, frame.channels.size)
    val ch1 = frame.channels[0]
    assertEquals(1, ch1.channel)
    assertTrue(ch1.peak)
    assertEquals(3, ch1.points)
    assertEquals(-0.4, ch1.min(0), 1e-9) // (118 - 128 - 0) * 0.04
    assertEquals(0.4, ch1.max(0), 1e-9)
    assertEquals(0.0, ch1.min(1), 1e-9) // Byte 128 is code 0: 0 V when the zero is code 0.
    assertEquals(-128 * 0.04, ch1.min(2), 1e-9) // Byte 0: the bottom rail.
    assertEquals(127 * 0.04, ch1.max(2), 1e-9) // Byte 255: the top rail (bytes are unsigned).
    assertEquals(-0.0000015, ch1.time(0), 1e-15)
    assertEquals(0.0000005, ch1.time(2), 1e-15)
    val ch2 = frame.channels[1]
    assertEquals(0.8, ch2.max(0), 1e-9) // (110 - 128 + 28) * 0.08
    assertEquals(-0.8, ch2.min(1), 1e-9) // (90 - 128 + 28) * 0.08
  }

  @Test fun settingsParse() {
    val reply = "0.0005|0|CHAN2|NEG|1.25|0|50|65536|0|0|" +
      "1|DC|10|5|-2.5|" +
      "0|AC|1|0.5|0|" +
      "EDGE|GRE|NAN|NAN|NAN|NAN"
    val s = ScopeSettings.parse(reply)
    assertEquals(0.0005, s.timeScale, 0.0)
    assertEquals(2, s.triggerSource)
    assertFalse(s.risingEdge)
    assertEquals(1.25, s.triggerLevel, 0.0)
    assertEquals(50.0, s.triggerPosition, 0.0)
    assertTrue(s.channels[0].enabled)
    assertEquals(10.0, s.channels[0].probe, 0.0)
    assertEquals(-2.5, s.channels[0].offset, 0.0)
    assertFalse(s.channels[1].enabled)
    assertTrue(s.channels[1].ac)
    assertEquals("EDGE", s.triggerType)
  }

  @Test fun statusParse() {
    val s = ScopeStatus.parse("STOP|NORM|100000000|0|NAN|1000.5|NAN|CLEAN|0")
    assertTrue(s.stopped)
    assertEquals("NORM", s.sweep)
    assertEquals(1e8, s.sampleRate, 0.0)
    assertEquals(1000.5, s.counters[0], 0.0)
    assertTrue(s.counters[1].isNaN())
  }

  @Test fun measurementsParse() {
    val m = Measurements.parse("1000,3.3,1.65,0.001,1.6,0,3.3,1.6,50,10,NAN,999.9,3.2,3.3,0.1,0,EDGE")!!
    assertEquals(1000.0, m.frequency, 0.0)
    assertEquals(50.0, m.duty, 0.0)
    assertEquals(3.2, m.amplitude, 0.0)
  }

  @Test fun timebaseStepsFollowTheFirmwareTable() {
    assertEquals(250e-9, Steps.timebase(100e-9, 1), 1e-15)
    assertEquals(50e-9, Steps.timebase(100e-9, -1), 1e-15)
    assertEquals(10e-9, Steps.timebase(10e-9, -1), 1e-15) // Clamped at the end.
    assertEquals(20.0, Steps.timebase(10.0, 1), 0.0)
  }

  @Test fun voltStepsScaleWithTheProbe() {
    assertEquals(2.5, Steps.voltsPerDiv(2.0, 1.0, 1), 1e-12)
    assertEquals(25.0, Steps.voltsPerDiv(20.0, 10.0, 1), 1e-12)
    assertEquals(0.02, Steps.voltsPerDiv(0.02, 1.0, -1), 1e-12)
  }

  @Test fun numbersAreSentWithoutExponents() {
    assertEquals("0.00000001", plain(1e-8))
    assertEquals("0.0005", plain(0.0005))
    assertEquals("2.5", plain(2.5))
    assertEquals("-1.2", plain(-1.2000000000000002))
  }

  @Test fun perDivLabels() {
    assertEquals("100 mV", perDiv(0.1, "V"))
    assertEquals("2.5 V", perDiv(2.5, "V"))
    assertEquals("500 µs", perDiv(0.0005, "s"))
    assertEquals("10 ns", perDiv(1e-8, "s"))
  }
}
