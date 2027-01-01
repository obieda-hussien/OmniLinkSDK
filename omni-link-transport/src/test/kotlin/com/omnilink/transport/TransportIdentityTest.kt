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

    @Test
    fun `public keys on the wire are X 509 SubjectPublicKeyInfo`() {
        val identity = JvmEcSigningIdentity.generate("desktop-spki", PeerRole.DESKTOP)
        val spki = identity.publicKeyEncoded

        assertEquals(91, spki.size)
        assertArrayEquals(spki, decodeEcPublicKey(spki).encoded)

        // SEC1 is the same key in another encoding; it must be refused by name, not as a bad key.
        val sec1 = spki.copyOfRange(spki.size - 65, spki.size)
        assertEquals(4, sec1[0].toInt())
        val error = assertThrows(PeerAuthenticationException::class.java) {
            decodeEcPublicKey(sec1)
        }
        assertEquals("unsupported_public_key_encoding", error.rejectionCode)
    }

    @Test
    fun `the pinned fingerprint is SHA-256 over the SPKI encoding`() {
        // Fixed P-256 key: the SPKI bytes and the fingerprint every peer must compute over them.
        val spki = (
            "3059301306072a8648ce3d020106082a8648ce3d03010703420004e1e0e2e5006f1de44120c09e1861b5" +
                "4e44234f955365f74ec471cfafffa869dd75c68479a2040e9473dc17b0d860e222b8b91c8e61f91a4b" +
                "99c076ab177f2a9b"
            ).hexToBytes()

        assertEquals(91, spki.size)
        assertEquals(
            "3546ef05998f596d98df33b4d3f940173034b3a9a20992fba4744b668f92e437",
            sha256Hex(spki)
        )
    }
}
