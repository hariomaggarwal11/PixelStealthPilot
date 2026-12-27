package com.pixelstealth.pilot.spoof

import android.content.Context
import android.webkit.WebSettings
import androidx.webkit.WebViewCompat
import org.json.JSONObject
import java.security.SecureRandom

data class SpoofDeviceProfile(
    val id: String,
    val displayName: String,
    val model: String,
    val manufacturer: String,
    val androidVersion: String,
    val chromeVersion: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val dpr: Double,
    val cpuCores: Int,
    val memoryGb: Int,
    val gpuVendor: String,
    val gpuRenderer: String
) {
    val chromeMajor: String get() = chromeVersion.substringBefore('.')

    val userAgent: String
        get() = "Mozilla/5.0 (Linux; Android $androidVersion; $model) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVersion Mobile Safari/537.36"

    /**
     * Dynamically aligns the spoofed profile's Chrome version with the device's real installed
     * WebView Chromium engine so UA, JS userAgentData, HTTP Sec-CH-UA, and TLS/JA4 match 100%.
     */
    fun withSyncedChromeVersion(realVersion: String?): SpoofDeviceProfile {
        val raw = realVersion?.trim().orEmpty()
        val exact = Regex("""\d+\.\d+\.\d+\.\d+""").find(raw)?.value
        return if (exact != null) copy(chromeVersion = exact) else this
    }

    fun toJson(): String = JSONObject().apply {
        put("id", id)
        put("displayName", displayName)
        put("model", model)
        put("manufacturer", manufacturer)
        put("androidVersion", androidVersion)
        put("chromeVersion", chromeVersion)
        put("screenWidth", screenWidth)
        put("screenHeight", screenHeight)
        put("dpr", dpr)
        put("cpuCores", cpuCores)
        put("memoryGb", memoryGb)
        put("gpuVendor", gpuVendor)
        put("gpuRenderer", gpuRenderer)
    }.toString()

    companion object {
        fun fromJson(raw: String): SpoofDeviceProfile {
            val j = JSONObject(raw)
            return SpoofDeviceProfile(
                id = j.optString("id", "pixel9"),
                displayName = j.optString("displayName", "Pixel 9"),
                model = j.optString("model", "Pixel 9"),
                manufacturer = j.optString("manufacturer", "Google"),
                androidVersion = j.optString("androidVersion", "15"),
                chromeVersion = j.optString("chromeVersion", "134.0.6998.135"),
                screenWidth = j.optInt("screenWidth", 412),
                screenHeight = j.optInt("screenHeight", 915),
                dpr = j.optDouble("dpr", 2.625),
                cpuCores = j.optInt("cpuCores", 8),
                memoryGb = j.optInt("memoryGb", 8),
                gpuVendor = j.optString("gpuVendor", "ARM"),
                gpuRenderer = j.optString("gpuRenderer", "Mali-G715")
            )
        }
    }
}

object DeviceSpoofDatabase {
    private val rng = SecureRandom()

    val profiles: List<SpoofDeviceProfile> = listOf(
        SpoofDeviceProfile("s25u_us", "Galaxy S25 Ultra", "SM-S938U", "Samsung", "15", "134.0.6998.135", 412, 915, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 830"),
        SpoofDeviceProfile("s25p_us", "Galaxy S25+", "SM-S936U", "Samsung", "15", "134.0.6998.108", 412, 915, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 830"),
        SpoofDeviceProfile("s25_us", "Galaxy S25", "SM-S931U", "Samsung", "15", "133.0.6943.137", 360, 780, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 830"),
        SpoofDeviceProfile("s24u_us", "Galaxy S24 Ultra", "SM-S928U", "Samsung", "15", "134.0.6998.95", 412, 915, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 750"),
        SpoofDeviceProfile("s24p_us", "Galaxy S24+", "SM-S926U", "Samsung", "15", "133.0.6943.121", 412, 915, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 750"),
        SpoofDeviceProfile("s24_us", "Galaxy S24", "SM-S921U", "Samsung", "14", "133.0.6943.89", 360, 780, 3.0, 8, 8, "Qualcomm", "Adreno (TM) 750"),
        SpoofDeviceProfile("s23u_us", "Galaxy S23 Ultra", "SM-S918U", "Samsung", "14", "132.0.6834.163", 412, 915, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 740"),
        SpoofDeviceProfile("s23_us", "Galaxy S23", "SM-S911U", "Samsung", "14", "132.0.6834.122", 360, 780, 3.0, 8, 8, "Qualcomm", "Adreno (TM) 740"),
        SpoofDeviceProfile("a56_us", "Galaxy A56 5G", "SM-A566U", "Samsung", "15", "134.0.6998.135", 384, 854, 2.8125, 8, 8, "ARM", "Mali-G720"),
        SpoofDeviceProfile("a36_us", "Galaxy A36 5G", "SM-A366U", "Samsung", "15", "133.0.6943.137", 384, 854, 2.8125, 8, 6, "Qualcomm", "Adreno (TM) 710"),
        SpoofDeviceProfile("a55_ca", "Galaxy A55 5G", "SM-A556W", "Samsung", "14", "132.0.6834.163", 384, 854, 2.8125, 8, 8, "ARM", "Mali-G68"),
        SpoofDeviceProfile("zfold7", "Galaxy Z Fold7", "SM-F966U", "Samsung", "15", "134.0.6998.135", 384, 882, 2.625, 8, 12, "Qualcomm", "Adreno (TM) 830"),
        SpoofDeviceProfile("zflip6", "Galaxy Z Flip6", "SM-F741U", "Samsung", "15", "133.0.6943.137", 412, 915, 2.625, 8, 12, "Qualcomm", "Adreno (TM) 750"),
        SpoofDeviceProfile("px10p", "Pixel 10 Pro", "Pixel 10 Pro", "Google", "16", "134.0.6998.135", 412, 915, 3.0, 8, 12, "ARM", "Mali-G925-Immortalis"),
        SpoofDeviceProfile("px10", "Pixel 10", "Pixel 10", "Google", "16", "134.0.6998.108", 412, 915, 2.625, 8, 12, "ARM", "Mali-G725-Immortalis"),
        SpoofDeviceProfile("px9pxl", "Pixel 9 Pro XL", "Pixel 9 Pro XL", "Google", "15", "134.0.6998.135", 412, 915, 3.0, 8, 16, "ARM", "Mali-G715"),
        SpoofDeviceProfile("px9p", "Pixel 9 Pro", "Pixel 9 Pro", "Google", "15", "133.0.6943.137", 412, 915, 3.0, 8, 16, "ARM", "Mali-G715"),
        SpoofDeviceProfile("px9", "Pixel 9", "Pixel 9", "Google", "15", "134.0.6998.95", 412, 915, 2.625, 8, 12, "ARM", "Mali-G715"),
        SpoofDeviceProfile("px9a", "Pixel 9a", "Pixel 9a", "Google", "15", "133.0.6943.121", 412, 915, 2.625, 8, 8, "ARM", "Mali-G715"),
        SpoofDeviceProfile("px8p", "Pixel 8 Pro", "Pixel 8 Pro", "Google", "15", "133.0.6943.89", 412, 915, 3.0, 8, 12, "ARM", "Mali-G715-Immortalis"),
        SpoofDeviceProfile("px8", "Pixel 8", "Pixel 8", "Google", "15", "132.0.6834.163", 412, 915, 2.625, 8, 8, "ARM", "Mali-G715-Immortalis"),
        SpoofDeviceProfile("px8a", "Pixel 8a", "Pixel 8a", "Google", "14", "132.0.6834.122", 412, 915, 2.625, 8, 8, "ARM", "Mali-G715"),
        SpoofDeviceProfile("op13r", "OnePlus 13R", "CPH2647", "OnePlus", "15", "134.0.6998.135", 412, 915, 3.0, 8, 12, "Qualcomm", "Adreno (TM) 750"),
        SpoofDeviceProfile("moto_e50p", "Motorola Edge 50 Pro", "motorola edge 50 pro", "motorola", "14", "133.0.6943.137", 412, 915, 2.625, 8, 12, "Qualcomm", "Adreno (TM) 720"),
        SpoofDeviceProfile("moto_r50u", "Motorola Razr 50 Ultra", "motorola razr 50 ultra", "motorola", "14", "133.0.6943.121", 412, 915, 2.625, 8, 12, "Qualcomm", "Adreno (TM) 735"),
        SpoofDeviceProfile("xperia1vi", "Sony Xperia 1 VI", "XQ-EC72", "Sony", "15", "134.0.6998.95", 384, 854, 2.8125, 8, 12, "Qualcomm", "Adreno (TM) 750")
    )

    fun pickRandomExcluding(excludedIds: Set<String>): SpoofDeviceProfile {
        val pool = profiles.filterNot { it.id in excludedIds }.ifEmpty { profiles }
        return pool[rng.nextInt(pool.size)]
    }

    fun detectInstalledWebViewChromeVersion(context: Context): String? {
        val pkgVer = runCatching {
            WebViewCompat.getCurrentWebViewPackage(context)?.versionName
        }.getOrNull()
        val fromPkg = pkgVer?.let { Regex("""\d+\.\d+\.\d+\.\d+""").find(it)?.value }
        if (fromPkg != null) return fromPkg

        val defaultUa = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull().orEmpty()
        return Regex("""Chrome/(\d+\.\d+\.\d+\.\d+)""").find(defaultUa)?.groupValues?.getOrNull(1)
    }
}
