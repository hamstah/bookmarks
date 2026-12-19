package dev.hamstah.bookmarks

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.security.auth.x500.X500Principal

internal class WebIdentity(store: KeyStore, alias: String, password: CharArray? = null) {
    private val certificate = store.getCertificate(alias) as X509Certificate
    val fingerprint = sha256(certificate.encoded).uppercase().chunked(2).joinToString(":")
    val sockets = SSLContext.getInstance("TLS").apply {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, password)
        init(keys.keyManagers, null, null)
    }.socketFactory
}

// The private key never leaves Android Keystore. Local names cannot get public CA certificates.
internal fun webIdentity(): WebIdentity {
    val alias = "bookmarks.web"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (!store.containsAlias(alias)) {
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setCertificateSubject(X500Principal("CN=Bookmarks on Android"))
            .build())
        generator.generateKeyPair()
    }
    return WebIdentity(store, alias)
}
