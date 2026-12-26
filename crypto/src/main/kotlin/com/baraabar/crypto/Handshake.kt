package com.baraabar.crypto

import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.SecureRandom

/** The handshake failed: a bad signature, a tampered or malformed message, or a wrong key. */
class HandshakeException(message: String) : Exception(message)

/** What a completed handshake establishes. */
class SessionKeys(
    /** The peer's long-term public key, proven by its signature over this session's transcript. */
    val peerPublicKey: ByteArray,
    val sendKey: ByteArray,
    val receiveKey: ByteArray,
    /** Hash of the whole handshake. Group tokens and join proofs are bound to it. */
    val transcriptHash: ByteArray,
)

/**
 * A SIGMA-I style authenticated key exchange (design §6), in three messages:
 *
 * ```
 * I→R  HS1 = ver ‖ ephI ‖ nonceI
 * R→I  HS2 = ver ‖ ephR ‖ nonceR ‖ AEAD_kR{ pubR, sigR }      sigR over th1 ‖ pubR
 * I→R  HS3 = AEAD_kI{ pubI, sigI }                              sigI over th2 ‖ pubI
 *
 * shared = ECDH-P256(ephI, ephR)
 * th1    = SHA-256(label ‖ HS1 ‖ ephR ‖ nonceR)
 * kR, kI = HKDF(shared, salt = nonceI ‖ nonceR, info = "baraabar/hs-keys/v1" ‖ th1)
 * th2    = SHA-256(th1 ‖ HS2 ciphertext),  th3 = SHA-256(th2 ‖ HS3)
 * keys   = HKDF(shared, salt = nonceI ‖ nonceR, info = "baraabar/session/v1" ‖ th3) → I→R, R→I
 * ```
 *
 * Properties:
 *  - **Mutual authentication:** each side signs the transcript, which contains
 *    both fresh ephemeral keys, plus its own identity. A signature can't be
 *    replayed into another session or misattributed.
 *  - **Identity hiding:** identities travel encrypted, so a passive listener
 *    learns nothing about who is talking. An active attacker could learn the
 *    responder's identity, which is the SIGMA-I trade-off.
 *  - **Forward secrecy:** the session keys come only from ephemeral ECDH, so a
 *    stolen device key doesn't decrypt past sessions.
 *
 * The caller then checks *who* the peer is (group membership, or the invite's
 * fingerprint); this class only proves it holds [SessionKeys.peerPublicKey].
 */
object Handshake {
    const val VERSION: Byte = 1
    private val LABEL = Hashes.ascii("baraabar/hs/v1")
    private val HS_KEYS = Hashes.ascii("baraabar/hs-keys/v1")
    private val SESSION_KEYS = Hashes.ascii("baraabar/session/v1")
    private val SIG_R = Hashes.ascii("baraabar/hs-responder/v1")
    private val SIG_I = Hashes.ascii("baraabar/hs-initiator/v1")
    private const val NONCE_BYTES = 32
    private val ZERO_NONCE = Aead.counterNonce(0)

    class Initiator(private val signer: DeviceSigner, private val random: SecureRandom = SecureRandom()) {
        private val eph: KeyPair = P256.generateKeyPair(random)
        private val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        private var hs1: ByteArray? = null
        private var keys: SessionKeys? = null

        fun hello(): ByteArray = (byteArrayOf(VERSION) + P256.rawPoint(eph.public) + nonce).also { hs1 = it }

        /** Checks the responder's message and returns HS3. */
        fun respond(hs2: ByteArray): ByteArray {
            val first = hs1 ?: throw IllegalStateException("hello() first")
            check(keys == null) { "already finished" }
            val fixed = 1 + P256.RAW_POINT_BYTES + NONCE_BYTES
            if (hs2.size <= fixed + Aead.TAG_BYTES || hs2[0] != VERSION) throw HandshakeException("bad HS2")
            val ephR = hs2.copyOfRange(1, 1 + P256.RAW_POINT_BYTES)
            val nonceR = hs2.copyOfRange(1 + P256.RAW_POINT_BYTES, fixed)
            val sealed = hs2.copyOfRange(fixed, hs2.size)
            val shared = agree(eph, ephR)
            val salt = nonce + nonceR
            val th1 = Hashes.sha256(LABEL, first, ephR, nonceR)
            val hsKeys = Hkdf.derive(shared, salt, HS_KEYS + th1, 64)
            val (kR, kI) = hsKeys.copyOfRange(0, 32) to hsKeys.copyOfRange(32, 64)

            val identity = Aead.open(kR, ZERO_NONCE, sealed, th1) ?: throw HandshakeException("HS2 failed to decrypt")
            val (pubR, sigR) = splitIdentity(identity)
            if (!Ecdsa.verify(pubR, SIG_R + th1 + pubR, sigR)) throw HandshakeException("responder signature invalid")

            val th2 = Hashes.sha256(th1, sealed)
            val pubI = signer.publicKey
            val sigI = signer.sign(SIG_I + th2 + pubI)
            val hs3 = Aead.seal(kI, ZERO_NONCE, joinIdentity(pubI, sigI), th2)
            val th3 = Hashes.sha256(th2, hs3)
            val app = Hkdf.derive(shared, salt, SESSION_KEYS + th3, 64)
            keys = SessionKeys(pubR, sendKey = app.copyOfRange(0, 32), receiveKey = app.copyOfRange(32, 64), transcriptHash = th3)
            return hs3
        }

        fun result(): SessionKeys = keys ?: throw IllegalStateException("not finished")
    }

    class Responder(private val signer: DeviceSigner, private val random: SecureRandom = SecureRandom()) {
        private val eph: KeyPair = P256.generateKeyPair(random)
        private val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        private var pending: Pending? = null

        private class Pending(val shared: ByteArray, val salt: ByteArray, val th2: ByteArray, val kI: ByteArray)

        /** Answers HS1 with HS2. */
        fun respond(hs1: ByteArray): ByteArray {
            check(pending == null) { "already responded" }
            if (hs1.size != 1 + P256.RAW_POINT_BYTES + NONCE_BYTES || hs1[0] != VERSION) throw HandshakeException("bad HS1")
            val ephI = hs1.copyOfRange(1, 1 + P256.RAW_POINT_BYTES)
            val nonceI = hs1.copyOfRange(1 + P256.RAW_POINT_BYTES, hs1.size)
            val ephR = P256.rawPoint(eph.public)
            val shared = agree(eph, ephI)
            val salt = nonceI + nonce
            val th1 = Hashes.sha256(LABEL, hs1, ephR, nonce)
            val hsKeys = Hkdf.derive(shared, salt, HS_KEYS + th1, 64)
            val (kR, kI) = hsKeys.copyOfRange(0, 32) to hsKeys.copyOfRange(32, 64)
            val pubR = signer.publicKey
            val sigR = signer.sign(SIG_R + th1 + pubR)
            val sealed = Aead.seal(kR, ZERO_NONCE, joinIdentity(pubR, sigR), th1)
            pending = Pending(shared, salt, Hashes.sha256(th1, sealed), kI)
            return byteArrayOf(VERSION) + ephR + nonce + sealed
        }

        /** Checks HS3 and returns the session keys. */
        fun finish(hs3: ByteArray): SessionKeys {
            val p = pending ?: throw IllegalStateException("respond() first")
            val identity = Aead.open(p.kI, ZERO_NONCE, hs3, p.th2) ?: throw HandshakeException("HS3 failed to decrypt")
            val (pubI, sigI) = splitIdentity(identity)
            if (!Ecdsa.verify(pubI, SIG_I + p.th2 + pubI, sigI)) throw HandshakeException("initiator signature invalid")
            val th3 = Hashes.sha256(p.th2, hs3)
            val app = Hkdf.derive(p.shared, p.salt, SESSION_KEYS + th3, 64)
            return SessionKeys(pubI, sendKey = app.copyOfRange(32, 64), receiveKey = app.copyOfRange(0, 32), transcriptHash = th3)
        }
    }

    private fun agree(own: KeyPair, peerRaw: ByteArray): ByteArray = try {
        Ecdh.sharedSecret(own, P256.publicKeyFromRawPoint(peerRaw))
    } catch (e: Exception) {
        throw HandshakeException("bad ephemeral key")
    }

    private fun joinIdentity(publicKey: ByteArray, signature: ByteArray): ByteArray =
        ByteBuffer.allocate(4 + publicKey.size + signature.size)
            .putShort(publicKey.size.toShort()).put(publicKey)
            .putShort(signature.size.toShort()).put(signature).array()

    private fun splitIdentity(bytes: ByteArray): Pair<ByteArray, ByteArray> = try {
        val buf = ByteBuffer.wrap(bytes)
        val pub = ByteArray(buf.short.toInt() and 0xffff).also { buf.get(it) }
        val sig = ByteArray(buf.short.toInt() and 0xffff).also { buf.get(it) }
        if (buf.hasRemaining()) throw HandshakeException("trailing bytes")
        pub to sig
    } catch (e: java.nio.BufferUnderflowException) {
        throw HandshakeException("truncated identity")
    }
}
