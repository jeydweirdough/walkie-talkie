package app.walkie.identity

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

/** JVM test stand-in for the Keystore-backed identity. */
class SoftwareSigner(
    private val keyPair: KeyPair = newKeyPair(),
    private val signingKeyPair: KeyPair = keyPair,
) : IdentitySigner {
    override val publicKey: ByteArray = keyPair.public.encoded
    val deviceId: String = IdentityCrypto.deviceIdOf(publicKey)

    override fun sign(data: ByteArray): ByteArray = Signature.getInstance(IdentityCrypto.SIGNATURE_ALGORITHM).run {
        initSign(signingKeyPair.private)
        update(data)
        sign()
    }

    companion object {
        fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

        /** Claims one public key but signs with another — must be rejected. */
        fun impostor() = SoftwareSigner(newKeyPair(), newKeyPair())
    }
}
