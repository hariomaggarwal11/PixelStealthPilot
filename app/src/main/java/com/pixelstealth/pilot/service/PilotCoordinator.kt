package com.pixelstealth.pilot.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.pixelstealth.pilot.proxy.EvoniConfig
import com.pixelstealth.pilot.proxy.GeoIpVerifier
import com.pixelstealth.pilot.proxy.LocalProxyBridge
import com.pixelstealth.pilot.proxy.SessionIdGenerator
import com.pixelstealth.pilot.shizuku.OmniShizukuBridge
import com.pixelstealth.pilot.spoof.DeviceSpoofDatabase
import com.pixelstealth.pilot.worker.ITabWorker
import com.pixelstealth.pilot.worker.ITabWorkerCallback
import com.pixelstealth.pilot.worker.TabWorkerService1
import com.pixelstealth.pilot.worker.TabWorkerService2
import com.pixelstealth.pilot.worker.TabWorkerService3
import com.pixelstealth.pilot.worker.TabWorkerService4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class TabLiveState(
    val tabIndex: Int,
    val status: String = "IDLE",
    val detail: String = "Ready",
    val sessionId: String = "-",
    val countryCode: String = "-",
    val exitIp: String = "-",
    val city: String = "-",
    val timezone: String = "-",
    val latencyMs: Long = 0,
    val deviceName: String = "-",
    val currentUrl: String = "",
    val cycleCount: Int = 0
)

data class LogEntry(
    val time: String,
    val source: String,
    val tag: String,
    val message: String
)

object PilotCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()
    private val ipMutex = Mutex()
    private val activeIps = ConcurrentHashMap<Int, String>()
    private val activeDeviceIds = ConcurrentHashMap<Int, String>()
    private val bridges = ConcurrentHashMap<Int, LocalProxyBridge>()
    private val workers = ConcurrentHashMap<Int, ITabWorker>()
    private val connections = ConcurrentHashMap<Int, ServiceConnection>()
    private val tabJobs = ConcurrentHashMap<Int, Job>()
    private val tabCycleSignals = ConcurrentHashMap<Int, MutableStateFlow<String>>()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _tabs = MutableStateFlow((1..4).map { TabLiveState(tabIndex = it) })
    val tabs: StateFlow<List<TabLiveState>> = _tabs

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val workerCallback = object : ITabWorkerCallback.Stub() {
        override fun onStateChanged(tabIndex: Int, status: String?, detail: String?) {
            val st = status.orEmpty()
            val dt = detail.orEmpty()
            updateTab(tabIndex) { it.copy(status = st, detail = dt) }
            if (st == "CYCLE_DONE" || st == "ERROR") {
                tabCycleSignals[tabIndex]?.value = st
            }
        }

        override fun onLog(tabIndex: Int, tag: String?, message: String?) {
            addLog("Tab $tabIndex", tag.orEmpty(), message.orEmpty())
        }

        override fun onUrlChanged(tabIndex: Int, currentUrl: String?) {
            updateTab(tabIndex) { it.copy(currentUrl = currentUrl.orEmpty()) }
        }
    }

    fun startAll(context: Context, config: EvoniConfig) {
        if (_running.value) return
        if (config.host.isBlank() || config.port <= 0) {
            addLog("Core", "ERR", "Evoni Host & Port required before starting.")
            return
        }

        _running.value = true
        activeIps.clear()
        activeDeviceIds.clear()
        addLog("Core", "START", "Launching ${config.tabCount} isolated tab(s) · Region: ${config.geoMode.label}")

        val appCtx = context.applicationContext
        val fgIntent = Intent(appCtx, PilotForegroundService::class.java)
        appCtx.startForegroundService(fgIntent)

        val count = config.tabCount.coerceIn(1, 4)
        for (tabIndex in 1..count) {
            tabCycleSignals[tabIndex] = MutableStateFlow("INIT")
            val job = scope.launch {
                // Stagger tab startups organically (0s, 3-7s, 7-14s, 11-20s) so tabs never fire in lockstep
                if (tabIndex > 1) {
                    delay(((tabIndex - 1) * 3200L) + rng.nextInt(3800))
                }
                runTabLoop(appCtx, tabIndex, config)
            }
            tabJobs[tabIndex] = job
        }
    }

    fun stopAll(context: Context) {
        if (!_running.value) return
        _running.value = false
        addLog("Core", "STOP", "Stopping all tabs & tearing down Evoni proxy bridges...")

        tabJobs.values.forEach { it.cancel() }
        tabJobs.clear()

        workers.forEach { (idx, w) ->
            runCatching { w.stopTask() }
            runCatching { w.clearSessionData() }
            updateTab(idx) { it.copy(status = "IDLE", detail = "Stopped") }
        }
        bridges.values.forEach { runCatching { it.stop() } }
        bridges.clear()
        activeIps.clear()
        activeDeviceIds.clear()

        val appCtx = context.applicationContext
        connections.forEach { (_, conn) ->
            runCatching { appCtx.unbindService(conn) }
        }
        connections.clear()
        workers.clear()

        scope.launch {
            OmniShizukuBridge.restoreEnvironment { msg -> addLog("Shizuku", "RESTORE", msg) }
        }
        runCatching { appCtx.stopService(Intent(appCtx, PilotForegroundService::class.java)) }
    }

    suspend fun testSingleEvoniProxy(config: EvoniConfig): String {
        if (config.host.isBlank() || config.port <= 0) return "Enter Evoni Host and Port first."
        val cc = config.pickCountryForTab(1)
        val sid = SessionIdGenerator.next(0)
        val (user, pass) = config.buildSessionCredentials(cc, sid)
        val bridge = LocalProxyBridge(0, config.host.trim(), config.port, config.protocol, user, pass)
        return try {
            val port = bridge.start(0)
            val res = GeoIpVerifier.verifyViaLocalProxy(port, expectedCountry = null)
            res.fold(
                onSuccess = { geo ->
                    "OK · ${geo.ip} (${geo.countryCode} · ${geo.city}) · TZ: ${geo.timezone} · ${geo.latencyMs}ms · SID: $sid"
                },
                onFailure = { err ->
                    "Failed: ${err.message}"
                }
            )
        } catch (e: Throwable) {
            "Error: ${e.message}"
        } finally {
            bridge.stop()
        }
    }

    private suspend fun runTabLoop(context: Context, tabIndex: Int, config: EvoniConfig) {
        val worker = bindTabWorker(context, tabIndex)
        if (worker == null) {
            updateTab(tabIndex) { it.copy(status = "ERROR", detail = "Failed to bind isolated process :tab$tabIndex") }
            addLog("Tab $tabIndex", "ERR", "Worker bind failed")
            return
        }

        var cycle = 0
        val urls = config.parsedUrls()

        while (scope.isActive && _running.value) {
            cycle += 1
            val targetUrl = urls[(cycle + tabIndex - 2).mod(urls.size)]
            updateTab(tabIndex) { it.copy(status = "ALLOCATING", detail = "Assigning fresh US/CA Session & IP...", cycleCount = cycle) }

            val allocated = allocateUniqueEvoniSession(tabIndex, config)
            if (allocated == null) {
                updateTab(tabIndex) { it.copy(status = "RETRY", detail = "Could not verify unique US/CA IP, retrying...") }
                delay(6_000L + rng.nextInt(4_000))
                continue
            }

            val (bridge, sessionId, geo) = allocated
            val excludedDevices = activeDeviceIds.filterKeys { it != tabIndex }.values.toSet()
            val profile = DeviceSpoofDatabase.pickRandomExcluding(excludedDevices)
            activeDeviceIds[tabIndex] = profile.id

            val locale = if (geo.countryCode == "CA") "en-CA" else "en-US"
            updateTab(tabIndex) {
                it.copy(
                    status = "ASSIGNED",
                    detail = "${geo.city}, ${geo.countryCode} · ${profile.displayName}",
                    sessionId = sessionId,
                    countryCode = geo.countryCode,
                    exitIp = geo.ip,
                    city = geo.city.ifBlank { geo.region },
                    timezone = geo.timezone,
                    latencyMs = geo.latencyMs,
                    deviceName = profile.displayName
                )
            }
            addLog("Tab $tabIndex", "IP", "Cycle #$cycle -> ${geo.ip} (${geo.countryCode} · ${geo.city}) · SID=$sessionId · ${profile.displayName}")

            if (config.useOmniShizuku && tabIndex == 1) {
                OmniShizukuBridge.applyStealthEnvironment(
                    timezone = geo.timezone,
                    lat = geo.lat,
                    lon = geo.lon,
                    onLog = { msg -> addLog("Shizuku", "SYNC", msg) }
                )
            }

            val signal = tabCycleSignals[tabIndex]!!
            signal.value = "RUNNING"

            try {
                worker.startTask(
                    tabIndex,
                    targetUrl,
                    bridge.localPort,
                    sessionId,
                    geo.countryCode,
                    geo.ip,
                    geo.timezone,
                    locale,
                    profile.toJson(),
                    config.workflowMode,
                    config.customJs,
                    config.clickChance,
                    config.dwellMinSec,
                    config.dwellMaxSec
                )
            } catch (e: Throwable) {
                addLog("Tab $tabIndex", "ERR", "IPC error: ${e.message}")
                bridge.stop()
                delay(4_000)
                continue
            }

            // Wait until worker signals CYCLE_DONE / ERROR or hard cap timeout (max 95s)
            val deadline = System.currentTimeMillis() + 95_000L
            while (scope.isActive && _running.value && signal.value == "RUNNING" && System.currentTimeMillis() < deadline) {
                delay(1000L)
            }

            runCatching { worker.stopTask() }
            runCatching { worker.clearSessionData() }
            bridge.stop()
            bridges.remove(tabIndex)
            activeIps.remove(tabIndex)

            if (!config.loopCycles || !_running.value) break

            // Organic cool-down jitter between cycles (never a robotic fixed interval)
            val cooldownSec = 6 + rng.nextInt(15)
            updateTab(tabIndex) { it.copy(status = "COOLDOWN", detail = "Rotating IP & device in ${cooldownSec}s...") }
            delay(cooldownSec * 1000L)
        }
    }

    private suspend fun allocateUniqueEvoniSession(
        tabIndex: Int,
        config: EvoniConfig
    ): Triple<LocalProxyBridge, String, com.pixelstealth.pilot.proxy.VerifiedGeoInfo>? {
        repeat(4) { attempt ->
            val wantedCountry = config.pickCountryForTab(tabIndex + attempt)
            val sessionId = SessionIdGenerator.next(tabIndex)
            val (user, pass) = config.buildSessionCredentials(wantedCountry, sessionId)

            bridges.remove(tabIndex)?.stop()
            val bridge = LocalProxyBridge(
                tabIndex = tabIndex,
                upstreamHost = config.host.trim(),
                upstreamPort = config.port,
                protocol = config.protocol,
                upstreamUser = user,
                upstreamPass = pass
            )
            val preferredPort = 18000 + tabIndex
            val port = bridge.start(preferredPort)

            val geoResult = GeoIpVerifier.verifyViaLocalProxy(
                localPort = port,
                expectedCountry = if (config.geoMode.name == "US_AND_CA") null else wantedCountry
            )

            val geo = geoResult.getOrNull()
            if (geo != null) {
                val duplicate = ipMutex.withLock {
                    val usedByOther = activeIps.any { (k, v) -> k != tabIndex && v == geo.ip }
                    if (!usedByOther) {
                        activeIps[tabIndex] = geo.ip
                        false
                    } else {
                        true
                    }
                }
                if (!duplicate) {
                    bridges[tabIndex] = bridge
                    return Triple(bridge, sessionId, geo)
                } else {
                    addLog("Tab $tabIndex", "DEDUP", "IP ${geo.ip} already assigned to another tab -> rotating Session ID")
                    bridge.stop()
                }
            } else {
                addLog("Tab $tabIndex", "PROXY", "Attempt ${attempt + 1} failed: ${geoResult.exceptionOrNull()?.message}")
                bridge.stop()
            }
            delay(1500L)
        }
        return null
    }

    private suspend fun bindTabWorker(context: Context, tabIndex: Int): ITabWorker? {
        workers[tabIndex]?.let { return it }
        val cls = when (tabIndex) {
            1 -> TabWorkerService1::class.java
            2 -> TabWorkerService2::class.java
            3 -> TabWorkerService3::class.java
            else -> TabWorkerService4::class.java
        }
        val intent = Intent(context, cls)
        var boundWorker: ITabWorker? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val w = ITabWorker.Stub.asInterface(service)
                runCatching { w.registerCallback(workerCallback) }
                workers[tabIndex] = w
                boundWorker = w
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                workers.remove(tabIndex)
            }
        }
        connections[tabIndex] = conn
        val ok = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        if (!ok) return null

        val deadline = System.currentTimeMillis() + 8_000L
        while (boundWorker == null && System.currentTimeMillis() < deadline) {
            delay(100L)
        }
        return boundWorker
    }

    private fun updateTab(tabIndex: Int, transform: (TabLiveState) -> TabLiveState) {
        _tabs.value = _tabs.value.map { if (it.tabIndex == tabIndex) transform(it) else it }
    }

    fun addLog(source: String, tag: String, message: String) {
        val entry = LogEntry(
            time = timeFmt.format(Date()),
            source = source,
            tag = tag,
            message = message
        )
        _logs.value = (listOf(entry) + _logs.value).take(200)
    }
}
