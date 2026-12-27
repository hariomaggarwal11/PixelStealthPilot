package com.pixelstealth.pilot.proxy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

data class VerifiedGeoInfo(
    val ip: String,
    val countryCode: String,
    val city: String,
    val region: String,
    val timezone: String,
    val lat: Double,
    val lon: Double,
    val latencyMs: Long
)

/**
 * Verifies the exact exit IP, country (strictly USA or Canada), city, and IANA timezone
 * through a specific tab's local proxy bridge port before any target website is opened.
 */
object GeoIpVerifier {
    private val ALLOWED_COUNTRIES = setOf("US", "CA")

    suspend fun verifyViaLocalProxy(
        localPort: Int,
        expectedCountry: String? = null
    ): Result<VerifiedGeoInfo> = withContext(Dispatchers.IO) {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localPort))
        val endpoints = listOf(
            "https://ipwho.is/",
            "http://ip-api.com/json/?fields=status,countryCode,regionName,city,lat,lon,timezone,query"
        )

        var lastError: Throwable? = null
        for (endpoint in endpoints) {
            try {
                val t0 = System.currentTimeMillis()
                val conn = (URL(endpoint).openConnection(proxy) as HttpURLConnection).apply {
                    connectTimeout = 14_000
                    readTimeout = 14_000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36")
                }
                val code = conn.responseCode
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val elapsed = System.currentTimeMillis() - t0
                if (code !in 200..299 || body.isBlank()) continue

                val json = JSONObject(body)
                val info = if (endpoint.contains("ipwho.is")) {
                    if (!json.optBoolean("success", true)) continue
                    val tzObj = json.optJSONObject("timezone")
                    VerifiedGeoInfo(
                        ip = json.optString("ip"),
                        countryCode = json.optString("country_code").uppercase(),
                        city = json.optString("city"),
                        region = json.optString("region"),
                        timezone = tzObj?.optString("id").orEmpty().ifBlank { defaultTzFor(json.optString("country_code")) },
                        lat = json.optDouble("latitude", 0.0),
                        lon = json.optDouble("longitude", 0.0),
                        latencyMs = elapsed
                    )
                } else {
                    if (json.optString("status") != "success") continue
                    VerifiedGeoInfo(
                        ip = json.optString("query"),
                        countryCode = json.optString("countryCode").uppercase(),
                        city = json.optString("city"),
                        region = json.optString("regionName"),
                        timezone = json.optString("timezone").ifBlank { defaultTzFor(json.optString("countryCode")) },
                        lat = json.optDouble("lat", 0.0),
                        lon = json.optDouble("lon", 0.0),
                        latencyMs = elapsed
                    )
                }

                if (info.ip.isBlank()) continue
                if (info.countryCode !in ALLOWED_COUNTRIES) {
                    return@withContext Result.failure(
                        IllegalStateException("Non-US/CA IP rejected: ${info.ip} (${info.countryCode})")
                    )
                }
                if (expectedCountry != null && !info.countryCode.equals(expectedCountry, ignoreCase = true)) {
                    return@withContext Result.failure(
                        IllegalStateException("Geo mismatch: wanted $expectedCountry, got ${info.countryCode} (${info.ip})")
                    )
                }
                return@withContext Result.success(info)
            } catch (e: Throwable) {
                lastError = e
            }
        }
        Result.failure(lastError ?: IllegalStateException("Proxy verification failed"))
    }

    private fun defaultTzFor(cc: String): String = when (cc.uppercase()) {
        "CA" -> "America/Toronto"
        else -> "America/New_York"
    }
}
