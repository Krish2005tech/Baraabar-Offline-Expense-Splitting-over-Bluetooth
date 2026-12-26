package com.baraabar.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PrimitivesTest {
    private val alice = SoftwareSigner.generate()
    private val bob = SoftwareSigner.generate()

    @Test
    fun `signatures verify only for the right key and message`() {
        val msg = "hello".toByteArray()
        val sig = alice.sign(msg)
        assertTrue(Ecdsa.verify(alice.publicKey, msg, sig))
        assertFalse(Ecdsa.verify(bob.publicKey, msg, sig))
        assertFalse(Ecdsa.verify(alice.publicKey, "hellO".toByteArray(), sig))
        assertFalse(Ecdsa.verify(alice.publicKey, msg, sig.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }))
        assertFalse(Ecdsa.verify(ByteArray(91), msg, sig), "garbage key never throws")
        assertFalse(Ecdsa.verify(alice.publicKey, msg, ByteArray(3)))
        assertEquals(91, alice.publicKey.size)
    }

    @Test
    fun `keys on other curves are refused`() {
        val p384 = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val sig = java.security.Signature.getInstance("SHA256withECDSA").run {
            initSign(p384.private)
            update(byteArrayOf(1))
            sign()
        }
        assertFalse(Ecdsa.verify(p384.public.encoded, byteArrayOf(1), sig))
    }

    @Test
    fun `off-curve ephemeral points are refused`() {
        val good = P256.rawPoint(P256.generateKeyPair().public)
        assertEquals(good.toList(), P256.rawPoint(P256.publicKeyFromRawPoint(good)).toList())
        val bad = good.copyOf().also { it[64] = (it[64] + 1).toByte() }
        assertThrows<IllegalArgumentException> { P256.publicKeyFromRawPoint(bad) }
        assertThrows<IllegalArgumentException> { P256.publicKeyFromRawPoint(ByteArray(65)) }
    }

    @Test
    fun `HKDF matches the RFC 5869 test vector 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val okm = Hkdf.derive(ikm, salt, info, 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm)
    }

    @Test
    fun `AES-GCM rejects any change to key, nonce, AAD or ciphertext`() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = Aead.counterNonce(7)
        val sealed = Aead.seal(key, nonce, "secret".toByteArray(), "aad".toByteArray())
        assertEquals("secret", Aead.open(key, nonce, sealed, "aad".toByteArray())!!.decodeToString())
        assertNull(Aead.open(key, Aead.counterNonce(8), sealed, "aad".toByteArray()))
        assertNull(Aead.open(key, nonce, sealed, "aaD".toByteArray()))
        assertNull(Aead.open(key.copyOf().also { it[0] = 9 }, nonce, sealed, "aad".toByteArray()))
        assertNull(Aead.open(key, nonce, sealed.copyOf().also { it[0] = (it[0] + 1).toByte() }, "aad".toByteArray()))
        for (size in 0..Aead.TAG_BYTES) assertNull(Aead.open(key, nonce, ByteArray(size)), "$size bytes")
    }

    @Test
    fun `group derivations are distinct and bound to their inputs`() {
        val s = GroupKeys.newSecret()
        val g = ByteArray(16) { 1 }
        val th = ByteArray(32) { 2 }
        assertNotEquals(GroupKeys.advertKey(s, g, 0).toList(), GroupKeys.advertKey(s, g, 1).toList())
        assertNotEquals(GroupKeys.groupToken(s, 0, th, 0).toList(), GroupKeys.groupToken(s, 0, ByteArray(32), 0).toList())
        assertNotEquals(GroupKeys.groupToken(s, 0, th, 0).toList(), GroupKeys.groupToken(s, 1, th, 0).toList())
        assertNotEquals(GroupKeys.groupToken(s, 0, th, 0).toList(), GroupKeys.groupToken(s, 0, th, 1).toList(), "role-bound")
        assertNotEquals(GroupKeys.joinMac(s, th, g, 0).toList(), GroupKeys.joinMac(s, th, g, 1).toList())
        assertNotEquals(GroupKeys.commitment(s).toList(), GroupKeys.commitment(GroupKeys.newSecret()).toList())
        assertEquals(16, GroupKeys.groupToken(s, 0, th, 0).size)
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

class HandshakeTest {
    private val alice = SoftwareSigner.generate()
    private val bob = SoftwareSigner.generate()

    private fun run(i: Handshake.Initiator, r: Handshake.Responder): Pair<SessionKeys, SessionKeys> {
        val hs2 = r.respond(i.hello())
        val hs3 = i.respond(hs2)
        return i.result() to r.finish(hs3)
    }

    @Test
    fun `both sides learn each other's key and agree on keys`() {
        val (ik, rk) = run(Handshake.Initiator(alice), Handshake.Responder(bob))
        assertArrayEquals(bob.publicKey, ik.peerPublicKey)
        assertArrayEquals(alice.publicKey, rk.peerPublicKey)
        assertArrayEquals(ik.sendKey, rk.receiveKey)
        assertArrayEquals(ik.receiveKey, rk.sendKey)
        assertFalse(ik.sendKey.contentEquals(ik.receiveKey), "each direction has its own key")
        assertArrayEquals(ik.transcriptHash, rk.transcriptHash)
    }

    @Test
    fun `every session gets fresh keys`() {
        val (a, _) = run(Handshake.Initiator(alice), Handshake.Responder(bob))
        val (b, _) = run(Handshake.Initiator(alice), Handshake.Responder(bob))
        assertFalse(a.sendKey.contentEquals(b.sendKey))
        assertFalse(a.transcriptHash.contentEquals(b.transcriptHash))
    }

    @Test
    fun `any flipped byte in any message aborts the handshake`() {
        for (target in 1..3) {
            val i = Handshake.Initiator(alice)
            val r = Handshake.Responder(bob)
            val result = runCatching {
                val hs1 = i.hello().let { if (target == 1) flip(it, 40) else it }
                val hs2 = r.respond(hs1).let { if (target == 2) flip(it, it.size - 5) else it }
                val hs3 = i.respond(hs2).let { if (target == 3) flip(it, 10) else it }
                r.finish(hs3)
            }
            assertTrue(result.exceptionOrNull() is HandshakeException, "message $target: $result")
        }
    }

    @Test
    fun `a man in the middle relaying with its own ephemeral keys is caught`() {
        // Mallory answers Alice as "Bob" using Bob's real HS2 from a separate
        // session; the signature covers a different transcript, so it fails.
        val mallory = SoftwareSigner.generate()
        val aliceSide = Handshake.Initiator(alice)
        val bobSide = Handshake.Responder(bob)
        val toBob = Handshake.Initiator(mallory)
        val bobsHs2 = bobSide.respond(toBob.hello())
        aliceSide.hello()
        assertThrows<HandshakeException> { aliceSide.respond(bobsHs2) }
    }

    @Test
    fun `the peer can't be someone without the private key`() {
        // Mallory completes a handshake with her own key: Alice sees Mallory's key, never Bob's.
        val mallory = SoftwareSigner.generate()
        val (ik, _) = run(Handshake.Initiator(alice), Handshake.Responder(mallory))
        assertArrayEquals(mallory.publicKey, ik.peerPublicKey)
        assertFalse(ik.peerPublicKey.contentEquals(bob.publicKey))
    }

    @Test
    fun `replaying an old HS3 into a new session fails`() {
        val i1 = Handshake.Initiator(alice)
        val r1 = Handshake.Responder(bob)
        val hs3 = i1.respond(r1.respond(i1.hello()))
        r1.finish(hs3)
        val i2 = Handshake.Initiator(alice)
        val r2 = Handshake.Responder(bob)
        r2.respond(i2.hello())
        assertThrows<HandshakeException> { r2.finish(hs3) }
    }

    @Test
    fun `truncated and garbage messages are refused cleanly`() {
        assertThrows<HandshakeException> { Handshake.Responder(bob).respond(ByteArray(10)) }
        val i = Handshake.Initiator(alice)
        i.hello()
        assertThrows<HandshakeException> { i.respond(ByteArray(200)) }
    }

    private fun flip(bytes: ByteArray, index: Int) = bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
}
