package app.scopelink.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.scopelink.scpi.ChannelSettings
import app.scopelink.scpi.Measurements
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Background = Color(0xFF0B0E12)
private val Panel = Color(0xFF141A21)
private val Muted = Color(0xFF8A96A3)
private val RunGreen = Color(0xFF3DDC84)
private val StopRed = Color(0xFFFF5252)

@Composable
fun ScopeApp(state: UiState, vm: ScopeViewModel) {
  // Android draws apps behind the status bar (clock, notifications): keep the controls clear of it.
  Box(Modifier.fillMaxSize().background(Background).safeDrawingPadding()) {
    when (val link = state.link) {
      is Link.Connected -> Column(Modifier.fillMaxSize()) {
        TopBar(state, link, vm)
        Box(Modifier.fillMaxSize()) {
          when (state.view) {
            ViewMode.Scope ->
              if (link.meterProfile) NotInScope(state.screen, vm) else ScopeView(state, vm)
            ViewMode.Mirror -> MirrorView(state, vm)
          }
          if (state.showLog) LogOverlay(Modifier.align(Alignment.BottomStart))
        }
      }
      else -> ConnectionScreen(link, state, vm)
    }
    state.message?.let { msg ->
      LaunchedEffect(msg) { delay(3500); vm.dismissMessage() }
      Snackbar(Modifier.align(Alignment.BottomCenter).padding(16.dp)) { Text(msg) }
    }
  }
}

// ---- Connection -------------------------------------------------------------------------------

@Composable
private fun ConnectionScreen(link: Link, state: UiState, vm: ScopeViewModel) {
  Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text("ScopeLink", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(24.dp))
    when (link) {
      Link.Connecting, Link.AwaitingPermission -> {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(if (link == Link.Connecting) "Connecting…" else "Allow USB access in the dialog", color = Muted)
      }
      is Link.Failed -> Text(link.message, color = StopRed)
      else -> Text("Connect the ZT703S with a USB cable.", color = Color.White, fontSize = 18.sp)
    }
    if (link !is Link.Connected) UsbDiagnostics(state)
    val logVersion by app.scopelink.scpi.TransportLog.version.collectAsState()
    val log = androidx.compose.runtime.remember(logVersion) { app.scopelink.scpi.TransportLog.snapshot() }
    if (log.isNotEmpty()) {
      Spacer(Modifier.height(12.dp))
      Text("Connection log (select to copy):", color = Muted, fontSize = 12.sp)
      androidx.compose.foundation.text.selection.SelectionContainer {
        Text(
          log.joinToString("\n"),
          color = Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
          modifier = Modifier.fillMaxWidth().background(Panel).padding(8.dp),
        )
      }
    }
    Spacer(Modifier.height(24.dp))
    Text(
      "On the instrument: OpenOSC firmware, Settings → Files & USB → USB controller set to Enabled\n" +
        "(or Auto), and the 200 MHz performance profile: OpenOSC turns USB off in the others.\n" +
        "Cable: if nothing is listed below, use a USB-A-to-C cable with a USB-C OTG adapter on the\n" +
        "tablet. C-to-C cables only work if the instrument's port tells the tablet to act as host.\n" +
        "Some tablets also need USB OTG switched on in their settings.",
      color = Muted,
      fontSize = 14.sp,
    )
    Spacer(Modifier.height(24.dp))
    OutlinedButton(onClick = vm::scan) { Text("Search again") }
  }
}

@Composable
private fun NotInScope(screen: String, vm: ScopeViewModel) {
  Column(
    Modifier.fillMaxSize(),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text("The instrument is in ${if (screen == "GEN") "generator" else "multimeter"} mode.", color = Color.White, fontSize = 18.sp)
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Button(onClick = vm::switchToScope) { Text("Switch to oscilloscope") }
      OutlinedButton(onClick = { vm.setView(ViewMode.Mirror) }) { Text("Mirror its screen") }
    }
    Spacer(Modifier.height(8.dp))
    Text("Switching mode reconnects USB; the app reconnects by itself.", color = Muted, fontSize = 13.sp)
  }
}

// ---- Top bar ----------------------------------------------------------------------------------

@Composable
private fun TopBar(state: UiState, link: Link.Connected, vm: ScopeViewModel) {
  Row(
    Modifier.fillMaxWidth().background(Panel).padding(horizontal = 12.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    val status = state.status
    val stopped = status?.stopped == true
    Text(
      status?.trigger ?: "…",
      color = Color.Black,
      fontWeight = FontWeight.Bold,
      modifier = Modifier.background(if (stopped) StopRed else RunGreen, RoundedCornerShape(4.dp))
        .padding(horizontal = 10.dp, vertical = 2.dp),
    )
    if (status != null && state.view == ViewMode.Scope) {
      Text(si(status.sampleRate, "Sa/s", 3), color = Color.White, fontFamily = FontFamily.Monospace)
      state.settings?.let { Text("${si(it.memoryDepth, "pts", 3)}", color = Muted, fontFamily = FontFamily.Monospace) }
      Text("Sweep ${status.sweep}", color = Muted)
    }
    Spacer(Modifier.weight(1f))
    Text(
      String.format("%.1f fps", state.framesPerSecond),
      color = if (state.showLog) Color.White else Muted, fontFamily = FontFamily.Monospace,
      modifier = Modifier.clickable { vm.toggleLog() },
    )
    Text("OpenOSC ${link.version}", color = Muted)
    SingleChoiceSegmentedButtonRow {
      ViewMode.entries.forEachIndexed { i, mode ->
        SegmentedButton(
          selected = state.view == mode,
          onClick = { vm.setView(mode) },
          enabled = !state.savingCsv, // Switching restarts the poller, which is saving.
          shape = SegmentedButtonDefaults.itemShape(i, ViewMode.entries.size),
        ) { Text(mode.name) }
      }
    }
  }
}

// ---- Scope ------------------------------------------------------------------------------------

@Composable
private fun ScopeView(state: UiState, vm: ScopeViewModel) {
  val picture = rememberGraphicsLayer() // The trace and its readouts, for screenshots.
  val scope = rememberCoroutineScope()
  Row(Modifier.fillMaxSize()) {
    Column(
      Modifier.weight(1f).fillMaxHeight()
        .drawWithContent {
          picture.record { this@drawWithContent.drawContent() }
          drawLayer(picture)
        }
        .background(Background).padding(8.dp),
    ) {
      WaveformView(
        state.frame,
        state.settings,
        Modifier.weight(1f).fillMaxWidth().border(1.dp, Color(0xFF26303B)),
      )
      ScaleBar(state)
      MeasurementBar(state)
    }
    ControlPanel(state, vm, Modifier.width(300.dp).fillMaxHeight()) {
      scope.launch { vm.saveScreenshot(picture.toImageBitmap()) }
    }
  }
}

@Composable
private fun ScaleBar(state: UiState) {
  val s = state.settings ?: return
  FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
    s.channels.forEachIndexed { i, ch ->
      if (ch.enabled) Text(
        "CH${i + 1}  ${perDiv(ch.scale, "V")}/div  ${if (ch.ac) "AC" else "DC"}  ×${perDiv(ch.probe, "")}",
        color = channelColor(i + 1), fontFamily = FontFamily.Monospace, fontSize = 15.sp,
      )
    }
    Text("H  ${perDiv(s.timeScale, "s")}/div", color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
    Text(
      "T  CH${s.triggerSource} ${if (s.risingEdge) "↑" else "↓"} ${si(s.triggerLevel, "V", 3)}",
      color = Color(0xFFFF8A3D), fontFamily = FontFamily.Monospace, fontSize = 15.sp,
    )
  }
}

@Composable
private fun MeasurementBar(state: UiState) {
  FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
    state.settings?.channels?.forEachIndexed { i, ch ->
      if (!ch.enabled) return@forEachIndexed
      val m: Measurements? = state.measurements[i + 1]
      val counter = state.status?.counters?.getOrNull(i) ?: Double.NaN
      val freq = m?.frequency?.takeIf { it.isFinite() } ?: counter
      Text(
        "f ${si(freq, "Hz")}   Vpp ${si(m?.peakToPeak ?: Double.NaN, "V")}   " +
          "Vrms ${si(m?.rms ?: Double.NaN, "V")}   Mean ${si(m?.mean ?: Double.NaN, "V")}",
        color = channelColor(i + 1), fontFamily = FontFamily.Monospace, fontSize = 14.sp,
      )
    }
  }
}

@Composable
private fun SaveButtons(state: UiState, vm: ScopeViewModel, onScreenshot: () -> Unit) {
  val padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)
  Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    OutlinedButton(onClick = onScreenshot, contentPadding = padding, modifier = Modifier.weight(1f)) { Text("Screenshot") }
    OutlinedButton(
      onClick = vm::saveCsv,
      enabled = !state.savingCsv && (state.link as? Link.Connected)?.meterProfile == false,
      contentPadding = padding,
      modifier = Modifier.weight(1f),
    ) { Text(if (state.savingCsv) "Saving…" else "Save CSV") }
  }
}

@Composable
private fun ControlPanel(state: UiState, vm: ScopeViewModel, modifier: Modifier, onScreenshot: () -> Unit) {
  val s = state.settings
  Column(
    modifier.background(Panel).verticalScroll(rememberScrollState()).padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      val stopped = state.status?.stopped == true
      Button(
        onClick = vm::runStop,
        colors = ButtonDefaults.buttonColors(containerColor = if (stopped) RunGreen else StopRed, contentColor = Color.Black),
        modifier = Modifier.weight(1f),
      ) { Text(if (stopped) "RUN" else "STOP", fontWeight = FontWeight.Bold) }
      FilledTonalButton(onClick = vm::single, modifier = Modifier.weight(1f)) { Text("SINGLE") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FilledTonalButton(onClick = vm::autoSetup, modifier = Modifier.weight(1f)) { Text("AUTO") }
      FilledTonalButton(onClick = vm::forceTrigger, modifier = Modifier.weight(1f)) { Text("FORCE") }
    }
    SaveButtons(state, vm, onScreenshot)
    if (s == null) return@Column

    Section("Acquisition", Color.White)
    Choice(listOf("Fast", "Peak detect"), if (state.peakDetect) 1 else 0) { vm.setPeakDetect(it == 1) }

    Section("Horizontal", Color.White)
    Stepper("Time/div", perDiv(s.timeScale, "s"), { vm.timebase(-1) }, { vm.timebase(1) })
    Stepper("Trig pos", "${perDiv(s.triggerPosition, "")}%", { vm.triggerPosition(-5.0) }, { vm.triggerPosition(5.0) })

    s.channels.forEachIndexed { i, ch -> ChannelControls(i + 1, ch, vm) }

    Section("Trigger", Color(0xFFFF8A3D))
    Choice(listOf("CH1", "CH2"), s.triggerSource - 1) { vm.triggerSource(it + 1) }
    Choice(listOf("Rising ↑", "Falling ↓"), if (s.risingEdge) 0 else 1) { vm.triggerSlope(it == 0) }
    Choice(listOf("AUTO", "NORM", "SING"), listOf("AUTO", "NORM", "SING").indexOf(state.status?.sweep)) {
      vm.sweep(listOf("AUTO", "NORM", "SING")[it])
    }
    Stepper("Level", si(s.triggerLevel, "V", 3), { vm.triggerLevel(-0.2) }, { vm.triggerLevel(0.2) })
  }
}

@Composable
private fun ChannelControls(n: Int, ch: ChannelSettings, vm: ScopeViewModel) {
  val color = channelColor(n)
  Row(verticalAlignment = Alignment.CenterVertically) {
    Section("CH$n", color, Modifier.weight(1f))
    Switch(checked = ch.enabled, onCheckedChange = { vm.channelEnabled(n, it) })
  }
  if (!ch.enabled) return
  Stepper("V/div", perDiv(ch.scale, "V"), { vm.voltsPerDiv(n, -1) }, { vm.voltsPerDiv(n, 1) })
  Stepper("Offset", si(ch.offset, "V", 3), { vm.offset(n, -0.5) }, { vm.offset(n, 0.5) }, onReset = { vm.offset(n, 0.0) })
  Choice(listOf("DC", "AC"), if (ch.ac) 1 else 0) { vm.coupling(n, it == 1) }
}

@Composable
private fun Section(title: String, color: Color, modifier: Modifier = Modifier) {
  Text(title, color = color, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = modifier.padding(top = 6.dp))
}

@Composable
private fun Stepper(label: String, value: String, onDown: () -> Unit, onUp: () -> Unit, onReset: (() -> Unit)? = null) {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(label, color = Muted, fontSize = 13.sp, modifier = Modifier.width(62.dp))
    SmallButton("−", onDown)
    Text(
      value, color = Color.White, fontFamily = FontFamily.Monospace,
      modifier = Modifier.weight(1f),
      textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
    SmallButton("+", onUp)
    if (onReset != null) SmallButton("0", onReset)
  }
}

@Composable
private fun SmallButton(text: String, onClick: () -> Unit) {
  FilledTonalButton(
    onClick = onClick,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
    modifier = Modifier.size(40.dp),
  ) { Text(text, fontSize = 18.sp) }
}

@Composable
private fun Choice(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
  SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
    options.forEachIndexed { i, label ->
      SegmentedButton(
        selected = i == selected,
        onClick = { onSelect(i) },
        shape = SegmentedButtonDefaults.itemShape(i, options.size),
      ) { Text(label, fontSize = 13.sp) }
    }
  }
}

// ---- Mirror -----------------------------------------------------------------------------------

@Composable
private fun MirrorView(state: UiState, vm: ScopeViewModel) {
  Row(Modifier.fillMaxSize().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
      val image = state.mirror
      if (image == null) CircularProgressIndicator()
      else Image(
        image, contentDescription = "Instrument screen",
        modifier = Modifier.fillMaxHeight().aspectRatio(4f / 3f),
        contentScale = ContentScale.Fit,
        filterQuality = FilterQuality.None, // Sharp pixels when scaling 320 x 240 up.
      )
    }
    Keypad(state, vm, Modifier.width(280.dp).fillMaxHeight())
  }
}

@Composable
private fun Keypad(state: UiState, vm: ScopeViewModel, modifier: Modifier) {
  Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
    KeyRow { listOf("F1", "F2", "F3", "F4").forEach { Key(it, vm) } }
    Spacer(Modifier.height(8.dp))
    KeyRow { Spacer(Modifier.weight(1f)); Key("UP", vm, "▲"); Spacer(Modifier.weight(1f)) }
    KeyRow { Key("LEFT", vm, "◀"); Key("MENU", vm); Key("RIGHT", vm, "▶") }
    KeyRow { Spacer(Modifier.weight(1f)); Key("DOWN", vm, "▼"); Spacer(Modifier.weight(1f)) }
    Spacer(Modifier.height(8.dp))
    KeyRow { Key("MODE", vm); Key("HOLD", vm) }
    KeyRow { Key("AUTO", vm); Key("REL", vm) }
    Text("MODE switches instrument and briefly reconnects USB.", color = Muted, fontSize = 12.sp)
    SaveButtons(state, vm) { state.mirror?.let(vm::saveScreenshot) }
  }
}

@Composable
private fun KeyRow(content: @Composable RowScope.() -> Unit) =
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)

@Composable
private fun RowScope.Key(name: String, vm: ScopeViewModel, label: String = name) {
  FilledTonalButton(onClick = { vm.key(name) }, modifier = Modifier.weight(1f).height(52.dp)) { Text(label) }
}

@Composable
private fun UsbDiagnostics(state: UiState) {
  Spacer(Modifier.height(16.dp))
  val lines = buildList {
    if (!state.usbHost) add("This device does not report USB host support: it cannot talk to USB instruments.")
    if (state.usbDevices.isEmpty()) add("USB devices seen: none")
    else {
      add("USB devices seen:")
      state.usbDevices.forEach { add("  $it") }
    }
  }
  androidx.compose.foundation.text.selection.SelectionContainer {
    Text(
      lines.joinToString("\n"),
      color = if (state.usbHost) Color.White else StopRed,
      fontFamily = FontFamily.Monospace, fontSize = 12.sp,
      modifier = Modifier.background(Panel).padding(10.dp),
    )
  }
}

@Composable
private fun LogOverlay(modifier: Modifier) {
  val version by app.scopelink.scpi.TransportLog.version.collectAsState()
  val log = androidx.compose.runtime.remember(version) { app.scopelink.scpi.TransportLog.snapshot().takeLast(12) }
  androidx.compose.foundation.text.selection.SelectionContainer(modifier.padding(12.dp)) {
    Text(
      log.joinToString("\n"),
      color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
      modifier = Modifier.background(Color(0xE0141A21)).padding(8.dp),
    )
  }
}
