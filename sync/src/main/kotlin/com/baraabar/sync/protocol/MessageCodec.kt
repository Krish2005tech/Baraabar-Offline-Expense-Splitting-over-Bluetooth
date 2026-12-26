package com.baraabar.sync.protocol

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EVENT_ID_BYTES
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.SHORT_ID_BYTES
import com.baraabar.sync.store.Head
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber

/** Raised for any message that can't be decoded. The session aborts on it. */
class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Protobuf encoding of [SyncMessage]: a small envelope (`type`, `body`) with
 * one body schema per type. Field numbers and type codes are permanent.
 */
object MessageCodec {
    private val proto = ProtoBuf

    private const val T_HELLO = 1
    private const val T_SUMMARY = 2
    private const val T_EVENTS = 3
    private const val T_ACK = 4
    private const val T_DONE = 5
    private const val T_BYE = 6
    private const val T_ABORT = 7

    fun encode(message: SyncMessage): ByteArray {
        val (type, body) = when (message) {
            is SyncMessage.Hello -> T_HELLO to proto.encodeToByteArray(
                WireHello(message.protocolVersion, message.device.toBytes(), message.groups.map { it.toBytes() }, message.offersAllGroups),
            )
            is SyncMessage.Summary -> T_SUMMARY to proto.encodeToByteArray(
                WireHeads(message.groupId.toBytes(), 0, summaryHeads(message.heads)),
            )
            is SyncMessage.Events -> T_EVENTS to proto.encodeToByteArray(
                WireEvents(message.groupId.toBytes(), message.batchNo, message.events),
            )
            is SyncMessage.Ack -> T_ACK to proto.encodeToByteArray(
                WireHeads(message.groupId.toBytes(), message.batchNo, heads(message.heads)),
            )
            is SyncMessage.Done -> T_DONE to proto.encodeToByteArray(WireGroup(message.groupId.toBytes()))
            SyncMessage.Bye -> T_BYE to ByteArray(0)
            is SyncMessage.Abort -> T_ABORT to proto.encodeToByteArray(WireAbort(message.reason.code))
        }
        return proto.encodeToByteArray(WireEnvelope(type, body))
    }

    fun decode(bytes: ByteArray): SyncMessage = try {
        val envelope = proto.decodeFromByteArray<WireEnvelope>(bytes)
        val body = envelope.body
        when (envelope.type) {
            T_HELLO -> proto.decodeFromByteArray<WireHello>(body).let { w ->
                SyncMessage.Hello(w.protocolVersion, device(w.device), w.groups.map(::group), w.offersAllGroups)
            }
            T_SUMMARY -> proto.decodeFromByteArray<WireHeads>(body).let { w ->
                SyncMessage.Summary(group(w.groupId), summaryHeads(w.heads))
            }
            T_EVENTS -> proto.decodeFromByteArray<WireEvents>(body).let { w ->
                SyncMessage.Events(group(w.groupId), w.batchNo, w.events)
            }
            T_ACK -> proto.decodeFromByteArray<WireHeads>(body).let { w ->
                SyncMessage.Ack(group(w.groupId), w.batchNo, heads(w.heads))
            }
            T_DONE -> SyncMessage.Done(group(proto.decodeFromByteArray<WireGroup>(body).groupId))
            T_BYE -> SyncMessage.Bye
            T_ABORT -> SyncMessage.Abort(AbortReason.fromCode(proto.decodeFromByteArray<WireAbort>(body).code))
            else -> throw ProtocolException("Unknown message type ${envelope.type}")
        }
    } catch (e: ProtocolException) {
        throw e
    } catch (e: RuntimeException) {
        // The bytes come from another phone; any decoding failure is that peer's protocol error.
        throw ProtocolException("Malformed message: ${e.message}", e)
    }

    private fun summaryHeads(map: Map<DeviceId, Head>): List<WireHead> =
        map.entries.sortedBy { it.key }.map { WireHead(it.key.toBytes(), it.value.seq, it.value.eventId.toBytes()) }

    private fun summaryHeads(list: List<WireHead>): Map<DeviceId, Head> {
        val map = LinkedHashMap<DeviceId, Head>()
        for (h in list) {
            if (h.seq < 1 || h.eventId.size != EVENT_ID_BYTES) throw ProtocolException("Summary head needs seq >= 1 and an event id")
            if (map.put(device(h.author), Head(h.seq, EventId.fromBytes(h.eventId))) != null) {
                throw ProtocolException("Duplicate author in heads")
            }
        }
        return map
    }

    private fun heads(map: Map<DeviceId, Long>): List<WireHead> =
        map.entries.sortedBy { it.key }.map { WireHead(it.key.toBytes(), it.value) }

    private fun heads(list: List<WireHead>): Map<DeviceId, Long> {
        val map = LinkedHashMap<DeviceId, Long>()
        for (h in list) {
            if (h.seq < 0) throw ProtocolException("Negative seq")
            if (map.put(device(h.author), h.seq) != null) throw ProtocolException("Duplicate author in heads")
        }
        return map
    }

    private fun device(b: ByteArray): DeviceId {
        if (b.size != SHORT_ID_BYTES) throw ProtocolException("Bad device id length")
        return DeviceId.fromBytes(b)
    }

    private fun group(b: ByteArray): GroupId {
        if (b.size != SHORT_ID_BYTES) throw ProtocolException("Bad group id length")
        return GroupId.fromBytes(b)
    }
}

@Serializable
internal class WireEnvelope(
    @ProtoNumber(1) val type: Int,
    @ProtoNumber(2) val body: ByteArray = ByteArray(0),
)

@Serializable
internal class WireHello(
    @ProtoNumber(1) val protocolVersion: Int,
    @ProtoNumber(2) val device: ByteArray,
    @ProtoNumber(3) val groups: List<ByteArray> = emptyList(),
    @ProtoNumber(4) val offersAllGroups: Boolean = false,
)

@Serializable
internal class WireHead(
    @ProtoNumber(1) val author: ByteArray,
    @ProtoNumber(2) val seq: Long,
    /** Set in Summary messages only. */
    @ProtoNumber(3) val eventId: ByteArray = ByteArray(0),
)

/** Used for both Summary (batchNo = 0) and Ack. */
@Serializable
internal class WireHeads(
    @ProtoNumber(1) val groupId: ByteArray,
    @ProtoNumber(2) val batchNo: Int,
    @ProtoNumber(3) val heads: List<WireHead> = emptyList(),
)

@Serializable
internal class WireEvents(
    @ProtoNumber(1) val groupId: ByteArray,
    @ProtoNumber(2) val batchNo: Int,
    @ProtoNumber(3) val events: List<ByteArray> = emptyList(),
)

@Serializable
internal class WireGroup(@ProtoNumber(1) val groupId: ByteArray)

@Serializable
internal class WireAbort(@ProtoNumber(1) val code: Int)
