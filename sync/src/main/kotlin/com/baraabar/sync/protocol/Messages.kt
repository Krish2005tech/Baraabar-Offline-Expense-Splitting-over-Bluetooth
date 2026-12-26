package com.baraabar.sync.protocol

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.store.Head

/**
 * Messages of sync protocol version [SyncMessage.PROTOCOL_VERSION]. They're
 * sent only after the handshake, encrypted by `SecureLink`, so the peer's
 * identity is already proven and nothing here is visible to a listener.
 */
sealed interface SyncMessage {

    /**
     * First message from each side after the handshake.
     *
     * @property groupTokens one keyed token per group and secret epoch this
     *   side holds (`GroupKeys.groupToken`). Only a holder of the same secret
     *   can recognise one, and tokens differ in every session.
     * @property join set when this side is joining with an invite from the peer.
     */
    class Hello(
        val protocolVersion: Int,
        val groupTokens: List<ByteArray>,
        val join: JoinRequest? = null,
    ) : SyncMessage {
        override fun equals(other: Any?) = other is Hello && other.protocolVersion == protocolVersion &&
            other.groupTokens.map { it.toList() } == groupTokens.map { it.toList() } && other.join == join

        override fun hashCode() = protocolVersion
        override fun toString() = "Hello(v=$protocolVersion, tokens=${groupTokens.size}, join=${join != null})"
    }

    /**
     * @property mac `GroupKeys.joinMac`: proves the joiner holds the invite's
     *   secret, bound to this session and the invite.
     */
    class JoinRequest(val inviteId: ByteArray, val mac: ByteArray, val displayName: String) {
        override fun equals(other: Any?) = other is JoinRequest && other.inviteId.contentEquals(inviteId) &&
            other.mac.contentEquals(mac) && other.displayName == displayName

        override fun hashCode() = displayName.hashCode()
    }

    /**
     * The groups this side is willing to sync with this peer: groups whose
     * tokens matched and where the peer is an active member device, plus a
     * group being joined. Both sides sync the intersection.
     */
    data class Accept(val groups: List<GroupId>) : SyncMessage

    /**
     * The highest contiguous seq this side holds per author, for one group,
     * with that event's ID. The ID lets the peer notice a forked history: the
     * same author and seq but different events, which seq numbers alone would hide.
     */
    data class Summary(val groupId: GroupId, val heads: Map<DeviceId, Head>) : SyncMessage

    /** Up to one batch of raw event bytes, which the sender doesn't re-encode. */
    class Events(val groupId: GroupId, val batchNo: Int, val events: List<ByteArray>) : SyncMessage {
        override fun equals(other: Any?): Boolean =
            other is Events && other.groupId == groupId && other.batchNo == batchNo &&
                other.events.size == events.size && other.events.indices.all { other.events[it].contentEquals(events[it]) }

        override fun hashCode(): Int = 31 * (31 * groupId.hashCode() + batchNo) + events.sumOf { it.contentHashCode() }
        override fun toString(): String = "Events(group=$groupId, batch=$batchNo, count=${events.size})"
    }

    /**
     * Signed events that conflict with others at the same author and seq:
     * equivocation proofs we hold, and our versions of forked heads. The
     * receiver keeps any pair it can verify.
     */
    class Evidence(val groupId: GroupId, val events: List<ByteArray>) : SyncMessage {
        override fun equals(other: Any?) = other is Evidence && other.groupId == groupId &&
            other.events.map { it.toList() } == events.map { it.toList() }

        override fun hashCode() = groupId.hashCode()
        override fun toString() = "Evidence(group=$groupId, count=${events.size})"
    }

    /**
     * A group secret for [epoch], sent only to an active member device. The
     * receiver keeps it only if it matches the commitment in its log.
     */
    class Secret(val groupId: GroupId, val epoch: Int, val secret: ByteArray) : SyncMessage {
        override fun equals(other: Any?) = other is Secret && other.groupId == groupId && other.epoch == epoch &&
            other.secret.contentEquals(secret)

        override fun hashCode() = 31 * groupId.hashCode() + epoch
        override fun toString() = "Secret(group=$groupId, epoch=$epoch)"
    }

    /**
     * The receiver's heads after storing batch [batchNo]. The sender continues
     * from these, which is also how an interrupted transfer resumes.
     */
    data class Ack(val groupId: GroupId, val batchNo: Int, val heads: Map<DeviceId, Long>) : SyncMessage

    /** This side has sent everything the peer lacked for [groupId]. */
    data class Done(val groupId: GroupId) : SyncMessage

    /** Every group is finished; the link can close. */
    data object Bye : SyncMessage

    /** The sender is giving up on the session. */
    data class Abort(val reason: AbortReason) : SyncMessage

    companion object {
        /** 2: authenticated and encrypted (Phase 4). 1 was the plaintext protocol of Phases 2–3. */
        const val PROTOCOL_VERSION = 2
    }
}

/** Codes are permanent wire values. */
enum class AbortReason(val code: Int) {
    UNSUPPORTED_VERSION(1),
    PROTOCOL_ERROR(2),
    SELF_CONNECTION(3),
    INTERNAL_ERROR(4),
    ;

    companion object {
        fun fromCode(code: Int): AbortReason = entries.firstOrNull { it.code == code } ?: PROTOCOL_ERROR
    }
}
