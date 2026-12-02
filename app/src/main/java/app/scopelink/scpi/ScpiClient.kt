package app.scopelink.scpi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TransportException(message: String) : Exception(message)

/** A message-based link to the instrument (USBTMC here; a serial or TCP link would also fit). */
interface ScpiTransport {
  fun write(message: ByteArray, timeoutMs: Int = 1000)
  fun read(timeoutMs: Int): ByteArray
  fun close()
}

/** The last USB events, shown on the error screen to diagnose a link that fails. */
object TransportLog {
  private val lines = ArrayDeque<String>()
  private val started = System.currentTimeMillis()

  /** Bumped on every line, so a screen showing the log recomposes. */
  val version = kotlinx.coroutines.flow.MutableStateFlow(0)

  @Synchronized fun add(line: String) {
    runCatching { android.util.Log.i("ScopeLink", line) } // Not available in unit tests.
    lines.addLast("%6.2f s  %s".format((System.currentTimeMillis() - started) / 1000.0, line))
    while (lines.size > 60) lines.removeFirst()
    version.value++
  }

  @Synchronized fun clear() = lines.clear()

  @Synchronized fun snapshot(): List<String> = lines.toList()
}

/**
 * Serialises SCPI traffic: one command or query at a time, on the IO dispatcher. The transport
 * keeps the link in step after a failed exchange.
 */
class ScpiClient(private val transport: ScpiTransport) {
  private val lock = Mutex()

  suspend fun send(command: String) = exchange(command) { transport.write(encode(command)) }

  suspend fun query(command: String, timeoutMs: Int = 2000): String = exchange(command) {
    transport.write(encode(command))
    String(transport.read(timeoutMs), Charsets.US_ASCII).trim()
  }

  /**
   * Sends commands as one exchange and returns the first error they queued ("0,..." when none).
   * The queue is cleared first, so errors left by polling queries are not reported against them.
   */
  suspend fun sendChecked(commands: List<String>): String = exchange(commands.joinToString(";")) {
    transport.write(encode("*CLS"))
    for (cmd in commands) transport.write(encode(cmd))
    transport.write(encode("SYST:ERR?"))
    String(transport.read(2000), Charsets.US_ASCII).trim()
  }

  /** A query answered with an IEEE 488.2 definite-length block; null when the reply is NAN. */
  suspend fun queryBlock(command: String, timeoutMs: Int = 3000): ByteArray? = exchange(command) {
    transport.write(encode(command))
    Ieee488.block(transport.read(timeoutMs))
  }

  fun close() = transport.close()

  private suspend fun <T> exchange(label: String, body: () -> T): T = withContext(Dispatchers.IO) {
    lock.withLock {
      try {
        body()
      } catch (e: TransportException) {
        TransportLog.add("$label: ${e.message}")
        throw e
      }
    }
  }

  private fun encode(command: String) = (command + "\n").toByteArray(Charsets.US_ASCII)
}

object Ieee488 {
  /** Extracts the payload of `#<n><length><payload>[LF]`; null for NAN or any other text reply. */
  fun block(reply: ByteArray): ByteArray? {
    if (reply.size < 2 || reply[0] != '#'.code.toByte()) return null
    val digits = reply[1].toInt() - '0'.code
    if (digits !in 1..9 || reply.size < 2 + digits) return null
    val length = String(reply, 2, digits, Charsets.US_ASCII).toIntOrNull() ?: return null
    val start = 2 + digits
    if (reply.size < start + length) throw TransportException("Short block: ${reply.size - start} of $length bytes")
    return reply.copyOfRange(start, start + length)
  }
}
