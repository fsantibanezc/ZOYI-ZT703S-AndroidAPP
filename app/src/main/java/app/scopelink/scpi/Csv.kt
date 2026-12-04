package app.scopelink.scpi

import java.math.BigDecimal

/** `time_s,ch1_V,ch2_V` (the channels that are on), one row per sample; time 0 is the trigger. */
object Csv {
  fun write(frame: WaveFrame, out: Appendable) {
    val traces = frame.channels
    out.append("time_s")
    traces.forEach { out.append(",ch${it.channel}_V") }
    out.append('\n')
    // A sample is one byte, so a channel has only 256 different values.
    val text = traces.map { t -> Array(256) { plain(t.volts(it.toByte())) } }
    for (i in 0 until traces.first().points) {
      val picoseconds = Math.round(traces[0].time(i) * 1e12)
      out.append(BigDecimal.valueOf(picoseconds, 12).toPlainString())
      traces.forEachIndexed { c, t -> out.append(',').append(text[c][t.data[i].toInt() and 0xff]) }
      out.append('\n')
    }
  }
}
