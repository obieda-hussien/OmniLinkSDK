package com.omnilink.sdk

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import com.omnilink.transport.OmniTransportConstants
import com.omnilink.transport.PeerRole
import com.omnilink.transport.SigningIdentity
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Long-lived network signing identity stored in AndroidKeyStore.
 *
 * This is deliberately separate from the APK signing private key: Android devices never receive the
 * developer's APK signing private key. The transport key proves continuity of the paired device/app
 * instance, while [platformSignerSha256] binds the signed handshake to the locally-observed APK
 * signer certificate for policy/audit.
 */
class AndroidKeystoreSigningIdentity private constructor(
    override val peerId: String,
    override val role: PeerRole,
    private val privateKey: PrivateKey,
    private val publicKey: PublicKey,
    override val platformSignerSha256: Set<String>
) : SigningIdentity {

    override val publicKeyEncoded: ByteArray
        get() = publicKey.encoded.clone()

    /**
     * Whether the private key lives in secure hardware, according to the platform. False on a
     * device, a key, or an API level where the platform reports nothing, so a caller that shows
     * this to a user is reporting a fact rather than an assumption.
     */
    fun isInsideSecureHardware(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) secureHardwareReport() else false

    /**
     * The API 23+ half of [isInsideSecureHardware]. A key only exists here on a device that passed
     * [isSupported], so below API 23 there is nothing to ask about.
     */
    @TargetApi(Build.VERSION_CODES.M)
    private fun secureHardwareReport(): Boolean = runCatching {
        val factory = KeyFactory.getInstance(OmniTransportConstants.KEY_ALGORITHM)
        val info = factory.getKeySpec(privateKey, KeyInfo::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // API 31 deprecated the boolean in favour of a named level. The two agree: software
            // and unknown are not hardware, and every other reported level is a hardware-backed
            // one (TEE, StrongBox, or the API 31 secure-hardware level).
            when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_SOFTWARE,
                KeyProperties.SECURITY_LEVEL_UNKNOWN -> false
                else -> true
            }
        } else {
            @Suppress("DEPRECATION")
            val legacy = info.isInsideSecureHardware
            legacy
        }
    }.getOrDefault(false)

    override fun sign(data: ByteArray): ByteArray {
        val signer = Signature.getInstance(OmniTransportConstants.SIGNATURE_ALGORITHM)
        signer.initSign(privateKey)
        signer.update(data)
        return signer.sign()
    }

    companion object {
        const val DEFAULT_ALIAS_PREFIX = "omnilink.transport.identity."

        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

        /**
         * Create or load the long-lived transport identity in AndroidKeyStore.
         *
         * The private key is generated in secure hardware and never leaves it: the caller can sign
         * with it but cannot read it, which is the property a pinned transport identity needs.
         *
         * [strongBox] asks for a StrongBox-backed key where the device has one (API 28+). A device
         * without StrongBox, or one that refuses the request, falls back to the TEE-backed key with
         * no change in behaviour and no error. A StrongBox key and a TEE key cannot share an alias,
         * so switching backing for an existing peer needs a new alias and a new pairing.
         */
        fun createOrLoad(
            context: Context,
            peerId: String,
            role: PeerRole = PeerRole.ANDROID,
            alias: String = DEFAULT_ALIAS_PREFIX + peerId,
            strongBox: Boolean = false
        ): AndroidKeystoreSigningIdentity {
            require(peerId.isNotBlank()) { "peerId must not be blank" }
            check(isSupported()) {
                "AndroidKeyStore EC transport identity requires API 23+. " +
                    "Use a custom SigningIdentity on API 21-22."
            }
            return Api23.createOrLoad(context.applicationContext, peerId, role, alias, strongBox)
        }
    }

    @TargetApi(Build.VERSION_CODES.M)
    private object Api23 {
        fun createOrLoad(
            context: Context,
            peerId: String,
            role: PeerRole,
            alias: String,
            strongBox: Boolean
        ): AndroidKeystoreSigningIdentity {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

            if (!keyStore.containsAlias(alias)) {
                generate(keyStore, alias, strongBox)
            }

            val privateKey = keyStore.getKey(alias, null) as? PrivateKey
                ?: error("AndroidKeyStore alias '$alias' has no private key")
            val publicKey = keyStore.getCertificate(alias)?.publicKey
                ?: error("AndroidKeyStore alias '$alias' has no public key")

            val signerHashes = SigningCertificateUtils
                .sha256ForPackage(context, context.packageName)
                .map { it.lowercase().replace(":", "").replace(" ", "") }
                .toSet()

            return AndroidKeystoreSigningIdentity(
                peerId = peerId,
                role = role,
                privateKey = privateKey,
                publicKey = publicKey,
                platformSignerSha256 = signerHashes
            )
        }

        /**
         * Generate the key pair for [alias], falling back to the TEE when StrongBox is refused.
         *
         * A device may advertise StrongBox and still refuse the request, and some throw from
         * initialisation or from generation. Either way the TEE-backed key is the fallback and not
         * an error: the identity has the same shape either way. An alias the refused attempt left
         * behind is cleared first, because a StrongBox key and a TEE key cannot share one. The
         * fallback re-runs the same builder, so a genuine argument error still surfaces there.
         */
        private fun generate(keyStore: KeyStore, alias: String, strongBox: Boolean) {
            if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    generateKey(alias, strongBoxBacked = true)
                    return
                } catch (e: Exception) {
                    runCatching { keyStore.deleteEntry(alias) }
                }
            }
            generateKey(alias, strongBoxBacked = false)
        }

        private fun generateKey(alias: String, strongBoxBacked: Boolean) {
            val generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC,
                "AndroidKeyStore"
            )
            val builder = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec(OmniTransportConstants.KEY_CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
            if (strongBoxBacked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                builder.setIsStrongBoxBacked(true)
            }
            generator.initialize(builder.build())
            generator.generateKeyPair()
        }
    }
}
