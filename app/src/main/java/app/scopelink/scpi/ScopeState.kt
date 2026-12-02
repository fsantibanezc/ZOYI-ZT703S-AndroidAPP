package app.scopelink.scpi

/** Parses a SCPI number; the firmware answers NAN for an unavailable value. */
fun scpiNumber(text: String): Double {
  val t = text.trim()
  if (t.equals("NAN", ignoreCase = true) || t.isEmpty()) return Double.NaN
  return t.toDoubleOrNull() ?: Double.NaN
}

data class ChannelSettings(
  val enabled: Boolean,
  val ac: Boolean,
  val probe: Double,
  /** Volts per division at the probe tip. */
  val scale: Double,
  /** Volts; a trace sits (v + offset) / scale divisions above the centre line. */
  val offset: Double,
)

/** `ACQ:SETT?`: the grouped scope settings, fields separated by '|'. */
data class ScopeSettings(
  val timeScale: Double,
  val timeOffset: Double,
  val triggerSource: Int,
  val risingEdge: Boolean,
  val triggerLevel: Double,
  /** Trigger position on screen, 0..100 % from the left edge. */
  val triggerPosition: Double,
  val memoryDepth: Double,
  val roll: Boolean,
  val channels: List<ChannelSettings>,
  val triggerType: String,
) {
  companion object {
    fun parse(reply: String): ScopeSettings {
      val f = reply.split('|')
      require(f.size >= 21) { "ACQ:SETT? returned ${f.size} fields" }
      fun ch(base: Int) = ChannelSettings(
        enabled = f[base].trim() == "1",
        ac = f[base + 1].trim().equals("AC", ignoreCase = true),
        probe = scpiNumber(f[base + 2]),
        scale = scpiNumber(f[base + 3]),
        offset = scpiNumber(f[base + 4]),
      )
      return ScopeSettings(
        timeScale = scpiNumber(f[0]),
        timeOffset = scpiNumber(f[1]),
        triggerSource = if (f[2].trim().endsWith("2")) 2 else 1,
        risingEdge = !f[3].trim().startsWith("NEG", ignoreCase = true),
        triggerLevel = scpiNumber(f[4]),
        triggerPosition = scpiNumber(f[6]),
        memoryDepth = scpiNumber(f[7]),
        roll = f[8].trim() == "1",
        channels = listOf(ch(10), ch(15)),
        triggerType = f[20].trim(),
      )
    }
  }
}

/** `ACQ:STAT?`: trigger state, sweep, sample rate and the hardware frequency counters. */
data class ScopeStatus(
  /** TD, WAIT, RUN, AUTO or STOP. */
  val trigger: String,
  /** AUTO, NORM or SING. */
  val sweep: String,
  val sampleRate: Double,
  val counters: List<Double>,
) {
  val stopped get() = trigger == "STOP"

  companion object {
    fun parse(reply: String): ScopeStatus {
      val f = reply.split('|')
      require(f.size >= 7) { "ACQ:STAT? returned ${f.size} fields" }
      return ScopeStatus(
        trigger = f[0].trim(),
        sweep = f[1].trim(),
        sampleRate = scpiNumber(f[2]),
        counters = listOf(scpiNumber(f[5]), scpiNumber(f[6])),
      )
    }
  }
}

/** `WAV:MEAS?`: the leading fields used by the readout bar. */
data class Measurements(
  val frequency: Double,
  val peakToPeak: Double,
  val rms: Double,
  val period: Double,
  val mean: Double,
  val min: Double,
  val max: Double,
  val duty: Double,
  val amplitude: Double,
) {
  companion object {
    fun parse(reply: String): Measurements? {
      val f = reply.split(',')
      if (f.size < 13) return null
      val n = f.map(::scpiNumber)
      return Measurements(
        frequency = n[0], peakToPeak = n[1], rms = n[2], period = n[3], mean = n[4],
        min = n[5], max = n[6], duty = n[8], amplitude = n[12],
      )
    }
  }
}

/** The firmware's step tables (acquisition/timebases.hpp and ranges.hpp). */
object Steps {
  private val timebaseNs = longArrayOf(
    10, 25, 50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000, 200_000, 500_000,
    1_000_000, 2_000_000, 5_000_000, 10_000_000, 20_000_000, 50_000_000, 100_000_000, 200_000_000,
    500_000_000, 1_000_000_000, 2_000_000_000, 5_000_000_000, 10_000_000_000, 20_000_000_000,
  )
  private val voltsMv = intArrayOf(20, 40, 50, 100, 200, 500, 1000, 2000, 2500, 5000, 10000)

  fun timebase(current: Double, direction: Int): Double {
    val ns = Math.round(current * 1e9)
    val next = if (direction > 0) timebaseNs.firstOrNull { it > ns } else timebaseNs.lastOrNull { it < ns }
    return (next ?: ns) / 1e9
  }

  /** Next V/div at the probe tip; the table is per volt at the input, scaled by the probe factor. */
  fun voltsPerDiv(current: Double, probe: Double, direction: Int): Double {
    val p = if (probe.isFinite() && probe > 0) probe else 1.0
    val mv = Math.round(current / p * 1000).toInt()
    val next = if (direction > 0) voltsMv.firstOrNull { it > mv } else voltsMv.lastOrNull { it < mv }
    return (next ?: mv) / 1000.0 * p
  }
}

/** Plain decimal text, never an exponent: the instrument's number parser needs no more. */
fun plain(value: Double): String =
  java.math.BigDecimal(value).round(java.math.MathContext(9)).stripTrailingZeros().toPlainString()
