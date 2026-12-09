package app.walkie.identity

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** Signs data with this device's private identity key. */
interface IdentitySigner {
    /** X.509 (SubjectPublicKeyInfo) encoded EC P-256 public key. */
    val publicKey: ByteArray
    fun sign(data: ByteArray): ByteArray
}

/** Pure-JVM helpers shared by the Keystore implementation and tests. */
object IdentityCrypto {
    const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    private const val DEVICE_ID_BYTES = 16

    /** Stable device ID: first 128 bits of SHA-256(publicKey), lowercase hex (32 chars). */
    fun deviceIdOf(publicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey)
            .copyOf(DEVICE_ID_BYTES)
            .joinToString("") { "%02x".format(it) }

    /** Short ID advertised before authentication. Never trusted on its own. */
    fun shortIdOf(deviceId: String): String = deviceId.take(8)

    fun verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean = try {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey))
        Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initVerify(key)
            update(data)
            verify(signature)
        }
    } catch (e: Exception) {
        false
    }
}
