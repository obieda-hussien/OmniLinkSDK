package com.omnilink.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantPrincipalShapeTest {

    private val app = GrantPrincipal("com.omni.dev", setOf("a".repeat(64)))
    private val peer = GrantPrincipal(
        transportPeerId = "desktop-1",
        transportPublicKeySha256 = "b".repeat(64)
    )

    @Test
    fun `a transport principal does not match an app principal, in either direction`() {
        assertFalse(peer.matches(app))
        assertFalse(app.matches(peer))
    }

    @Test
    fun `a transport principal matches only the same peer and the same pinned key`() {
        assertTrue(peer.matches(peer))
        assertTrue(peer.matches(peer.copy(transportPublicKeySha256 = "B".repeat(64))))
        assertFalse(peer.matches(peer.copy(transportPeerId = "desktop-2")))
        assertFalse(peer.matches(peer.copy(transportPublicKeySha256 = "c".repeat(64))))
    }

    @Test
    fun `a principal carries exactly one shape`() {
        assertIllegalArgument { GrantPrincipal("com.omni.dev", setOf("a".repeat(64)), "desktop-1", "b".repeat(64)) }
        assertIllegalArgument { GrantPrincipal(transportPeerId = "desktop-1") }
        assertIllegalArgument { GrantPrincipal(transportPublicKeySha256 = "b".repeat(64)) }
        assertIllegalArgument { GrantPrincipal("com.omni.dev", emptySet()) }
        assertIllegalArgument { GrantPrincipal("", setOf("a".repeat(64))) }
        assertIllegalArgument { GrantPrincipal(transportPeerId = " ", transportPublicKeySha256 = "b".repeat(64)) }
    }

    @Test
    fun `canonical normalizes the pinned key so two spellings of one key are one principal`() {
        // Same key as `peer`, written in upper case. The first version of this test used a
        // different key by mistake and asserted that two keys match, which is the opposite of the
        // property it is here to protect.
        val upper = GrantPrincipal(
            transportPeerId = "desktop-1",
            transportPublicKeySha256 = "b".repeat(64).uppercase()
        )
        assertEquals("b".repeat(64), upper.canonical().transportPublicKeySha256)
        assertTrue(upper.canonical().matches(peer))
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
