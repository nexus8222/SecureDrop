package com.securedrop.lan.security

import android.content.Context
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import com.securedrop.lan.util.TransferHistoryStore
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Unified App Lock supporting BOTH:
 * - Native Android 9+ BiometricPrompt (Fingerprint / Face on phones, API 28+ built-in)
 * - D-Pad-friendly 4–6 digit PIN Pad backed by salted PBKDF2-SHA256 inside AndroidKeyStore
 *   (works seamlessly on Android 9 TVs with a remote control!)
 * Plus 1-tap Panic Wipe destroying the hardware keystore master key and all secrets.
 */
class AppLockManager(
    private val context: Context,
    private val vault: VaultStore,
    private val historyStore: TransferHistoryStore,
) {
    fun isLockEnabled(): Boolean = !vault.getSecret(KEY_PIN_HASH).isNullOrBlank()

    fun setPin(pin: String) {
        val clean = pin.trim()
        require(clean.length in 4..6 && clean.all { it.isDigit() }) { "PIN must be 4 to 6 digits" }
        val salt = SecureCrypto.randomBytes(16)
        val hash = pbkdf2(clean, salt)
        vault.putSecret(KEY_PIN_HASH, "${SecureCrypto.b64UrlEncode(salt)}.${SecureCrypto.b64UrlEncode(hash)}")
    }

    fun verifyPin(pin: String): Boolean {
        val stored = vault.getSecret(KEY_PIN_HASH) ?: return true
        val parts = stored.split(".")
        if (parts.size != 2) return false
        return try {
            val salt = SecureCrypto.b64UrlDecode(parts[0])
            val expected = SecureCrypto.b64UrlDecode(parts[1])
            val actual = pbkdf2(pin.trim(), salt)
            MessageDigest.isEqual(expected, actual)
        } catch (_: Throwable) {
            false
        }
    }

    fun disableLock() {
        vault.removeSecret(KEY_PIN_HASH)
    }

    fun tryBiometricUnlock(
        activityContext: Context,
        onSuccess: () -> Unit,
        onFallbackToPin: () -> Unit,
    ) {
        try {
            val prompt = BiometricPrompt.Builder(activityContext)
                .setTitle("Unlock SecureDrop Vault")
                .setSubtitle("Verify your identity to access E2EE keys & LAN transfers")
                .setNegativeButton("Use PIN", activityContext.mainExecutor) { _, _ ->
                    onFallbackToPin()
                }
                .build()
            prompt.authenticate(
                CancellationSignal(),
                activityContext.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onSuccess()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        onFallbackToPin()
                    }
                },
            )
        } catch (_: Throwable) {
            onFallbackToPin()
        }
    }

    /**
     * Panic Wipe: permanently deletes AndroidKeyStore AES-256 master key, cookies, E2EE keys,
     * Ed25519 pins, TLS CA, transfer history, and temporary cache files.
     */
    fun panicWipe() {
        vault.panicWipeAll()
        historyStore.clear()
        try {
            context.cacheDir?.deleteRecursively()
        } catch (_: Throwable) {
        }
    }

    private fun pbkdf2(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 50_000, 256)
        val out = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return out
    }

    companion object {
        private const val KEY_PIN_HASH = "app_lock_pin_hash_v1"
    }
}
