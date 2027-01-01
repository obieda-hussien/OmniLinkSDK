package com.omnilink.transport

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.SignatureException
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

interface SigningIdentity {
    val peerId: String
    val role: PeerRole
    val publicKeyEncoded: ByteArray
    val platformSignerSha256: Set<String>

    fun sign(data: ByteArray): ByteArray

    /**
     * SHA-256 over the X.509 SubjectPublicKeyInfo encoding in [publicKeyEncoded]. This is the value
     * a peer pins, so it is defined over SPKI and not over a SEC1 point.
     */
    fun publicKeySha256(): String = sha256Hex(publicKeyEncoded)
}

class JvmEcSigningIdentity private constructor(
    override val peerId: String,
    override val role: PeerRole,
    private val privateKey: PrivateKey,
    private val publicKey: PublicKey,
    override val platformSignerSha256: Set<String>
) : SigningIdentity {

    override val publicKeyEncoded: ByteArray
        get() = publicKey.encoded.clone()

    override fun sign(data: ByteArray): ByteArray {
        val signature = Signature.getInstance(OmniTransportConstants.SIGNATURE_ALGORITHM)
        signature.initSign(privateKey)
        signature.update(data)
        return signature.sign()
    }

    fun export(): ExportedJvmIdentity = ExportedJvmIdentity(
        peerId = peerId,
        role = role,
        privateKeyPkcs8Hex = privateKey.encoded.toHex(),
        publicKeyX509Hex = publicKey.encoded.toHex(),
        platformSignerSha256 = platformSignerSha256
    )

    companion object {
        fun generate(
            peerId: String,
            role: PeerRole,
            platformSignerSha256: Set<String> = emptySet()
        ): JvmEcSigningIdentity {
            require(peerId.isNotBlank()) { "peerId must not be blank" }

            val generator = KeyPairGenerator.getInstance(OmniTransportConstants.KEY_ALGORITHM)
            generator.initialize(ECGenParameterSpec(OmniTransportConstants.KEY_CURVE))
            val pair = generator.generateKeyPair()

            return fromKeyPair(peerId, role, pair, platformSignerSha256)
        }

        fun import(exported: ExportedJvmIdentity): JvmEcSigningIdentity {
            val factory = KeyFactory.getInstance(OmniTransportConstants.KEY_ALGORITHM)
            val privateKey = factory.generatePrivate(
                PKCS8EncodedKeySpec(exported.privateKeyPkcs8Hex.hexToBytes())
            )
            val publicKey = factory.generatePublic(
                X509EncodedKeySpec(exported.publicKeyX509Hex.hexToBytes())
            )
            return JvmEcSigningIdentity(
                exported.peerId,
                exported.role,
                privateKey,
                publicKey,
                exported.platformSignerSha256
            )
        }

        private fun fromKeyPair(
            peerId: String,
            role: PeerRole,
            pair: KeyPair,
            platformSignerSha256: Set<String>
        ) = JvmEcSigningIdentity(
            peerId = peerId,
            role = role,
            privateKey = pair.private,
            publicKey = pair.public,
            platformSignerSha256 = platformSignerSha256.map(::normalizeFingerprint).toSet()
        )
    }
}

@kotlinx.serialization.Serializable
data class ExportedJvmIdentity(
    val peerId: String,
    val role: PeerRole,
    val privateKeyPkcs8Hex: String,
    val publicKeyX509Hex: String,
    val platformSignerSha256: Set<String> = emptySet()
)

internal fun decodeEcPublicKey(encoded: ByteArray): PublicKey =
    try {
        KeyFactory.getInstance(OmniTransportConstants.KEY_ALGORITHM)
            .generatePublic(X509EncodedKeySpec(encoded))
    } catch (e: Exception) {
        throw PeerAuthenticationException(
            "Public key is not a P-256 X.509 SubjectPublicKeyInfo (${encoded.size} bytes). " +
                "The transport carries SPKI keys, about 91 bytes; a raw 65-byte SEC1 point is a " +
                "different encoding of the same key and must be wrapped in SPKI before sending. " +
                "Pinned fingerprints are SHA-256 over the SPKI bytes.",
            rejectionCode = "unsupported_public_key_encoding"
        )
    }

/**
 * Verify an ECDSA signature over SHA-256.
 *
 * The wire format is ASN.1 DER, a `SEQUENCE` of two `INTEGER`s, which is what `SHA256withECDSA`
 * produces and consumes on the JVM. A peer built on another stack that sends raw r||s (64 bytes)
 * fails here, and the failure names the encoding instead of blaming the key. Signatures are
 * randomized, so callers verify rather than compare bytes.
 */
internal fun verifySignature(
    publicKeyEncoded: ByteArray,
    data: ByteArray,
    signatureBytes: ByteArray
): Boolean {
    if (!isDerEcdsaSignature(signatureBytes)) {
        throw PeerAuthenticationException(
            "Signature is not an ASN.1 DER ECDSA value over SHA-256: expected a DER SEQUENCE of " +
                "two INTEGERs (typically 70 to 72 bytes for P-256), got ${signatureBytes.size} " +
                "bytes. A raw r||s pair is not accepted.",
            rejectionCode = "unsupported_signature_encoding"
        )
    }
    return try {
        Signature.getInstance(OmniTransportConstants.SIGNATURE_ALGORITHM).run {
            initVerify(decodeEcPublicKey(publicKeyEncoded))
            update(data)
            verify(signatureBytes)
        }
    } catch (_: SignatureException) {
        // Well-formed DER that does not match this key and data is a plain mismatch.
        false
    }
}

/**
 * Shape check for an ASN.1 DER `ECDSA-Sig-Value` with a single-byte length prefix, which is what a
 * P-256 signature always uses. Rejecting anything else here gives a peer that sends another
 * encoding a named error instead of a silent false.
 */
private fun isDerEcdsaSignature(bytes: ByteArray): Boolean {
    if (bytes.size < 8 || bytes.size > 72) return false
    if (bytes[0] != 0x30.toByte()) return false
    if ((bytes[1].toInt() and 0xFF) != bytes.size - 2) return false
    if (bytes[2] != 0x02.toByte()) return false
    val rLength = bytes[3].toInt() and 0xFF
    if (rLength <= 0 || 4 + rLength + 2 > bytes.size) return false
    val sTagIndex = 4 + rLength
    if (bytes[sTagIndex] != 0x02.toByte()) return false
    val sLength = bytes[sTagIndex + 1].toInt() and 0xFF
    if (sLength <= 0) return false
    return sTagIndex + 2 + sLength == bytes.size
}
