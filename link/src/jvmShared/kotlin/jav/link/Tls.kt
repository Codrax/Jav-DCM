package jav.link

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * This side's TLS identity: an EC P-256 key + self-signed certificate in a PKCS#12 file, created on first use.
 * Trust doesn't come from the certificate: the pairing key authenticates both sides, and the server
 * certificate's fingerprint is mixed into that proof (channel binding), so a man in the middle can't relay it.
 */
class TlsIdentity private constructor(private val keyStore: KeyStore, private val password: CharArray) {
    val certificate: X509Certificate = keyStore.getCertificate(ALIAS) as X509Certificate
    val fingerprint: String = fingerprint(certificate)

    /** For an HTTPS server with this identity (the proxy's client + device port): key store, alias, password. */
    val serverKeyStore: KeyStore get() = keyStore
    val serverKeyAlias: String get() = ALIAS
    val serverKeyPassword: CharArray get() = password.copyOf()

    val sslContext: SSLContext by lazy {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(CapturingTrustManager()), SecureRandom()) }
    }

    fun serverSocket(host: String, port: Int): SSLServerSocket =
        (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            bind(InetSocketAddress(host, port))
        }

    /** Connects and handshakes. Returns the socket and the fingerprint of the certificate the server presented. */
    fun connect(host: String, port: Int, timeoutMs: Int = 5_000): Pair<SSLSocket, String> {
        val tm = CapturingTrustManager()
        val ctx = SSLContext.getInstance("TLS").apply {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, password)
            init(kmf.keyManagers, arrayOf(tm), SecureRandom())
        }
        val socket = ctx.socketFactory.createSocket() as SSLSocket
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.startHandshake()
            socket.soTimeout = 0
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        val fp = tm.serverFingerprint ?: run { socket.close(); error("no server certificate") }
        return socket to fp
    }

    /** Accepts any server certificate but remembers its fingerprint for channel binding. */
    private class CapturingTrustManager : X509TrustManager {
        @Volatile var serverFingerprint: String? = null
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
            serverFingerprint = fingerprint(chain[0])
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val ALIAS = "jav"

        /** The fingerprint of the first certificate in a PEM file (a Let's Encrypt fullchain.pem: the site's own), or null. */
        fun fingerprintOfPem(file: java.io.File): String? = runCatching {
            file.inputStream().use { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
        }.getOrNull()?.let { fingerprint(it) }

        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }

        /** Loads [file], or creates a new identity there. [password] protects the file (it isn't a secret of the protocol). */
        fun loadOrCreate(file: File, commonName: String, password: String = "jav-link"): TlsIdentity {
            val pw = password.toCharArray()
            val ks = KeyStore.getInstance("PKCS12")
            if (file.isFile) {
                file.inputStream().use { ks.load(it, pw) }
            } else {
                ks.load(null, pw)
                val kpg = KeyPairGenerator.getInstance("EC")
                kpg.initialize(ECGenParameterSpec("secp256r1"))
                val kp = kpg.generateKeyPair()
                val name = X500Name("CN=" + commonName.replace(Regex("[,=+<>#;\"\\\\]"), "_"))
                val now = System.currentTimeMillis()
                val builder = JcaX509v3CertificateBuilder(
                    name, BigInteger(64, SecureRandom()), Date(now - 86_400_000L), Date(now + 20L * 365 * 86_400_000L),
                    name, kp.public,
                )
                val signer = JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)
                val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))
                ks.setKeyEntry(ALIAS, kp.private, pw, arrayOf(cert))
                file.absoluteFile.parentFile?.mkdirs()
                file.outputStream().use { ks.store(it, pw) }
            }
            return TlsIdentity(ks, pw)
        }
    }
}
