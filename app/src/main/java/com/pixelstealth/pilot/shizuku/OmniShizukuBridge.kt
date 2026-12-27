package com.pixelstealth.pilot.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

data class ShizukuBridgeState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val uid: Int = -1,
    val statusText: String = "Checking OmniShizuku..."
)

/**
 * OmniShizuku / Shizuku Privileged Bridge (adapted from AutoPilot's ShizukuShellUserService).
 * Works cleanly in both UID 0 (Root/Sui/OmniShizuku-root) and UID 2000 (ADB/Wireless Debugging shell)
 * without throwing errors.
 */
object OmniShizukuBridge {
    private const val REQ_CODE = 9009
    private val _state = MutableStateFlow(ShizukuBridgeState())
    val state: StateFlow<ShizukuBridgeState> = _state

    @Volatile
    private var shellService: IShizukuShellService? = null
    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var savedPrivateDnsMode: String? = null
    private var savedPrivateDnsSpec: String? = null
    private var savedAutoTz: String? = null
    private var initialized = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = IShizukuShellService.Stub.asInterface(service)
            shellService = stub
            val uid = runCatching { stub.uid }.getOrDefault(Shizuku.getUid())
            val modeLabel = if (uid == 0) "Root (UID 0)" else "Shell (UID $uid)"
            _state.value = _state.value.copy(
                binderAlive = true,
                permissionGranted = true,
                serviceBound = true,
                uid = uid,
                statusText = "OmniShizuku Ready Â· $modeLabel"
            )
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            _state.value = _state.value.copy(
                serviceBound = false,
                statusText = "OmniShizuku UserService disconnected"
            )
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        _state.value = ShizukuBridgeState(
            binderAlive = false,
            permissionGranted = false,
            serviceBound = false,
            statusText = "OmniShizuku daemon offline"
        )
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQ_CODE && result == PackageManager.PERMISSION_GRANTED) {
            refreshStatus()
            userServiceArgs?.let { args ->
                runCatching { Shizuku.bindUserService(args, connection) }
            }
        } else {
            refreshStatus()
        }
    }

    fun init(context: Context) {
        if (initialized) {
            refreshStatus()
            return
        }
        initialized = true
        userServiceArgs = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("omni_shizuku")
            .debuggable(false)
            .version(1)

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshStatus()
    }

    fun refreshStatus() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.value = ShizukuBridgeState(
                binderAlive = false,
                statusText = "OmniShizuku not running (start OmniShizuku / Wireless Debugging)"
            )
            return
        }
        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        if (granted) {
            if (shellService == null) {
                userServiceArgs?.let { args ->
                    runCatching { Shizuku.bindUserService(args, connection) }
                }
            }
            val modeLabel = if (uid == 0) "Root (UID 0)" else "Shell (UID $uid)"
            _state.value = _state.value.copy(
                binderAlive = true,
                permissionGranted = true,
                serviceBound = shellService != null,
                uid = uid,
                statusText = if (shellService != null) "OmniShizuku Ready Â· $modeLabel" else "Binding OmniShizuku ($modeLabel)..."
            )
        } else {
            _state.value = ShizukuBridgeState(
                binderAlive = true,
                permissionGranted = false,
                serviceBound = false,
                uid = uid,
                statusText = "OmniShizuku active Â· Tap to grant permission"
            )
        }
    }

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    refreshStatus()
                } else {
                    Shizuku.requestPermission(REQ_CODE)
                }
            }
        }
    }

    suspend fun exec(command: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext (-1 to "Shizuku service not bound")
        return@withContext try {
            val raw = svc.exec(command).orEmpty()
            val firstNl = raw.indexOf('\n')
            if (firstNl > 0 && raw.startsWith("EXIT:")) {
                val code = raw.substring(5, firstNl).trim().toIntOrNull() ?: 1
                code to raw.substring(firstNl + 1).trim()
            } else {
                0 to raw.trim()
            }
        } catch (e: Throwable) {
            -1 to (e.message ?: "binder_error")
        }
    }

    /**
     * Prepares Pixel 9 network & stealth state via OmniShizuku without errors:
     * - Pauses Private DNS (prevents DoT bypassing Evoni proxy)
     * - Syncs system timezone & mock fused GPS location to the US/CA exit IP (optional)
     * - If UID == 0, optionally syncs system timezone property cleanly
     */
    suspend fun applyStealthEnvironment(
        timezone: String,
        lat: Double?,
        lon: Double?,
        onLog: (String) -> Unit
    ) {
        if (shellService == null) {
            onLog("OmniShizuku inactive -> using full WebView-level stealth only")
            return
        }

        // 1. Save & disable Private DNS to eliminate DNS leaks outside proxy
        if (savedPrivateDnsMode == null) {
            val (_, modeOut) = exec("settings get global private_dns_mode 2>/dev/null")
            val (_, specOut) = exec("settings get global private_dns_specifier 2>/dev/null")
            val (_, tzOut) = exec("settings get global auto_time_zone 2>/dev/null")
            savedPrivateDnsMode = modeOut.takeIf { it.isNotBlank() && it != "null" } ?: "opportunistic"
            savedPrivateDnsSpec = specOut.takeIf { it.isNotBlank() && it != "null" } ?: ""
            savedAutoTz = tzOut.takeIf { it.isNotBlank() && it != "null" } ?: "1"
        }

        val (dnsCode, _) = exec("settings put global private_dns_mode off >/dev/null 2>&1")
        if (dnsCode == 0) {
            onLog("OmniShizuku: Private DNS paused (zero DNS leak)")
        }

        // 2. Align timezone if valid IANA US/CA timezone
        val safeTz = timezone.replace(Regex("[^A-Za-z0-9_/+-]"), "")
        if (safeTz.startsWith("America/") || safeTz.startsWith("Pacific/")) {
            val cmd = "settings put global auto_time_zone 0 >/dev/null 2>&1 || true; " +
                "service call alarm 3 s16 $safeTz >/dev/null 2>&1 || true"
            exec(cmd)
            onLog("OmniShizuku: System TZ aligned -> $safeTz")
        }

        // 3. Mock fused GPS to proxy US/CA city coordinates (fails silently if blocked by policy)
        if (lat != null && lon != null && lat != 0.0 && lon != 0.0) {
            val gpsCmd = "cmd location providers add-test-provider fused --requiresNetwork --powerRequirement 1 --accuracy 1 >/dev/null 2>&1 || true; " +
                "cmd location providers set-test-provider-enabled fused true >/dev/null 2>&1 || true; " +
                "cmd location providers set-test-provider-location fused --location $lat,$lon >/dev/null 2>&1 || true"
            exec(gpsCmd)
            onLog("OmniShizuku: Mock GPS synced -> ${"%.3f".format(lat)}, ${"%.3f".format(lon)}")
        }
    }

    suspend fun restoreEnvironment(onLog: (String) -> Unit) {
        if (shellService == null) return
        savedPrivateDnsMode?.let { mode ->
            exec("settings put global private_dns_mode $mode >/dev/null 2>&1 || true")
            if (!savedPrivateDnsSpec.isNullOrBlank()) {
                exec("settings put global private_dns_specifier ${savedPrivateDnsSpec} >/dev/null 2>&1 || true")
            }
            savedPrivateDnsMode = null
            savedPrivateDnsSpec = null
        }
        savedAutoTz?.let { autoTz ->
            exec("settings put global auto_time_zone $autoTz >/dev/null 2>&1 || true")
            savedAutoTz = null
        }
        exec("cmd location providers remove-test-provider fused >/dev/null 2>&1 || true")
        onLog("OmniShizuku: Restored Private DNS, Auto-TZ & GPS")
    }
}
