package com.pixelstealth.pilot.security

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest

/**
 * Local-only Pixel 9 hardware lock (zero network/account checks).
 * 1) Verifies hardware is Google Pixel 9 family (tokay/caiman/komodo/comet/tegu).
 * 2) On first run on your Pixel 9, seals a local SHA-256 hardware binding in Android Keystore.
 */
object DeviceLockGuard {
    private val PIXEL_9_CODENAMES = setOf("tokay", "caiman", "komodo", "comet", "tegu")

    data class LockStatus(
        val allowed: Boolean,
        val deviceSummary: String,
        val reason: String,
        val localBindingHash: String
    )

    fun verify(context: Context): LockStatus {
        val mfg = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val device = Build.DEVICE.orEmpty().lowercase()
        val summary = "$mfg $model ($device · Android ${Build.VERSION.RELEASE} · arm64)"

        val isGoogle = mfg.equals("Google", ignoreCase = true)
        val isPixel9 = model.contains("Pixel 9", ignoreCase = true) || device in PIXEL_9_CODENAMES

        if (!isGoogle || !isPixel9) {
            return LockStatus(
                allowed = false,
                deviceSummary = summary,
                reason = "Blocked: This local build is locked strictly to Google Pixel 9.",
                localBindingHash = ""
            )
        }

        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        }.getOrDefault("")

        val rawSeed = listOf(mfg, model, device, Build.BOARD, Build.HARDWARE, androidId).joinToString("|")
        val currentHash = sha256(rawSeed).take(16)

        val vault = LocalVault(context)
        val savedHash = vault.getBoundHardwareHash()
        if (savedHash.isBlank()) {
            vault.setBoundHardwareHash(currentHash)
        } else if (savedHash != currentHash) {
            return LockStatus(
                allowed = false,
                deviceSummary = summary,
                reason = "Blocked: Hardware seal mismatch for this Pixel 9 install.",
                localBindingHash = currentHash
            )
        }

        return LockStatus(
            allowed = true,
            deviceSummary = summary,
            reason = "Pixel 9 Verified (Local Hardware Seal Active)",
            localBindingHash = currentHash
        )
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
