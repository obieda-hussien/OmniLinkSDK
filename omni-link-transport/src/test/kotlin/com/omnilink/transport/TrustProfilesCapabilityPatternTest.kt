package com.omnilink.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A pairing must produce exact capability names. The transport can interpret patterns in a stored
 * record, and a host may choose one deliberately, but a helper that takes its names from a pairing UI
 * must not approve capabilities that do not exist yet.
 */
class TrustProfilesCapabilityPatternTest {

    private val candidate = PeerCandidate(
        peerId = "desktop-1",
        role = PeerRole.DESKTOP,
        publicKeySha256 = "aa",
        platformSignerSha256 = emptySet(),
        pairingCode = "123456"
    )

    @Test
    fun `trusted desktop refuses a wildcard capability in either direction`() {
        assertThrows(IllegalArgumentException::class.java) {
            PeerTrustProfiles.trustedDesktop(
                candidate = candidate,
                expectedPublicKeySha256 = "aa",
                inboundCapabilities = setOf("desktop.*"),
                outboundCapabilities = setOf("desktop.read_file")
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PeerTrustProfiles.trustedDesktop(
                candidate = candidate,
                expectedPublicKeySha256 = "aa",
                inboundCapabilities = setOf("desktop.read_file"),
                outboundCapabilities = setOf("*")
            )
        }
    }

    @Test
    fun `trusted desktop accepts exact names and authorizes only those`() {
        val record = PeerTrustProfiles.trustedDesktop(
            candidate = candidate,
            expectedPublicKeySha256 = "aa",
            inboundCapabilities = setOf("desktop.read_file"),
            outboundCapabilities = setOf("desktop.read_file")
        )

        assertEquals(TransportTrustLevel.TRUSTED_PARTNER, record.trustLevel)
        assertTrue(record.permitsInbound("desktop.read_file"))
        assertFalse(record.permitsInbound("desktop.write_file"))
    }

    @Test
    fun `a record built directly can still carry a pattern deliberately`() {
        // The transport's matcher keeps its pattern support; this test pins that the restriction
        // above lives in the pairing helper and not in the record.
        val record = PeerTrustRecord(
            peerId = "desktop-1",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.TRUSTED_PARTNER,
            inboundCapabilities = setOf("desktop.*")
        )

        assertTrue(record.permitsInbound("desktop.a_capability_written_later"))
    }

    @Test
    fun `the chat sandbox keeps its patterns`() {
        // The SDK writes these names itself against a vocabulary it owns, and the PAIRED ceiling
        // bounds them. If a later change starts refusing patterns everywhere, this fails first.
        val record = PeerTrustProfiles.chatSandbox(candidate)

        assertTrue(record.permitsInbound("chat.send"))
        assertFalse(record.permitsInbound("desktop.read_file"))
    }
}
