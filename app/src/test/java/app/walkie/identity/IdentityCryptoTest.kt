package app.walkie.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityCryptoTest {
    private val signer = SoftwareSigner()

    @Test fun deviceIdIsStable32HexChars() {
        val id = IdentityCrypto.deviceIdOf(signer.publicKey)
        assertEquals(32, id.length)
        assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(id, IdentityCrypto.deviceIdOf(signer.publicKey.copyOf()))
        assertEquals(id.take(8), IdentityCrypto.shortIdOf(id))
    }

    @Test fun differentKeysGiveDifferentIds() {
        assertNotEquals(signer.deviceId, SoftwareSigner().deviceId)
    }

    @Test fun signatureVerifiesAndDetectsTampering() {
        val data = "hello".toByteArray()
        val sig = signer.sign(data)
        assertTrue(IdentityCrypto.verify(signer.publicKey, data, sig))
        assertFalse(IdentityCrypto.verify(signer.publicKey, "hellO".toByteArray(), sig))
        assertFalse(IdentityCrypto.verify(SoftwareSigner().publicKey, data, sig))
    }

    @Test fun garbageKeyOrSignatureIsRejectedNotThrown() {
        assertFalse(IdentityCrypto.verify(byteArrayOf(1, 2, 3), byteArrayOf(1), byteArrayOf(2)))
        assertFalse(IdentityCrypto.verify(signer.publicKey, byteArrayOf(1), byteArrayOf(0, 0)))
    }
}
