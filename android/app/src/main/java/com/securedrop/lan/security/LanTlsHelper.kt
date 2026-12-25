package com.securedrop.lan.security

import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Supports standard HTTPS certificates PLUS pinned SecureDrop Local LAN Root CA (`/api/tls/ca.crt`)
 * without ever weakening TLS verification globally for non-LAN hosts.
 */
object LanTlsHelper {

    fun configureTls(builder: OkHttpClient.Builder, pinnedCaPem: String?): OkHttpClient.Builder {
        if (pinnedCaPem.isNullOrBlank()) return builder
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val caCert = cf.generateCertificate(
                ByteArrayInputStream(pinnedCaPem.toByteArray(StandardCharsets.UTF_8))
            ) as X509Certificate

            // Combine default system truststore + pinned LAN CA
            val defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            defaultTmf.init(null as KeyStore?)
            val systemTm = defaultTmf.trustManagers.filterIsInstance<X509TrustManager>().first()

            val customKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("securedrop_lan_ca", caCert)
            }
            val customTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            customTmf.init(customKs)
            val customTm = customTmf.trustManagers.filterIsInstance<X509TrustManager>().first()

            val compositeTm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    systemTm.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try {
                        customTm.checkServerTrusted(chain, authType)
                    } catch (_: Exception) {
                        systemTm.checkServerTrusted(chain, authType)
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    systemTm.acceptedIssuers + customTm.acceptedIssuers
            }

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(compositeTm), null)
            }
            builder.sslSocketFactory(sslContext.socketFactory, compositeTm)
            builder.hostnameVerifier(HostnameVerifier { hostname, session ->
                val defaultOk = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                    .verify(hostname, session)
                if (defaultOk) true else SecureCrypto.isPrivateLanAddress(hostname)
            })
            builder
        } catch (_: Throwable) {
            builder
        }
    }

    fun caFingerprintSha256(pem: String): String? {
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(
                ByteArrayInputStream(pem.toByteArray(StandardCharsets.UTF_8))
            ) as X509Certificate
            SecureCrypto.sha256Hex(cert.encoded).uppercase().chunked(4).take(8).joinToString(":")
        } catch (_: Throwable) {
            null
        }
    }
}
