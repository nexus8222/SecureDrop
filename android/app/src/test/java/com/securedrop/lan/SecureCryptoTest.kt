package com.securedrop.lan

import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.QrTools
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class SecureCryptoTest {

    @Test
    fun shareChunkAesGcmRoundtripAndTamperRejection() {
        val key = SecureCrypto.generateAes256KeyB64()
        val plain = "SecureDrop LAN v3.1 Zero-Knowledge Payload!".repeat(500).toByteArray(StandardCharsets.UTF_8)
        val enc = SecureCrypto.encryptChunkAesGcm(key, plain)
        assertEquals(plain.size + 12 + 16, enc.payload.size)
        assertEquals(SecureCrypto.sha256Hex(plain), enc.plainSha256)
        assertEquals(SecureCrypto.sha256Hex(enc.payload), enc.cipherSha256)

        val dec = SecureCrypto.decryptChunkAesGcm(key, enc.payload)
        assertArrayEquals(plain, dec)

        // Tampering a single ciphertext byte must fail GCM authentication
        val tampered = enc.payload.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        var threw = false
        try {
            SecureCrypto.decryptChunkAesGcm(key, tampered)
        } catch (_: Throwable) {
            threw = true
        }
        assertTrue("GCM must reject tampered ciphertext", threw)
    }

    @Test
    fun dmE2eeWireFormatCompatibleWithWeb() {
        val secret = "SuperSecretLANPassphrase!2026"
        val msg = "Hello Android TV & Laptop 🚀"
        val wire = SecureCrypto.encryptDmE2EE(msg, secret)
        assertTrue(wire.startsWith("e2ee:"))
        assertEquals(3, wire.removePrefix("e2ee:").split(".").size)
        assertEquals(msg, SecureCrypto.decryptDmE2EE(wire, secret))
        assertTrue(SecureCrypto.decryptDmE2EE(wire, "wrong-key").contains("Unable to Decrypt"))
        assertTrue(SecureCrypto.decryptDmE2EE(wire, "").contains("Enter Shared Key"))
    }

    @Test
    fun quickCasIdMatchesWebFormulaSmallAndLarge() {
        // Small file (<= 1 MB): head || ":size:"
        val small = "hello-cas-world".toByteArray(StandardCharsets.UTF_8)
        val casSmall = SecureCrypto.computeQuickCasId(
            fileSize = small.size.toLong(),
            openHeadStream = { ByteArrayInputStream(small) },
            openTailStream = { ByteArrayInputStream(ByteArray(0)) },
        )
        val expectedSmall = MessageDigest.getInstance("SHA-256").run {
            update(small)
            update(":${small.size}:".toByteArray(StandardCharsets.UTF_8))
            SecureCrypto.bytesToHex(digest())
        }
        assertEquals(expectedSmall, casSmall)

        // Large file (> 1 MB): head(1MB) || ":size:" || tail(1MB)
        val large = ByteArray(2 * 1024 * 1024 + 123) { (it % 251).toByte() }
        val casLarge = SecureCrypto.computeQuickCasId(
            fileSize = large.size.toLong(),
            openHeadStream = { ByteArrayInputStream(large) },
            openTailStream = { skip -> ByteArrayInputStream(large, skip.toInt(), large.size - skip.toInt()) },
        )
        val expectedLarge = MessageDigest.getInstance("SHA-256").run {
            update(large, 0, 1024 * 1024)
            update(":${large.size}:".toByteArray(StandardCharsets.UTF_8))
            update(large, large.size - 1024 * 1024, 1024 * 1024)
            SecureCrypto.bytesToHex(digest())
        }
        assertEquals(expectedLarge, casLarge)
    }

    @Test
    fun privateLanSsrfGuardAndUrlKeyExtraction() {
        assertTrue(SecureCrypto.isPrivateLanAddress("10.212.206.54"))
        assertTrue(SecureCrypto.isPrivateLanAddress("192.168.1.42"))
        assertTrue(SecureCrypto.isPrivateLanAddress("172.16.0.5"))
        assertTrue(SecureCrypto.isPrivateLanAddress("127.0.0.1"))
        assertFalse(SecureCrypto.isPrivateLanAddress("8.8.8.8"))
        assertFalse(SecureCrypto.isPrivateLanAddress("1.1.1.1"))

        val (tok, key) = SecureCrypto.extractShareKeyFromInput("http://10.212.206.54:8000/share/shr_abc123#key=MyKey_99")
        assertEquals("shr_abc123", tok)
        assertEquals("MyKey_99", key)

        assertEquals("safe_file.mkv", DeviceProfile.sanitizeFileName("../../etc/safe_file.mkv"))
    }

    @Test
    fun qrCodeMatrixAndWifiQrParserWork() {
        val matrix = QrTools.encodeQrMatrix("http://10.71.226.54:8088?pin=4821", 41)
        assertNotNull("QR matrix must encode cleanly", matrix)
        assertTrue(matrix!!.width >= 21)

        val wifi = QrTools.parseWifiQr("WIFI:T:WPA;S:SecureDrop-5G;P:SuperSecret99;;")
        assertNotNull(wifi)
        assertEquals("SecureDrop-5G", wifi!!.ssid)
        assertEquals("SuperSecret99", wifi.password)
        assertNull(QrTools.parseWifiQr("http://192.168.1.5:8000"))
    }
}
