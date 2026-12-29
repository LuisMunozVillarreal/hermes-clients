package com.lm3labs.hermesbridge.conversations

import android.content.Context
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.CertificateException
import java.security.cert.PKIXReason
import java.security.cert.X509Certificate
import java.security.interfaces.ECKey
import java.security.interfaces.RSAKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509TrustManager
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.toByteString

internal class TrustOffer(val server: String, val fingerprint: String) : IOException()
internal class CertificateChanged : IOException()

private val HttpUrl.server: String get() {
    val name = if (':' in host) "[$host]" else host
    return "https://$name:$port"
}

private fun X509Certificate.fingerprint() = encoded.toByteString().sha256().hex()
    .uppercase().chunked(2).joinToString(":")

/** Only Hermes Clients conversations use this store. Receiver TLS and the platform trust store are independent. */
internal class ClientsTrust(context: Context) {
    private val pins = context.getSharedPreferences("bridge_leaf_trust", Context.MODE_PRIVATE)
    val saved get() = pins.all.map { TrustOffer(it.key, it.value as String) }

    fun accept(offer: TrustOffer) {
        check(!pins.contains(offer.server))
        pins.edit().putString(offer.server, offer.fingerprint).apply()
    }

    fun revoke(server: String) = pins.edit().remove(server).apply()
    fun clear() = pins.edit().clear().apply()

    fun client(url: HttpUrl, default: OkHttpClient = OkHttpClient(), discover: Boolean = false): OkHttpClient {
        if (!url.isHttps) return default
        val server = url.server
        val pin = pins.getString(server, null)
        val builder = default.newBuilder().addNetworkInterceptor { chain ->
            // Recheck even on pooled connections, including a client created before approval or revocation.
            val target = chain.request().url
            if (!target.isHttps || target.server != server || pins.getString(server, null) != pin) throw IOException()
            chain.proceed(chain.request())
        }
        if (pin != null) {
            val manager = LeafManager(default.x509TrustManager!!, pin)
            builder.useManager(manager).addInterceptor { chain ->
                try { chain.proceed(chain.request()) } catch (error: IOException) {
                    if (error.causes().any { it is DifferentLeaf }) throw CertificateChanged()
                    throw error
                }
            }
        } else if (discover) {
            // Keep the normal handshake untouched. Only a missing issuer on the initial hello
            // warrants a fresh, credential-free TLS inspection, never a replay of the request.
            builder.addInterceptor { chain ->
                try { chain.proceed(chain.request()) } catch (error: SSLHandshakeException) {
                    if (chain.request().url.encodedPath == WorkspacePolicy.API_PATH + "/hello" &&
                        error.unknownIssuer() && !chain.call().isCanceled()) inspect(url, default)
                    throw error
                }
            }
        }
        return builder.build()
    }

    private fun inspect(url: HttpUrl, default: OkHttpClient) {
        val manager = LeafManager(default.x509TrustManager!!, null)
        // OkHttp verifies the SAN and TLS proof of possession before network interceptors run.
        // Stop before writing even an unauthenticated HTTP request.
        val probe = OkHttpClient.Builder().useManager(manager).retryOnConnectionFailure(false)
            .addNetworkInterceptor { throw TrustOffer(url.server, requireNotNull(manager.observed)) }.build()
        probe.newCall(Request.Builder().url(url).build()).execute().close()
    }
}

private fun Throwable.causes() = generateSequence(this) { it.cause }.take(12)
private fun Throwable.unknownIssuer() = causes().any {
    it is CertPathValidatorException && (it.reason == PKIXReason.NO_TRUST_ANCHOR ||
        (it.reason == CertPathValidatorException.BasicReason.UNSPECIFIED &&
            it.message == "Trust anchor for certification path not found."))
}

private fun OkHttpClient.Builder.useManager(manager: LeafManager): OkHttpClient.Builder {
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
    return sslSocketFactory(tls.socketFactory, manager)
}

private class DifferentLeaf : CertificateException()

private class LeafManager(private val platform: X509TrustManager, private val pin: String?) : X509TrustManager {
    var observed: String? = null
        private set

    override fun getAcceptedIssuers() = platform.acceptedIssuers
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        platform.checkClientTrusted(chain, authType)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        val fingerprint = leaf.fingerprint()
        if (pin != null && fingerprint != pin) throw DifferentLeaf()
        try {
            platform.checkServerTrusted(chain, authType)
        } catch (error: CertificateException) {
            if (!error.unknownIssuer()) throw error
            try { validatePrivateChain(chain) } catch (_: GeneralSecurityException) { throw error }
            observed = fingerprint
            return
        }
        // An inspection must not offer trust if the peer changed to a publicly trusted certificate.
        if (pin == null) throw CertificateException()
    }
}

private fun validatePrivateChain(chain: Array<X509Certificate>) {
    val leaf = chain.first()
    if (leaf.basicConstraints >= 0 || leaf.keyUsage?.getOrNull(0) == false ||
        leaf.extendedKeyUsage?.none { it == "1.3.6.1.5.5.7.3.1" || it == "2.5.29.37.0" } == true) {
        throw CertificateException()
    }
    for ((index, cert) in chain.withIndex()) {
        cert.checkValidity()
        val strong = when (val key = cert.publicKey) {
            is RSAKey -> key.modulus.bitLength() >= 2048
            is ECKey -> key.params.order.bitLength() >= 224
            else -> false
        }
        if (!strong || cert.hasUnsupportedCriticalExtension() ||
            !cert.sigAlgName.uppercase().startsWithAnyStrongDigest()) throw CertificateException()
        if (index > 0 && (cert.basicConstraints < index - 1 || cert.keyUsage?.getOrNull(5) == false)) {
            throw CertificateException()
        }
    }
    // Validate every link supplied by the peer. The last certificate is only a temporary
    // path boundary, never an issuer we save or use to authorize another leaf.
    val last = chain.last()
    if (last.subjectX500Principal == last.issuerX500Principal) last.verify(last.publicKey)
    if (chain.size > 1) {
        // PKIX does not enforce name constraints on its trust anchor. Fail closed there.
        if (last.getExtensionValue("2.5.29.30") != null) throw CertificateException()
        val path = CertificateFactory.getInstance("X.509").generateCertPath(chain.dropLast(1))
        val params = PKIXParameters(setOf(TrustAnchor(last, null))).apply { isRevocationEnabled = false }
        CertPathValidator.getInstance("PKIX").validate(path, params)
    }
}

private fun String.startsWithAnyStrongDigest() = startsWith("SHA256") || startsWith("SHA384") || startsWith("SHA512")
