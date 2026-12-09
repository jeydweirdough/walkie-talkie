package app.walkie.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Device identity backed by a non-exportable EC P-256 key in the Android Keystore.
 * Generated once on first launch; the private key never leaves the Keystore.
 */
class KeystoreIdentity : IdentitySigner {

    private val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    init {
        if (!keyStore.containsAlias(ALIAS)) generate()
    }

    override val publicKey: ByteArray = keyStore.getCertificate(ALIAS).publicKey.encoded

    val deviceId: String = IdentityCrypto.deviceIdOf(publicKey)

    override fun sign(data: ByteArray): ByteArray {
        val key = keyStore.getKey(ALIAS, null) as PrivateKey
        return Signature.getInstance(IdentityCrypto.SIGNATURE_ALGORITHM).run {
            initSign(key)
            update(data)
            sign()
        }
    }

    private fun generate() {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "walkie_device_identity_v1"
    }
}
