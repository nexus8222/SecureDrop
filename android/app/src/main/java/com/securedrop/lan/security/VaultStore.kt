package com.securedrop.lan.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM Encrypted Vault (API 28+ native).
 * Zero third-party crypto wrapper dependencies; encrypts session cookies, E2EE keys,
 * Ed25519 host fingerprints, and pinned TLS CA certificates strictly at rest.
 */
class VaultStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cachedKey: SecretKey? = null

    private fun getOrCreateMasterKey(): SecretKey {
        cachedKey?.let { return it }
        synchronized(this) {
            cachedKey?.let { return it }
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) {
                cachedKey = existing
                return existing
            }
            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGen.init(spec)
            val created = keyGen.generateKey()
            cachedKey = created
            return created
        }
    }

    fun putSecret(key: String, value: String) {
        try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ct.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
            val encoded = Base64.getEncoder().encodeToString(combined)
            prefs.edit().putString("enc_$key", encoded).apply()
        } catch (_: Throwable) {
            // Never silently store plaintext on keystore error
        }
    }

    fun getSecret(key: String): String? {
        val raw = prefs.getString("enc_$key", null) ?: return null
        return try {
            val combined = Base64.getDecoder().decode(raw)
            if (combined.size < 14) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen != 12 || combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ct = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    fun removeSecret(key: String) {
        prefs.edit().remove("enc_$key").apply()
    }

    fun putPlain(key: String, value: String) {
        prefs.edit().putString("cfg_$key", value).apply()
    }

    fun getPlain(key: String, default: String? = null): String? =
        prefs.getString("cfg_$key", default)

    fun putBool(key: String, value: Boolean) {
        prefs.edit().putBoolean("cfg_$key", value).apply()
    }

    fun getBool(key: String, default: Boolean): Boolean =
        prefs.getBoolean("cfg_$key", default)

    fun saveShareKey(token: String, rawKeyB64: String) {
        putSecret("e2ee_share_$token", rawKeyB64)
    }

    fun getShareKey(token: String): String? = getSecret("e2ee_share_$token")

    fun savePinnedHostFingerprint(hostKey: String, fingerprint: String, pubKeyB64: String) {
        putSecret("ed25519_pin_$hostKey", "$fingerprint|$pubKeyB64|${System.currentTimeMillis()}")
    }

    fun getPinnedHostFingerprint(hostKey: String): Triple<String, String, Long>? {
        val v = getSecret("ed25519_pin_$hostKey") ?: return null
        val parts = v.split("|")
        if (parts.size < 3) return null
        return Triple(parts[0], parts[1], parts[2].toLongOrNull() ?: 0L)
    }

    fun clearPinnedHostFingerprint(hostKey: String) {
        removeSecret("ed25519_pin_$hostKey")
    }

    fun listPinnedHostKeys(): List<String> =
        prefs.all.keys.filter { it.startsWith("enc_ed25519_pin_") }
            .map { it.removePrefix("enc_ed25519_pin_") }

    fun savePinnedCaPem(pem: String) {
        putSecret("pinned_lan_ca_pem", pem)
    }

    fun getPinnedCaPem(): String? = getSecret("pinned_lan_ca_pem")

    fun clearPinnedCaPem() {
        removeSecret("pinned_lan_ca_pem")
    }

    fun panicWipeAll() {
        cachedKey = null
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        } catch (_: Throwable) {
        }
        prefs.edit().clear().commit()
    }

    companion object {
        private const val PREFS_NAME = "securedrop_lan_vault_v3"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "securedrop_lan_master_aes256_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
