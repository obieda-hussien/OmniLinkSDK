package com.omnilink.sdk

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.omnilink.transport.OmniTransportConstants
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Who a capability grant is about.
 *
 * A principal names exactly one kind of thing, and the two kinds are not interchangeable:
 *
 *  - an installed app: [packageName] plus the one to eight signing certificates the host observed;
 *  - a paired transport peer: [transportPeerId] plus the single key pinned for it, and no package
 *    and no app signers, because a peer is not an app.
 *
 * The two shapes never match each other, in either direction. A package name is an identifier a
 * desktop peer cannot hold, and a transport key proves possession of a key rather than the identity
 * of the binary behind it, so a grant minted for one must not authorize the other.
 */
@Serializable
data class GrantPrincipal(
    val packageName: String = "",
    val signerSha256: Set<String> = emptySet(),
    /** The paired transport peer, when this principal names a peer rather than an installed app. */
    val transportPeerId: String? = null,
    /** The SHA-256 fingerprint of the key pinned for [transportPeerId]. */
    val transportPublicKeySha256: String? = null
) {
    init {
        val peerId = transportPeerId
        val namesTransport = peerId != null || transportPublicKeySha256 != null
        if (namesTransport) {
            require(packageName.isBlank() && signerSha256.isEmpty()) {
                "a transport principal carries no package name and no app signers"
            }
            require(peerId != null && peerId.isNotBlank() && peerId.length <= MAX_PEER_ID_LENGTH) {
                "transportPeerId must be non-blank and no longer than $MAX_PEER_ID_LENGTH characters"
            }
            require(normalizeFingerprint(transportPublicKeySha256.orEmpty()) != null) {
                "transportPublicKeySha256 must be a SHA-256 fingerprint"
            }
        } else {
            require(packageName.isNotBlank() && packageName.length <= MAX_PACKAGE_NAME_LENGTH) {
                "packageName must be 1..$MAX_PACKAGE_NAME_LENGTH characters"
            }
            require(signerSha256.isNotEmpty() && signerSha256.size <= MAX_SIGNER_COUNT &&
                signerSha256.all { normalizeFingerprint(it) != null }
            ) {
                "signerSha256 must contain one or more SHA-256 fingerprints"
            }
        }
    }

    /** True when this principal names a transport peer instead of an installed app. */
    val isTransport: Boolean get() = transportPeerId != null

    internal fun canonical(): GrantPrincipal =
        if (isTransport) {
            copy(
                transportPublicKeySha256 =
                    normalizeFingerprint(transportPublicKeySha256.orEmpty()) ?: transportPublicKeySha256
            )
        } else {
            copy(signerSha256 = signerSha256.mapNotNull(::normalizeFingerprint).toSortedSet())
        }

    internal fun matches(other: GrantPrincipal): Boolean {
        if (isTransport != other.isTransport) return false
        if (isTransport) {
            return transportPeerId == other.transportPeerId &&
                normalizeFingerprint(transportPublicKeySha256.orEmpty()) ==
                normalizeFingerprint(other.transportPublicKeySha256.orEmpty())
        }
        return packageName == other.packageName &&
            signerSha256.mapNotNull(::normalizeFingerprint).toSet() ==
            other.signerSha256.mapNotNull(::normalizeFingerprint).toSet()
    }

    companion object {
        const val MAX_SIGNER_COUNT = 8
        const val MAX_PACKAGE_NAME_LENGTH = 255

        /**
         * The handshake frame that carries a peer id is the only bound the transport puts on one, so
         * this is the same bound rather than a stricter rule of our own: any peer the transport
         * accepts can be represented as a principal here. A tighter limit would belong at pairing,
         * where the user could be told about it, not silently in the ledger.
         */
        const val MAX_PEER_ID_LENGTH = OmniTransportConstants.MAX_HANDSHAKE_FRAME_BYTES
    }
}

/** An exact resource scope. Global access must be explicit; wildcards are not interpreted. */
@Serializable
data class CapabilityResourceScope(
    val resourceIds: Set<String> = emptySet(),
    val global: Boolean = false
) {
    init {
        require(global.xor(resourceIds.isNotEmpty())) {
            "scope must be either explicitly global or contain exact resource IDs"
        }
        require(resourceIds.all { it.isNotBlank() && it.length <= MAX_RESOURCE_ID_LENGTH }) {
            "resource IDs must be non-blank and at most $MAX_RESOURCE_ID_LENGTH characters"
        }
        require(resourceIds.size <= MAX_SCOPE_RESOURCES) {
            "scope cannot contain more than $MAX_SCOPE_RESOURCES resources"
        }
    }

    companion object {
        const val MAX_RESOURCE_ID_LENGTH = 512
        const val MAX_SCOPE_RESOURCES = 64
    }
}

@Serializable
data class CapabilityGrantRequest(
    val requester: GrantPrincipal,
    val provider: GrantPrincipal,
    val capability: String,
    val resourceScope: CapabilityResourceScope,
    /**
     * Why this capability is being asked for, in the words the user is shown.
     *
     * The ledger compares this byte for byte when it decides whether a stored decision still
     * applies, together with [dataScopes] and [risk]. It must therefore be a fixed phrase per
     * capability and scope: anything request-specific in it - a path, a count, a timestamp - makes
     * every stored decision stop matching, which silently turns
     * [CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE] into a no-op and asks the user
     * again on every call.
     */
    val purpose: String,
    val dataScopes: Set<DataScope> = emptySet(),
    val risk: CapabilityRisk = CapabilityRisk.LOW,
    val requestId: String,
    val actionId: String? = null,
    val sessionId: String? = null
) {
    init {
        require(capability.isNotBlank() && capability.length <= MAX_CAPABILITY_LENGTH)
        require(requestId.isNotBlank() && requestId.length <= MAX_TOKEN_LENGTH)
        require(actionId == null || actionId.isNotBlank() && actionId.length <= MAX_TOKEN_LENGTH)
        require(sessionId == null || sessionId.isNotBlank() && sessionId.length <= MAX_TOKEN_LENGTH)
        require(purpose.isNotBlank() && purpose.length <= MAX_PURPOSE_LENGTH)
    }

    companion object {
        const val MAX_CAPABILITY_LENGTH = 128
        const val MAX_TOKEN_LENGTH = 256
        const val MAX_PURPOSE_LENGTH = 2_048
        const val MAX_GRANT_RECORDS = 2_048
        const val MAX_BLOCKED_PAIRS = 512
    }

    internal fun canonical(): CapabilityGrantRequest = copy(
        requester = requester.canonical(),
        provider = provider.canonical(),
        resourceScope = resourceScope.copy(resourceIds = resourceScope.resourceIds.toSet()),
        dataScopes = dataScopes.toSet()
    )
}

@Serializable
enum class CapabilityGrantDecision {
    THIS_ACTION,
    THIS_CAPABILITY_ONCE,
    THIS_SESSION,
    ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE,
    DENY,
    BLOCK
}

@Serializable
data class CapabilityGrantRecord(
    val grantId: String,
    val requester: GrantPrincipal,
    val provider: GrantPrincipal,
    val capability: String,
    val resourceScope: CapabilityResourceScope,
    val purpose: String,
    val dataScopes: Set<DataScope>,
    val risk: CapabilityRisk,
    val decision: CapabilityGrantDecision,
    val requestId: String,
    val actionId: String? = null,
    val sessionId: String? = null,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long? = null
)

@Serializable
data class BlockedAppPair(
    val requester: GrantPrincipal,
    val provider: GrantPrincipal
)

@Serializable
data class CapabilityGrantSnapshot(
    val grants: List<CapabilityGrantRecord> = emptyList(),
    val blockedPairs: List<BlockedAppPair> = emptyList()
)

interface CapabilityGrantPersistence {
    /** Load must throw on corruption. Returning an empty snapshot on parse failure grants fail-open behavior. */
    fun load(): CapabilityGrantSnapshot
    /** Must durably commit before returning true. */
    fun save(snapshot: CapabilityGrantSnapshot): Boolean
    val supportsPersistentGrants: Boolean
}

class InMemoryCapabilityGrantPersistence : CapabilityGrantPersistence {
    private var snapshot = CapabilityGrantSnapshot()
    override val supportsPersistentGrants: Boolean = false

    @Synchronized
    override fun load(): CapabilityGrantSnapshot = snapshot.detachedCopy()

    @Synchronized
    override fun save(snapshot: CapabilityGrantSnapshot): Boolean {
        this.snapshot = snapshot.detachedCopy()
        return true
    }
}

class GrantStoreUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

@Serializable
private data class EncryptedGrantEnvelope(val version: Int, val iv: String, val ciphertext: String)

/**
 * The rules for reading a stored grant envelope, kept free of Android types so the version policy
 * can be tested on the JVM rather than only on a device.
 *
 * Version 2 can name a transport peer. Version 1 could only name an installed app, so it still
 * loads, and a version this build does not know is refused in both directions: an older build
 * reading a newer store fails closed instead of misreading a transport principal as an app with no
 * package.
 */
internal object GrantEnvelope {

    /** Version 2 adds transport principals; nothing else about the stored form changed. */
    const val CURRENT_VERSION = 2

    private val SUPPORTED_VERSIONS = 1..CURRENT_VERSION

    /**
     * The associated data binds the envelope to its version, so a version cannot be flipped without
     * the decryption failing, and a version 1 envelope still decrypts under the data it was written
     * with.
     */
    fun aad(packageName: String, preferencesName: String, version: Int): ByteArray =
        "$packageName:$preferencesName:$version".toByteArray(Charsets.UTF_8)

    fun requireSupported(version: Int) {
        require(version in SUPPORTED_VERSIONS) {
            "capability grant envelope version $version is not supported by this build"
        }
    }

    /**
     * Decodes a decrypted snapshot and enforces what its version could have written. A version 1
     * envelope that carries a transport principal is not a version 1 envelope, so it is refused
     * rather than read as an app with an empty package.
     */
    fun decodeSnapshot(version: Int, plaintext: String): CapabilityGrantSnapshot {
        requireSupported(version)
        val snapshot = OmniJson.instance.decodeFromString(CapabilityGrantSnapshot.serializer(), plaintext)
        if (version < CURRENT_VERSION) {
            require(snapshot.namesAppsOnly()) {
                "a version $version capability grant envelope cannot carry a transport principal"
            }
        }
        return snapshot
    }
}

private fun CapabilityGrantSnapshot.namesAppsOnly(): Boolean =
    grants.all { !it.requester.isTransport && !it.provider.isTransport } &&
        blockedPairs.all { !it.requester.isTransport && !it.provider.isTransport }

/**
 * Private app storage encrypted with an Android Keystore AES-GCM key. On Android versions without
 * Android Keystore AES support, persistent grants are unavailable and the ledger fails closed.
 */
class AndroidEncryptedCapabilityGrantPersistence(
    context: Context,
    private val preferencesName: String = "omnilink_capability_grants"
) : CapabilityGrantPersistence {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private fun aad(version: Int) = GrantEnvelope.aad(appContext.packageName, preferencesName, version)

    override val supportsPersistentGrants: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    override fun load(): CapabilityGrantSnapshot = synchronized(PREFERENCES_LOCK) {
        if (!supportsPersistentGrants) {
            throw GrantStoreUnavailableException("Android Keystore-backed grants require API 23 or newer")
        }
        val encoded = preferences.getString(KEY_SNAPSHOT, null) ?: return@synchronized CapabilityGrantSnapshot()
        try {
            require(encoded.length <= MAX_ENCRYPTED_ENVELOPE_CHARS) { "encrypted grant state exceeds size limit" }
            val envelope = OmniJson.instance.decodeFromString(EncryptedGrantEnvelope.serializer(), encoded)
            GrantEnvelope.requireSupported(envelope.version)
            val iv = Base64.decode(envelope.iv, Base64.NO_WRAP)
            val ciphertext = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
            require(iv.size == GCM_IV_BYTES && ciphertext.size >= GCM_TAG_BYTES / 8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BYTES, iv))
            cipher.updateAAD(aad(envelope.version))
            val plaintext = cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
            GrantEnvelope.decodeSnapshot(envelope.version, plaintext)
        } catch (error: Exception) {
            throw GrantStoreUnavailableException("Encrypted capability grant data is unreadable; authorization is disabled", error)
        }
    }

    override fun save(snapshot: CapabilityGrantSnapshot): Boolean = synchronized(PREFERENCES_LOCK) {
        if (!supportsPersistentGrants) return@synchronized false
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(aad(GrantEnvelope.CURRENT_VERSION))
            val plaintext = OmniJson.instance.encodeToString(CapabilityGrantSnapshot.serializer(), snapshot)
                .toByteArray(Charsets.UTF_8)
            require(plaintext.size <= MAX_GRANT_SNAPSHOT_BYTES) { "capability grant state exceeds size limit" }
            val encrypted = cipher.doFinal(plaintext)
            val envelope = EncryptedGrantEnvelope(
                version = GrantEnvelope.CURRENT_VERSION,
                iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
                ciphertext = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            )
            preferences.edit()
                .putString(KEY_SNAPSHOT, OmniJson.instance.encodeToString(EncryptedGrantEnvelope.serializer(), envelope))
                .commit()
        } catch (error: Exception) {
            throw GrantStoreUnavailableException("Could not durably save capability grants", error)
        }
    }

    /** Call only after host UI has made the user review this unreadable grant store. */
    fun resetAfterUserReview(): Boolean = synchronized(PREFERENCES_LOCK) {
        val cleared = runCatching { preferences.edit().remove(KEY_SNAPSHOT).commit() }.getOrDefault(false)
        if (!cleared) return@synchronized false
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            keyStore.deleteEntry(keyAlias(appContext.packageName, preferencesName))
        }.isSuccess
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val alias = keyAlias(appContext.packageName, preferencesName)
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            throw GrantStoreUnavailableException("Android Keystore AES keys require API 23 or newer")
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }
    }

    private fun keyAlias(packageName: String, name: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$packageName:$name".toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "omnilink_grants_v1_$digest"
    }

    private companion object {
        const val KEY_SNAPSHOT = "encrypted_snapshot_v1"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BYTES = 128
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val MAX_GRANT_SNAPSHOT_BYTES = 2 * 1024 * 1024
        const val MAX_ENCRYPTED_ENVELOPE_CHARS = 3 * 1024 * 1024
        val PREFERENCES_LOCK = Any()
    }
}

sealed interface CapabilityAuthorization {
    data class Allowed(val grantId: String, val decision: CapabilityGrantDecision) : CapabilityAuthorization
    data class Denied(val reason: String) : CapabilityAuthorization
}

enum class GrantMutationResult {
    RECORDED,
    REQUIRES_DURABLE_STORAGE,
    INVALID_REQUEST,
    LIMIT_REACHED,
    STORAGE_UNAVAILABLE
}

/**
 * Synchronous, exact-scope grant ledger. Call from a worker thread when using Android encrypted
 * persistence because every update is committed before it can authorize an operation.
 */
class CapabilityGrantLedger(
    private val persistence: CapabilityGrantPersistence,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { java.util.UUID.randomUUID().toString() }
) {
    private val lock = Any()
    private val revocationListeners = CopyOnWriteArraySet<(Set<String>) -> Unit>()
    private var storageHealthy = true
    private var snapshot = try {
        persistence.load().deepCopy().canonical()
    } catch (_: Exception) {
        storageHealthy = false
        CapabilityGrantSnapshot()
    }

    fun addRevocationListener(listener: (Set<String>) -> Unit): Closeable {
        revocationListeners += listener
        return Closeable { revocationListeners -= listener }
    }

    fun recordDecision(
        request: CapabilityGrantRequest,
        decision: CapabilityGrantDecision
    ): GrantMutationResult {
        val normalized = request.canonical()
        var revokedIds = emptySet<String>()
        val result = synchronized(lock) {
            if (!storageHealthy) return@synchronized GrantMutationResult.STORAGE_UNAVAILABLE
            if (decision in setOf(
                    CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE,
                    CapabilityGrantDecision.BLOCK
                ) &&
                !persistence.supportsPersistentGrants
            ) return@synchronized GrantMutationResult.REQUIRES_DURABLE_STORAGE
            if (decision == CapabilityGrantDecision.THIS_ACTION && normalized.actionId == null) {
                return@synchronized GrantMutationResult.INVALID_REQUEST
            }
            if (decision == CapabilityGrantDecision.THIS_CAPABILITY_ONCE && normalized.requestId.isBlank()) {
                return@synchronized GrantMutationResult.INVALID_REQUEST
            }
            if (decision == CapabilityGrantDecision.THIS_SESSION && normalized.sessionId == null) {
                return@synchronized GrantMutationResult.INVALID_REQUEST
            }
            if (decision == CapabilityGrantDecision.DENY && normalized.actionId == null && normalized.requestId.isBlank()) {
                return@synchronized GrantMutationResult.INVALID_REQUEST
            }

            val currentTime = nowEpochMs()
            val previous = snapshot
            val matching = snapshot.grants.filter { it.sameTarget(normalized) }
            val kept = snapshot.grants.filterNot { it.sameTarget(normalized) }
            revokedIds = matching.filter { it.decision.isAllow() }.map { it.grantId }.toSet()
            val newGrantId = idGenerator()
            if (newGrantId.isBlank() || newGrantId.length > CapabilityGrantRequest.MAX_TOKEN_LENGTH ||
                snapshot.grants.any { it.grantId == newGrantId }
            ) return@synchronized GrantMutationResult.INVALID_REQUEST
            val newRecord = CapabilityGrantRecord(
                grantId = newGrantId,
                requester = normalized.requester,
                provider = normalized.provider,
                capability = normalized.capability,
                resourceScope = normalized.resourceScope,
                purpose = normalized.purpose,
                dataScopes = normalized.dataScopes,
                risk = normalized.risk,
                decision = decision,
                requestId = normalized.requestId,
                actionId = normalized.actionId,
                sessionId = normalized.sessionId,
                createdAtEpochMs = currentTime,
                expiresAtEpochMs = expiryFor(decision, currentTime)
            )
            val blocked = snapshot.blockedPairs.toMutableList()
            if (decision == CapabilityGrantDecision.BLOCK) {
                blocked.removeAll { it.samePair(normalized.requester, normalized.provider) }
                blocked += BlockedAppPair(normalized.requester, normalized.provider)
                // A block applies to the complete app pair, so revoke every existing grant for it.
                val pairGrants = snapshot.grants.filter {
                    it.requester.matches(normalized.requester) && it.provider.matches(normalized.provider) && it.decision.isAllow()
                }
                revokedIds = pairGrants.map { it.grantId }.toSet()
                val updated = CapabilityGrantSnapshot(
                    grants = kept.filterNot {
                        it.requester.matches(normalized.requester) && it.provider.matches(normalized.provider)
                    },
                    blockedPairs = blocked
                )
                if (updated.grants.size > CapabilityGrantRequest.MAX_GRANT_RECORDS ||
                    updated.blockedPairs.size > CapabilityGrantRequest.MAX_BLOCKED_PAIRS
                ) return@synchronized GrantMutationResult.LIMIT_REACHED
                persistOrRollback(previous, updated) ?: return@synchronized GrantMutationResult.STORAGE_UNAVAILABLE
                return@synchronized GrantMutationResult.RECORDED
            }
            val updated = CapabilityGrantSnapshot(
                grants = kept + newRecord,
                blockedPairs = blocked
            )
            if (updated.grants.size > CapabilityGrantRequest.MAX_GRANT_RECORDS ||
                updated.blockedPairs.size > CapabilityGrantRequest.MAX_BLOCKED_PAIRS
            ) return@synchronized GrantMutationResult.LIMIT_REACHED
            persistOrRollback(previous, updated) ?: return@synchronized GrantMutationResult.STORAGE_UNAVAILABLE
            GrantMutationResult.RECORDED
        }
        if (result != GrantMutationResult.RECORDED && storageHealthy) {
            revokedIds = emptySet()
        }
        notifyRevoked(revokedIds)
        return result
    }

    fun authorize(request: CapabilityGrantRequest): CapabilityAuthorization {
        val normalized = request.canonical()
        var revokedIds = emptySet<String>()
        val result = synchronized(lock) {
            if (!storageHealthy) return@synchronized CapabilityAuthorization.Denied("grant_store_unavailable")
            if (snapshot.blockedPairs.any { it.samePair(normalized.requester, normalized.provider) }) {
                return@synchronized CapabilityAuthorization.Denied("app_pair_blocked")
            }
            val currentTime = nowEpochMs()
            val expired = snapshot.grants.filter { it.expiresAtEpochMs?.let { expiry -> expiry <= currentTime } == true }
            if (expired.isNotEmpty()) {
                revokedIds = expired.filter { it.decision.isAllow() }.map { it.grantId }.toSet()
                val previous = snapshot
                val updated = snapshot.copy(grants = snapshot.grants - expired.toSet())
                if (persistOrRollback(previous, updated) == null) {
                    return@synchronized CapabilityAuthorization.Denied("grant_store_unavailable")
                }
            }

            val targetRecords = snapshot.grants.filter { it.sameTarget(normalized) }
            val denial = targetRecords.lastOrNull {
                it.decision == CapabilityGrantDecision.DENY &&
                    it.matchesConsentDetails(normalized) && it.matchesAction(normalized)
            }
            if (denial != null) return@synchronized CapabilityAuthorization.Denied("user_denied")

            val grant = targetRecords.lastOrNull {
                it.matchesConsentDetails(normalized) && it.matchesGrant(normalized)
            }
                ?: return@synchronized CapabilityAuthorization.Denied("no_matching_grant")

            if (grant.decision == CapabilityGrantDecision.THIS_ACTION ||
                grant.decision == CapabilityGrantDecision.THIS_CAPABILITY_ONCE
            ) {
                val previous = snapshot
                val updated = snapshot.copy(grants = snapshot.grants - grant)
                if (persistOrRollback(previous, updated) == null) {
                    return@synchronized CapabilityAuthorization.Denied("grant_store_unavailable")
                }
            }
            CapabilityAuthorization.Allowed(grant.grantId, grant.decision)
        }
        notifyRevoked(revokedIds)
        return result
    }

    fun revoke(grantId: String): Boolean {
        var revokedIds = emptySet<String>()
        val success = synchronized(lock) {
            if (!storageHealthy) return@synchronized false
            val match = snapshot.grants.firstOrNull { it.grantId == grantId } ?: return@synchronized false
            revokedIds = if (match.decision.isAllow()) setOf(grantId) else emptySet()
            val previous = snapshot
            val updated = snapshot.copy(grants = snapshot.grants.filterNot { it.grantId == grantId })
            if (persistOrRollback(previous, updated) == null) return@synchronized false
            true
        }
        notifyRevoked(revokedIds)
        return success
    }

    fun revokeIdentity(identity: GrantPrincipal): Int {
        val principal = identity.canonical()
        var revokedIds = emptySet<String>()
        val count = synchronized(lock) {
            if (!storageHealthy) return@synchronized 0
            val removed = snapshot.grants.filter {
                it.requester.matches(principal) || it.provider.matches(principal)
            }
            val blocked = snapshot.blockedPairs.filterNot {
                it.requester.matches(principal) || it.provider.matches(principal)
            }
            if (removed.isEmpty() && blocked.size == snapshot.blockedPairs.size) return@synchronized 0
            revokedIds = removed.filter { it.decision.isAllow() }.map { it.grantId }.toSet()
            val previous = snapshot
            val updated = snapshot.copy(grants = snapshot.grants - removed.toSet(), blockedPairs = blocked)
            if (persistOrRollback(previous, updated) == null) return@synchronized 0
            removed.size
        }
        notifyRevoked(revokedIds)
        return count
    }

    fun revokeCapability(
        requester: GrantPrincipal,
        provider: GrantPrincipal,
        capability: String,
        resourceScope: CapabilityResourceScope? = null
    ): Int {
        val requesterKey = requester.canonical()
        val providerKey = provider.canonical()
        var revokedIds = emptySet<String>()
        val count = synchronized(lock) {
            if (!storageHealthy) return@synchronized 0
            val removed = snapshot.grants.filter {
                it.decision.isAllow() &&
                    it.requester.matches(requesterKey) &&
                    it.provider.matches(providerKey) &&
                    it.capability == capability &&
                    (resourceScope == null || it.resourceScope == resourceScope)
            }
            if (removed.isEmpty()) return@synchronized 0
            revokedIds = removed.map { it.grantId }.toSet()
            val previous = snapshot
            val updated = snapshot.copy(grants = snapshot.grants - removed.toSet())
            if (persistOrRollback(previous, updated) == null) return@synchronized 0
            removed.size
        }
        notifyRevoked(revokedIds)
        return count
    }

    fun endSession(sessionId: String): Int {
        if (sessionId.isBlank()) return 0
        var revokedIds = emptySet<String>()
        val count = synchronized(lock) {
            if (!storageHealthy) return@synchronized 0
            val removed = snapshot.grants.filter {
                it.decision == CapabilityGrantDecision.THIS_SESSION && it.sessionId == sessionId
            }
            if (removed.isEmpty()) return@synchronized 0
            revokedIds = removed.map { it.grantId }.toSet()
            val previous = snapshot
            val updated = snapshot.copy(grants = snapshot.grants - removed.toSet())
            if (persistOrRollback(previous, updated) == null) return@synchronized 0
            removed.size
        }
        notifyRevoked(revokedIds)
        return count
    }

    fun unblockPair(requester: GrantPrincipal, provider: GrantPrincipal): Boolean {
        val requesterKey = requester.canonical()
        val providerKey = provider.canonical()
        return synchronized(lock) {
            if (!storageHealthy) return@synchronized false
            val updatedBlocks = snapshot.blockedPairs.filterNot {
                it.samePair(requesterKey, providerKey)
            }
            if (updatedBlocks.size == snapshot.blockedPairs.size) return@synchronized false
            val previous = snapshot
            val updated = snapshot.copy(blockedPairs = updatedBlocks)
            persistOrRollback(previous, updated) != null
        }
    }

    /** Returns a detached snapshot for host review UI; modifying it cannot change the ledger. */
    fun currentSnapshot(): CapabilityGrantSnapshot = synchronized(lock) { snapshot.deepCopy() }

    private fun persistOrRollback(previous: CapabilityGrantSnapshot, updated: CapabilityGrantSnapshot): Boolean? {
        snapshot = updated
        val stored = runCatching { persistence.save(updated.deepCopy()) }.getOrDefault(false)
        if (!stored) {
            snapshot = previous
            storageHealthy = false
            return null
        }
        return true
    }

    private fun expiryFor(decision: CapabilityGrantDecision, now: Long): Long? = when (decision) {
        CapabilityGrantDecision.THIS_ACTION,
        CapabilityGrantDecision.THIS_CAPABILITY_ONCE,
        CapabilityGrantDecision.DENY -> now + ONE_TIME_TTL_MS
        CapabilityGrantDecision.THIS_SESSION -> now + SESSION_MAX_TTL_MS
        CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE,
        CapabilityGrantDecision.BLOCK -> null
    }

    private fun notifyRevoked(ids: Set<String>) {
        if (ids.isEmpty()) return
        val listeners = revocationListeners.iterator()
        while (listeners.hasNext()) {
            val listener = listeners.next()
            runCatching { listener(ids) }
        }
    }

    private fun CapabilityGrantSnapshot.canonical() = copy(
        grants = grants.map {
            it.copy(
                requester = it.requester.canonical(),
                provider = it.provider.canonical(),
                resourceScope = it.resourceScope.copy(resourceIds = it.resourceScope.resourceIds.toSet()),
                dataScopes = it.dataScopes.toSet()
            )
        },
        blockedPairs = blockedPairs.map {
            BlockedAppPair(it.requester.canonical(), it.provider.canonical())
        }
    )

    private fun CapabilityGrantSnapshot.deepCopy() = detachedCopy()

    private fun CapabilityGrantRecord.sameTarget(request: CapabilityGrantRequest): Boolean =
        requester.matches(request.requester) && provider.matches(request.provider) &&
            capability == request.capability && resourceScope == request.resourceScope

    private fun CapabilityGrantRecord.matchesConsentDetails(request: CapabilityGrantRequest): Boolean =
        purpose == request.purpose && dataScopes == request.dataScopes && risk == request.risk

    private fun CapabilityGrantRecord.matchesAction(request: CapabilityGrantRequest): Boolean =
        actionId != null && actionId == request.actionId ||
            actionId == null && requestId == request.requestId

    private fun CapabilityGrantRecord.matchesGrant(request: CapabilityGrantRequest): Boolean = when (decision) {
        CapabilityGrantDecision.THIS_ACTION -> actionId != null && actionId == request.actionId
        CapabilityGrantDecision.THIS_CAPABILITY_ONCE -> requestId == request.requestId
        CapabilityGrantDecision.THIS_SESSION -> sessionId != null && sessionId == request.sessionId
        CapabilityGrantDecision.ALWAYS_FOR_THIS_CAPABILITY_AND_SCOPE -> true
        CapabilityGrantDecision.DENY,
        CapabilityGrantDecision.BLOCK -> false
    }

    private fun CapabilityGrantDecision.isAllow(): Boolean = this != CapabilityGrantDecision.DENY && this != CapabilityGrantDecision.BLOCK

    private fun BlockedAppPair.samePair(requester: GrantPrincipal, provider: GrantPrincipal): Boolean =
        this.requester.matches(requester) && this.provider.matches(provider)

    private companion object {
        const val ONE_TIME_TTL_MS = 10 * 60 * 1000L
        const val SESSION_MAX_TTL_MS = 24 * 60 * 60 * 1000L
    }
}

private fun normalizeFingerprint(value: String): String? {
    val normalized = value.replace(":", "").replace(" ", "").lowercase()
    return normalized.takeIf { it.length == 64 && it.all { char -> char in '0'..'9' || char in 'a'..'f' } }
}

private fun CapabilityGrantSnapshot.detachedCopy(): CapabilityGrantSnapshot = copy(
    grants = grants.map {
        it.copy(
            requester = it.requester.copy(signerSha256 = it.requester.signerSha256.toSet()),
            provider = it.provider.copy(signerSha256 = it.provider.signerSha256.toSet()),
            resourceScope = it.resourceScope.copy(resourceIds = it.resourceScope.resourceIds.toSet()),
            dataScopes = it.dataScopes.toSet()
        )
    },
    blockedPairs = blockedPairs.map {
        BlockedAppPair(
            it.requester.copy(signerSha256 = it.requester.signerSha256.toSet()),
            it.provider.copy(signerSha256 = it.provider.signerSha256.toSet())
        )
    }
)
