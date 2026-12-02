package app.scopelink.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import app.scopelink.scpi.ScpiTransport
import app.scopelink.scpi.TransportException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * USBTMC (USB Test & Measurement Class) over Android's USB host API.
 *
 * OpenOSC exposes a composite device: interface 0 is USBTMC (Bulk-OUT 0x01, Bulk-IN 0x81) and
 * interfaces 1-2 are a CDC serial port. This class speaks only USBTMC, so no kernel driver or
 * third-party serial library is needed, and binary blocks arrive with exact lengths.
 */
class UsbTmcTransport private constructor(
  private val connection: UsbDeviceConnection,
  private val tmcInterface: UsbInterface,
  private val bulkOut: UsbEndpoint,
  private val bulkIn: UsbEndpoint,
) : ScpiTransport {

  private var tag = 0
  private val chunk = ByteArray(CHUNK_BYTES)

  override fun write(message: ByteArray, timeoutMs: Int) {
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
      val sent = connection.bulkTransfer(bulkOut, packet, offset, length, timeoutMs)
      if (sent <= 0) throw TransportException("USB write failed ($sent)")
      offset += sent
    }
  }

  override fun read(timeoutMs: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      val t = nextTag()
      val request = ByteArray(HEADER_BYTES)
      ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(MSG_REQUEST_DEV_DEP_IN); put(t.toByte()); put(t.inv().toByte()); put(0)
        putInt(MAX_TRANSFER)
        put(0); put(0); put(0); put(0) // No TermChar.
      }
      if (connection.bulkTransfer(bulkOut, request, request.size, remaining(deadline)) != request.size)
        throw TransportException("USB read request failed")

      // The first packet carries the 12-byte response header. Zero-length packets left over from
      // an earlier response that ended on a packet boundary are skipped.
      var n: Int
      do {
        n = connection.bulkTransfer(bulkIn, chunk, chunk.size, remaining(deadline))
        if (n < 0) throw TransportException("Timed out waiting for the instrument")
      } while (n == 0)
      if (n < HEADER_BYTES || chunk[0] != MSG_DEV_DEP_IN || (chunk[1].toInt() and 0xff) != t)
        throw TransportException("Unexpected USBTMC response header")
      val header = ByteBuffer.wrap(chunk, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
      val size = header.getInt(4)
      val eom = (chunk[8].toInt() and 1) != 0
      var got = minOf(n - HEADER_BYTES, size)
      out.write(chunk, HEADER_BYTES, got)
      while (got < size) {
        n = connection.bulkTransfer(bulkIn, chunk, chunk.size, remaining(deadline))
        if (n < 0) throw TransportException("Timed out reading the instrument's reply")
        val take = minOf(n, size - got) // Anything past `size` is alignment padding.
        out.write(chunk, 0, take)
        got += take
      }
      if (eom) return out.toByteArray()
    }
  }

  /** USBTMC INITIATE_CLEAR / CHECK_CLEAR_STATUS, then drain Bulk-IN: resynchronises after a timeout. */
  override fun clear() {
    val index = tmcInterface.id
    val status = ByteArray(2)
    connection.controlTransfer(CLASS_IN, REQ_INITIATE_CLEAR, 0, index, status, 1, 500)
    for (attempt in 0 until 20) {
      val n = connection.controlTransfer(CLASS_IN, REQ_CHECK_CLEAR_STATUS, 0, index, status, 2, 500)
      if (n < 1 || status[0] != STATUS_PENDING) break
      connection.bulkTransfer(bulkIn, chunk, chunk.size, 50)
    }
    // CLEAR_FEATURE(ENDPOINT_HALT) on Bulk-OUT, as the class specification requires after a clear.
    connection.controlTransfer(0x02, 0x01, 0, bulkOut.address, null, 0, 500)
    while (connection.bulkTransfer(bulkIn, chunk, chunk.size, 30) > 0) { /* drain */ }
  }

  override fun close() {
    runCatching { connection.releaseInterface(tmcInterface) }
    connection.close()
  }

  private fun nextTag(): Int {
    tag = if (tag >= 255) 1 else tag + 1
    return tag
  }

  private fun remaining(deadline: Long): Int =
    (deadline - System.currentTimeMillis()).coerceIn(10, Int.MAX_VALUE.toLong()).toInt()

  companion object {
    const val VENDOR_ID = 0x0483
    const val PRODUCT_ID = 0x572A

    private const val HEADER_BYTES = 12
    private const val CHUNK_BYTES = 16384
    private const val MAX_TRANSFER = 1 shl 20
    private const val MSG_DEV_DEP_OUT: Byte = 1
    private const val MSG_REQUEST_DEV_DEP_IN: Byte = 2
    private const val MSG_DEV_DEP_IN: Byte = 2
    private const val CLASS_IN = 0xA1
    private const val REQ_INITIATE_CLEAR = 5
    private const val REQ_CHECK_CLEAR_STATUS = 6
    private const val STATUS_PENDING: Byte = 2

    fun isInstrument(device: UsbDevice) =
      device.vendorId == VENDOR_ID && device.productId == PRODUCT_ID && findTmcInterface(device) != null

    private fun findTmcInterface(device: UsbDevice): UsbInterface? =
      (0 until device.interfaceCount).map(device::getInterface).firstOrNull {
        it.interfaceClass == UsbConstants.USB_CLASS_APP_SPEC && it.interfaceSubclass == 3
      }

    fun open(manager: UsbManager, device: UsbDevice): UsbTmcTransport {
      val intf = findTmcInterface(device) ?: throw TransportException("No USBTMC interface on this device")
      var out: UsbEndpoint? = null
      var inp: UsbEndpoint? = null
      for (i in 0 until intf.endpointCount) {
        val ep = intf.getEndpoint(i)
        if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
        if (ep.direction == UsbConstants.USB_DIR_OUT) out = ep else inp = ep
      }
      if (out == null || inp == null) throw TransportException("USBTMC bulk endpoints missing")
      val connection = manager.openDevice(device) ?: throw TransportException("Could not open the USB device")
      if (!connection.claimInterface(intf, true)) {
        connection.close()
        throw TransportException("Could not claim the USBTMC interface")
      }
      return UsbTmcTransport(connection, intf, out, inp).also { it.clear() }
    }
  }
}
