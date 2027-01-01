package com.omnilink.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement

/**
 * Known-answer test for the session key schedule.
 *
 * The fixtures are a fixed P-256 pair of ephemeral keys. The expected shared secret was computed
 * independently with `openssl pkeyutl -derive`, and the expected OKM and session id with an
 * independent HKDF-SHA256 implementation over that secret, so this test pins the recipe rather than
 * re-deriving it the same way the code does.
 */
class TransportCryptoTest {

    private val clientNonce = ByteArray(32) { 0x11 }
    private val serverNonce = ByteArray(32) { 0x22 }
    private val transcript = "omnilink-kat-transcript".toByteArray(Charsets.UTF_8)

    @Test
    fun `session keys come from the ECDH x coordinate through HKDF-SHA256`() {
        val client = ephemeral(CLIENT_PRIVATE_PKCS8, CLIENT_PUBLIC_SPKI)
        val server = ephemeral(SERVER_PRIVATE_PKCS8, SERVER_PUBLIC_SPKI)

        // Key agreement yields the 32-byte x-coordinate, not the full point and not a hash of it.
        assertEquals(SHARED_SECRET, agreementSecret(client, server.pair.public.encoded).toHex())

        val keys = TransportCrypto.deriveSessionKeys(
            localEphemeral = client,
            remoteEphemeralPublic = server.pair.public.encoded,
            clientNonce = clientNonce,
            serverNonce = serverNonce,
            transcript = transcript
        )

        assertEquals(EXPECTED_OKM, keys.materialHex())
        assertEquals(EXPECTED_SESSION_ID, keys.sessionId)
        assertEquals(32, keys.clientToServerKey.size)
        assertEquals(32, keys.serverToClientKey.size)
        assertEquals(4, keys.clientNoncePrefix.size)
        assertEquals(4, keys.serverNoncePrefix.size)
    }

    @Test
    fun `a secret that is not a P-256 x coordinate is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            TransportCrypto.deriveSessionKeysFromSecret(
                ByteArray(33),
                clientNonce,
                serverNonce,
                transcript
            )
        }
    }

    private fun DerivedSessionKeys.materialHex(): String =
        (clientToServerKey + serverToClientKey + clientNoncePrefix + serverNoncePrefix).toHex()

    private fun ephemeral(privateKeyHex: String, publicKeyHex: String): EphemeralKeyPair {
        val factory = KeyFactory.getInstance(OmniTransportConstants.KEY_ALGORITHM)
        val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(privateKeyHex.hexToBytes()))
        val publicKey = factory.generatePublic(X509EncodedKeySpec(publicKeyHex.hexToBytes()))
        return EphemeralKeyPair(KeyPair(publicKey, privateKey))
    }

    private fun agreementSecret(local: EphemeralKeyPair, remotePublic: ByteArray): ByteArray =
        KeyAgreement.getInstance(OmniTransportConstants.KEY_AGREEMENT_ALGORITHM).run {
            init(local.pair.private)
            doPhase(decodeEcPublicKey(remotePublic), true)
            generateSecret()
        }

    private companion object {
        const val CLIENT_PRIVATE_PKCS8 =
            "308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b02010104202df9d7d880" +
                "000ed8a23fcde67078b016e4bc5c69e16f43edcaa0aba306e48ee1a14403420004e1e0e2e5006f1de4" +
                "4120c09e1861b54e44234f955365f74ec471cfafffa869dd75c68479a2040e9473dc17b0d860e222" +
                "b8b91c8e61f91a4b99c076ab177f2a9b"

        const val CLIENT_PUBLIC_SPKI =
            "3059301306072a8648ce3d020106082a8648ce3d03010703420004e1e0e2e5006f1de44120c09e1861" +
                "b54e44234f955365f74ec471cfafffa869dd75c68479a2040e9473dc17b0d860e222b8b91c8e61f9" +
                "1a4b99c076ab177f2a9b"

        const val SERVER_PRIVATE_PKCS8 =
            "308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420461a6c8b88" +
                "f2ae0e88feef672139722df5596233b194812c50898bfe2c9a2f72a144034200049866fe3a057d4513" +
                "a55ac9edaa117eda4c82bf5957cf85e457453966e743e02f4a53b7aa6ce11ad914c72d381da61975" +
                "2f7919bdda33a69997185b555319be4b"

        const val SERVER_PUBLIC_SPKI =
            "3059301306072a8648ce3d020106082a8648ce3d030107034200049866fe3a057d4513a55ac9edaa11" +
                "7eda4c82bf5957cf85e457453966e743e02f4a53b7aa6ce11ad914c72d381da619752f7919bdda33" +
                "a69997185b555319be4b"

        /** x-coordinate of the shared point, from `openssl pkeyutl -derive` over these two keys. */
        const val SHARED_SECRET =
            "e4aad3c250ca01d2081644e2b79f4e81f276348afc0e2ec00c41fa0434fa40e4"

        /** HKDF-SHA256 output with the documented salt and info string, 72 bytes. */
        const val EXPECTED_OKM =
            "66e3ce9d40c2406ef2a6a47a2e49978595dff05accefbc40d9d5c2cebb184e49" +
                "15e1faa9e01afb53c7683e075e25d31b413cef86718fbafea32f8742e32aaaac" +
                "ca5e96dc5fa80fd3"

        const val EXPECTED_SESSION_ID = "e336ba0806dfc907d4ac71a07f61e67f"
    }
}
