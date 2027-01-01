package com.omnilink.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityGrantEnvelopeTest {

    private val appRequester = GrantPrincipal("com.omni.dev", setOf("a".repeat(64)))
    private val appProvider = GrantPrincipal("com.omni.ide", setOf("b".repeat(64)))
    private val peerRequester = GrantPrincipal(
        transportPeerId = "desktop-1",
        transportPublicKeySha256 = "c".repeat(64)
    )

    private fun encoded(requester: GrantPrincipal, provider: GrantPrincipal): String =
        OmniJson.instance.encodeToString(
            CapabilityGrantSnapshot.serializer(),
            CapabilityGrantSnapshot(blockedPairs = listOf(BlockedAppPair(requester, provider)))
        )

    @Test
    fun `an envelope from the previous version still loads when it only names apps`() {
        val snapshot = GrantEnvelope.decodeSnapshot(1, encoded(appRequester, appProvider))

        assertEquals(1, snapshot.blockedPairs.size)
        assertTrue(snapshot.blockedPairs.single().requester.matches(appRequester))
    }

    @Test
    fun `a version 1 envelope carrying a transport principal is refused, not read as an app`() {
        // Version 1 could not express a transport peer. An envelope that claims to be version 1 and
        // carries one is not a version 1 envelope, so it fails closed instead of being read as an
        // app with an empty package.
        assertIllegalArgument { GrantEnvelope.decodeSnapshot(1, encoded(peerRequester, appProvider)) }
        assertIllegalArgument { GrantEnvelope.decodeSnapshot(1, encoded(appRequester, peerRequester)) }
    }

    @Test
    fun `the current version loads a transport principal`() {
        val snapshot = GrantEnvelope.decodeSnapshot(
            GrantEnvelope.CURRENT_VERSION,
            encoded(peerRequester, appProvider)
        )

        assertTrue(snapshot.blockedPairs.single().requester.isTransport)
    }

    @Test
    fun `a version this build does not know is refused in both directions`() {
        val current = GrantEnvelope.CURRENT_VERSION
        assertIllegalArgument { GrantEnvelope.requireSupported(current + 1) }
        assertIllegalArgument { GrantEnvelope.requireSupported(0) }
        assertIllegalArgument { GrantEnvelope.decodeSnapshot(current + 1, encoded(appRequester, appProvider)) }
        assertIllegalArgument { GrantEnvelope.decodeSnapshot(0, encoded(appRequester, appProvider)) }
    }

    @Test
    fun `the associated data binds the envelope to its version`() {
        // A version cannot be flipped without the decryption failing, and a version 1 envelope still
        // decrypts under the data it was written with.
        val v1 = String(GrantEnvelope.aad("com.omni.dev", "grants", 1), Charsets.UTF_8)
        val v2 = String(GrantEnvelope.aad("com.omni.dev", "grants", 2), Charsets.UTF_8)

        assertEquals("com.omni.dev:grants:1", v1)
        assertEquals("com.omni.dev:grants:2", v2)
        assertTrue(v1 != v2)
    }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return
        }
        throw AssertionError("expected IllegalArgumentException")
    }
}
