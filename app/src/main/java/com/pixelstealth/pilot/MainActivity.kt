package com.pixelstealth.pilot

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.pixelstealth.pilot.proxy.EvoniConfig
import com.pixelstealth.pilot.proxy.GeoRegionMode
import com.pixelstealth.pilot.proxy.ProxyProtocol
import com.pixelstealth.pilot.proxy.SessionFormatMode
import com.pixelstealth.pilot.security.DeviceLockGuard
import com.pixelstealth.pilot.security.LocalVault
import com.pixelstealth.pilot.service.LogEntry
import com.pixelstealth.pilot.service.PilotCoordinator
import com.pixelstealth.pilot.service.TabLiveState
import com.pixelstealth.pilot.shizuku.OmniShizukuBridge
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val BgDark = Color(0xFF090D16)
private val CardDark = Color(0xFF12192A)
private val BorderSubtle = Color(0xFF24314D)
private val AccentBlue = Color(0xFF3B82F6)
private val AccentGreen = Color(0xFF10B981)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)

class MainActivity : ComponentActivity() {
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val lockStatus = DeviceLockGuard.verify(this)
        if (lockStatus.allowed) {
            OmniShizukuBridge.init(this)
        }

        val vault = LocalVault(this)
        val initialConfig = vault.loadConfig()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgDark,
                    surface = CardDark,
                    primary = AccentBlue,
                    secondary = AccentGreen
                )
            ) {
                if (!lockStatus.allowed) {
                    LockedOutScreen(lockStatus)
                } else {
                    PilotMainScreen(
                        lockStatus = lockStatus,
                        initialConfig = initialConfig,
                        onSaveConfig = { vault.saveConfig(it) }
                    )
                }
            }
        }
    }
}

@Composable
private fun LockedOutScreen(status: DeviceLockGuard.LockStatus) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(modifier = Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Device Lock Active", color = AccentRed, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(status.reason, color = Color.White, fontSize = 14.sp)
                Text("Detected: ${status.deviceSummary}", color = Color(0xFF94A3B8), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PilotMainScreen(
    lockStatus: DeviceLockGuard.LockStatus,
    initialConfig: EvoniConfig,
    onSaveConfig: (EvoniConfig) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedNav by remember { mutableIntStateOf(0) }
    var config by remember { mutableStateOf(initialConfig) }
    var proxyTestResult by remember { mutableStateOf("") }
    var testingProxy by remember { mutableStateOf(false) }

    val running by PilotCoordinator.running.collectAsState()
    val tabs by PilotCoordinator.tabs.collectAsState()
    val logs by PilotCoordinator.logs.collectAsState()
    val shizuku by OmniShizukuBridge.state.collectAsState()

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedNav == 0,
                    onClick = { selectedNav = 0 },
                    icon = { Text("⚡", fontSize = 16.sp) },
                    label = { Text("Dashboard") }
                )
                NavigationBarItem(
                    selected = selectedNav == 1,
                    onClick = { selectedNav = 1 },
                    icon = { Text("🌐", fontSize = 16.sp) },
                    label = { Text("Evoni & Flow") }
                )
                NavigationBarItem(
                    selected = selectedNav == 2,
                    onClick = { selectedNav = 2 },
                    icon = { Text("📜", fontSize = 16.sp) },
                    label = { Text("Logs (${logs.size})") }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (selectedNav) {
                0 -> DashboardView(
                    lockStatus = lockStatus,
                    shizukuState = shizuku,
                    config = config,
                    running = running,
                    tabs = tabs.take(config.tabCount.coerceIn(1, 4)),
                    onRefreshShizuku = { OmniShizukuBridge.refreshStatus() },
                    onGrantShizuku = { OmniShizukuBridge.requestPermission() },
                    onStart = {
                        onSaveConfig(config)
                        PilotCoordinator.startAll(context, config)
                    },
                    onStop = { PilotCoordinator.stopAll(context) }
                )
                1 -> EvoniConfigView(
                    config = config,
                    proxyTestResult = proxyTestResult,
                    testingProxy = testingProxy,
                    onChange = { updated ->
                        config = updated
                        onSaveConfig(updated)
                    },
                    onTestProxy = {
                        onSaveConfig(config)
                        testingProxy = true
                        proxyTestResult = "Testing Evoni US/CA session..."
                        scope.launch {
                            proxyTestResult = PilotCoordinator.testSingleEvoniProxy(config)
                            testingProxy = false
                        }
                    }
                )
                else -> LiveLogsView(logs = logs)
            }
        }
    }
}

@Composable
private fun DashboardView(
    lockStatus: DeviceLockGuard.LockStatus,
    shizukuState: com.pixelstealth.pilot.shizuku.ShizukuBridgeState,
    config: EvoniConfig,
    running: Boolean,
    tabs: List<TabLiveState>,
    onRefreshShizuku: () -> Unit,
    onGrantShizuku: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("PixelStealth Pilot", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("Local Pixel 9 Build · Zero Account", fontSize = 12.sp, color = Color(0xFF94A3B8))
            }
            Text(
                text = if (running) "● RUNNING" else "● IDLE",
                color = if (running) AccentGreen else Color(0xFF94A3B8),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
        }

        // Pixel 9 Hardware Lock Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp)),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Pixel 9 Local Hardware Lock", color = AccentGreen, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(lockStatus.deviceSummary, color = Color.White, fontSize = 13.sp)
                Text("Seal: ${lockStatus.localBindingHash} · Geo: ${config.geoMode.label} (US/CA only)", color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }

        // OmniShizuku Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp)),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = shizukuState.statusText,
                    color = if (shizukuState.serviceBound) AccentGreen else AccentAmber,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (shizukuState.binderAlive && !shizukuState.permissionGranted) {
                        Button(onClick = onGrantShizuku) { Text("Grant OmniShizuku") }
                    }
                    OutlinedButton(onClick = onRefreshShizuku) { Text("Refresh Bridge") }
                }
            }
        }

        // Start / Stop Controls
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onStart,
                enabled = !running,
                modifier = Modifier.weight(1f).height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentGreen)
            ) {
                Text("▶ Start (${config.tabCount} Isolated Tabs)", fontWeight = FontWeight.Bold, color = Color(0xFF042F1E))
            }
            Button(
                onClick = onStop,
                enabled = running,
                modifier = Modifier.width(105.dp).height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentRed)
            ) {
                Text("■ Stop", fontWeight = FontWeight.Bold, color = Color.White)
            }
        }

        // Per-Tab Isolated Session & IP Cards
        Text("Isolated Tabs (Unique Session ID & IP per Tab)", color = Color(0xFFCBD5E1), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        tabs.forEach { tab ->
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Tab #${tab.tabIndex} · Cycle #${tab.cycleCount}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(
                            text = tab.status,
                            color = when (tab.status) {
                                "REDIRECTED", "DWELLING", "BROWSING" -> AccentGreen
                                "ERROR" -> AccentRed
                                else -> AccentBlue
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                    Text("IP: ${tab.exitIp} (${tab.countryCode} · ${tab.city}) · ${tab.latencyMs}ms", color = Color(0xFF6EE7B7), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("Session ID: ${tab.sessionId} · TZ: ${tab.timezone}", color = Color(0xFF93C5FD), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    Text("Spoofed: ${tab.deviceName} · ${tab.detail}", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    if (tab.currentUrl.isNotBlank()) {
                        Text(tab.currentUrl.take(72), color = Color(0xFF64748B), fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun EvoniConfigView(
    config: EvoniConfig,
    proxyTestResult: String,
    testingProxy: Boolean,
    onChange: (EvoniConfig) -> Unit,
    onTestProxy: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Evoni Residential Proxy (USA & CA)", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)

        OutlinedTextField(
            value = config.evoniId,
            onValueChange = { onChange(config.copy(evoniId = it)) },
            label = { Text("Evoni ID / Username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = config.password,
            onValueChange = { onChange(config.copy(password = it)) },
            label = { Text("Evoni Password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth()
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = config.host,
                onValueChange = { onChange(config.copy(host = it)) },
                label = { Text("Host (e.g. rp.evomi.com)") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = if (config.port > 0) config.port.toString() else "",
                onValueChange = { onChange(config.copy(port = it.filter(Char::isDigit).toIntOrNull() ?: 0)) },
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(105.dp)
            )
        }

        // Protocol selector
        Text("Proxy Protocol", color = Color(0xFFCBD5E1), fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProxyProtocol.entries.forEach { proto ->
                FilterChip(
                    selected = config.protocol == proto,
                    onClick = { onChange(config.copy(protocol = proto)) },
                    label = { Text(proto.name) }
                )
            }
        }

        // Geo Region (strictly USA & Canada)
        Text("Target Location (USA & Canada Only)", color = Color(0xFFCBD5E1), fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GeoRegionMode.entries.forEach { mode ->
                FilterChip(
                    selected = config.geoMode == mode,
                    onClick = { onChange(config.copy(geoMode = mode)) },
                    label = { Text(mode.label, fontSize = 11.sp) }
                )
            }
        }

        // Evoni sticky session format
        Text("Evoni Session Parameter Format", color = Color(0xFFCBD5E1), fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SessionFormatMode.entries.forEach { fmt ->
                FilterChip(
                    selected = config.sessionFormat == fmt,
                    onClick = { onChange(config.copy(sessionFormat = fmt)) },
                    label = { Text(fmt.name.replace("_", " "), fontSize = 10.sp) }
                )
            }
        }
        if (config.sessionFormat == SessionFormatMode.CUSTOM) {
            OutlinedTextField(
                value = config.customTemplate,
                onValueChange = { onChange(config.copy(customTemplate = it)) },
                label = { Text("Template ({USER},{PASS},{CC},{cc},{SID})") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Button(
            onClick = onTestProxy,
            enabled = !testingProxy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (testingProxy) "Testing Evoni Tunnel..." else "Test Evoni US/CA Session & IP")
        }
        if (proxyTestResult.isNotBlank()) {
            Text(
                text = proxyTestResult,
                color = if (proxyTestResult.startsWith("OK")) AccentGreen else AccentAmber,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text("Target Website & Workflow", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)

        OutlinedTextField(
            value = config.targetUrls,
            onValueChange = { onChange(config.copy(targetUrls = it)) },
            label = { Text("Target URL(s) (comma or newline separated)") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth()
        )

        Text("Isolated Parallel Tabs: ${config.tabCount} (Each gets unique Session ID + IP)", color = Color.White, fontSize = 13.sp)
        Slider(
            value = config.tabCount.toFloat(),
            onValueChange = { onChange(config.copy(tabCount = it.roundToInt().coerceIn(1, 4))) },
            valueRange = 1f..4f,
            steps = 2
        )

        Text("Click Chance: ${(config.clickChance * 100).roundToInt()}% (remaining % = organic browse-only)", color = Color.White, fontSize = 13.sp)
        Slider(
            value = config.clickChance,
            onValueChange = { onChange(config.copy(clickChance = it)) },
            valueRange = 0.5f..1.0f
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("AUTO_6_PERSONA" to "6-Persona Random", "AUTOPILOT_SMART_CTA" to "Smart CTA", "CUSTOM_JS" to "Custom JS").forEach { (id, label) ->
                FilterChip(
                    selected = config.workflowMode == id,
                    onClick = { onChange(config.copy(workflowMode = id)) },
                    label = { Text(label, fontSize = 11.sp) }
                )
            }
        }

        if (config.workflowMode == "CUSTOM_JS") {
            OutlinedTextField(
                value = config.customJs,
                onValueChange = { onChange(config.copy(customJs = it)) },
                label = { Text("Custom JS Body") },
                minLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Use OmniShizuku (Pause Private DNS + TZ/GPS)", color = Color.White, fontSize = 13.sp)
            Switch(
                checked = config.useOmniShizuku,
                onCheckedChange = { onChange(config.copy(useOmniShizuku = it)) }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Auto-Loop & Rotate IP/Device Every Cycle", color = Color.White, fontSize = 13.sp)
            Switch(
                checked = config.loopCycles,
                onCheckedChange = { onChange(config.copy(loopCycles = it)) }
            )
        }
    }
}

@Composable
private fun LiveLogsView(logs: List<LogEntry>) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
    ) {
        Text("Live Engine Activity", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(modifier = Modifier.height(8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(logs) { entry ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(entry.time, color = Color(0xFF64748B), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        Text(
                            text = "${entry.source} [${entry.tag}]",
                            color = when (entry.tag) {
                                "ERR" -> AccentRed
                                "IP", "CTA" -> AccentGreen
                                "SHIZUKU", "SYNC" -> AccentAmber
                                else -> AccentBlue
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(entry.message, color = Color(0xFFE2E8F0), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
