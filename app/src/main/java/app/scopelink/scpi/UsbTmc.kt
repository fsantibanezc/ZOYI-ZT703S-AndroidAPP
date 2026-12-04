package app.scopelink.scpi

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The USB operations USBTMC needs; [app.scopelink.usb.UsbTmcTransport] maps them to Android. */
interface TmcPipe {
  /** Bulk-OUT; bytes sent, or a negative value on error or timeout. */
  fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int
  /** Bulk-IN, one transfer (ends at a short packet); bytes received, or negative on timeout. */
  fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int
  /** A USBTMC class request to the interface (bmRequestType 0xA1). */
  fun classIn(request: Int, buffer: ByteArray, length: Int, timeoutMs: Int): Int
  /** CLEAR_FEATURE(ENDPOINT_HALT) on Bulk-OUT. */
  fun clearHaltOut(): Int
  fun close()
}

/**
 * USBTMC (USB Test & Measurement Class) message layer for OpenOSC.
 *
 * The firmware (scpi/tmc.cpp) treats a REQUEST_DEV_DEP_MSG_IN sent while an earlier one is still
 * unanswered as a malformed header and halts Bulk-OUT until a USBTMC CLEAR. So this class never
 * abandons a request: after a timeout it remembers the request, and the next read first collects
 * (and discards) the late reply before asking for its own.
 */
class UsbTmc(private val pipe: TmcPipe) : ScpiTransport {

  private var tag = 0
  private val chunk = ByteArray(CHUNK_BYTES)

  /** bTag of a REQUEST_DEV_DEP_MSG_IN whose response has not been read yet, or 0. */
  private var outstanding = 0

  /** Replies of abandoned queries still to be read up to their EOM and discarded. */
  private var stale = 0

  override fun write(message: ByteArray, timeoutMs: Int) {
    try {
      writeMessage(message, timeoutMs)
    } catch (e: TransportException) {
      // A halted Bulk-OUT (the firmware halts it after a malformed header) refuses every write.
      // One recovery attempt: a USBTMC CLEAR, then the same message again.
      TransportLog.add("write failed: ${e.message}; trying USBTMC CLEAR")
      if (!initiateClear()) throw TransportException("${e.message}; USBTMC CLEAR failed too. Unplug and replug the cable.")
      writeMessage(message, timeoutMs)
      TransportLog.add("write succeeded after CLEAR")
    }
  }

  private fun writeMessage(message: ByteArray, timeoutMs: Int) {
    val t = nextTag()
    val padded = (HEADER_BYTES + message.size + 3) and 3.inv()
    val packet = ByteArray(padded)
    ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).apply {
      put(MSG_DEV_DEP_OUT); put(t.toByte()); put(t.inv().toByte()); put(0)
      putInt(message.size)
      put(1) // EOM: the whole command is in this transfer.
      put(0); put(0); put(0)
      put(message)
    }
    var offset = 0
    while (offset < packet.size) {
      val length = minOf(CHUNK_BYTES, packet.size - offset)
      val sent = pipe.bulkOut(packet, offset, length, timeoutMs)
      if (sent <= 0) throw TransportException("USB write failed ($sent) sending '${preview(message)}'")
      offset += sent
    }
  }

  override fun read(timeoutMs: Int): ByteArray {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (stale > 0) {
      receiveMessage(deadline)
      stale--
      TransportLog.add("discarded a late reply")
    }
    stale++ // Until it is complete, this reply counts as abandoned.
    val reply = receiveMessage(deadline)
    stale--
    return reply
  }

  /** One SCPI reply: DEV_DEP_MSG_IN transfers up to the one with EOM. */
  private fun receiveMessage(deadline: Long): ByteArray {
    val out = ByteArrayOutputStream()
    while (true) {
      if (outstanding == 0) outstanding = sendRequest(deadline)
      val eom = receiveTransfer(outstanding, out, deadline)
      outstanding = 0
      if (eom) return out.toByteArray()
    }
  }

  private fun sendRequest(deadline: Long): Int {
    val t = nextTag()
    val request = ByteArray(HEADER_BYTES)
    ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).apply {
      put(MSG_REQUEST_DEV_DEP_IN); put(t.toByte()); put(t.inv().toByte()); put(0)
      putInt(MAX_TRANSFER)
      put(0); put(0); put(0); put(0) // No TermChar.
    }
    val sent = pipe.bulkOut(request, 0, request.size, remaining(deadline))
    if (sent != request.size) throw TransportException("USB read request failed ($sent)")
    return t
  }

  /** Reads one transfer of the response to request [expected]; returns its EOM bit. */
  private fun receiveTransfer(expected: Int, out: ByteArrayOutputStream, deadline: Long): Boolean {
    // The first packet carries the 12-byte header. A zero-length packet that ended an earlier
    // transfer on a packet boundary is skipped.
    var n: Int
    do {
      n = pipe.bulkIn(chunk, chunk.size, remaining(deadline))
      if (n < 0) throw TransportException("Timed out waiting for the instrument") // Request stays outstanding.
    } while (n == 0)
    if (n < HEADER_BYTES || chunk[0] != MSG_DEV_DEP_IN) {
      resynchronise()
      throw TransportException("Unexpected USBTMC data (${n} bytes)")
    }
    val got = chunk[1].toInt() and 0xff
    if (got != expected) TransportLog.add("response tag $got, expected $expected")
    val size = ByteBuffer.wrap(chunk, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
    val eom = (chunk[8].toInt() and 1) != 0
    var received = minOf(n - HEADER_BYTES, size)
    out.write(chunk, HEADER_BYTES, received)
    while (received < size) {
      // A whole record takes longer than any one reply's timeout: what counts is that data still arrives.
      n = pipe.bulkIn(chunk, chunk.size, maxOf(remaining(deadline), STALL_MS))
      if (n < 0) {
        // Mid-transfer: drain the rest so the firmware completes it, and drop this reply.
        resynchronise()
        throw TransportException("Timed out inside a reply ($received of $size bytes)")
      }
      val take = minOf(n, size - received) // Anything past `size` is alignment padding.
      out.write(chunk, 0, take)
      received += take
    }
    return eom
  }

  /** Reads Bulk-IN until it is quiet; the request it belonged to is then complete. */
  private fun resynchronise() {
    while (pipe.bulkIn(chunk, chunk.size, 100) >= 0) { /* drain */ }
    outstanding = 0
    stale = 0 // The drained transfer is taken as the end of the reply it belonged to.
    TransportLog.add("drained Bulk-IN")
  }

  /**
   * USBTMC INITIATE_CLEAR, CHECK_CLEAR_STATUS until it is no longer pending, then
   * CLEAR_FEATURE(ENDPOINT_HALT) on Bulk-OUT. Only as recovery: the firmware halts Bulk-OUT
   * when it accepts the clear.
   */
  private fun initiateClear(): Boolean {
    val status = ByteArray(2)
    val n = pipe.classIn(REQ_INITIATE_CLEAR, status, 1, 1000)
    TransportLog.add("INITIATE_CLEAR -> $n, status 0x%02x".format(status[0]))
    if (n < 1 || status[0] != STATUS_SUCCESS) return false
    val deadline = System.currentTimeMillis() + 5000
    var result: Byte = STATUS_PENDING
    while (System.currentTimeMillis() < deadline) {
      val m = pipe.classIn(REQ_CHECK_CLEAR_STATUS, status, 2, 1000)
      if (m < 1) break
      result = status[0]
      if (result != STATUS_PENDING) break
      // bmClear D0: the device still has Bulk-IN data for us to read.
      if (m >= 2 && (status[1].toInt() and 1) != 0) pipe.bulkIn(chunk, chunk.size, 100)
      else Thread.sleep(20)
    }
    TransportLog.add("CHECK_CLEAR_STATUS -> 0x%02x".format(result))
    val halt = pipe.clearHaltOut()
    TransportLog.add("CLEAR_FEATURE(halt) -> $halt")
    while (pipe.bulkIn(chunk, chunk.size, 50) > 0) { /* drain */ }
    outstanding = 0
    stale = 0
    return result == STATUS_SUCCESS
  }

  override fun close() = pipe.close()

  /** Reads and drops anything left on Bulk-IN by an earlier session (the app closed mid-query). */
  fun dropLeftovers() {
    while (pipe.bulkIn(chunk, chunk.size, 50) > 0) TransportLog.add("dropped data left from an earlier session")
  }

  private fun nextTag(): Int {
    tag = if (tag >= 255) 1 else tag + 1
    return tag
  }

  private fun remaining(deadline: Long): Int =
    (deadline - System.currentTimeMillis()).coerceIn(10, Int.MAX_VALUE.toLong()).toInt()

  private fun preview(message: ByteArray) =
    String(message, Charsets.US_ASCII).trim().take(40)

  companion object {
    private const val HEADER_BYTES = 12
    private const val CHUNK_BYTES = 16384
    private const val STALL_MS = 5000
    private const val MAX_TRANSFER = 1 shl 20
    private const val MSG_DEV_DEP_OUT: Byte = 1
    private const val MSG_REQUEST_DEV_DEP_IN: Byte = 2
    private const val MSG_DEV_DEP_IN: Byte = 2
    const val REQ_INITIATE_CLEAR = 5
    const val REQ_CHECK_CLEAR_STATUS = 6
    private const val STATUS_SUCCESS: Byte = 1
    private const val STATUS_PENDING: Byte = 2
  }
}
