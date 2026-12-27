package com.pixelstealth.pilot.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.pixelstealth.pilot.proxy.EvoniConfig
import com.pixelstealth.pilot.proxy.GeoRegionMode
import com.pixelstealth.pilot.proxy.ProxyProtocol
import com.pixelstealth.pilot.proxy.SessionFormatMode
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local-only AES-256-GCM storage backed by Pixel 9 Android Keystore (Titan M2 / TEE).
 * No account, no cloud sync, no telemetry.
 */
class LocalVault(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("psp_local_vault_v1", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_ALIAS = "psp_pixel9_aes256_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + enc.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(enc, 0, combined, iv.size, enc.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun decrypt(encoded: String): String {
        if (encoded.isEmpty()) return ""
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size <= 12) return ""
            val iv = raw.copyOfRange(0, 12)
            val data = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun getBoundHardwareHash(): String = prefs.getString("hw_seal", "").orEmpty()
    fun setBoundHardwareHash(hash: String) {
        prefs.edit().putString("hw_seal", hash).apply()
    }

    fun saveConfig(cfg: EvoniConfig) {
        prefs.edit()
            .putString("evoni_id", encrypt(cfg.evoniId))
            .putString("evoni_pass", encrypt(cfg.password))
            .putString("evoni_host", cfg.host)
            .putInt("evoni_port", cfg.port)
            .putString("evoni_proto", cfg.protocol.name)
            .putString("evoni_fmt", cfg.sessionFormat.name)
            .putString("evoni_custom_tpl", cfg.customTemplate)
            .putString("geo_mode", cfg.geoMode.name)
            .putString("target_urls", cfg.targetUrls)
            .putInt("tab_count", cfg.tabCount.coerceIn(1, 4))
            .putInt("dwell_min", cfg.dwellMinSec)
            .putInt("dwell_max", cfg.dwellMaxSec)
            .putFloat("click_chance", cfg.clickChance)
            .putString("workflow_mode", cfg.workflowMode)
            .putString("custom_js", cfg.customJs)
            .putBoolean("use_shizuku", cfg.useOmniShizuku)
            .putBoolean("loop_cycles", cfg.loopCycles)
            .apply()
    }

    fun loadConfig(): EvoniConfig {
        val proto = runCatching {
            ProxyProtocol.valueOf(prefs.getString("evoni_proto", ProxyProtocol.HTTP.name)!!)
        }.getOrDefault(ProxyProtocol.HTTP)
        val fmt = runCatching {
            SessionFormatMode.valueOf(prefs.getString("evoni_fmt", SessionFormatMode.PASSWORD_SUFFIX.name)!!)
        }.getOrDefault(SessionFormatMode.PASSWORD_SUFFIX)
        val geo = runCatching {
            GeoRegionMode.valueOf(prefs.getString("geo_mode", GeoRegionMode.US_AND_CA.name)!!)
        }.getOrDefault(GeoRegionMode.US_AND_CA)

        return EvoniConfig(
            evoniId = decrypt(prefs.getString("evoni_id", "").orEmpty()),
            password = decrypt(prefs.getString("evoni_pass", "").orEmpty()),
            host = prefs.getString("evoni_host", "").orEmpty(),
            port = prefs.getInt("evoni_port", 1000),
            protocol = proto,
            sessionFormat = fmt,
            customTemplate = prefs.getString("evoni_custom_tpl", "{PASS}_country-{CC}_session-{SID}_lifetime-30").orEmpty(),
            geoMode = geo,
            targetUrls = prefs.getString("target_urls", "https://www.figmentdesk.cv").orEmpty(),
            tabCount = prefs.getInt("tab_count", 2).coerceIn(1, 4),
            dwellMinSec = prefs.getInt("dwell_min", 14),
            dwellMaxSec = prefs.getInt("dwell_max", 26),
            clickChance = prefs.getFloat("click_chance", 0.90f),
            workflowMode = prefs.getString("workflow_mode", "AUTO_6_PERSONA").orEmpty(),
            customJs = prefs.getString("custom_js", "").orEmpty(),
            useOmniShizuku = prefs.getBoolean("use_shizuku", true),
            loopCycles = prefs.getBoolean("loop_cycles", true)
        )
    }
}
