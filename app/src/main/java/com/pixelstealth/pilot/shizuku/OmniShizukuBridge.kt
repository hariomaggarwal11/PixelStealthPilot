package com.pixelstealth.pilot.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.pixelstealth.pilot.BuildConfig
import com.pixelstealth.pilot.service.PilotCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

data class ShizukuBridgeState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val shellVerified: Boolean = false,
    val uid: Int = -1,
    val serverVersion: Int = -1,
    val statusText: String = "Checking Shizuku / OmniShizuku...",
    val lastVerifyOutput: String = ""
)

object OmniShizukuBridge {
    private const val REQ_CODE = 9009
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ShizukuBridgeState())
    val state: StateFlow<ShizukuBridgeState> = _state

    @Volatile
    private var shellService: IShizukuShellService? = null
    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var savedPrivateDnsMode: String? = null
    private var savedPrivateDnsSpec: String? = null
    private var savedAutoTz: String? = null
    private var initialized = false
    private var bindingInProgress = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bindingInProgress = false
            val stub = IShizukuShellService.Stub.asInterface(service)
            shellService = stub
            val uid = runCatching { stub.uid }.getOrDefault(runCatching { Shizuku.getUid() }.getOrDefault(-1))
            val ver = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
            val modeLabel = if (uid == 0) "Root (UID 0)" else "Shell (UID $uid)"
            _state.value = _state.value.copy(
                binderAlive = true,
                permissionGranted = true,
                serviceBound = true,
                uid = uid,
                serverVersion = ver,
                statusText = "Shizuku Connected | $modeLabel (v$ver)"
            )
            PilotCoordinator.addDeepLog(
                source = "Shizuku",
                level = "INFO",
                tag = "SHIZUKU",
                message = "UserService bound: $modeLabel (API v$ver)",
                details = mapOf("uid" to uid.toString(), "serverVersion" to ver.toString())
            )
            scope.launch { verifyShellNow() }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bindingInProgress = false
            shellService = null
            _state.value = _state.value.copy(
                serviceBound = false,
                shellVerified = false,
                statusText = "Shizuku UserService disconnected"
            )
            PilotCoordinator.addDeepLog("Shizuku", "WARN", "SHIZUKU", "UserService disconnected")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        PilotCoordinator.addDeepLog("Shizuku", "INFO", "SHIZUKU", "Binder received from Shizuku server")
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        bindingInProgress = false
        shellService = null
        _state.value = ShizukuBridgeState(
            binderAlive = false,
            permissionGranted = false,
            serviceBound = false,
            shellVerified = false,
            statusText = "Shizuku binder dead (restart Shizuku / Wireless Debugging)"
        )
        PilotCoordinator.addDeepLog("Shizuku", "WARN", "SHIZUKU", "Binder died")
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQ_CODE && result == PackageManager.PERMISSION_GRANTED) {
            PilotCoordinator.addDeepLog("Shizuku", "INFO", "SHIZUKU", "Permission granted by user")
            refreshStatus()
        } else {
            PilotCoordinator.addDeepLog("Shizuku", "WARN", "SHIZUKU", "Permission denied (code=$code, result=$result)")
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
            .debuggable(BuildConfig.DEBUG)
            .version(2)

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }.onFailure { err ->
            PilotCoordinator.addDeepLog("Shizuku", "ERROR", "SHIZUKU", "Listener init failed: ${err.message}")
        }
        refreshStatus()
    }

    fun refreshStatus() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.value = _state.value.copy(
                binderAlive = false,
                permissionGranted = false,
                serviceBound = false,
                shellVerified = false,
                statusText = "Shizuku binder not received (open Shizuku, ensure Running, then return here)"
            )
            return
        }

        val ver = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
        val granted = runCatching {
            !preV11 && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)

        if (granted) {
            val svcAlive = runCatching { shellService?.asBinder()?.pingBinder() == true }.getOrDefault(false)
            if (!svcAlive) {
                shellService = null
                if (!bindingInProgress) {
                    bindingInProgress = true
                    userServiceArgs?.let { args ->
                        runCatching { Shizuku.bindUserService(args, connection) }
                            .onFailure { err ->
                                bindingInProgress = false
                                PilotCoordinator.addDeepLog(
                                    "Shizuku",
                                    "ERROR",
                                    "SHIZUKU",
                                    "bindUserService failed: ${err.message}"
                                )
                            }
                    }
                }
            }
            val modeLabel = if (uid == 0) "Root (UID 0)" else "Shell (UID $uid)"
            _state.value = _state.value.copy(
                binderAlive = true,
                permissionGranted = true,
                serviceBound = svcAlive,
                uid = uid,
                serverVersion = ver,
                statusText = if (svcAlive) {
                    if (_state.value.shellVerified) "Shizuku Verified | $modeLabel (v$ver)"
                    else "Shizuku Bound | $modeLabel (v$ver)"
                } else {
                    "Binding Shizuku UserService ($modeLabel)..."
                }
            )
        } else {
            _state.value = _state.value.copy(
                binderAlive = true,
                permissionGranted = false,
                serviceBound = false,
                shellVerified = false,
                uid = uid,
                serverVersion = ver,
                statusText = "Shizuku active (v$ver) | Tap Grant Permission"
            )
        }
    }

    fun requestPermission() {
        runCatching {
            if (!Shizuku.pingBinder()) {
                PilotCoordinator.addDeepLog("Shizuku", "WARN", "SHIZUKU", "Cannot request permission: binder offline")
                refreshStatus()
                return
            }
            if (Shizuku.isPreV11()) {
                PilotCoordinator.addDeepLog("Shizuku", "ERROR", "SHIZUKU", "Shizuku server pre-v11 unsupported")
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refreshStatus()
            } else {
                Shizuku.requestPermission(REQ_CODE)
            }
        }.onFailure { err ->
            PilotCoordinator.addDeepLog("Shizuku", "ERROR", "SHIZUKU", "requestPermission error: ${err.message}")
        }
    }

    suspend fun verifyShellNow(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (shellService == null) {
            refreshStatus()
            return@withContext (false to "UserService not bound yet")
        }
        val (code, out) = exec("id; echo \"dns=\$(settings get global private_dns_mode 2>/dev/null)\"; echo \"tz=\$(getprop persist.sys.timezone 2>/dev/null)\"")
        val ok = code == 0 && out.contains("uid=")
        val cleanOut = out.replace("\n", " | ").take(180)
        val uid = _state.value.uid
        val ver = _state.value.serverVersion
        val modeLabel = if (uid == 0) "Root (UID 0)" else "Shell (UID $uid)"
        _state.value = _state.value.copy(
            shellVerified = ok,
            lastVerifyOutput = cleanOut,
            statusText = if (ok) "Shizuku Verified | $modeLabel (v$ver)" else "Shizuku Shell Check Failed (exit=$code)"
        )
        PilotCoordinator.addDeepLog(
            source = "Shizuku",
            level = if (ok) "INFO" else "ERROR",
            tag = "SHIZUKU_VERIFY",
            message = if (ok) "Shell verified OK: $cleanOut" else "Shell verify failed (exit=$code): $cleanOut",
            details = mapOf("exitCode" to code.toString(), "output" to cleanOut)
        )
        ok to cleanOut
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

    suspend fun applyStealthEnvironment(
        timezone: String,
        lat: Double?,
        lon: Double?,
        onLog: (String) -> Unit
    ) {
        if (shellService == null) {
            onLog("Shizuku inactive -> using full WebView-level stealth only")
            return
        }

        if (savedPrivateDnsMode == null) {
            val (_, modeOut) = exec("settings get global private_dns_mode 2>/dev/null")
            val (_, specOut) = exec("settings get global private_dns_specifier 2>/dev/null")
            val (_, tzOut) = exec("settings get global auto_time_zone 2>/dev/null")
            savedPrivateDnsMode = modeOut.takeIf { it.isNotBlank() && it != "null" } ?: "opportunistic"
            savedPrivateDnsSpec = specOut.takeIf { it.isNotBlank() && it != "null" } ?: ""
            savedAutoTz = tzOut.takeIf { it.isNotBlank() && it != "null" } ?: "1"
        }

        val (dnsCode, dnsOut) = exec("settings put global private_dns_mode off 2>&1")
        if (dnsCode == 0) {
            onLog("Private DNS paused (zero DNS leak)")
        } else {
            PilotCoordinator.addDeepLog("Shizuku", "WARN", "SHIZUKU", "Private DNS pause exit=$dnsCode: $dnsOut")
        }

        val safeTz = timezone.replace(Regex("[^A-Za-z0-9_/+-]"), "")
        if (safeTz.startsWith("America/") || safeTz.startsWith("Pacific/")) {
            val cmd = "settings put global auto_time_zone 0 >/dev/null 2>&1 || true; " +
                "service call alarm 3 s16 $safeTz >/dev/null 2>&1 || true"
            exec(cmd)
            onLog("System TZ aligned -> $safeTz")
        }

        if (lat != null && lon != null && lat != 0.0 && lon != 0.0) {
            val gpsCmd = "cmd location providers add-test-provider fused --requiresNetwork --powerRequirement 1 --accuracy 1 >/dev/null 2>&1 || true; " +
                "cmd location providers set-test-provider-enabled fused true >/dev/null 2>&1 || true; " +
                "cmd location providers set-test-provider-location fused --location $lat,$lon >/dev/null 2>&1 || true"
            exec(gpsCmd)
            onLog("Mock GPS synced -> ${"%.3f".format(lat)}, ${"%.3f".format(lon)}")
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
        onLog("Restored Private DNS, Auto-TZ & GPS")
    }
}
