package com.pixelstealth.pilot.proxy

import java.security.SecureRandom

enum class ProxyProtocol {
    HTTP,
    SOCKS5
}

enum class GeoRegionMode(val label: String) {
    US_ONLY("USA Only"),
    CA_ONLY("Canada Only"),
    US_AND_CA("USA + CA Mix")
}

enum class SessionFormatMode(val label: String) {
    PASSWORD_SUFFIX("Evomi Hard"),
    NORMAL_STICKY("Evomi Normal"),
    USERNAME_SUFFIX("User Suffix"),
    CUSTOM("Custom")
}

data class EvoniConfig(
    val evoniId: String = "",
    val password: String = "",
    val host: String = "",
    val port: Int = 1002,
    val protocol: ProxyProtocol = ProxyProtocol.SOCKS5,
    val sessionFormat: SessionFormatMode = SessionFormatMode.PASSWORD_SUFFIX,
    val customTemplate: String = "{PASS}_country-{CC}_hardsession-{SID}",
    val geoMode: GeoRegionMode = GeoRegionMode.US_AND_CA,
    val targetUrls: String = "https://www.figmentdesk.cv",
    val tabCount: Int = 2,
    val dwellMinSec: Int = 14,
    val dwellMaxSec: Int = 26,
    val clickChance: Float = 0.90f,
    val workflowMode: String = "AUTO_6_PERSONA",
    val customJs: String = "",
    val useOmniShizuku: Boolean = true,
    val loopCycles: Boolean = true
) {
    fun pickCountryForTab(tabIndex: Int): String = when (geoMode) {
        GeoRegionMode.US_ONLY -> "US"
        GeoRegionMode.CA_ONLY -> "CA"
        GeoRegionMode.US_AND_CA -> if ((tabIndex + SecureRandom().nextInt(2)) % 2 == 0) "US" else "CA"
    }

    fun buildSessionCredentials(countryCode: String, sessionId: String): Pair<String, String> {
        val ccUpper = countryCode.uppercase()
        val ccLower = countryCode.lowercase()
        return when (sessionFormat) {
            SessionFormatMode.PASSWORD_SUFFIX -> {
                // Evomi Core Residential Sticky Hard Session: PASSWORD_country-US_hardsession-9CHAR (no _lifetime-)
                evoniId.trim() to "${password.trim()}_country-${ccUpper}_hardsession-${sessionId}"
            }
            SessionFormatMode.NORMAL_STICKY -> {
                // Evomi Core Residential Normal Sticky Session: PASSWORD_country-US_session-9CHAR_lifetime-25
                evoniId.trim() to "${password.trim()}_country-${ccUpper}_session-${sessionId}_lifetime-25"
            }
            SessionFormatMode.USERNAME_SUFFIX -> {
                "${evoniId.trim()}-country-${ccLower}-session-${sessionId}" to password.trim()
            }
            SessionFormatMode.CUSTOM -> {
                val tpl = customTemplate.trim()
                val replaced = tpl
                    .replace("{USER}", evoniId.trim())
                    .replace("{PASS}", password.trim())
                    .replace("{CC}", ccUpper)
                    .replace("{cc}", ccLower)
                    .replace("{SID}", sessionId)
                if (tpl.contains("{USER}")) {
                    replaced to password.trim()
                } else {
                    evoniId.trim() to replaced
                }
            }
        }
    }

    fun parsedUrls(): List<String> = targetUrls
        .split(",", "\n", ";")
        .map { it.trim() }
        .filter { it.startsWith("http://") || it.startsWith("https://") }
        .ifEmpty { listOf("https://www.figmentdesk.cv") }
}

data class TabProxyAssignment(
    val tabIndex: Int,
    val localPort: Int,
    val sessionId: String,
    val requestedCountry: String,
    val verifiedIp: String,
    val verifiedCountry: String,
    val city: String,
    val region: String,
    val timezone: String,
    val lat: Double,
    val lon: Double,
    val latencyMs: Long
)

/**
 * Generates strictly 9-character UPPERCASE alphanumeric session IDs (e.g. T1A9K3M7P)
 * matching Evomi's Core Residential Hard/Normal Sticky spec (e.g. 4S9K030GP / 9B8P97HY7).
 */
object SessionIdGenerator {
    private val rng = SecureRandom()
    private val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun next(tabIndex: Int): String {
        val safeIdx = tabIndex.coerceIn(0, 9)
        val sb = StringBuilder("T$safeIdx")
        repeat(7) {
            sb.append(alphabet[rng.nextInt(alphabet.length)])
        }
        return sb.toString()
    }
}
