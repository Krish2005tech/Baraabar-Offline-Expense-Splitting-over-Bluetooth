package com.baraabar.sync

import com.baraabar.domain.id.EventId
import com.baraabar.sync.protocol.AbortReason
import com.baraabar.sync.protocol.MessageCodec
import com.baraabar.sync.protocol.ProtocolException
import com.baraabar.sync.protocol.SyncMessage
import com.baraabar.sync.store.Head
import com.baraabar.sync.testing.TestKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MessageCodecTest {
    private val g = TestKeys.group(1)
    private val d1 = TestKeys.device(1)
    private val d2 = TestKeys.device(2)

    @Test
    fun `every message round-trips`() {
        val messages = listOf(
            SyncMessage.Hello(2, listOf(ByteArray(16) { 1 }, ByteArray(16) { 2 })),
            SyncMessage.Hello(2, emptyList(), SyncMessage.JoinRequest(ByteArray(16) { 3 }, ByteArray(32) { 4 }, "Bea")),
            SyncMessage.Accept(listOf(g, TestKeys.group(2))),
            SyncMessage.Accept(emptyList()),
            SyncMessage.Evidence(g, listOf(byteArrayOf(5, 6), byteArrayOf(7))),
            SyncMessage.Secret(g, 3, ByteArray(32) { 8 }),
            SyncMessage.Summary(g, mapOf(d1 to Head(5, EventId("ab".repeat(32))), d2 to Head(1, EventId("cd".repeat(32))))),
            SyncMessage.Summary(g, emptyMap()),
            SyncMessage.Events(g, 3, listOf(byteArrayOf(1, 2, 3), byteArrayOf(), byteArrayOf(9))),
            SyncMessage.Ack(g, 3, mapOf(d2 to 7L)),
            SyncMessage.Done(g),
            SyncMessage.Bye,
            SyncMessage.Abort(AbortReason.UNSUPPORTED_VERSION),
        )
        for (m in messages) assertEquals(m, MessageCodec.decode(MessageCodec.encode(m)), "round-trip of $m")
    }

    @Test
    fun `garbage is a protocol error, never a crash`() {
        assertThrows<ProtocolException> { MessageCodec.decode(byteArrayOf()) }
        assertThrows<ProtocolException> { MessageCodec.decode(byteArrayOf(0x08, 0x63)) } // type 99
        assertThrows<ProtocolException> { MessageCodec.decode(byteArrayOf(0x7f, 0x7f, 0x7f, 0x7f)) }
        // Valid envelope, Summary type, body with a group ID of the wrong length.
        val badBody = byteArrayOf(0x0a, 0x02, 0x01, 0x02)
        assertThrows<ProtocolException> { MessageCodec.decode(byteArrayOf(0x08, 0x02, 0x12, badBody.size.toByte()) + badBody) }
    }

    @Test
    fun `duplicate authors in heads are rejected`() {
        val ok = MessageCodec.encode(SyncMessage.Summary(g, mapOf(d1 to Head(1, EventId("ab".repeat(32))))))
        // A hand-built Summary that lists the same author twice.
        val head = com.baraabar.sync.protocol.WireHead(d1.toBytes(), 1, EventId("ab".repeat(32)).toBytes())
        val body = kotlinx.serialization.protobuf.ProtoBuf.encodeToByteArray(
            com.baraabar.sync.protocol.WireHeads.serializer(),
            com.baraabar.sync.protocol.WireHeads(g.toBytes(), 0, listOf(head, head)),
        )
        val envelope = kotlinx.serialization.protobuf.ProtoBuf.encodeToByteArray(
            com.baraabar.sync.protocol.WireEnvelope.serializer(),
            com.baraabar.sync.protocol.WireEnvelope(2, body),
        )
        assertEquals(SyncMessage.Summary(g, mapOf(d1 to Head(1, EventId("ab".repeat(32))))), MessageCodec.decode(ok))
        assertThrows<ProtocolException> { MessageCodec.decode(envelope) }
    }
}
