package app.scopelink.scpi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A USBTMC device that follows OpenOSC's rules (scpi/tmc.cpp, usb/tmc_recovery.hpp):
 * - a REQUEST_DEV_DEP_MSG_IN while an earlier one is unanswered is a malformed header: Bulk-OUT halts;
 * - an accepted INITIATE_CLEAR halts Bulk-OUT until CLEAR_FEATURE(ENDPOINT_HALT);
 * - a reply longer than [transferCap] is sent in several transfers, EOM on the last.
 */
private class FakeOpenOsc(private val transferCap: Int = 1_000_000) : TmcPipe {
  var halted = false
  var malformed = 0
  var clears = 0
  private var requested = 0
  private val replies = ArrayDeque<Reply>()
  private var sending = ByteArray(0)
  private var sendingAt = 0
  val received = mutableListOf<String>()

  class Reply(val data: ByteArray, var delayPolls: Int) { var offset = 0 }

  /** Replies by command; "SLOW?" misses the first read (a timeout) and answers the next. */
  var answer: (String) -> Reply? = { cmd ->
    when (cmd) {
      "*IDN?" -> Reply("OpenOSC,DS1052,ABC,0.22.17\n".toByteArray(), 0)
      "SLOW?" -> Reply("late\n".toByteArray(), 1)
      "BIG?" -> Reply(ByteArray(5000) { (it % 251).toByte() }, 0)
      else -> null
    }
  }

  override fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
    if (halted) return -1
    val b = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.LITTLE_ENDIAN)
    val id = buffer[offset].toInt()
    val tag = buffer[offset + 1].toInt() and 0xff
    val size = b.getInt(offset + 4)
    when (id) {
      1 -> {
        val cmd = String(buffer, offset + 12, size).trim()
        received += cmd
        answer(cmd)?.let(replies::addLast)
      }
      2 -> {
        if (requested != 0) { malformed++; halted = true; return length } // Accepted, then OUT halts.
        requested = tag
      }
    }
    return length
  }

  override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
    if (sendingAt < sending.size) return pump(buffer, length)
    val reply = replies.firstOrNull()
    if (requested == 0 || reply == null) return -1 // Nothing asked for, or nothing to send: timeout.
    if (reply.delayPolls > 0) { reply.delayPolls--; return -1 }
    val size = minOf(transferCap, reply.data.size - reply.offset)
    val eom = reply.offset + size == reply.data.size
    val padded = (12 + size + 3) and 3.inv()
    val t = ByteArray(padded)
    ByteBuffer.wrap(t).order(ByteOrder.LITTLE_ENDIAN).apply {
      put(2); put(requested.toByte()); put(requested.inv().toByte()); put(0)
      putInt(size); put(if (eom) 1 else 0); put(0); put(0); put(0)
      put(reply.data, reply.offset, size)
    }
    reply.offset += size
    if (eom) replies.removeFirst()
    requested = 0
    sending = t
    sendingAt = 0
    return pump(buffer, length)
  }

  private fun pump(buffer: ByteArray, length: Int): Int {
    val n = minOf(length, sending.size - sendingAt)
    System.arraycopy(sending, sendingAt, buffer, 0, n)
    sendingAt += n
    return n
  }

  override fun classIn(request: Int, buffer: ByteArray, length: Int, timeoutMs: Int): Int {
    when (request) {
      UsbTmc.REQ_INITIATE_CLEAR -> {
        clears++
        halted = true; requested = 0; replies.clear(); sending = ByteArray(0); sendingAt = 0
        buffer[0] = 1
        return 1
      }
      UsbTmc.REQ_CHECK_CLEAR_STATUS -> { buffer[0] = 1; buffer[1] = 0; return 2 }
    }
    return -1
  }

  override fun clearHaltOut(): Int { halted = false; return 0 }
  override fun close() {}
}

class UsbTmcTest {
  private fun UsbTmc.query(cmd: String, timeoutMs: Int = 200): String {
    write("$cmd\n".toByteArray(), 100)
    return String(read(timeoutMs)).trim()
  }

  @Test fun queryNeedsNoClear() {
    val dev = FakeOpenOsc()
    val tmc = UsbTmc(dev)
    assertEquals("OpenOSC,DS1052,ABC,0.22.17", tmc.query("*IDN?"))
    assertEquals(0, dev.clears)
    assertFalse(dev.halted)
  }

  @Test fun aTimedOutQueryNeverCausesASecondRequest() {
    val dev = FakeOpenOsc()
    val tmc = UsbTmc(dev)
    try {
      tmc.query("SLOW?")
      fail("SLOW? should time out")
    } catch (_: TransportException) {
    }
    // The late reply to SLOW? arrives first and must be dropped, not returned for *IDN?.
    assertEquals("OpenOSC,DS1052,ABC,0.22.17", tmc.query("*IDN?"))
    assertEquals(0, dev.malformed)
    assertFalse(dev.halted)
    assertEquals("OpenOSC,DS1052,ABC,0.22.17", tmc.query("*IDN?"))
  }

  @Test fun aHaltedBulkOutIsRecoveredWithClear() {
    val dev = FakeOpenOsc().apply { halted = true }
    val tmc = UsbTmc(dev)
    assertEquals("OpenOSC,DS1052,ABC,0.22.17", tmc.query("*IDN?"))
    assertEquals(1, dev.clears)
  }

  @Test fun aReplyInSeveralTransfersIsJoined() {
    val dev = FakeOpenOsc(transferCap = 1000)
    val tmc = UsbTmc(dev)
    tmc.write("BIG?\n".toByteArray(), 100)
    val reply = tmc.read(500)
    assertArrayEquals(ByteArray(5000) { (it % 251).toByte() }, reply)
    assertTrue(tmc.query("*IDN?").startsWith("OpenOSC"))
    assertEquals(0, dev.malformed)
  }
}
