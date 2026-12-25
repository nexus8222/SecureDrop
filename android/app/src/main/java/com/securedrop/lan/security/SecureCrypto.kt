package com.securedrop.lan.security

import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedChunk(
    val payload: ByteArray, // 12-byte IV || ciphertext || 16-byte GCM tag
    val nonceB64: String,
    val plainSha256: String,
    val cipherSha256: String,
)

/**
 * Pure JVM/Android API 28+ Cryptographic Suite — 100% wire-compatible with
 * SecureDrop Web (`frontend/src/crypto.ts`, `frontend/src/e2ee.ts`) and Python v3 backend.
 */
object SecureCrypto {
    private val rng = SecureRandom()
    private val b64UrlEnc = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDec = Base64.getUrlDecoder()

    fun b64UrlEncode(bytes: ByteArray): String = b64UrlEnc.encodeToString(bytes)

    fun b64UrlDecode(str: String): ByteArray {
        val clean = str.trim()
        return b64UrlDec.decode(clean)
    }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }

    fun sha256Bytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, offset, length)
        return md.digest()
    }

    fun sha256Hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String =
        bytesToHex(sha256Bytes(bytes, offset, length))

    fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    // -------------------------------------------------------------------------
    // 1. Zero-Knowledge File Share E2EE (Wire-compatible with crypto.ts)
    // -------------------------------------------------------------------------

    fun generateAes256KeyB64(): String = b64UrlEncode(randomBytes(32))

    fun encryptChunkAesGcm(rawKeyB64: String, plain: ByteArray, length: Int = plain.size): EncryptedChunk {
        val keyBytes = b64UrlDecode(rawKeyB64)
        require(keyBytes.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = randomBytes(12)
        val plainSha = sha256Hex(plain, 0, length)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain, 0, length)
        val payload = ByteArray(12 + ct.size)
        System.arraycopy(iv, 0, payload, 0, 12)
        System.arraycopy(ct, 0, payload, 12, ct.size)
        val cipherSha = sha256Hex(payload)
        return EncryptedChunk(
            payload = payload,
            nonceB64 = b64UrlEncode(iv),
            plainSha256 = plainSha,
            cipherSha256 = cipherSha,
        )
    }

    fun decryptChunkAesGcm(rawKeyB64: String, payload: ByteArray): ByteArray {
        require(payload.size >= 28) { "Encrypted chunk too short" }
        val keyBytes = b64UrlDecode(rawKeyB64)
        require(keyBytes.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = payload.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(payload, 12, payload.size - 12)
    }

    // -------------------------------------------------------------------------
    // 2. DM E2EE (`e2ee:<salt>.<iv>.<ct>` — Wire-compatible with e2ee.ts)
    // -------------------------------------------------------------------------

    private fun deriveDmKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 60_000, 256)
        val encoded = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(encoded, "AES")
    }

    fun encryptDmE2EE(plaintext: String, passphrase: String): String {
        if (passphrase.isEmpty()) return plaintext
        val salt = randomBytes(12)
        val iv = randomBytes(12)
        val key = deriveDmKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return "e2ee:${b64UrlEncode(salt)}.${b64UrlEncode(iv)}.${b64UrlEncode(ct)}"
    }

    fun decryptDmE2EE(payload: String, passphrase: String): String {
        if (!payload.startsWith("e2ee:")) return payload
        if (passphrase.isEmpty()) return "[Encrypted Message — Enter Shared Key]"
        return try {
            val parts = payload.removePrefix("e2ee:").split(".")
            if (parts.size != 3) return "[Malformed Encrypted Message]"
            val salt = b64UrlDecode(parts[0])
            val iv = b64UrlDecode(parts[1])
            val ct = b64UrlDecode(parts[2])
            val key = deriveDmKey(passphrase, salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        } catch (_: Throwable) {
            "[Unable to Decrypt — Wrong Key]"
        }
    }

    // -------------------------------------------------------------------------
    // 3. Quick CAS Fingerprint (Byte-for-byte compatible with e2ee.ts!)
    // SHA-256(head(min(1MB, size)) || ":<size>:" || tail(min(1MB, size) if size > 1MB))
    // -------------------------------------------------------------------------

    fun computeQuickCasId(
        fileSize: Long,
        openHeadStream: () -> InputStream,
        openTailStream: (skipOffset: Long) -> InputStream,
    ): String {
        val sampleSize = 1024 * 1024
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)

        // Head up to 1 MB
        var headRem = minOf(sampleSize.toLong(), fileSize)
        openHeadStream().use { ins ->
            while (headRem > 0L) {
                val n = ins.read(buf, 0, minOf(buf.size.toLong(), headRem).toInt())
                if (n <= 0) break
                md.update(buf, 0, n)
                headRem -= n
            }
        }

        // Size separator
        md.update(":$fileSize:".toByteArray(StandardCharsets.UTF_8))

        // Tail up to 1 MB when fileSize > 1 MB
        if (fileSize > sampleSize.toLong()) {
            val tailLen = minOf(sampleSize.toLong(), fileSize)
            val skipOffset = fileSize - tailLen
            var tailRem = tailLen
            openTailStream(skipOffset).use { ins ->
                while (tailRem > 0L) {
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), tailRem).toInt())
                    if (n <= 0) break
                    md.update(buf, 0, n)
                    tailRem -= n
                }
            }
        }
        return bytesToHex(md.digest())
    }

    // -------------------------------------------------------------------------
    // 4. Private LAN SSRF Safety Check
    // -------------------------------------------------------------------------

    fun isPrivateLanAddress(host: String): Boolean {
        val clean = host.trim().lowercase()
        if (clean == "localhost" || clean == "127.0.0.1" || clean.endsWith(".local")) return true
        return try {
            val addr = InetAddress.getByName(clean)
            if (addr is Inet4Address) {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                b0 == 10 ||
                    (b0 == 172 && b1 in 16..31) ||
                    (b0 == 192 && b1 == 168) ||
                    (b0 == 169 && b1 == 254) ||
                    b0 == 127
            } else {
                addr.isSiteLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun extractShareKeyFromInput(input: String): Pair<String, String?> {
        val trimmed = input.trim()
        val keyRegex = Regex("[#&?]key=([A-Za-z0-9_-]+)")
        val key = keyRegex.find(trimmed)?.groupValues?.getOrNull(1)
        val tokenRegex = Regex("/share/([A-Za-z0-9_-]+)")
        val token = tokenRegex.find(trimmed)?.groupValues?.getOrNull(1)
            ?: trimmed.substringBefore("#").substringBefore("?")
        return token to key
    }
}
