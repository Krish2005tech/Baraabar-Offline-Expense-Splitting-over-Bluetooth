package com.baraabar.sync.session

import com.baraabar.crypto.Aead
import com.baraabar.crypto.SessionKeys
import com.baraabar.sync.protocol.ProtocolException
import com.baraabar.sync.transport.Link

/**
 * Encrypts and authenticates every sync message after the handshake, with
 * AES-256-GCM under the session's per-direction keys.
 *
 * The nonce is a message counter per direction, starting at 1. The receiver
 * expects exactly the next counter, so a replayed, reordered, dropped or
 * altered message fails to open and the session aborts. Keys are fresh per
 * session, so counters never repeat under one key.
 */
class SecureLink(private val inner: Link, private val keys: SessionKeys) : Link {
    private var sendCounter = 1L
    private var receiveCounter = 1L

    override val maxMessageBytes: Int get() = inner.maxMessageBytes - Aead.TAG_BYTES
    override val description: String get() = inner.description
    override val remoteHandleId: String? get() = inner.remoteHandleId

    override suspend fun send(message: ByteArray) {
        val sealed = Aead.seal(keys.sendKey, Aead.counterNonce(sendCounter++), message)
        inner.send(sealed)
    }

    override suspend fun receive(): ByteArray {
        val sealed = inner.receive()
        return Aead.open(keys.receiveKey, Aead.counterNonce(receiveCounter++), sealed)
            ?: throw ProtocolException("message failed authentication")
    }

    override fun close() = inner.close()
}
