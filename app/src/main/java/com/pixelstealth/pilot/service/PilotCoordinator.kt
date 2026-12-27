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
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class TabLiveState(
    val tabIndex: Int,
    val status: String = "IDLE",
    val detail: String = "Ready",
    val sessionId: String = "-",
    val countryCode: String = "-",
    val exitIp: String = "-",
    val ipLockStatus: String = "-", // LOCKED | DRIFT | PENDING | -
    val city: String = "-",
    val timezone: String = "-",
    val latencyMs: Long = 0,
    val deviceName: String = "-",
    val currentUrl: String = "",
    val cycleCount: Int = 0
)

data class LogEntry(
    val seq: Long,
    val tsIso: String,
    val time: String,
    val level: String,
    val source: String,
    val tag: String,
    val message: String,
    val details: Map<String, String> = emptyMap()
)

data class EngineMetrics(
    val totalCycles: Int = 0,
    val totalRedirects: Int = 0,
    val ipLockedOk: Int = 0,
    val ipDriftCount: Int = 0,
    val errorCount: Int = 0,
    val warnCount: Int = 0
)

object PilotCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()
    private val ipMutex = Mutex()
    private val logSeq = AtomicLong(0L)
    private val activeIps = ConcurrentHashMap<Int, String>()
    private val activeDeviceIds = ConcurrentHashMap<Int, String>()
    private val bridges = ConcurrentHashMap<Int, LocalProxyBridge>()
    private val workers = ConcurrentHashMap<Int, ITabWorker>()
    private val connections = ConcurrentHashMap<Int, ServiceConnection>()
    private val tabJobs = ConcurrentHashMap<Int, Job>()
    private val tabCycleSignals = ConcurrentHashMap<Int, MutableStateFlow<String>>()
    private val redirectIpChecked = ConcurrentHashMap<Int, Boolean>()
    private val redirectCountedThisCycle = ConcurrentHashMap<Int, Boolean>()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _tabs = MutableStateFlow((1..4).map { TabLiveState(tabIndex = it) })
    val tabs: StateFlow<List<TabLiveState>> = _tabs

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs

    private val _metrics = MutableStateFlow(EngineMetrics())
    val metrics: StateFlow<EngineMetrics> = _metrics

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val workerCallback = object : ITabWorkerCallback.Stub() {
        override fun onStateChanged(tabIndex: Int, status: String?, detail: String?) {
            val st = status.orEmpty()
            val dt = detail.orEmpty()
            updateTab(tabIndex) { it.copy(status = st, detail = dt) }
            if (st == "REDIRECTED") {
                if (redirectCountedThisCycle.putIfAbsent(tabIndex, true) == null) {
                    _metrics.value = _metrics.value.copy(totalRedirects = _metrics.value.totalRedirects + 1)
                }
                triggerPostRedirectIpVerification(tabIndex)
            }
            if (st == "CYCLE_DONE" || st == "ERROR") {
                tabCycleSignals[tabIndex]?.value = st
            }
        }

        override fun onLog(tabIndex: Int, tag: String?, message: String?) {
            val t = tag.orEmpty()
            val lvl = if (t.contains("ERR")) "ERROR" else "INFO"
            addDeepLog("Tab $tabIndex", lvl, t, message.orEmpty())
        }

        override fun onUrlChanged(tabIndex: Int, currentUrl: String?) {
            updateTab(tabIndex) { it.copy(currentUrl = currentUrl.orEmpty()) }
        }

        override fun onDeepLog(
            tabIndex: Int,
            level: String?,
            tag: String?,
            message: String?,
            detailsJson: String?
        ) {
            val map = parseDetailsJson(detailsJson)
            addDeepLog(
                source = "Tab $tabIndex",
                level = level.orEmpty().ifBlank { "INFO" },
                tag = tag.orEmpty().ifBlank { "LOG" },
                message = message.orEmpty(),
                details = map
            )
        }
    }

    private fun triggerPostRedirectIpVerification(tabIndex: Int) {
        if (redirectIpChecked.putIfAbsent(tabIndex, true) != null) return
        val bridge = bridges[tabIndex] ?: return
        val startIp = activeIps[tabIndex] ?: return
        val port = bridge.localPort
        if (port <= 0) return

        scope.launch {
            val res = GeoIpVerifier.verifyViaLocalProxy(port, expectedCountry = null)
            res.fold(
                onSuccess = { postGeo ->
                    if (postGeo.ip == startIp) {
                        updateTab(tabIndex) { it.copy(ipLockStatus = "LOCKED") }
                        _metrics.value = _metrics.value.copy(ipLockedOk = _metrics.value.ipLockedOk + 1)
                        addDeepLog(
                            source = "Tab $tabIndex",
                            level = "INFO",
                            tag = "IP_CHECK",
                            message = "LOCKED OK: startIp ($startIp) == redirectIp (${postGeo.ip})",
                            details = mapOf(
                                "startIp" to startIp,
                                "redirectIp" to postGeo.ip,
                                "country" to postGeo.countryCode,
                                "latencyMs" to postGeo.latencyMs.toString(),
                                "verdict" to "LOCKED"
                            )
                        )
                    } else {
                        updateTab(tabIndex) {
                            it.copy(
                                status = "ABORTED",
                                ipLockStatus = "DRIFT",
                                detail = "IP drifted ($startIp -> ${postGeo.ip}) | Rotating immediately"
                            )
                        }
                        _metrics.value = _metrics.value.copy(ipDriftCount = _metrics.value.ipDriftCount + 1)
                        addDeepLog(
                            source = "Tab $tabIndex",
                            level = "ERROR",
                            tag = "IP_CHECK",
                            message = "IP DRIFT AUTO-ABORT: start=$startIp != redirect=${postGeo.ip}",
                            details = mapOf(
                                "startIp" to startIp,
                                "redirectIp" to postGeo.ip,
                                "country" to postGeo.countryCode,
                                "verdict" to "DRIFT_ABORTED"
                            )
                        )
                        runCatching { workers[tabIndex]?.stopTask() }
                        runCatching { workers[tabIndex]?.clearSessionData() }
                        tabCycleSignals[tabIndex]?.value = "IP_DRIFT"
                    }
                },
                onFailure = { err ->
                    addDeepLog(
                        source = "Tab $tabIndex",
                        level = "WARN",
                        tag = "IP_CHECK",
                        message = "Post-redirect IP check failed (hard lock blocked swap): ${err.message}",
                        details = mapOf("startIp" to startIp, "error" to (err.message ?: "unknown"))
                    )
                }
            )
        }
    }

    fun startAll(context: Context, config: EvoniConfig) {
        if (_running.value) return
        if (config.host.isBlank() || config.port <= 0) {
            addDeepLog("Core", "ERROR", "CONFIG", "Evoni Host & Port required before starting.")
            return
        }

        _running.value = true
        activeIps.clear()
        activeDeviceIds.clear()
        redirectIpChecked.clear()
        redirectCountedThisCycle.clear()
        addDeepLog(
            source = "Core",
            level = "INFO",
            tag = "START",
            message = "Launching ${config.tabCount} isolated tab(s) | Geo: ${config.geoMode.label} | Format: ${config.sessionFormat.label}",
            details = mapOf(
                "tabCount" to config.tabCount.toString(),
                "geoMode" to config.geoMode.name,
                "protocol" to config.protocol.name,
                "sessionFormat" to config.sessionFormat.name,
                "workflowMode" to config.workflowMode
            )
        )

        val appCtx = context.applicationContext
        val fgIntent = Intent(appCtx, PilotForegroundService::class.java)
        appCtx.startForegroundService(fgIntent)

        val count = config.tabCount.coerceIn(1, 4)
        for (tabIndex in 1..count) {
            tabCycleSignals[tabIndex] = MutableStateFlow("INIT")
            val job = scope.launch {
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
        addDeepLog("Core", "INFO", "STOP", "Stopping all tabs & tearing down Evoni proxy bridges...")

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
        redirectIpChecked.clear()
        redirectCountedThisCycle.clear()

        val appCtx = context.applicationContext
        connections.forEach { (_, conn) ->
            runCatching { appCtx.unbindService(conn) }
        }
        connections.clear()
        workers.clear()

        scope.launch {
            OmniShizukuBridge.restoreEnvironment { msg -> addDeepLog("Shizuku", "INFO", "RESTORE", msg) }
        }
        runCatching { appCtx.stopService(Intent(appCtx, PilotForegroundService::class.java)) }
    }

    fun clearLogs() {
        _logs.value = emptyList()
        _metrics.value = EngineMetrics()
    }

    suspend fun testSingleEvoniProxy(config: EvoniConfig): String {
        if (config.host.isBlank() || config.port <= 0) return "Enter Evoni Host and Port first."
        val cc = config.pickCountryForTab(1)
        val sid = SessionIdGenerator.next(0)
        val (user, pass) = config.buildSessionCredentials(cc, sid)
        val bridge = LocalProxyBridge(
            tabIndex = 0,
            upstreamHost = config.host.trim(),
            upstreamPort = config.port,
            protocol = config.protocol,
            upstreamUser = user,
            upstreamPass = pass,
            onProxyError = { target, err ->
                addDeepLog("ProxyTest", "ERROR", "PROXY_ERR", "$target -> $err")
            }
        )
        return try {
            val port = bridge.start(0)
            val res1 = GeoIpVerifier.verifyViaLocalProxy(port, expectedCountry = null)
            res1.fold(
                onSuccess = { geo1 ->
                    val res2 = GeoIpVerifier.verifyViaLocalProxy(port, expectedCountry = null)
                    val ip2 = res2.getOrNull()?.ip ?: geo1.ip
                    val lockVerdict = if (ip2 == geo1.ip) "HARD LOCKED OK" else "DRIFT ($ip2)"
                    addDeepLog(
                        source = "ProxyTest",
                        level = if (ip2 == geo1.ip) "INFO" else "ERROR",
                        tag = "PROXY_TEST",
                        message = "${geo1.ip} (${geo1.countryCode} | ${geo1.city}) | $lockVerdict | SID=$sid",
                        details = mapOf(
                            "ip1" to geo1.ip,
                            "ip2" to ip2,
                            "country" to geo1.countryCode,
                            "city" to geo1.city,
                            "tz" to geo1.timezone,
                            "latencyMs" to geo1.latencyMs.toString(),
                            "sessionId" to sid,
                            "format" to config.sessionFormat.label
                        )
                    )
                    "OK | ${geo1.ip} (${geo1.countryCode}, ${geo1.city}) | $lockVerdict | ${geo1.latencyMs}ms | SID: $sid"
                },
                onFailure = { err ->
                    addDeepLog("ProxyTest", "ERROR", "PROXY_TEST", "Failed: ${err.message}")
                    "Failed: ${err.message}"
                }
            )
        } catch (e: Throwable) {
            addDeepLog("ProxyTest", "ERROR", "PROXY_TEST", "Exception: ${e.message}")
            "Error: ${e.message}"
        } finally {
            bridge.stop()
        }
    }

    private suspend fun runTabLoop(context: Context, tabIndex: Int, config: EvoniConfig) {
        val worker = bindTabWorker(context, tabIndex)
        if (worker == null) {
            updateTab(tabIndex) { it.copy(status = "ERROR", detail = "Failed to bind isolated process :tab$tabIndex") }
            addDeepLog("Tab $tabIndex", "ERROR", "IPC", "Worker bind failed for :tab$tabIndex")
            return
        }

        var cycle = 0
        val urls = config.parsedUrls()

        while (scope.isActive && _running.value) {
            cycle += 1
            redirectIpChecked.remove(tabIndex)
            redirectCountedThisCycle.remove(tabIndex)
            _metrics.value = _metrics.value.copy(totalCycles = _metrics.value.totalCycles + 1)
            val targetUrl = urls[(cycle + tabIndex - 2).mod(urls.size)]
            updateTab(tabIndex) {
                it.copy(
                    status = "ALLOCATING",
                    detail = "Assigning hard-locked US/CA Session & IP...",
                    ipLockStatus = "PENDING",
                    cycleCount = cycle
                )
            }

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
                    detail = "${geo.city}, ${geo.countryCode} | ${profile.displayName}",
                    sessionId = sessionId,
                    countryCode = geo.countryCode,
                    exitIp = geo.ip,
                    ipLockStatus = "PENDING",
                    city = geo.city.ifBlank { geo.region },
                    timezone = geo.timezone,
                    latencyMs = geo.latencyMs,
                    deviceName = profile.displayName
                )
            }
            addDeepLog(
                source = "Tab $tabIndex",
                level = "INFO",
                tag = "IP",
                message = "Cycle #$cycle -> ${geo.ip} (${geo.countryCode}, ${geo.city}) | SID=$sessionId | ${profile.displayName}",
                details = mapOf(
                    "cycle" to cycle.toString(),
                    "ip" to geo.ip,
                    "country" to geo.countryCode,
                    "city" to geo.city,
                    "tz" to geo.timezone,
                    "latencyMs" to geo.latencyMs.toString(),
                    "sessionId" to sessionId,
                    "device" to profile.displayName
                )
            )

            if (config.useOmniShizuku && tabIndex == 1) {
                OmniShizukuBridge.applyStealthEnvironment(
                    timezone = geo.timezone,
                    lat = geo.lat,
                    lon = geo.lon,
                    onLog = { msg -> addDeepLog("Shizuku", "INFO", "SYNC", msg) }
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
                addDeepLog("Tab $tabIndex", "ERROR", "IPC", "startTask IPC error: ${e.message}")
                bridge.stop()
                delay(4_000)
                continue
            }

            val deadline = System.currentTimeMillis() + 95_000L
            while (scope.isActive && _running.value && signal.value == "RUNNING" && System.currentTimeMillis() < deadline) {
                delay(500L)
            }
            if (signal.value == "RUNNING") {
                addDeepLog("Tab $tabIndex", "WARN", "TIMEOUT", "Cycle #$cycle hit 95s hard cap -> rotating")
            }

            runCatching { worker.stopTask() }
            runCatching { worker.clearSessionData() }
            bridge.stop()
            bridges.remove(tabIndex)
            activeIps.remove(tabIndex)

            if (!config.loopCycles || !_running.value) break

            val cooldownSec = if (signal.value == "IP_DRIFT") 3 else (6 + rng.nextInt(15))
            updateTab(tabIndex) {
                it.copy(
                    status = "COOLDOWN",
                    detail = if (signal.value == "IP_DRIFT") "Drift aborted -> fresh IP in ${cooldownSec}s..."
                    else "Rotating locked IP & device in ${cooldownSec}s..."
                )
            }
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
                upstreamPass = pass,
                onProxyError = { target, err ->
                    addDeepLog(
                        source = "Tab $tabIndex",
                        level = "ERROR",
                        tag = "PROXY_ERR",
                        message = "$target -> $err",
                        details = mapOf("target" to target, "error" to err, "sessionId" to sessionId)
                    )
                }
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
                    addDeepLog("Tab $tabIndex", "WARN", "DEDUP", "IP ${geo.ip} already used by another tab -> rotating Session ID")
                    bridge.stop()
                }
            } else {
                addDeepLog(
                    source = "Tab $tabIndex",
                    level = "ERROR",
                    tag = "PROXY",
                    message = "Attempt ${attempt + 1} failed: ${geoResult.exceptionOrNull()?.message}",
                    details = mapOf("attempt" to (attempt + 1).toString(), "sessionId" to sessionId, "wantedCountry" to wantedCountry)
                )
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
                addDeepLog("Tab $tabIndex", "WARN", "IPC", "Worker service :tab$tabIndex disconnected")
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
        val lvl = if (tag.contains("ERR")) "ERROR" else "INFO"
        addDeepLog(source, lvl, tag, message)
    }

    fun addDeepLog(
        source: String,
        level: String,
        tag: String,
        message: String,
        details: Map<String, String> = emptyMap()
    ) {
        val now = Date()
        val normLevel = level.uppercase(Locale.US)
        val entry = LogEntry(
            seq = logSeq.incrementAndGet(),
            tsIso = synchronized(isoFmt) { isoFmt.format(now) },
            time = synchronized(timeFmt) { timeFmt.format(now) },
            level = normLevel,
            source = source,
            tag = tag,
            message = message,
            details = details
        )
        _logs.value = (listOf(entry) + _logs.value).take(1500)
        if (normLevel == "ERROR") {
            _metrics.value = _metrics.value.copy(errorCount = _metrics.value.errorCount + 1)
        } else if (normLevel == "WARN") {
            _metrics.value = _metrics.value.copy(warnCount = _metrics.value.warnCount + 1)
        }
    }

    private fun parseDetailsJson(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k)
            }
            map
        }.getOrDefault(emptyMap())
    }
}
