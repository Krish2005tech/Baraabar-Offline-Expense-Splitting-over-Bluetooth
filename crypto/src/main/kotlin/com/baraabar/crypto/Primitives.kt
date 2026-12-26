package com.baraabar.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A device's long-term signing key: ECDSA P-256 with SHA-256 (design §2).
 * In the app the private key lives in the Android Keystore and never leaves
 * it; tests and simulations use [SoftwareSigner].
 */
interface DeviceSigner {
    /** X.509 SubjectPublicKeyInfo encoding (91 bytes for P-256). The device ID is derived from it. */
    val publicKey: ByteArray

    /** DER-encoded ECDSA signature over [message]. */
    fun sign(message: ByteArray): ByteArray
}

/** A signer whose private key is an ordinary JCA object, for tests and simulations. */
class SoftwareSigner(private val keyPair: KeyPair) : DeviceSigner {
    override val publicKey: ByteArray = keyPair.public.encoded

    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance(Ecdsa.ALGORITHM).run {
            initSign(keyPair.private)
            update(message)
            sign()
        }

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): SoftwareSigner = SoftwareSigner(P256.generateKeyPair(random))
    }
}

object Ecdsa {
    const val ALGORITHM = "SHA256withECDSA"

    /** False for a wrong signature, a malformed key or signature, or a key that isn't on P-256. Never throws. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        val key = P256.decodePublicKey(publicKey)
        Signature.getInstance(ALGORITHM).run {
            initVerify(key)
            update(message)
            verify(signature)
        }
    } catch (e: Exception) {
        false
    }
}

/** NIST P-256 helpers: key generation, encoding and validation. */
object P256 {
    val params: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
    }

    /** Size of an uncompressed point: 0x04 ‖ x ‖ y. */
    const val RAW_POINT_BYTES = 65

    fun generateKeyPair(random: SecureRandom = SecureRandom()): KeyPair =
        KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), random)
            generateKeyPair()
        }

    /** Parses an X.509 public key and checks that it really is a P-256 point. */
    fun decodePublicKey(encoded: ByteArray): ECPublicKey {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) as? ECPublicKey
            ?: throw IllegalArgumentException("not an EC key")
        require(key.params.order == params.order && key.params.curve == params.curve) { "not a P-256 key" }
        require(isOnCurve(key.w)) { "point not on curve" }
        return key
    }

    fun rawPoint(key: PublicKey): ByteArray {
        val w = (key as ECPublicKey).w
        return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)
    }

    /** Parses an uncompressed point and rejects anything off the curve (invalid-curve attacks). */
    fun publicKeyFromRawPoint(raw: ByteArray): ECPublicKey {
        require(raw.size == RAW_POINT_BYTES && raw[0] == 4.toByte()) { "bad point encoding" }
        val point = ECPoint(BigInteger(1, raw.copyOfRange(1, 33)), BigInteger(1, raw.copyOfRange(33, 65)))
        require(isOnCurve(point)) { "point not on curve" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
    }

    private fun isOnCurve(p: ECPoint): Boolean {
        if (p == ECPoint.POINT_INFINITY) return false
        val field = (params.curve.field as java.security.spec.ECFieldFp).p
        val x = p.affineX
        val y = p.affineY
        if (x.signum() < 0 || x >= field || y.signum() < 0 || y >= field) return false
        val lhs = y.modPow(BigInteger.TWO, field)
        val rhs = x.modPow(BigInteger.valueOf(3), field).add(params.curve.a.multiply(x)).add(params.curve.b).mod(field)
        return lhs == rhs
    }

    private fun fixed(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size == 33 && b[0] == 0.toByte() -> b.copyOfRange(1, 33)
            b.size < 32 -> ByteArray(32 - b.size) + b
            else -> throw IllegalArgumentException("coordinate too large")
        }
    }
}

object Ecdh {
    fun sharedSecret(own: KeyPair, peer: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run {
            init(own.private)
            doPhase(peer, true)
            generateSecret()
        }
}

/** HKDF-SHA256 (RFC 5869), from Bouncy Castle. */
object Hkdf {
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(ikm, salt, info)) }.generateBytes(out, 0, length)
        return out
    }
}

/** AES-256-GCM with 96-bit nonces and 128-bit tags. */
object Aead {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16

    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plaintext)

    /** The plaintext, or null if the key, nonce, AAD or ciphertext don't match. */
    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? {
        // Too short to hold a tag. JDK 17 throws an unchecked ProviderException for this, not AEADBadTagException.
        if (ciphertext.size < TAG_BYTES) return null
        return try {
            cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: java.security.GeneralSecurityException) {
            null
        }
    }

    /** Nonce for message number [counter] of one direction: 4 zero bytes ‖ 64-bit big-endian counter. */
    fun counterNonce(counter: Long): ByteArray = ByteBuffer.allocate(NONCE_BYTES).putInt(0).putLong(counter).array()

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher {
        require(key.size == KEY_BYTES) { "AES-256 key must be 32 bytes" }
        require(nonce.size == NONCE_BYTES) { "GCM nonce must be 12 bytes" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            if (aad.isNotEmpty()) updateAAD(aad)
        }
    }
}

object Hashes {
    fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            parts.forEach(::update)
            digest()
        }

    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach(::update)
            doFinal()
        }

    /** Compares MACs without leaking where they differ. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun ascii(label: String): ByteArray = label.toByteArray(Charsets.US_ASCII)

    fun int32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
}

/**
 * Everything derived from a group secret (design §6). Each value uses its own
 * label, so no derived value can stand in for another.
 */
object GroupKeys {
    const val SECRET_BYTES = 32

    fun newSecret(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(SECRET_BYTES).also(random::nextBytes)

    /** Published in the log (`GroupCreated`, `SecretRotated`); lets a phone check a secret it's handed. */
    fun commitment(secret: ByteArray): ByteArray = Hashes.sha256(Hashes.ascii("baraabar/secret-commitment/v1"), secret)

    /** Key for advert tags in one epoch. */
    fun advertKey(secret: ByteArray, groupId: ByteArray, epoch: Int): ByteArray =
        Hkdf.derive(secret, groupId, Hashes.ascii("baraabar/advert/v1") + Hashes.int32(epoch), 32)

    /**
     * Proves in a session that we hold the group's secret for [epoch], without
     * naming the group. Bound to the session transcript, so it's useless to
     * anyone else and can't be linked across sessions, and to the sender's
     * handshake role, so a peer can't echo our own token back to us.
     */
    fun groupToken(secret: ByteArray, epoch: Int, transcriptHash: ByteArray, senderRole: Int): ByteArray =
        Hashes.hmacSha256(
            secret,
            Hashes.ascii("baraabar/group-token/v1"),
            Hashes.int32(epoch),
            Hashes.int32(senderRole),
            transcriptHash,
        ).copyOf(16)

    /** A joiner's proof that it scanned invite [inviteId], bound to this session and role. */
    fun joinMac(secret: ByteArray, transcriptHash: ByteArray, inviteId: ByteArray, senderRole: Int): ByteArray =
        Hashes.hmacSha256(secret, Hashes.ascii("baraabar/join/v1"), Hashes.int32(senderRole), transcriptHash, inviteId)
}
