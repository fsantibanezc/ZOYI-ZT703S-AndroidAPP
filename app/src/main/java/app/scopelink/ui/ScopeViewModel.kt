package app.scopelink.ui

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.scopelink.scpi.FrameParser
import app.scopelink.scpi.Measurements
import app.scopelink.scpi.ScopeSettings
import app.scopelink.scpi.ScopeStatus
import app.scopelink.scpi.ScpiClient
import app.scopelink.scpi.Steps
import app.scopelink.scpi.WaveFrame
import app.scopelink.scpi.plain
import app.scopelink.usb.UsbTmcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
)

class ScopeViewModel(app: Application) : AndroidViewModel(app) {
  private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state

  private var client: ScpiClient? = null
  private var device: UsbDevice? = null
  private var poller: Job? = null
  private var permissionRefused = false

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
        UsbManager.ACTION_USB_DEVICE_DETACHED -> if (dev.deviceName == device?.deviceName) disconnect(Link.NoDevice)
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
    if (client != null || _state.value.link is Link.Connecting || _state.value.link is Link.AwaitingPermission) return
    usb.deviceList.values.firstOrNull(UsbTmcTransport::isInstrument)?.let(::onDeviceAttached)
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
        if (idn.firstOrNull() != "OpenOSC") throw IllegalStateException("Not an OpenOSC instrument: ${idn.joinToString(",")}")
        client = c
        device = dev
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
    poller?.cancel()
    poller = null
    client?.let { c -> runCatching { c.close() } }
    client = null
    device = null
    _state.update { it.copy(link = reason, frame = null, status = null, mirror = null) }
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
      var lastModeCheck = 0L
      while (isActive) {
        val c = client ?: break
        try {
          val now = System.currentTimeMillis()
          if (now - lastModeCheck > 2000) {
            val screen = c.query("SYST:MODE?")
            _state.update { it.copy(screen = screen) }
            lastModeCheck = now
          }
          when (_state.value.view) {
            ViewMode.Mirror -> pollMirror(c)
            ViewMode.Scope ->
              if ((_state.value.link as? Link.Connected)?.meterProfile == true) delay(500) // Scope commands unavailable.
              else pollScope(c, frames)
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
          if (++failures >= 5) {
            disconnect(Link.Failed("Lost the instrument: ${e.message}"))
            break
          }
          delay(200)
        }
      }
    }
  }

  private suspend fun pollScope(c: ScpiClient, frameIndex: Int) {
    val settings = ScopeSettings.parse(c.query("ACQ:SETT?"))
    val status = ScopeStatus.parse(c.query("ACQ:STAT?"))
    // ENV? waits for a fresh acquisition in RUN: allow one second plus the record's duration.
    val record = if (status.sampleRate > 0) settings.memoryDepth / status.sampleRate else 0.0
    val timeout = (1500 + record.coerceIn(0.0, 200.0) * 1000 * 1.2).toInt()
    val block = c.queryBlock("WAV:ENV? $ENVELOPE_BUCKETS", timeout)
    val frame = block?.let(FrameParser::parse)
    _state.update { it.copy(settings = settings, status = status, frame = frame ?: it.frame) }

    // ENV? leased this record, so MEAS? measures the frame just drawn. Measurements are optional:
    // a failure only skips them.
    if (frameIndex % 4 == 0 && frame != null) {
      val values = buildMap {
        settings.channels.forEachIndexed { i, ch ->
          if (!ch.enabled) return@forEachIndexed
          runCatching {
            c.send("WAV:SOUR CHAN${i + 1}")
            Measurements.parse(c.query("WAV:MEAS? REC", 3000))
          }.getOrNull()?.let { put(i + 1, it) }
        }
      }
      _state.update { it.copy(measurements = values) }
    }
    if (status.stopped) delay(150) // A held record does not change: no need to spin.
  }

  private suspend fun pollMirror(c: ScpiClient) {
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
        val error = c.sendChecked(commands.toList())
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
    private const val ENVELOPE_BUCKETS = 2000
  }
}
