# OmniLink 3.1 — Desktop / Device Transport

OmniLink 2.0 adds a real cross-platform transport implementation without changing any consuming Omni
application.

The repository now publishes two layers:

- `omni-link-sdk`: Android AAR, Binder protocol, trust/capability model and Android adapters.
- `omni-link-transport`: pure JVM transport usable by Android and desktop Java/Kotlin.

## What works now

The transport module can open a TCP server or connect as a TCP client on either side:

```text
Android                         Desktop
   │                               │
   ├──── ClientHello ─────────────►│
   │◄── signed ServerHello ────────┤
   ├──── signed ClientProof ──────►│
   │◄──── HandshakeFinished ───────┤
   │                               │
   │════ AES-GCM session ══════════│
   │                               │
   ├──── encrypted REQUEST ───────►│
   │◄── encrypted RESPONSE ────────┤
   │◄──────── EVENT ───────────────┤
   └──────── STREAM ──────────────►│
```

Both peers may act as client or server. The protocol is symmetrical after the handshake.

Use this module for cross-device communication, desktop companions, trusted partners, test tools, or
same-device localhost links where Android's same-signature Binder trust is not the correct boundary.

For a complete integration decision tree, read
[INTEGRATION_GUIDE.md](INTEGRATION_GUIDE.md).

## Cryptographic identity

The network identity is intentionally distinct from the APK signing private key.

An Android installation does not possess the developer's APK signing private key, so it cannot use
that key to sign a network challenge.

Instead:

1. Android generates a long-lived P-256 transport signing key in AndroidKeyStore.
2. Desktop generates a long-lived P-256 transport signing key.
3. The first pairing pins the peer's transport public-key SHA-256 fingerprint.
4. Future sessions require proof of possession of that private key.
5. Android also includes the locally observed APK signer certificate fingerprints in the signed
   handshake metadata.

The APK signer fingerprints are useful for policy and continuity checks, but they are **not** treated
as standalone remote proof of APK signing-key possession.

### Signature encoding

Handshake signatures are ECDSA over SHA-256, encoded as ASN.1 DER: a `SEQUENCE` of two `INTEGER`s,
r then s. This is the JVM's `SHA256withECDSA` convention. A raw 64-byte r||s pair is a different
encoding, and the SDK refuses it with `unsupported_signature_encoding` instead of reporting a
signature mismatch.

ECDSA signatures are randomized. Two signatures over the same bytes differ, so a peer verifies a
signature and never compares signatures byte for byte.

### Public key encoding

`identityPublicKeyHex` and `ephemeralPublicKeyHex` carry X.509 SubjectPublicKeyInfo: 91 bytes for
P-256, starting `3059 3013 0607 2a8648ce3d0201 0608 2a8648ce3d030107`. A 65-byte SEC1 point
(`04 || x || y`) is a different encoding of the same key and is refused with
`unsupported_public_key_encoding`.

The pinned fingerprint is SHA-256 over the SPKI bytes, and it is the value a pairing dialog shows.
An implementation in another language must compute it over the same encoding, or the pins will not
match even though the key is identical.

## Session handshake

Every connection uses fresh ephemeral P-256 ECDH keys and 32-byte random nonces.

The long-lived identity keys sign the handshake transcript with SHA256withECDSA. Once both signatures
are accepted, both sides derive fresh session material using HKDF-SHA256.

The derived material contains independent:

- client -> server AES-256 key,
- server -> client AES-256 key,
- client -> server GCM nonce prefix,
- server -> client GCM nonce prefix.

The long-lived private identity key is never used as an encryption key.

### Session key derivation

The KDF input is the raw ECDH shared secret: the 32-byte x-coordinate of the shared P-256 point, as
`KeyAgreement.generateSecret()` returns it. It is not the full point and not a hash of it.

```text
salt                        = SHA-256(clientNonce || serverNonce || SHA-256(transcript))
PRK                         = HMAC-SHA256(salt, sharedSecret)
OKM                         = HKDF-Expand(PRK, "omnilink-session-v1", 72)
client -> server key        = OKM[0..32]
server -> client key        = OKM[32..64]
client -> server nonce prefix = OKM[64..68]
server -> client nonce prefix = OKM[68..72]
session id                  = first 16 bytes of SHA-256(transcript), hex
```

`transcript` is the handshake transcript described above. A peer that feeds a different secret or a
different info string derives different keys, and the mismatch surfaces as an AEAD tag failure on
the first frame rather than at the handshake. `TransportCryptoTest` pins this recipe with fixed
inputs so it cannot drift silently.

### Hello encoding is part of the protocol

Each hello is signed as raw bytes, so its encoding is a wire rule rather than an implementation
detail. A hello is canonical when it is the transport's own encoding of the hello fields:

- a field carrying its default value is omitted (`protocolVersion`, `platformSignerSha256`,
  `supportedFeatures`),
- fields appear in declaration order,
- the object is compact JSON with no insignificant whitespace.

The client rebuilds the transcript by decoding the server hello and re-encoding it, so a server that
adds a default-valued field produces a hello whose signature cannot verify. The SDK therefore checks
canonical encoding before verifying: a server hello that is not canonical fails the client with
`non_canonical_hello`, and a client hello that is not canonical is answered with the rejection code
`non_canonical_hello`. The transcript itself is unchanged by this check; only the diagnosis is.

## Frame security

Each encrypted record contains a monotonically increasing sequence number.

AES-GCM authenticates:

- ciphertext,
- session id,
- direction,
- sequence number.

The receiver requires the exact next sequence. A duplicate, replayed or reordered frame terminates the
session.

TCP gives reliable ordered delivery; the sequence layer adds protocol-level replay protection and
prevents an encrypted record from being valid in another position or direction.

## Trust store

A peer is represented by `PeerTrustRecord`:

```text
peerId
publicKeySha256
trustLevel
inboundCapabilities
outboundCapabilities
expectedPlatformSignerSha256
expiresAtEpochMs
```

For Android FIRST_PARTY enrollment over TCP, pass the host-owned pinned transport key to
`PeerTrustProfiles.firstParty(..., expectedTransportPublicKeySha256 = pin)`.
The remotely asserted APK signer is metadata and cannot independently establish official Omni
membership; verify the installed package and certificate through a local trusted Android boundary.

Trust levels are:

```text
UNTRUSTED
PAIRED
TRUSTED_PARTNER
FIRST_PARTY
CORE
```

Trust level alone does not grant authority. The inbound/outbound capability ACL is always enforced.

An empty ACL means deny-all in that direction, not "no restriction". `PeerTrustProfiles.trustedDesktop`
accepts an empty inbound set, which is how a peer that must never call back is pinned. The only
inbound capabilities such a session still carries are the transport-internal `_transport.ping` and
`_transport.pong` control messages, which are authorized by trust level and carry no application
payload.

An expired record (`expiresAtEpochMs` in the past) is inert: inbound and outbound application
capabilities are refused and the record no longer authenticates the peer, so a lapse closes both
directions until the user pairs again.

Capability patterns can be exact, global `*`, or prefix wildcards such as:

```text
chat.*
search.*
build.read
```

### Bare key pins are bounded

A bare key pin (`PeerTrustProfiles.trustedDesktop`) is recorded at `TRUSTED_PARTNER`, not
`FIRST_PARTY`, because a pinned key proves possession of a key at pairing time and nothing about the
binary or the vendor behind it. Its ceiling admits the `desktop.*` capability vocabulary and refuses
everything else, including a wildcard grant. `FIRST_PARTY` keeps the unlimited ceiling because its
profile requires a host-owned transport pin and a host-owned signer allowlist, which is a different
proof.

`trustedDesktop` also pins the platform signer fingerprints the desktop advertises, when it
advertises any. That is continuity metadata: the host cannot verify a remote signer independently,
so the pin catches a different binary reusing the same key, and nothing more.

A pin may carry `expiresAtEpochMs`. An expired record refuses both directions and stops
authenticating the peer, so a lapse needs a fresh pairing rather than a retry.

### Unpair

Either peer may ask to be forgotten with a `_transport.unpair` control message. It is a
transport-level capability like `_transport.ping`, so it is authorized by trust level rather than by
an application ACL: a peer that has decided to stop trusting the other end must be able to say so
without depending on the grants it is asking to drop. The receiver acknowledges with
`_transport.unpaired`, removes the record, closes the session, and reports `PeerUnpairedException`
to its caller. A peer that does not know the message refuses it as unauthorized and keeps its
record, which is why a sender must treat "no acknowledgement" as "the other end still holds its
copy".

## PAIRED chat-only sandbox
`PeerTrustProfiles.chatSandbox(candidate)` provides a safe default for a paired but low-trust peer.

It allows only:

```text
chat.*
search.*
summarize.*
translate.*
extract.*
```

It does not grant terminal, root, device-control, agent-team, memory, project or arbitrary cross-app
capabilities.

The transport enforces this ceiling from the trust level itself. Even if a PAIRED record accidentally
contains a wildcard ACL, terminal/Agent/Team/private-memory/project-modification namespaces remain
unavailable.

A user/admin may later replace the record with TRUSTED_PARTNER or FIRST_PARTY only after an explicit
trust decision and with deliberate inbound/outbound ACLs.

## Unknown peers

Unknown peers are rejected by default through `StrictPeerAdmission`.

For explicit pairing, a consumer supplies `PeerAdmissionHandler`. The handler receives:

- peer id,
- role,
- public-key fingerprint,
- signed platform signer claims,
- six-digit pairing code.

A newly admitted peer is **not persisted until its signature proof succeeds**.

### Admission runs before the proof, on purpose

The server resolves trust from the hello, before it reads `ClientProof`, and writes its rejection at
that point. The reasons:

- an unknown peer is refused without being asked for a signature it cannot produce: the server
  sends its hello, which the signed transcript needs, and then the refusal, and it never waits for a
  `ClientProof`;
- a rejected peer never learns whether its key would have been accepted, because nothing about the
  outcome depends on its proof.

The cost is that an unproven peer does receive the server hello, and with it the server's identity
public key and the pairing code, before it is refused. Both are public-key material and a six-digit code derived from two
fingerprints, and neither is usable without a pin the user approves out of band. Moving admission
after the proof would cost an extra round trip for every unknown peer and require a protocol-version
bump, so the ordering stays and this section is the record of why. `OmniTcpTransportTest` asserts it:
an unknown peer is refused without ever sending a proof.

The six-digit code is derived from both long-lived public-key fingerprints. A real UI should show it
on both endpoints or verify the full fingerprint out of band before granting meaningful privileges.

## Android identity

`AndroidKeystoreSigningIdentity.createOrLoad(...)` stores the transport private key in
AndroidKeyStore on API 23+.

The private key is never exported by OmniLink.

API 21-22 remain supported by the Android AAR, but the built-in Keystore transport identity is not
available there; a consumer must provide a custom `SigningIdentity` if it intentionally enables
desktop transport on those versions.

## Desktop identity

`JvmEcSigningIdentity` provides a portable JVM identity.

For persistence, `EncryptedJvmIdentityStore` encrypts PKCS#8 private-key material using:

- PBKDF2-HMAC-SHA256,
- a random salt,
- AES-256-GCM,
- authenticated identity-store domain data.

File permissions are restricted to owner read/write on a best-effort basis.

## Network permissions and Android lifecycle

The Android AAR declares:

```xml
android.permission.INTERNET
android.permission.ACCESS_NETWORK_STATE
```

They are normal install-time permissions.

The library deliberately does not auto-start a permanent background server. A consuming application
must decide when a server/client is allowed to run and own the lifecycle/notification policy.

This matters because modern Android restricts background and foreground-service starts.

Local-network privacy rules are also evolving on current Android releases. A consumer must handle any
runtime local-network/nearby-device permission required by the Android version it targets.

## Example: desktop identity and first connection

Create one stable identity and persist it. Do not generate a new identity on every launch.

```kotlin
val identityStore = EncryptedJvmIdentityStore(
    File("secrets/omnilink-identity.json")
)

val identity = if (File("secrets/omnilink-identity.json").exists()) {
    identityStore.load(password)
} else {
    JvmEcSigningIdentity.generate(
        peerId = "my-desktop",
        role = PeerRole.DESKTOP
    ).also { identityStore.save(it, password) }
}

val trustStore = JsonFilePeerTrustStore(
    File("data/omnilink-trust.json")
)
```

For a one-shot/manual connection use OmniTcpClient.

For a real persistent desktop companion prefer OmniReliableClient and OmniMultiplexedConnection.

## Example: multiplexed server

```kotlin
val server = OmniTcpServer(
    identity = identity,
    trustStore = trustStore,
    port = OmniTransportConstants.DEFAULT_PORT
)

server.start { secureSession ->
    val connection = OmniMultiplexedConnection(secureSession)

    connection.incomingRequests.collect { request ->
        when (request.capability) {
            "desktop.system.info" -> {
                connection.respondUtf8(
                    request,
                    collectSafeSystemInfo()
                )
            }
        }
    }
}
```

Unauthorized capabilities are rejected by the secure session before normal application routing.

## What this release does not do

Because no other Omni repository is modified in this release:

- Workspace does not automatically start this server yet.
- AndroidIDE does not automatically expose build/project capabilities over LAN yet.
- No desktop UI is created here.
- No consumer lifecycle service is auto-installed.
- No peer receives capabilities that the consuming application has not implemented.

The transport is nevertheless real and executable: once a consumer supplies a handler and starts
`OmniTcpServer` or `OmniTcpClient`, signed trusted peers can exchange encrypted capability-scoped
messages.

## Reliability runtime

`OmniReliableClient` is the recommended long-lived outgoing client supervisor. It does not auto-start
on Android.

It provides:

- encrypted application-independent ping/pong health checks,
- measured round-trip latency,
- reconnect after process/network loss,
- exponential backoff with configurable jitter,
- a circuit breaker after repeated failures,
- observable `StateFlow<ReliableConnectionState>`,
- access to the currently active `OmniMultiplexedConnection`.

Reserved transport health controls are only available to authenticated peers and do not grant
application capabilities.

## Multiplexed RPC

`OmniMultiplexedConnection` places a single reader on each encrypted socket and dispatches:

- concurrent requests,
- correlated responses,
- events,
- stream chunks,
- transport control messages.

Concurrent sends allocate their encryption sequence number inside the same critical section that writes
the frame. This prevents two writers from reversing sequence order on the TCP stream.

## USB / ADB tunnels

The wire protocol is ordinary authenticated TCP and does not depend on Wi-Fi.

A developer or future desktop companion can carry it through an ADB tunnel without weakening
OmniLink authentication.

Desktop connecting to an Android-side server:

```bash
adb forward tcp:49371 tcp:49371
```

The desktop client can then connect to:

```text
127.0.0.1:49371
```

Android connecting to a desktop-side server can use an ADB reverse tunnel where the device/ADB
environment supports it:

```bash
adb reverse tcp:49371 tcp:49371
```

The ADB tunnel is only transport. OmniLink still performs its normal signed mutual handshake, peer
pinning, encryption and capability authorization inside that tunnel.

## JitPack multi-module coordinates

JitPack supports multi-module Gradle projects. The repository aggregate can still be consumed with the
normal repository coordinate, while individual modules can be selected with the repository-qualified
group and module artifact id.

For consumers that want only the JVM transport:

```kotlin
implementation(
    "com.github.obieda-hussien.OmniLinkSDK:omni-link-transport:v3.1.0"
)
```

For first-party Android consumers:

```kotlin
implementation(
    "com.github.obieda-hussien.OmniLinkSDK:omni-link-sdk:v3.1.0"
)
```

The repository aggregate remains:

```kotlin
implementation("com.github.obieda-hussien:OmniLinkSDK:v3.1.0")
```

Prefer the exact module when you do not need the full repository surface.


## Which trust profile should a desktop/device peer get?

### Unknown peer

Reject by default.

### Newly user-paired personal device

Start with:

```text
PAIRED
```

Use the chat sandbox until the device's ownership and intended role are verified.

### Official Omni desktop companion

After explicit verification, use:

```text
FIRST_PARTY
```

with explicit inbound/outbound ACLs. FIRST_PARTY is not an excuse to store `*` automatically.

### External organization / partner device

Use:

```text
TRUSTED_PARTNER
```

and allow only the capabilities in the integration contract.

### CORE

Reserve for narrowly defined infrastructure that really needs core authority.

Do not use CORE as "FIRST_PARTY but easier."

## Android third-party note

A differently-signed Android partner that only needs network/device integration can use the pure JVM
transport artifact without consuming the first-party Android AAR.

If that Android app needs a hardware-backed local transport identity, it can implement the
`SigningIdentity` interface with Android Keystore in its own project. The built-in
`AndroidKeystoreSigningIdentity` adapter lives in the first-party Android SDK module.

Do not add the full Android AAR to an unrelated app merely to copy this helper.

## Payload guidance

The default encrypted frame maximum is 4 MiB.

The binary message codec can represent a larger payload, but the secure-session frame cap is the
effective default.

For large files:

- chunk at application level using STREAM_CHUNK;
- or use a dedicated file transfer path;
- do not simply raise the frame limit to hundreds of megabytes.

Large-stream automatic chunking/backpressure remains future work.

## Remaining future transport work

Not yet implemented by the 1.4 runtime:

- hardware-backed key-attestation verification;
- mDNS/NSD discovery with explicit user approval;
- session-resumption tickets;
- durable request outbox/inbox across process death;
- fully credit-based large-stream backpressure;
- dedicated large-file transfer;
- QUIC or alternative transport adapters;
- benchmark regression budgets.

Multiplexing, heartbeat, reconnect, exponential backoff and circuit breaker are already implemented in
1.4 and are no longer future items.

## Integration references

- [INTEGRATION_GUIDE.md](INTEGRATION_GUIDE.md)
- [SIGNING_TRUST.md](SIGNING_TRUST.md)
- [OMNILINK_TRUST_MESH.md](OMNILINK_TRUST_MESH.md)
- [CHANGELOG.md](CHANGELOG.md)
