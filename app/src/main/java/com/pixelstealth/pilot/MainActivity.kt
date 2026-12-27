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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.pixelstealth.pilot.proxy.EvoniConfig
import com.pixelstealth.pilot.proxy.GeoRegionMode
import com.pixelstealth.pilot.proxy.ProxyProtocol
import com.pixelstealth.pilot.proxy.SessionFormatMode
import com.pixelstealth.pilot.security.DeviceLockGuard
import com.pixelstealth.pilot.security.LocalVault
import com.pixelstealth.pilot.service.EngineMetrics
import com.pixelstealth.pilot.service.LogEntry
import com.pixelstealth.pilot.service.LogExporter
import com.pixelstealth.pilot.service.PilotCoordinator
import com.pixelstealth.pilot.service.TabLiveState
import com.pixelstealth.pilot.shizuku.OmniShizukuBridge
import com.pixelstealth.pilot.shizuku.ShizukuBridgeState
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val BgDark = Color(0xFF070B14)
private val CardDark = Color(0xFF101726)
private val CardInner = Color(0xFF162033)
private val BorderSubtle = Color(0xFF23324D)
private val TextPrimary = Color(0xFFF1F5F9)
private val TextSecondary = Color(0xFF94A3B8)
private val TextMuted = Color(0xFF64748B)
private val AccentBlue = Color(0xFF3B82F6)
private val AccentGreen = Color(0xFF10B981)
private val AccentCyan = Color(0xFF22D3EE)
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

    override fun onResume() {
        super.onResume()
        // Essential on Android 15/16/17: re-probe Shizuku binder when returning from Shizuku app
        OmniShizukuBridge.refreshStatus()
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
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.border(1.dp, AccentRed.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
        ) {
            Column(modifier = Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Device Lock Active", color = AccentRed, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(status.reason, color = TextPrimary, fontSize = 14.sp)
                Text("Detected: ${status.deviceSummary}", color = TextSecondary, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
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
    var exportNotice by remember { mutableStateOf("") }

    val running by PilotCoordinator.running.collectAsState()
    val tabs by PilotCoordinator.tabs.collectAsState()
    val logs by PilotCoordinator.logs.collectAsState()
    val metrics by PilotCoordinator.metrics.collectAsState()
    val shizuku by OmniShizukuBridge.state.collectAsState()

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedNav == 0,
                    onClick = { selectedNav = 0 },
                    icon = { Text("\u26A1", fontSize = 16.sp) },
                    label = { Text("Dashboard", maxLines = 1) }
                )
                NavigationBarItem(
                    selected = selectedNav == 1,
                    onClick = { selectedNav = 1 },
                    icon = { Text("\uD83C\uDF10", fontSize = 16.sp) },
                    label = { Text("Evoni", maxLines = 1) }
                )
                NavigationBarItem(
                    selected = selectedNav == 2,
                    onClick = { selectedNav = 2 },
                    icon = { Text("\uD83D\uDCDC", fontSize = 16.sp) },
                    label = { Text("Logs (${logs.size})", maxLines = 1) }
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
                    metrics = metrics,
                    tabs = tabs.take(config.tabCount.coerceIn(1, 4)),
                    onRefreshShizuku = { OmniShizukuBridge.refreshStatus() },
                    onGrantShizuku = { OmniShizukuBridge.requestPermission() },
                    onVerifyShizuku = {
                        scope.launch { OmniShizukuBridge.verifyShellNow() }
                    },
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
                        proxyTestResult = "Testing Evomi locked US/CA session..."
                        scope.launch {
                            proxyTestResult = PilotCoordinator.testSingleEvoniProxy(config)
                            testingProxy = false
                        }
                    }
                )
                else -> LiveLogsView(
                    logs = logs,
                    exportNotice = exportNotice,
                    onSaveJson = {
                        val json = LogExporter.buildJsonReport(lockStatus, shizuku, config, tabs, logs, metrics)
                        val res = LogExporter.saveToDownloads(context, json)
                        exportNotice = res.fold(
                            onSuccess = { path -> "Saved: $path" },
                            onFailure = { err -> "Save failed: ${err.message}" }
                        )
                    },
                    onShareJson = {
                        val json = LogExporter.buildJsonReport(lockStatus, shizuku, config, tabs, logs, metrics)
                        val res = LogExporter.shareJsonFile(context, json)
                        exportNotice = res.fold(
                            onSuccess = { name -> "Sharing $name..." },
                            onFailure = { err -> "Share failed: ${err.message}" }
                        )
                    },
                    onCopyJson = {
                        val json = LogExporter.buildJsonReport(lockStatus, shizuku, config, tabs, logs, metrics, maxLogs = 250)
                        LogExporter.copyToClipboard(context, json)
                        exportNotice = "Copied JSON report (latest 250 logs) to clipboard"
                    },
                    onClear = {
                        PilotCoordinator.clearLogs()
                        exportNotice = "Logs cleared"
                    }
                )
            }
        }
    }
}

@Composable
private fun DashboardView(
    lockStatus: DeviceLockGuard.LockStatus,
    shizukuState: ShizukuBridgeState,
    config: EvoniConfig,
    running: Boolean,
    metrics: EngineMetrics,
    tabs: List<TabLiveState>,
    onRefreshShizuku: () -> Unit,
    onGrantShizuku: () -> Unit,
    onVerifyShizuku: () -> Unit,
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
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("PixelStealth Pilot", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text("Pixel 9 Local Engine \u2022 v4 Hardened Stealth", fontSize = 12.sp, color = TextSecondary)
            }
            StatusPill(
                text = if (running) "RUNNING" else "IDLE",
                color = if (running) AccentGreen else TextSecondary
            )
        }

        // Live KPI Stats Strip
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile("Cycles", metrics.totalCycles.toString(), AccentBlue, Modifier.weight(1f))
            MetricTile("Redirects", metrics.totalRedirects.toString(), AccentCyan, Modifier.weight(1f))
            MetricTile("IP Locked", metrics.ipLockedOk.toString(), AccentGreen, Modifier.weight(1f))
            MetricTile(
                label = "Errors",
                value = metrics.errorCount.toString(),
                accent = if (metrics.errorCount > 0) AccentRed else TextSecondary,
                modifier = Modifier.weight(1f)
            )
        }

        // Pixel 9 Hardware Lock Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, BorderSubtle, RoundedCornerShape(16.dp)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Hardware Lock", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    StatusPill("PIXEL 9 VERIFIED", AccentGreen)
                }
                Text(lockStatus.deviceSummary, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = "Seal: ${lockStatus.localBindingHash} \u2022 Geo: ${config.geoMode.label} \u2022 ${config.sessionFormat.label}",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // Shizuku / OmniShizuku Bridge Card
        val shizukuColor = when {
            shizukuState.shellVerified -> AccentGreen
            shizukuState.serviceBound -> AccentCyan
            shizukuState.binderAlive -> AccentAmber
            else -> AccentRed
        }
        val shizukuBadge = when {
            shizukuState.shellVerified -> "VERIFIED UID ${shizukuState.uid}"
            shizukuState.serviceBound -> "BOUND UID ${shizukuState.uid}"
            shizukuState.binderAlive -> "NEEDS PERM"
            else -> "OFFLINE"
        }
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, shizukuColor.copy(alpha = 0.45f), RoundedCornerShape(16.dp)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Shizuku / OmniShizuku", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    StatusPill(shizukuBadge, shizukuColor)
                }
                Text(shizukuState.statusText, color = TextSecondary, fontSize = 12.sp)
                Text(
                    text = "Binder: ${if (shizukuState.binderAlive) "OK" else "NO"} \u2022 Perm: ${if (shizukuState.permissionGranted) "OK" else "NO"} \u2022 Shell: ${if (shizukuState.serviceBound) "OK" else "NO"}",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                if (shizukuState.lastVerifyOutput.isNotBlank()) {
                    Text(
                        text = shizukuState.lastVerifyOutput,
                        color = AccentGreen,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (shizukuState.binderAlive && !shizukuState.permissionGranted) {
                        Button(
                            onClick = onGrantShizuku,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text("Grant", fontSize = 12.sp, maxLines = 1)
                        }
                    }
                    if (shizukuState.serviceBound) {
                        Button(
                            onClick = onVerifyShizuku,
                            colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text("Verify Shell", fontSize = 12.sp, color = Color(0xFF042F1E), fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                    OutlinedButton(
                        onClick = onRefreshShizuku,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.height(36.dp)
                    ) {
                        Text("Refresh", fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }

        // Start / Stop Controls (cleanly sized for Pixel 9)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onStart,
                enabled = !running,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentGreen,
                    contentColor = Color(0xFF042F1E),
                    disabledContainerColor = CardInner,
                    disabledContentColor = TextSecondary
                )
            ) {
                Text(
                    text = "\u25B6 Start (${config.tabCount} ${if (config.tabCount == 1) "Tab" else "Tabs"})",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = if (!running) Color(0xFF042F1E) else TextSecondary,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Button(
                onClick = onStop,
                enabled = running,
                modifier = Modifier
                    .width(104.dp)
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentRed,
                    contentColor = Color.White,
                    disabledContainerColor = CardInner,
                    disabledContentColor = TextMuted
                )
            ) {
                Text(
                    text = "\u25A0 Stop",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = if (running) Color.White else TextMuted,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        // Isolated Tab Cards
        Text(
            text = "Isolated Tabs (Locked Session & Unique IP)",
            color = TextSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        tabs.forEach { tab ->
            TabStatusCard(tab)
        }
    }
}

@Composable
private fun MetricTile(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(CardDark)
            .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
            .padding(vertical = 10.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value, color = accent, fontSize = 18.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        Text(label, color = TextMuted, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
private fun TabStatusCard(tab: TabLiveState) {
    val statusColor = when (tab.status) {
        "REDIRECTED", "DWELLING", "BROWSING" -> AccentGreen
        "ERROR", "ABORTED" -> AccentRed
        "COOLDOWN", "RETRY", "WIPING" -> AccentAmber
        "IDLE" -> TextMuted
        else -> AccentBlue
    }
    val lockColor = when (tab.ipLockStatus) {
        "LOCKED" -> AccentGreen
        "DRIFT" -> AccentRed
        "PENDING" -> AccentAmber
        else -> TextMuted
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderSubtle, RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Tab #${tab.tabIndex}  \u2022  Cycle #${tab.cycleCount}",
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(tab.status, statusColor)
                    if (tab.ipLockStatus != "-") {
                        StatusPill("IP ${tab.ipLockStatus}", lockColor)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(CardInner)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = "IP: ${tab.exitIp}  (${tab.countryCode}, ${tab.city})  ${tab.latencyMs}ms",
                    color = AccentGreen,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "SID: ${tab.sessionId}  \u2022  TZ: ${tab.timezone}",
                    color = AccentCyan,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Device: ${tab.deviceName}  \u2022  ${tab.detail}",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (tab.currentUrl.isNotBlank()) {
                Text(
                    text = tab.currentUrl,
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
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
        Text("Evomi / Evoni Proxy (Locked US & CA)", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextPrimary)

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
                modifier = Modifier.width(100.dp)
            )
        }

        Text("Proxy Protocol", color = TextSecondary, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProxyProtocol.entries.forEach { proto ->
                FilterChip(
                    selected = config.protocol == proto,
                    onClick = { onChange(config.copy(protocol = proto)) },
                    label = { Text(proto.name) }
                )
            }
        }

        Text("Target Location (USA & Canada Only)", color = TextSecondary, fontSize = 12.sp)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            GeoRegionMode.entries.forEach { mode ->
                FilterChip(
                    selected = config.geoMode == mode,
                    onClick = { onChange(config.copy(geoMode = mode)) },
                    label = { Text(mode.label, fontSize = 12.sp) }
                )
            }
        }

        Text("Session Lock Format (Evomi Hard = _hardsession- Strict IP)", color = TextSecondary, fontSize = 12.sp)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SessionFormatMode.entries.forEach { fmt ->
                FilterChip(
                    selected = config.sessionFormat == fmt,
                    onClick = { onChange(config.copy(sessionFormat = fmt)) },
                    label = { Text(fmt.label, fontSize = 12.sp) }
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
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(if (testingProxy) "Testing Locked US/CA Tunnel..." else "Test Proxy & Verify IP Lock")
        }
        if (proxyTestResult.isNotBlank()) {
            Text(
                text = proxyTestResult,
                color = if (proxyTestResult.startsWith("OK")) AccentGreen else AccentAmber,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        HorizontalDivider(color = BorderSubtle, modifier = Modifier.padding(vertical = 4.dp))
        Text("Target Website & Workflow", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextPrimary)

        OutlinedTextField(
            value = config.targetUrls,
            onValueChange = { onChange(config.copy(targetUrls = it)) },
            label = { Text("Target URL(s) (comma or newline separated)") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth()
        )

        Text("Isolated Parallel Tabs: ${config.tabCount}", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Slider(
            value = config.tabCount.toFloat(),
            onValueChange = { onChange(config.copy(tabCount = it.roundToInt().coerceIn(1, 4))) },
            valueRange = 1f..4f,
            steps = 2
        )

        Text("Click Chance: ${(config.clickChance * 100).roundToInt()}%", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Slider(
            value = config.clickChance,
            onValueChange = { onChange(config.copy(clickChance = it)) },
            valueRange = 0.5f..1.0f
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("AUTO_6_PERSONA" to "6-Persona Random", "AUTOPILOT_SMART_CTA" to "Smart CTA", "CUSTOM_JS" to "Custom JS").forEach { (id, label) ->
                FilterChip(
                    selected = config.workflowMode == id,
                    onClick = { onChange(config.copy(workflowMode = id)) },
                    label = { Text(label, fontSize = 12.sp) }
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
            Text("Use Shizuku (Pause Private DNS + TZ/GPS)", color = TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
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
            Text("Auto-Loop & Rotate IP/Device Every Cycle", color = TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Switch(
                checked = config.loopCycles,
                onCheckedChange = { onChange(config.copy(loopCycles = it)) }
            )
        }
    }
}

@Composable
private fun LiveLogsView(
    logs: List<LogEntry>,
    exportNotice: String,
    onSaveJson: () -> Unit,
    onShareJson: () -> Unit,
    onCopyJson: () -> Unit,
    onClear: () -> Unit
) {
    var filter by remember { mutableStateOf("ALL") }

    val filtered = remember(logs, filter) {
        when (filter) {
            "ERR" -> logs.filter { it.level == "ERROR" || it.level == "WARN" }
            "NET" -> logs.filter { it.tag in setOf("IP", "IP_CHECK", "PROXY", "PROXY_ERR", "PROXY_TEST", "NET_ERR", "HTTP_ERR", "SSL_ERR") }
            "FLOW" -> logs.filter { it.tag in setOf("FLOW", "CTA", "DWELL", "URL_NAV", "STEALTH", "STEALTH_AUDIT", "NATIVE_TOUCH", "INTENT_RESOLVE", "DEEP_CLEAN", "JS_CONSOLE") }
            "SHIZUKU" -> logs.filter { it.source == "Shizuku" || it.tag.startsWith("SHIZUKU") || it.tag == "SYNC" }
            else -> logs
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Deep Logs (${filtered.size})", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
            OutlinedButton(
                onClick = onClear,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Text("Clear", fontSize = 11.sp)
            }
        }

        // Export Bar (AI-readable JSON)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onSaveJson,
                colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Save JSON", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF042F1E), maxLines = 1)
            }
            Button(
                onClick = onShareJson,
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Share", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
            }
            OutlinedButton(
                onClick = onCopyJson,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Copy", fontSize = 12.sp, maxLines = 1)
            }
        }

        if (exportNotice.isNotBlank()) {
            Text(
                text = exportNotice,
                color = AccentCyan,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        // Filter Chips
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "ALL" to "All",
                "ERR" to "Errors/Warn",
                "NET" to "IP/Proxy",
                "FLOW" to "Flow/Stealth",
                "SHIZUKU" to "Shizuku"
            ).forEach { (id, label) ->
                FilterChip(
                    selected = filter == id,
                    onClick = { filter = id },
                    label = { Text(label, fontSize = 11.sp) }
                )
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { it.seq }) { entry ->
                val badgeColor = when {
                    entry.level == "ERROR" -> AccentRed
                    entry.level == "WARN" -> AccentAmber
                    entry.tag in setOf("IP", "IP_CHECK", "CTA", "SHIZUKU_VERIFY", "NATIVE_TOUCH", "INTENT_RESOLVE") -> AccentGreen
                    entry.tag in setOf("STEALTH", "STEALTH_AUDIT", "DEEP_CLEAN") -> AccentCyan
                    else -> AccentBlue
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${entry.time}  \u2022  ${entry.source}",
                                color = TextMuted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            StatusPill("${entry.level}:${entry.tag}", badgeColor)
                        }
                        Text(entry.message, color = TextPrimary, fontSize = 12.sp)
                        if (entry.details.isNotEmpty()) {
                            val detailStr = entry.details.entries.joinToString(" | ") { "${it.key}=${it.value}" }
                            Text(
                                text = detailStr,
                                color = TextMuted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
