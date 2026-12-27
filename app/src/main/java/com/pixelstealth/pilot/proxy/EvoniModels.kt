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
    PASSWORD_SUFFIX("Evomi Locked"),
    USERNAME_SUFFIX("User Suffix"),
    CUSTOM("Custom")
}

data class EvoniConfig(
    val evoniId: String = "",
    val password: String = "",
    val host: String = "",
    val port: Int = 1000,
    val protocol: ProxyProtocol = ProxyProtocol.HTTP,
    val sessionFormat: SessionFormatMode = SessionFormatMode.PASSWORD_SUFFIX,
    val customTemplate: String = "{PASS}_country-{CC}_lockedsession-{SID}",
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
                // Evomi strict locked session: binds session to 1 fixed IP (never swaps mid-session)
                evoniId.trim() to "${password.trim()}_country-${ccUpper}_lockedsession-${sessionId}"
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
 * Generates strictly 8-character alphanumeric session IDs (t1xxxxxx) matching Evomi's 6-10 char spec.
 */
object SessionIdGenerator {
    private val rng = SecureRandom()
    private val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"

    fun next(tabIndex: Int): String {
        val sb = StringBuilder("t${tabIndex}")
        repeat(6) {
            sb.append(alphabet[rng.nextInt(alphabet.length)])
        }
        return sb.toString()
    }
}
