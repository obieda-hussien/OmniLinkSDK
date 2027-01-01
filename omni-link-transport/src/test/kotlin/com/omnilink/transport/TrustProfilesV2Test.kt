package com.omnilink.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustProfilesV2Test {
    @Test
    fun `first party requires host-owned signer and explicit capabilities`() {
        val candidate = PeerCandidate(
            peerId = "android-1",
            role = PeerRole.ANDROID,
            publicKeySha256 = "aa",
            platformSignerSha256 = setOf("11:22"),
            pairingCode = "123456"
        )

        val record = PeerTrustProfiles.firstParty(
            candidate = candidate,
            expectedPlatformSignerSha256 = setOf("1122"),
            inboundCapabilities = setOf("workspace.memory.*"),
            outboundCapabilities = setOf("ide.*"),
            expectedTransportPublicKeySha256 = "aa"
        )

        assertEquals(TransportTrustLevel.FIRST_PARTY, record.trustLevel)
        assertEquals(setOf("1122"), record.expectedPlatformSignerSha256)
    }

    @Test
    fun `first party rejects self asserted unknown signer`() {
        val candidate = PeerCandidate(
            peerId = "android-1",
            role = PeerRole.ANDROID,
            publicKeySha256 = "aa",
            platformSignerSha256 = setOf("deadbeef"),
            pairingCode = "123456"
        )

        assertThrows(IllegalArgumentException::class.java) {
            PeerTrustProfiles.firstParty(
                candidate = candidate,
                expectedPlatformSignerSha256 = setOf("cafebabe"),
                inboundCapabilities = setOf("workspace.memory.read"),
                outboundCapabilities = setOf("ide.health"),
                expectedTransportPublicKeySha256 = "aa"
            )
        }
    }

    @Test
    fun `trusted desktop may be pinned with no inbound authority`() {
        val candidate = PeerCandidate(
            peerId = "desktop-1",
            role = PeerRole.DESKTOP,
            publicKeySha256 = "aa",
            platformSignerSha256 = emptySet(),
            pairingCode = "123456"
        )

        val record = PeerTrustProfiles.trustedDesktop(
            candidate = candidate,
            expectedPublicKeySha256 = "aa",
            inboundCapabilities = emptySet(),
            outboundCapabilities = setOf("desktop.read_file")
        )

        assertEquals(emptySet<String>(), record.inboundCapabilities)
        assertFalse(record.permitsInbound("desktop.read_file"))
        assertFalse(record.permitsInbound("desktop.notify"))
        assertTrue(record.permitsOutbound("desktop.read_file"))
    }

    @Test
    fun `trusted desktop still requires outbound capabilities`() {
        val candidate = PeerCandidate(
            peerId = "desktop-1",
            role = PeerRole.DESKTOP,
            publicKeySha256 = "aa",
            platformSignerSha256 = emptySet(),
            pairingCode = "123456"
        )

        assertThrows(IllegalArgumentException::class.java) {
            PeerTrustProfiles.trustedDesktop(
                candidate = candidate,
                expectedPublicKeySha256 = "aa",
                inboundCapabilities = emptySet(),
                outboundCapabilities = emptySet()
            )
        }
    }

    @Test
    fun `claiming an approved APK signer cannot promote an unpinned transport identity`() {
        val candidate = PeerCandidate(
            peerId = "spoofed-android", role = PeerRole.ANDROID,
            publicKeySha256 = "deadbeef", platformSignerSha256 = setOf("1122"),
            pairingCode = "123456"
        )
        assertThrows(IllegalArgumentException::class.java) {
            PeerTrustProfiles.firstParty(
                candidate, setOf("1122"), setOf("workspace.*"), setOf("ide.*")
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PeerTrustProfiles.firstParty(
                candidate, setOf("1122"), setOf("workspace.*"), setOf("ide.*"),
                expectedTransportPublicKeySha256 = "cafebabe"
            )
        }
    }

    @Test
    fun `a trusted desktop is a bounded bare pin with a lifetime`() {
        val candidate = PeerCandidate(
            peerId = "desktop-2",
            role = PeerRole.DESKTOP,
            publicKeySha256 = "aa",
            platformSignerSha256 = emptySet(),
            pairingCode = "123456"
        )

        // A live deadline, not a small constant: a record whose expiry has already passed refuses
        // every capability, which is the behaviour the next assertion below relies on.
        val expiry = System.currentTimeMillis() + 60_000L
        val record = PeerTrustProfiles.trustedDesktop(
            candidate = candidate,
            expectedPublicKeySha256 = "aa",
            inboundCapabilities = emptySet(),
            outboundCapabilities = setOf("desktop.read_file"),
            expiresAtEpochMs = expiry
        )

        assertEquals(TransportTrustLevel.TRUSTED_PARTNER, record.trustLevel)
        assertEquals(expiry, record.expiresAtEpochMs)
        assertTrue(record.permitsOutbound("desktop.read_file"))
        assertFalse(record.permitsOutbound("terminal.exec"))
        assertFalse(record.copy(expiresAtEpochMs = 1L).permitsOutbound("desktop.read_file"))
    }

    @Test
    fun `a trusted desktop pins the signer fingerprints the desktop advertised`() {
        val candidate = PeerCandidate(
            peerId = "desktop-3",
            role = PeerRole.DESKTOP,
            publicKeySha256 = "aa",
            platformSignerSha256 = setOf("AB:CD"),
            pairingCode = "123456"
        )

        val record = PeerTrustProfiles.trustedDesktop(
            candidate = candidate,
            expectedPublicKeySha256 = "aa",
            inboundCapabilities = emptySet(),
            outboundCapabilities = setOf("desktop.read_file")
        )

        assertEquals(setOf("abcd"), record.expectedPlatformSignerSha256)
        assertTrue(record.verifyCandidate(candidate))
        assertFalse(record.verifyCandidate(candidate.copy(platformSignerSha256 = setOf("9999"))))
    }
}
