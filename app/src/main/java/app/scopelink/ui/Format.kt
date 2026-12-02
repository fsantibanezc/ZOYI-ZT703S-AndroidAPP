package app.scopelink.ui

import java.math.BigDecimal
import java.math.MathContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10

private val prefixes = listOf(1e9 to "G", 1e6 to "M", 1e3 to "k", 1.0 to "", 1e-3 to "m", 1e-6 to "µ", 1e-9 to "n", 1e-12 to "p")

private fun prefixFor(value: Double) = prefixes.firstOrNull { abs(value) >= it.first * 0.9995 } ?: prefixes.last()

/** Engineering notation with a fixed number of significant digits: 0.0005, "s" -> "500 µs". */
fun si(value: Double, unit: String, digits: Int = 4): String {
  if (!value.isFinite()) return "--- $unit"
  if (value == 0.0) return "0 $unit"
  val (scale, prefix) = prefixFor(value)
  val scaled = value / scale
  val decimals = (digits - 1 - floor(log10(abs(scaled))).toInt()).coerceIn(0, 6)
  return String.format(Locale.US, "%.${decimals}f %s%s", scaled, prefix, unit)
}

/** A setting without trailing zeros: "500 mV", "2.5 V", "1 µs". */
fun perDiv(value: Double, unit: String): String {
  if (!value.isFinite()) return "--- $unit"
  if (value == 0.0) return "0 $unit"
  val (scale, prefix) = prefixFor(value)
  val text = BigDecimal(value / scale).round(MathContext(3)).stripTrailingZeros().toPlainString()
  return "$text $prefix$unit"
}
