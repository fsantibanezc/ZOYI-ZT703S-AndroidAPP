package app.scopelink.ui

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.scopelink.scpi.Csv
import app.scopelink.scpi.FrameParser
import app.scopelink.scpi.LocalMeasure
import app.scopelink.scpi.Measurements
import app.scopelink.scpi.ScopeSettings
import app.scopelink.scpi.ScopeStatus
import app.scopelink.scpi.ScpiClient
import app.scopelink.scpi.Steps
import app.scopelink.scpi.TransportLog
import app.scopelink.scpi.WaveFrame
import app.scopelink.scpi.plain
import app.scopelink.scpi.scpiNumber
import app.scopelink.usb.UsbTmcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ViewMode { Scope, Mirror }

sealed interface Link {
  data object NoDevice : Link
  data object AwaitingPermission : Link
  data object Connecting : Link
  data class Connected(val version: String, val meterProfile: Boolean) : Link
  data class Failed(val message: String) : Link
}

data class UiState(
  val link: Link = Link.NoDevice,
  val view: ViewMode = ViewMode.Scope,
  /** SCOP, DMM or GEN: the instrument's current screen. */
  val screen: String = "",
  val settings: ScopeSettings? = null,
  val status: ScopeStatus? = null,
  val frame: WaveFrame? = null,
  val measurements: Map<Int, Measurements> = emptyMap(),
  val mirror: ImageBitmap? = null,
  val framesPerSecond: Float = 0f,
  val message: String? = null,
  /** Whether Android reports USB host support (needed to talk to the instrument at all). */
  val usbHost: Boolean = true,
  /** Every USB device Android sees, for the connection screen. */
  val usbDevices: List<String> = emptyList(),
  /** Min/max envelope instead of every Nth point: keeps narrow pulses, but is several times slower. */
  val peakDetect: Boolean = false,
  /** The connection log over the trace (tap the fps counter). */
  val showLog: Boolean = false,
  /** A CSV capture is being read and written. */
  val savingCsv: Boolean = false,
)

class ScopeViewModel(app: Application) : AndroidViewModel(app) {
  private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state

  private var client: ScpiClient? = null
  private var device: UsbDevice? = null
  private var poller: Job? = null
  private var permissionRefused = false

  /**
   * Whether the firmware has the grouped ACQ:SETT? / ACQ:STAT? queries (added after 0.21.19).
   * Null until the first poll of a connection finds out.
   */
  private var grouped: Boolean? = null
  private var settingsDirty = true
  private var settingsAt = 0L
  private var framesReady = false
  private val timing = Timing()

  private val receiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      val dev = intent.usbDevice() ?: return
      when (intent.action) {
        ACTION_PERMISSION ->
          if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect(dev)
          else {
            permissionRefused = true
            _state.update { it.copy(link = Link.Failed("USB permission was refused. Replug the cable to ask again.")) }
          }
        UsbManager.ACTION_USB_DEVICE_ATTACHED -> onDeviceAttached(dev)
        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
          TransportLog.add("Android: detached %04X:%04X %s".format(dev.vendorId, dev.productId, dev.deviceName))
          if (dev.deviceName == device?.deviceName) disconnect(Link.NoDevice)
        }
      }
    }
  }

  init {
    val filter = IntentFilter().apply {
      addAction(ACTION_PERMISSION)
      addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
      addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
    }
    ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    _state.update { it.copy(usbHost = app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST)) }
    // Android announces an attached device to activities, not to receivers. Rescan while idle so the
    // link comes back by itself after MODE re-enumerates USB.
    viewModelScope.launch {
      while (isActive) {
        val link = _state.value.link
        if (link is Link.NoDevice || (link is Link.Failed && !permissionRefused)) scan()
        delay(1500)
      }
    }
  }


  /** Looks for an instrument already plugged in. */
  fun scan() {
    val devices = usb.deviceList.values.toList()
    val described = devices.map(::describe)
    if (described != _state.value.usbDevices) TransportLog.add("Android sees: " + described.ifEmpty { listOf("no USB devices") }.joinToString(" | "))
    _state.update { it.copy(usbDevices = described) }
    if (client != null || _state.value.link is Link.Connecting || _state.value.link is Link.AwaitingPermission) return
    devices.firstOrNull(UsbTmcTransport::isInstrument)?.let(::onDeviceAttached)
  }

  /** "0483:572A  ZT703S Instruments  if0 FE/03, if1 02/02, if2 0A/00": enough to tell what it is. */
  private fun describe(d: UsbDevice): String {
    val name = runCatching { d.productName }.getOrNull() ?: "?"
    val interfaces = (0 until d.interfaceCount).joinToString(", ") {
      val i = d.getInterface(it)
      "if${i.id} %02X/%02X".format(i.interfaceClass, i.interfaceSubclass)
    }
    val verdict = when {
      UsbTmcTransport.isInstrument(d) -> "OpenOSC instrument"
      d.vendorId == UsbTmcTransport.VENDOR_ID && d.productId == UsbTmcTransport.PRODUCT_ID -> "OpenOSC, but no instrument interface (Recovery?)"
      else -> "not an OpenOSC instrument"
    }
    return "%04X:%04X  %s  [%s]  %s".format(d.vendorId, d.productId, name, interfaces, verdict)
  }

  fun onDeviceAttached(dev: UsbDevice, fromUser: Boolean = false) {
    if (!UsbTmcTransport.isInstrument(dev) || client != null) return
    if (fromUser) permissionRefused = false
    if (usb.hasPermission(dev)) connect(dev) else {
      _state.update { it.copy(link = Link.AwaitingPermission) }
      val intent = Intent(ACTION_PERMISSION).setPackage(getApplication<Application>().packageName)
      val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
      usb.requestPermission(dev, PendingIntent.getBroadcast(getApplication(), 0, intent, flags))
    }
  }

  private fun connect(dev: UsbDevice) {
    if (client != null) return
    _state.update { it.copy(link = Link.Connecting) }
    viewModelScope.launch {
      try {
        val c = ScpiClient(UsbTmcTransport.open(usb, dev))
        val idn = c.query("*IDN?").split(',')
        TransportLog.add("*IDN? -> ${idn.joinToString(",")}")
        if (idn.firstOrNull() != "OpenOSC") throw IllegalStateException("Not an OpenOSC instrument: ${idn.joinToString(",")}")
        client = c
        device = dev
        grouped = null
        settingsDirty = true
        framesReady = false
        leaseHeld = false
        pending.clear()
        lastSignature = null
        lastSequence = -1
        // The screen (SCOP, DMM or GEN) is read once: changing it re-enumerates USB, so a new
        // connection reads it again.
        val screen = runCatching { c.query("SYST:MODE?") }.getOrDefault("")
        _state.update { it.copy(screen = screen, settings = null, status = null) }
        _state.update {
          it.copy(link = Link.Connected(version = idn.getOrElse(3) { "?" }, meterProfile = idn.getOrNull(1) == "XDM1041"))
        }
        startPolling()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        _state.update { it.copy(link = Link.Failed(e.message ?: e.toString())) }
      }
    }
  }

  private fun disconnect(reason: Link) {
    TransportLog.add("disconnect: $reason")
    poller?.cancel()
    poller = null
    client?.let { c -> runCatching { c.close() } }
    client = null
    device = null
    _state.update { it.copy(link = reason, frame = null, status = null, mirror = null, savingCsv = false) }
  }

  fun setView(mode: ViewMode) {
    _state.update { it.copy(view = mode) }
    if (client != null) startPolling()
  }

  fun dismissMessage() = _state.update { it.copy(message = null) }

  // ---- Polling --------------------------------------------------------------------------------

  private fun startPolling() {
    poller?.cancel()
    poller = viewModelScope.launch {
      var failures = 0
      var frames = 0
      var windowStart = System.currentTimeMillis()
      while (isActive) {
        val c = client ?: break
        try {
          if (_state.value.savingCsv) captureCsv(c)
          when (_state.value.view) {
            ViewMode.Mirror -> pollMirror(c)
            ViewMode.Scope ->
              if ((_state.value.link as? Link.Connected)?.meterProfile == true) delay(500) // Scope commands unavailable.
              else pollScope(c)
          }
          failures = 0
          frames++
          val elapsed = System.currentTimeMillis() - windowStart
          if (elapsed >= 1000) {
            val fps = frames * 1000f / elapsed
            _state.update { it.copy(framesPerSecond = fps) }
            frames = 0
            windowStart = System.currentTimeMillis()
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          TransportLog.add("poll failed (${failures + 1}/5): ${e.message}")
          if (++failures >= 5) {
            disconnect(Link.Failed("Lost the instrument: ${e.message}"))
            break
          }
          delay(200)
        }
      }
    }
  }

  // Every exchange costs the instrument at least one pass of its main loop, and while it draws the
  // trace on its own screen a pass is long. So a frame is, whenever possible, one exchange: the frame
  // query itself. Settings are read when the frame shows they changed (its preamble carries the
  // sample spacing, the points and each channel's scale and zero), after a command of ours, and
  // otherwise one field every few frames in turn.

  /** One field of ACQ:SETT? (or of ACQ:STAT?, [status]) and the query that reads it alone. */
  private class Field(val index: Int, val command: String, val status: Boolean = false)

  private val settingFields = MutableList(26) { "NAN" }.also { it[20] = "EDGE" }
  private val statusFields = MutableList(9) { "NAN" }
  /** OpenOSC 0.21.x: FALLBACK indices to read in the next frames, oldest first. */
  private val pending = LinkedHashSet<Int>()
  private var rotation = 0
  private var frameCount = 0L
  private var lastSignature: List<List<Double>>? = null
  private var lastSequence = -1L
  /** The last frame query leased a record that the next message gives back (WAV:SNAP). */
  private var leaseHeld = false

  /** A query; the first of a frame also returns the record leased by the previous frame query. */
  private suspend fun ask(c: ScpiClient, command: String, timeoutMs: Int = 2000): String =
    c.query(withRelease(command), timeoutMs)

  private fun withRelease(command: String): String {
    if (!leaseHeld) return command
    leaseHeld = false
    // A lease held keeps the instrument from applying its own keys ("Finish data transfer first").
    return "WAV:SNAP;:$command"
  }

  /** Points per channel and sampling mode for WAV:FRAM?, sent once a connection. */
  private suspend fun setUpFrames(c: ScpiClient) {
    if (framesReady) return
    c.send(withRelease("WAV:POIN:MODE STR"))
    c.send("WAV:POIN $FAST_POINTS")
    framesReady = true
  }

  private suspend fun readGrouped(c: ScpiClient): Pair<ScopeSettings, ScopeStatus>? {
    val previous = _state.value.settings
    val status = _state.value.status
    val now = System.currentTimeMillis()
    if (previous != null && status != null && !settingsDirty && now - settingsAt < SETTINGS_PERIOD_MS) return previous to status
    val reply = ask(c, "ACQ:SETT?")
    val parsed = runCatching { ScopeSettings.parse(reply) }.getOrNull()
    if (parsed == null) {
      if (grouped == null) {
        grouped = false
        TransportLog.add("ACQ:SETT? not supported (reply '${reply.take(20)}'): using individual queries")
        return null
      }
      throw IllegalStateException("ACQ:SETT? reply: ${reply.take(40)}")
    }
    grouped = true
    settingsDirty = false
    settingsAt = now
    return parsed to ScopeStatus.parse(ask(c, "ACQ:STAT?"))
  }

  private suspend fun readFallback(c: ScpiClient): Pair<ScopeSettings, ScopeStatus> {
    if (_state.value.settings == null) pending.addAll(FALLBACK.indices)
    val batch = when {
      pending.isNotEmpty() -> pending.take(PENDING_PER_FRAME).also { pending.removeAll(it.toSet()) }
      frameCount % ROTATION_EVERY == 0L -> listOf(rotation).also { rotation = (rotation + 1) % FALLBACK.size }
      else -> emptyList()
    }
    for (i in batch) {
      val f = FALLBACK[i]
      val reply = ask(c, f.command)
      if (f.status) statusFields[f.index] = reply else settingFields[f.index] = reply
    }
    return ScopeSettings.parse(settingFields.joinToString("|")) to ScopeStatus.parse(statusFields.joinToString("|"))
  }

  /** Queues the fallback fields a command (or a change seen in a frame) can have changed. */
  private fun refresh(predicate: (String) -> Boolean) {
    FALLBACK.forEachIndexed { i, f -> if (predicate(f.command)) pending.add(i) }
  }

  private fun refreshAfter(command: String) {
    settingsDirty = true // The grouped queries: one exchange each, so simply read them again.
    val header = command.substringBefore(' ').substringBefore('?').uppercase()
    when {
      header.startsWith("CHAN1") -> refresh { it.startsWith("CHAN1:") }
      header.startsWith("CHAN2") -> refresh { it.startsWith("CHAN2:") }
      header.startsWith("TIM") -> refresh { it.startsWith("TIM:") || it == "TRIG:POS?" || it.startsWith("ACQ:") }
      header.startsWith("TRIG") -> refresh { it.startsWith("TRIG:") }
      header in setOf("RUN", "STOP", "SING", "TFOR") -> refresh { it == "TRIG:STAT?" }
      else -> refresh { true } // AUT and anything else: everything.
    }
  }

  /** Changes the frame itself shows: the settings behind them are read in the next frames. */
  private fun noticeChanges(frame: WaveFrame) {
    val signature = (1..2).map { ch ->
      val t = frame.channels.firstOrNull { it.channel == ch }
      if (t == null) listOf(0.0) else listOf(1.0, t.points.toDouble(), t.xIncrement, t.yIncrement, t.yOrigin)
    }
    val before = lastSignature
    lastSignature = signature
    if (frame.sequence == lastSequence || _state.value.status?.stopped == true) refresh { it == "TRIG:STAT?" } // Held, or running again.
    lastSequence = frame.sequence
    if (before == null || before == signature) return
    settingsDirty = true
    if (before.map { it[0] } != signature.map { it[0] }) refresh { it.endsWith(":DISP?") }
    for (ch in 1..2) {
      val (b, n) = before[ch - 1] to signature[ch - 1]
      if (b.size < 5 || n.size < 5) continue
      if (b[1] != n[1] || b[2] != n[2]) refresh { it.startsWith("TIM:") || it == "TRIG:POS?" || it.startsWith("ACQ:") }
      if (b[3] != n[3] || b[4] != n[4]) refresh { it.startsWith("CHAN$ch:") }
    }
  }

  private suspend fun pollScope(c: ScpiClient) {
    val t0 = System.currentTimeMillis()
    val peak = _state.value.peakDetect
    if (!peak) setUpFrames(c)
    val (settings, status) = (if (grouped != false) readGrouped(c) else null) ?: readFallback(c)
    val t1 = System.currentTimeMillis()
    // A frame query waits for a fresh acquisition in RUN: allow one second plus the record's duration.
    val record = if (status.sampleRate > 0) settings.memoryDepth / status.sampleRate else 0.0
    val timeout = (1500 + record.coerceIn(0.0, 200.0) * 1000 * 1.2).toInt()
    // Fast: every Nth point, which the firmware streams straight from the record at USB speed.
    // Peak: min/max pairs, which it stages 512 bytes a main-loop pass: slower, but keeps narrow pulses.
    val block = c.queryBlock(withRelease(if (peak) "WAV:ENV? $PEAK_BUCKETS" else "WAV:FRAM?"), timeout)
    val frame = block?.let(FrameParser::parse)
    leaseHeld = frame != null
    val t2 = System.currentTimeMillis()
    frameCount++
    if (frame != null) noticeChanges(frame)
    // Readouts from the frame itself: WAV:MEAS? would scan the whole record on the instrument.
    val values = frame?.channels?.mapNotNull { t -> LocalMeasure.of(t)?.let { t.channel to it } }?.toMap()
    _state.update {
      it.copy(settings = settings, status = status, frame = frame ?: it.frame, measurements = values ?: it.measurements)
    }
    timing.add(t1 - t0, 0, t2 - t1, block?.size ?: 0, System.currentTimeMillis() - t0)
    if (status.stopped) { // A held record does not change: no need to spin.
      release(c)
      delay(150)
    }
  }

  /** Averages of each step of a frame, logged every few seconds to show where the time goes. */
  private class Timing {
    private var n = 0
    private var settings = 0L; private var status = 0L; private var wave = 0L; private var bytes = 0L; private var total = 0L
    private var since = System.currentTimeMillis()
    fun add(settingsMs: Long, statusMs: Long, waveMs: Long, waveBytes: Int, totalMs: Long) {
      n++; settings += settingsMs; status += statusMs; wave += waveMs; bytes += waveBytes; total += totalMs
      if (System.currentTimeMillis() - since < 5000) return
      TransportLog.add(
        "frame avg over $n: total ${total / n} ms = settings ${settings / n} + waveform ${wave / n} ms " +
          "(${bytes / n} B) + rest",
      )
      n = 0; settings = 0; status = 0; wave = 0; bytes = 0; total = 0; since = System.currentTimeMillis()
    }
  }

  fun setPeakDetect(on: Boolean) = _state.update { it.copy(peakDetect = on) }
  fun toggleLog() = _state.update { it.copy(showLog = !it.showLog) }

  /** Gives back a leased record now rather than with the next message, so the instrument's keys work. */
  private suspend fun release(c: ScpiClient) {
    if (!leaseHeld) return
    leaseHeld = false
    c.send("WAV:SNAP")
  }

  // ---- Captures -------------------------------------------------------------------------------

  /** Saves every sample of one acquisition; the poller does it, between two frames. */
  fun saveCsv() = _state.update { it.copy(savingCsv = true) }

  private suspend fun captureCsv(c: ScpiClient) {
    val message = try {
      val rate = scpiNumber(ask(c, "ACQ:SRAT?"))
      val record = if (rate > 0) scpiNumber(ask(c, "ACQ:MDEP?")) / rate else 0.0
      framesReady = false // The next frame sets its number of points again.
      c.send("WAV:POIN 0")
      // In RUN the instrument waits for a new acquisition, up to 1 s plus the record's duration.
      val timeout = 3000 + (if (record.isFinite()) record.coerceIn(0.0, 200.0) * 1200 else 0.0).toInt()
      val block = c.queryBlock("WAV:FRAM?", timeout)
      leaseHeld = true
      release(c)
      if (block == null) "No acquisition arrived. Waiting for a trigger?"
      else withContext(Dispatchers.IO) {
        val frame = FrameParser.parse(block)
        "Saved " + Captures.save(getApplication(), csv = true) { out ->
          out.bufferedWriter().use { Csv.write(frame, it) }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      "Could not save the CSV: ${e.message}"
    }
    _state.update { it.copy(savingCsv = false, message = message) }
  }

  fun saveScreenshot(image: ImageBitmap) {
    viewModelScope.launch {
      val message = try {
        withContext(Dispatchers.IO) {
          "Saved " + Captures.save(getApplication(), csv = false) {
            image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        "Could not save the screenshot: ${e.message}"
      }
      _state.update { it.copy(message = message) }
    }
  }

  private suspend fun pollMirror(c: ScpiClient) {
    release(c)
    val bmp = c.queryBlock("DISP:DATA?", 4000) ?: return delay(100)
    val image = BitmapFactory.decodeByteArray(bmp, 0, bmp.size)?.asImageBitmap() ?: return
    _state.update { it.copy(mirror = image) }
  }

  // ---- Commands -------------------------------------------------------------------------------

  /** Sends commands, then reads the error queue so a refused value is reported. */
  fun command(vararg commands: String) {
    val c = client ?: return
    viewModelScope.launch {
      try {
        val error = c.sendChecked(commands.map(::withRelease))
        commands.forEach(::refreshAfter)
        if (!error.startsWith("0")) _state.update { it.copy(message = "${commands.last()}: $error") }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        _state.update { it.copy(message = e.message) }
      }
    }
  }

  fun runStop() = command(if (_state.value.status?.stopped == true) "RUN" else "STOP")
  fun single() = command("SING")
  fun autoSetup() = command("AUT")
  fun forceTrigger() = command("TFOR")

  fun timebase(direction: Int) {
    val s = _state.value.settings ?: return
    command("TIM:SCAL ${plain(Steps.timebase(s.timeScale, direction))}")
  }

  fun triggerPosition(delta: Double) {
    val s = _state.value.settings ?: return
    command("TRIG:POS ${plain((s.triggerPosition + delta).coerceIn(0.0, 100.0))}")
  }

  fun channelEnabled(ch: Int, on: Boolean) = command("CHAN$ch:DISP ${if (on) 1 else 0}")
  fun coupling(ch: Int, ac: Boolean) = command("CHAN$ch:COUP ${if (ac) "AC" else "DC"}")

  fun voltsPerDiv(ch: Int, direction: Int) {
    val c = _state.value.settings?.channels?.getOrNull(ch - 1) ?: return
    command("CHAN$ch:SCAL ${plain(Steps.voltsPerDiv(c.scale, c.probe, direction))}")
  }

  /** Moves a trace by half a division; the firmware allows +-4 divisions. */
  fun offset(ch: Int, divisions: Double) {
    val c = _state.value.settings?.channels?.getOrNull(ch - 1) ?: return
    val value = if (divisions == 0.0) 0.0 else (c.offset + divisions * c.scale).coerceIn(-4 * c.scale, 4 * c.scale)
    command("CHAN$ch:OFFS ${plain(value)}")
  }

  fun triggerSource(ch: Int) = command("TRIG:EDGE:SOUR CHAN$ch")
  fun triggerSlope(rising: Boolean) = command("TRIG:EDGE:SLOP ${if (rising) "POS" else "NEG"}")
  fun sweep(mode: String) = command("TRIG:SWE $mode")

  fun triggerLevel(divisions: Double) {
    val s = _state.value.settings ?: return
    val scale = s.channels[s.triggerSource - 1].scale
    command("TRIG:EDGE:LEV ${plain(s.triggerLevel + divisions * scale)}")
  }

  /** A panel key, as if pressed on the instrument. MODE may make USB reconnect. */
  fun key(name: String) = if (name == "MODE") reconnecting("SYST:KEY MODE") else command("SYST:KEY $name")

  fun switchToScope() = reconnecting("SYST:MODE SCOP")

  /** A command after which USB re-enumerates: no reply can be read, so the error check is skipped. */
  private fun reconnecting(cmd: String) {
    val c = client ?: return
    viewModelScope.launch { runCatching { c.send(cmd) } }
  }

  override fun onCleared() {
    runCatching { getApplication<Application>().unregisterReceiver(receiver) }
    disconnect(Link.NoDevice)
  }

  private fun Intent.usbDevice(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra(UsbManager.EXTRA_DEVICE)

  companion object {
    private const val ACTION_PERMISSION = "app.scopelink.USB_PERMISSION"
    private const val FAST_POINTS = 1200
    private const val PEAK_BUCKETS = 600
    private const val SETTINGS_PERIOD_MS = 1000L
    private const val PENDING_PER_FRAME = 4
    private const val ROTATION_EVERY = 3L

    /** OpenOSC 0.21.x: ACQ:SETT? fields, then the ACQ:STAT? fields that change slowly. */
    private val FALLBACK = listOf(
      Field(0, "TIM:SCAL?"), Field(1, "TIM:OFFS?"), Field(2, "TRIG:EDGE:SOUR?"), Field(3, "TRIG:EDGE:SLOP?"),
      Field(4, "TRIG:EDGE:LEV?"), Field(6, "TRIG:POS?"), Field(7, "ACQ:MDEP?"),
      Field(10, "CHAN1:DISP?"), Field(11, "CHAN1:COUP?"), Field(12, "CHAN1:PROB?"), Field(13, "CHAN1:SCAL?"), Field(14, "CHAN1:OFFS?"),
      Field(15, "CHAN2:DISP?"), Field(16, "CHAN2:COUP?"), Field(17, "CHAN2:PROB?"), Field(18, "CHAN2:SCAL?"), Field(19, "CHAN2:OFFS?"),
      Field(0, "TRIG:STAT?", status = true), Field(1, "TRIG:SWE?", status = true), Field(2, "ACQ:SRAT?", status = true),
      Field(5, "CHAN1:FCNT?", status = true), Field(6, "CHAN2:FCNT?", status = true),
    )
  }
}
