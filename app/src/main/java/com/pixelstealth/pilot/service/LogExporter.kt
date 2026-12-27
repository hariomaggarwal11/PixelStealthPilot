package com.pixelstealth.pilot.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.pixelstealth.pilot.BuildConfig
import com.pixelstealth.pilot.proxy.EvoniConfig
import com.pixelstealth.pilot.security.DeviceLockGuard
import com.pixelstealth.pilot.shizuku.ShizukuBridgeState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Exports structured, AI-readable JSON diagnostic reports (credentials strictly redacted)
 * so every error, Shizuku check, proxy handshake, stealth audit, and IP lock check can be decoded.
 */
object LogExporter {

    fun buildJsonReport(
        lockStatus: DeviceLockGuard.LockStatus,
        shizuku: ShizukuBridgeState,
        config: EvoniConfig,
        tabs: List<TabLiveState>,
        logs: List<LogEntry>,
        metrics: EngineMetrics,
        maxLogs: Int = 1500
    ): String {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val root = JSONObject()
        root.put("reportFormat", "pixelstealth_diagnostic_v4")
        root.put("exportedAtUtc", isoFmt.format(Date()))

        root.put("device", JSONObject().apply {
            put("appVersion", BuildConfig.VERSION_NAME)
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("codename", Build.DEVICE)
            put("androidRelease", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            put("hardwareSeal", lockStatus.localBindingHash)
        })

        root.put("shizuku", JSONObject().apply {
            put("binderAlive", shizuku.binderAlive)
            put("permissionGranted", shizuku.permissionGranted)
            put("serviceBound", shizuku.serviceBound)
            put("shellVerified", shizuku.shellVerified)
            put("uid", shizuku.uid)
            put("serverVersion", shizuku.serverVersion)
            put("statusText", shizuku.statusText)
            put("lastVerifyOutput", shizuku.lastVerifyOutput)
        })

        root.put("configRedacted", JSONObject().apply {
            put("evoniIdSet", config.evoniId.isNotBlank())
            put("evoniPasswordSet", config.password.isNotBlank())
            put("host", config.host)
            put("port", config.port)
            put("protocol", config.protocol.name)
            put("sessionFormat", config.sessionFormat.name)
            put("geoMode", config.geoMode.name)
            put("tabCount", config.tabCount)
            put("clickChance", config.clickChance.toDouble())
            put("workflowMode", config.workflowMode)
            put("useOmniShizuku", config.useOmniShizuku)
            put("loopCycles", config.loopCycles)
            put("targetUrls", JSONArray(config.parsedUrls()))
        })

        val errorBreakdown = JSONObject()
        logs.filter { it.level == "ERROR" || it.level == "WARN" }
            .groupingBy { "${it.level}:${it.tag}" }
            .eachCount()
            .forEach { (k, v) -> errorBreakdown.put(k, v) }

        root.put("metrics", JSONObject().apply {
            put("totalCycles", metrics.totalCycles)
            put("totalRedirects", metrics.totalRedirects)
            put("ipLockedOk", metrics.ipLockedOk)
            put("ipDriftCount", metrics.ipDriftCount)
            put("deepCleanCount", metrics.deepCleanCount)
            put("nativeTouchCount", metrics.nativeTouchCount)
            put("errorCount", metrics.errorCount)
            put("warnCount", metrics.warnCount)
            put("errorBreakdown", errorBreakdown)
        })

        val tabsArr = JSONArray()
        tabs.forEach { t ->
            tabsArr.put(JSONObject().apply {
                put("tabIndex", t.tabIndex)
                put("cycleCount", t.cycleCount)
                put("status", t.status)
                put("detail", t.detail)
                put("sessionId", t.sessionId)
                put("exitIp", t.exitIp)
                put("ipLockStatus", t.ipLockStatus)
                put("country", t.countryCode)
                put("city", t.city)
                put("timezone", t.timezone)
                put("latencyMs", t.latencyMs)
                put("spoofedDevice", t.deviceName)
                put("currentUrl", t.currentUrl)
            })
        }
        root.put("tabs", tabsArr)

        // Export chronologically (oldest -> newest) for clean timeline decoding
        val logsArr = JSONArray()
        logs.take(maxLogs).reversed().forEach { e ->
            logsArr.put(JSONObject().apply {
                put("seq", e.seq)
                put("ts", e.tsIso)
                put("level", e.level)
                put("src", e.source)
                put("tag", e.tag)
                put("msg", e.message)
                if (e.details.isNotEmpty()) {
                    put("details", JSONObject(e.details))
                }
            })
        }
        root.put("logs", logsArr)
        return root.toString(2)
    }

    fun saveToDownloads(context: Context, jsonContent: String): Result<String> {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "pixelstealth_report_$stamp.json"
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PixelStealthPilot")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jsonContent.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("Cannot open output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Downloads/PixelStealthPilot/$filename"
        }
    }

    fun shareJsonFile(context: Context, jsonContent: String): Result<String> {
        return runCatching {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(dir, "pixelstealth_report_$stamp.json")
            outFile.writeText(jsonContent, Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "PixelStealth Pilot Diagnostic Report ($stamp)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Share Diagnostic JSON")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            outFile.name
        }
    }

    fun copyToClipboard(context: Context, jsonContent: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("PixelStealth Diagnostic JSON", jsonContent))
    }
}
