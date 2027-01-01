package com.omnilink.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A grant names one kind of thing, and the two kinds are not interchangeable. These go through the
 * ledger rather than through `matches`, because the question is whether the ledger authorizes the
 * other kind, not whether a helper agrees with itself.
 */
class TransportPrincipalGrantTest {

    private class MemoryPersistence : CapabilityGrantPersistence {
        private var current = CapabilityGrantSnapshot()
        override val supportsPersistentGrants: Boolean = true
        override fun load(): CapabilityGrantSnapshot = current
        override fun save(snapshot: CapabilityGrantSnapshot): Boolean {
            current = snapshot
            return true
        }
    }

    private val host = GrantPrincipal("com.omni.dev", setOf("a".repeat(64)))
    private val desktop = GrantPrincipal(
        transportPeerId = "desktop-1",
        transportPublicKeySha256 = "c".repeat(64)
    )
    private val scope = CapabilityResourceScope(resourceIds = setOf("project:42"))

    private fun request(requester: GrantPrincipal) = CapabilityGrantRequest(
        requester = requester,
        provider = host,
        capability = "desktop.read_file",
        resourceScope = scope,
        purpose = "Read the file the user selected on the desktop",
        requestId = "req-1"
    )

    @Test
    fun `a grant minted for a transport peer does not authorize an app`() {
        val ledger = CapabilityGrantLedger(MemoryPersistence())
        val fromDesktop = request(desktop)

        assertEquals(
            GrantMutationResult.RECORDED,
            ledger.recordDecision(fromDesktop, CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE)
        )
        assertTrue(ledger.authorize(fromDesktop) is CapabilityAuthorization.Allowed)

        assertEquals(
            "no_matching_grant",
            (ledger.authorize(request(host)) as CapabilityAuthorization.Denied).reason
        )
    }

    @Test
    fun `a grant minted for an app does not authorize a transport peer`() {
        val ledger = CapabilityGrantLedger(MemoryPersistence())
        val fromApp = request(host)

        assertEquals(
            GrantMutationResult.RECORDED,
            ledger.recordDecision(fromApp, CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE)
        )
        assertTrue(ledger.authorize(fromApp) is CapabilityAuthorization.Allowed)

        assertEquals(
            "no_matching_grant",
            (ledger.authorize(request(desktop)) as CapabilityAuthorization.Denied).reason
        )
    }

    @Test
    fun `revoking a transport peer leaves an app grant alone`() {
        val ledger = CapabilityGrantLedger(MemoryPersistence())
        ledger.recordDecision(request(desktop), CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE)
        ledger.recordDecision(request(host), CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE)

        assertEquals(1, ledger.revokeIdentity(desktop))
        assertTrue(ledger.authorize(request(host)) is CapabilityAuthorization.Allowed)
        assertEquals(
            "no_matching_grant",
            (ledger.authorize(request(desktop)) as CapabilityAuthorization.Denied).reason
        )
    }
}
