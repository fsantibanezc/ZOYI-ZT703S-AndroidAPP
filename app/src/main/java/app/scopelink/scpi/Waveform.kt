package app.scopelink.scpi

/**
 * One channel of a `WAV:ENV?` / `WAV:VIEW?` / `WAV:FRAM?` block.
 *
 * Preamble (Rigol layout): format, type, points, count, xIncrement, xOrigin, xReference,
 * yIncrement, yOrigin, yReference. Type 0 sends one byte per point; type 1 sends min, max per
 * bucket. Time of point i is xOrigin + i * xIncrement, with t = 0 at the trigger.
 *
 * A byte is the signed ADC code plus yReference (128), and yOrigin is the record's zero in signed
 * codes (scpi/waveform.cpp: `uint8_t(low + 128)`, preamble `zeroCode`). Volts at the probe tip are
 * therefore (byte - yReference - yOrigin) * yIncrement, Rigol's formula.
 */
class ChannelTrace(
  val channel: Int,
  val peak: Boolean,
  val points: Int,
  val xIncrement: Double,
  val xOrigin: Double,
  val yIncrement: Double,
  val yOrigin: Double,
  val yReference: Double,
  val data: ByteArray,
) {
  fun min(i: Int): Double = volts(data[if (peak) 2 * i else i])
  fun max(i: Int): Double = volts(data[if (peak) 2 * i + 1 else i])
  fun time(i: Int): Double = xOrigin + i * xIncrement
  private fun volts(code: Byte): Double = ((code.toInt() and 0xff) - yReference - yOrigin) * yIncrement
}

class WaveFrame(val sequence: Long, val channels: List<ChannelTrace>)

object FrameParser {
  fun parse(payload: ByteArray): WaveFrame {
    var pos = 0
    fun line(): String {
      val end = payload.indexOfFrom(LF, pos)
      require(end >= 0) { "Missing line in waveform header" }
      return String(payload, pos, end - pos, Charsets.US_ASCII).also { pos = end + 1 }
    }
    val head = line().split(',')
    val sequence = head[0].trim().toLong()
    val count = head[1].trim().toInt()
    data class Pre(val ch: Int, val peak: Boolean, val points: Int, val xi: Double, val xo: Double, val yi: Double, val yo: Double, val yr: Double)
    val pres = List(count) {
      val f = line().split(',')
      require(f.size >= 11 && f[0].startsWith("CHAN")) { "Bad channel preamble" }
      Pre(
        ch = f[0].removePrefix("CHAN").toInt(),
        peak = f[2].trim() == "1",
        points = f[3].trim().toInt(),
        xi = f[5].toDouble(), xo = f[6].toDouble(), yi = f[8].toDouble(), yo = f[9].toDouble(), yr = f[10].trim().toDouble(),
      )
    }
    val traces = pres.map { p ->
      val bytes = if (p.peak) 2 * p.points else p.points
      require(pos + bytes <= payload.size) { "Waveform data shorter than its preamble" }
      ChannelTrace(p.ch, p.peak, p.points, p.xi, p.xo, p.yi, p.yo, p.yr, payload.copyOfRange(pos, pos + bytes))
        .also { pos += bytes }
    }
    return WaveFrame(sequence, traces)
  }

  private const val LF: Byte = 10
  private fun ByteArray.indexOfFrom(value: Byte, from: Int): Int {
    for (i in from until size) if (this[i] == value) return i
    return -1
  }
}
