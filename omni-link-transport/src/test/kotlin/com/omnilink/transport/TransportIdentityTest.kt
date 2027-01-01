package com.omnilink.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportIdentityTest {

    @Test
    fun `JVM identity survives export import and signs correctly`() {
        val identity = JvmEcSigningIdentity.generate("desktop-1", PeerRole.DESKTOP)
        val restored = JvmEcSigningIdentity.import(identity.export())
        val payload = "omnilink-handshake".toByteArray()

        val signature = restored.sign(payload)

        assertArrayEquals(identity.publicKeyEncoded, restored.publicKeyEncoded)
        assertTrue(verifySignature(restored.publicKeyEncoded, payload, signature))
        assertFalse(
            verifySignature(
                restored.publicKeyEncoded,
                "tampered".toByteArray(),
                signature
            )
        )
    }

    @Test
    fun `a signature must be ASN 1 DER encoded`() {
        val identity = JvmEcSigningIdentity.generate("desktop-der", PeerRole.DESKTOP)
        val payload = "omnilink-der-encoding".toByteArray()

        val der = identity.sign(payload)
        assertTrue(verifySignature(identity.publicKeyEncoded, payload, der))

        // r||s is the other common encoding; it must be named, not silently rejected as a mismatch.
        val raw = ByteArray(64) { 1 }
        val error = assertThrows(PeerAuthenticationException::class.java) {
            verifySignature(identity.publicKeyEncoded, payload, raw)
        }
        assertEquals("unsupported_signature_encoding", error.rejectionCode)
    }
}
