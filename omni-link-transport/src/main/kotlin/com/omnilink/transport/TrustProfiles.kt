package com.omnilink.transport

/**
 * Safe defaults for common pairings.
 *
 * v2 deliberately refuses to derive FIRST_PARTY authority from claims supplied by the candidate.
 * The host must provide the signer/key material it already trusts and explicit directional ACLs.
 */
object PeerTrustProfiles {

    fun chatSandbox(candidate: PeerCandidate): PeerTrustRecord =
        PeerTrustRecord(
            peerId = candidate.peerId,
            publicKeySha256 = candidate.publicKeySha256,
            trustLevel = TransportTrustLevel.PAIRED,
            inboundCapabilities = setOf(
                "chat.*",
                "search.*",
                "summarize.*",
                "translate.*",
                "extract.*"
            ),
            outboundCapabilities = setOf(
                "chat.*",
                "search.*",
                "summarize.*",
                "translate.*",
                "extract.*"
            ),
            expectedPlatformSignerSha256 = emptySet(),
            notes = "Chat-only sandbox pairing; platform signer is not treated as trusted identity"
        )

    fun firstParty(
        candidate: PeerCandidate,
        expectedPlatformSignerSha256: Set<String>,
        inboundCapabilities: Set<String>,
        outboundCapabilities: Set<String>,
        // Source-compatible default fails closed for old callers. Supply a previously pinned
        // transport identity verified by the host, not a key copied from this candidate.
        expectedTransportPublicKeySha256: String? = null
    ): PeerTrustRecord {
        require(!expectedTransportPublicKeySha256.isNullOrBlank()) {
            "FIRST_PARTY requires a host-owned, previously pinned transport public key"
        }
        require(constantTimeEqualsHex(expectedTransportPublicKeySha256, candidate.publicKeySha256)) {
            "Candidate transport key does not match the host-owned first-party pin"
        }
        require(expectedPlatformSignerSha256.isNotEmpty()) {
            "FIRST_PARTY requires host-owned expected platform signer fingerprints"
        }
        require(inboundCapabilities.isNotEmpty()) {
            "FIRST_PARTY inbound capabilities must be explicit"
        }
        require(outboundCapabilities.isNotEmpty()) {
            "FIRST_PARTY outbound capabilities must be explicit"
        }

        val expected = expectedPlatformSignerSha256.map(::normalizeFingerprint).toSet()
        val actual = candidate.platformSignerSha256.map(::normalizeFingerprint).toSet()
        require(actual.any(expected::contains)) {
            "Candidate platform signer does not match the host-owned first-party signer allowlist"
        }

        return PeerTrustRecord(
            peerId = candidate.peerId,
            publicKeySha256 = candidate.publicKeySha256,
            trustLevel = TransportTrustLevel.FIRST_PARTY,
            inboundCapabilities = inboundCapabilities,
            outboundCapabilities = outboundCapabilities,
            expectedPlatformSignerSha256 = expected,
            notes = "Host-pinned transport identity; remotely asserted APK signer is metadata, not independent verification"
        )
    }

    /**
     * Pin the desktop the user has just paired.
     *
     * [inboundCapabilities] may be empty, and an empty set means deny-all inbound: the transport
     * refuses any application capability that no pattern matches
     * ([PeerTrustRecord.permitsInbound]), so a peer that must never call back is expressible
     * without granting a capability nobody handles. Transport-internal control capabilities
     * (`_transport.ping`, `_transport.pong`, `_transport.unpair`) are authorized by trust level
     * rather than by the ACL because they carry no application payload.
     *
     * [outboundCapabilities] must be explicit. An empty outbound set would mean the phone pinned a
     * peer it can never talk to, which is a pairing mistake rather than a policy.
     *
     * The result is a bare key pin: [TransportTrustLevel.TRUSTED_PARTNER], whose ceiling admits the
     * `desktop.*` vocabulary and nothing else, because a pinned key proves possession of a key at
     * pairing time and nothing about the binary or vendor behind it.
     *
     * [expiresAtEpochMs] gives the pin a lifetime. An expired record refuses both directions and
     * stops authenticating the peer, so a lapse needs a fresh pairing rather than a retry.
     *
     * When the candidate advertises platform signer fingerprints they are pinned here. That is
     * continuity metadata, not proof: the host cannot verify a remote signer independently, so the
     * pin catches a different binary reusing the same key, and nothing more. Pin them and the check
     * runs ([PeerTrustRecord.verifyCandidate]); leave them empty and it is skipped.
     */
    fun trustedDesktop(
        candidate: PeerCandidate,
        expectedPublicKeySha256: String,
        inboundCapabilities: Set<String>,
        outboundCapabilities: Set<String>,
        expiresAtEpochMs: Long? = null
    ): PeerTrustRecord {
        require(constantTimeEqualsHex(expectedPublicKeySha256, candidate.publicKeySha256)) {
            "Desktop transport key does not match the host-owned pinned identity"
        }
        require(outboundCapabilities.isNotEmpty()) {
            "Trusted desktop outbound capabilities must be explicit"
        }
        return PeerTrustRecord(
            peerId = candidate.peerId,
            publicKeySha256 = candidate.publicKeySha256,
            trustLevel = TransportTrustLevel.TRUSTED_PARTNER,
            inboundCapabilities = inboundCapabilities,
            outboundCapabilities = outboundCapabilities,
            expectedPlatformSignerSha256 = candidate.platformSignerSha256
                .map(::normalizeFingerprint)
                .filter { it.isNotEmpty() }
                .toSet(),
            expiresAtEpochMs = expiresAtEpochMs,
            notes = "Bare key pin: bounded to the desktop capability vocabulary; signer pins are continuity metadata only"
        )
    }
}
