package com.omnilink.transport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerTrustTest {

    @Test
    fun `capability wildcards are directional`() {
        val record = PeerTrustRecord(
            peerId = "pc",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.FIRST_PARTY,
            inboundCapabilities = setOf("chat.*", "build.read"),
            outboundCapabilities = setOf("reply.*")
        )

        assertTrue(record.permitsInbound("chat.ask"))
        assertTrue(record.permitsInbound("build.read"))
        assertFalse(record.permitsInbound("terminal.exec"))

        assertTrue(record.permitsOutbound("reply.answer"))
        assertFalse(record.permitsOutbound("chat.ask"))
    }

    @Test
    fun `paired peer cannot escape chat sandbox even with wildcard acl`() {
        val record = PeerTrustRecord(
            peerId = "paired",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.PAIRED,
            inboundCapabilities = setOf("*"),
            outboundCapabilities = setOf("*")
        )

        assertTrue(record.permitsInbound("chat.ask"))
        assertTrue(record.permitsOutbound("summarize.text"))
        assertFalse(record.permitsInbound("terminal.exec"))
        assertFalse(record.permitsOutbound("agent.team.start"))
        assertTrue(record.permitsInbound(TRANSPORT_PING))
        assertTrue(record.permitsOutbound(TRANSPORT_PONG))
    }

    @Test
    fun `empty inbound acl refuses every application capability`() {
        val record = PeerTrustRecord(
            peerId = "desktop",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.FIRST_PARTY,
            inboundCapabilities = emptySet(),
            outboundCapabilities = setOf("desktop.read_file")
        )

        assertFalse(record.permitsInbound("desktop.read_file"))
        assertFalse(record.permitsInbound("desktop.notify"))
        assertFalse(record.permitsInbound("*"))
        assertTrue(record.permitsOutbound("desktop.read_file"))
        // Transport control is authorized by trust level, not by the application ACL.
        assertTrue(record.permitsInbound(TRANSPORT_PING))
        assertTrue(record.permitsOutbound(TRANSPORT_PONG))
    }

    @Test
    fun `expired record denies both directions`() {
        val record = PeerTrustRecord(
            peerId = "old",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.PAIRED,
            inboundCapabilities = setOf("*"),
            outboundCapabilities = setOf("*"),
            expiresAtEpochMs = 1L
        )

        assertFalse(record.permitsInbound("anything"))
        assertFalse(record.permitsOutbound("anything"))
    }

    @Test
    fun `a bare key pin cannot hold a capability outside the desktop vocabulary`() {
        val record = PeerTrustRecord(
            peerId = "desktop",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.TRUSTED_PARTNER,
            inboundCapabilities = setOf("*"),
            outboundCapabilities = setOf("desktop.read_file", "terminal.exec", "*")
        )

        assertTrue(record.permitsOutbound("desktop.read_file"))
        assertFalse(record.permitsOutbound("terminal.exec"))
        assertFalse(record.permitsOutbound("agent.team.start"))
        assertTrue(record.capabilityAllowedByCeiling("desktop.write_file"))
        assertFalse(record.capabilityAllowedByCeiling("ide.read_file"))
    }

    @Test
    fun `a first party pin keeps the wider ceiling`() {
        val record = PeerTrustRecord(
            peerId = "app",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.FIRST_PARTY,
            inboundCapabilities = setOf("ide.*"),
            outboundCapabilities = setOf("ide.*")
        )

        assertTrue(record.permitsOutbound("ide.read_file"))
        assertTrue(record.capabilityAllowedByCeiling("terminal.exec"))
    }

    @Test
    fun `an expired record no longer authenticates the peer`() {
        val record = PeerTrustRecord(
            peerId = "old",
            publicKeySha256 = "aa",
            trustLevel = TransportTrustLevel.TRUSTED_PARTNER,
            outboundCapabilities = setOf("desktop.read_file"),
            expiresAtEpochMs = 1L
        )
        val candidate = PeerCandidate("old", PeerRole.DESKTOP, "aa", emptySet(), "123456")

        assertFalse(record.verifyCandidate(candidate))
    }
}
