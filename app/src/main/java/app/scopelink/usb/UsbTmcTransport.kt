package app.scopelink.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import app.scopelink.scpi.TmcPipe
import app.scopelink.scpi.TransportException
import app.scopelink.scpi.TransportLog
import app.scopelink.scpi.UsbTmc

/**
 * The USBTMC interface of an OpenOSC instrument through Android's USB host API.
 *
 * OpenOSC exposes a composite device: interface 0 is USBTMC (Bulk-OUT 0x01, Bulk-IN 0x81) and
 * interfaces 1-2 are a CDC serial port. Only USBTMC is used, so no kernel driver or third-party
 * serial library is needed. The protocol itself is in [UsbTmc].
 */
class UsbTmcTransport private constructor(
  private val connection: UsbDeviceConnection,
  private val tmcInterface: UsbInterface,
  private val out: UsbEndpoint,
  private val inp: UsbEndpoint,
) : TmcPipe {

  override fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int) =
    connection.bulkTransfer(out, buffer, offset, length, timeoutMs)

  override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int) =
    connection.bulkTransfer(inp, buffer, length, timeoutMs)

  override fun classIn(request: Int, buffer: ByteArray, length: Int, timeoutMs: Int) =
    connection.controlTransfer(0xA1, request, 0, tmcInterface.id, buffer, length, timeoutMs)

  override fun clearHaltOut() = connection.controlTransfer(0x02, 0x01, 0, out.address, null, 0, 1000)

  override fun close() {
    runCatching { connection.releaseInterface(tmcInterface) }
    connection.close()
  }

  companion object {
    const val VENDOR_ID = 0x0483
    const val PRODUCT_ID = 0x572A

    fun isInstrument(device: UsbDevice) =
      device.vendorId == VENDOR_ID && device.productId == PRODUCT_ID && findTmcInterface(device) != null

    private fun findTmcInterface(device: UsbDevice): UsbInterface? =
      (0 until device.interfaceCount).map(device::getInterface).firstOrNull {
        it.interfaceClass == UsbConstants.USB_CLASS_APP_SPEC && it.interfaceSubclass == 3
      }

    fun open(manager: UsbManager, device: UsbDevice): UsbTmc {
      TransportLog.add("---- opening ${device.deviceName}")
      val intf = findTmcInterface(device) ?: throw TransportException("No USBTMC interface on this device")
      var out: UsbEndpoint? = null
      var inp: UsbEndpoint? = null
      for (i in 0 until intf.endpointCount) {
        val ep = intf.getEndpoint(i)
        if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
        if (ep.direction == UsbConstants.USB_DIR_OUT) out = ep else inp = ep
      }
      if (out == null || inp == null) throw TransportException("USBTMC bulk endpoints missing")
      TransportLog.add(
        "${device.productName ?: "device"}: interface ${intf.id}, OUT 0x%02x/%d, IN 0x%02x/%d"
          .format(out.address, out.maxPacketSize, inp.address, inp.maxPacketSize),
      )
      val connection = manager.openDevice(device) ?: throw TransportException("Could not open the USB device")
      if (!connection.claimInterface(intf, true)) {
        connection.close()
        throw TransportException("Could not claim the USBTMC interface")
      }
      // No USBTMC CLEAR here: the firmware halts Bulk-OUT for it. Leftovers are read instead.
      return UsbTmc(UsbTmcTransport(connection, intf, out, inp)).also { it.dropLeftovers() }
    }
  }
}
