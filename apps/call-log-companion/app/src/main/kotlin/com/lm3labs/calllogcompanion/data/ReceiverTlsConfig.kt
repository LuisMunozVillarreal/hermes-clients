package com.lm3labs.calllogcompanion.data

import android.content.Context
import com.lm3labs.calllogcompanion.R
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

data class ReceiverTlsConfig(
    val socketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
)

fun buildReceiverTlsConfig(context: Context): ReceiverTlsConfig {
    val certificate = context.resources.openRawResource(R.raw.call_log_receiver_ca).use { input ->
        CertificateFactory.getInstance("X.509").generateCertificate(input)
    }
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("call-log-receiver-ca", certificate)
    }
    val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore)
    }
    val trustManager = trustManagerFactory.trustManagers
        .filterIsInstance<X509TrustManager>()
        .single()
    val sslContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(trustManager), null)
    }
    return ReceiverTlsConfig(sslContext.socketFactory, trustManager)
}
