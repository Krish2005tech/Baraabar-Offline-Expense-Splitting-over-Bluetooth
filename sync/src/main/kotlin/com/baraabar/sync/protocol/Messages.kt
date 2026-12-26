package com.baraabar.sync.protocol

import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.store.Head

/**
 * Messages of sync protocol version [SyncMessage.PROTOCOL_VERSION].
 *
 * Phase 2 runs these in plaintext with self-declared identities. Phase 4 adds a
 * mutually authenticated, encrypted handshake beneath them, and replaces the
 * plaintext group list in [Hello] with keyed tokens that reveal nothing to
 * non-members.
 */
sealed interface SyncMessage {

    /**
     * First message from each side.
     *
     * @property offersAllGroups debug joining only (assumption A28): this side
     *   will sync all its groups with the peer, not just the shared ones.
     */
    data class Hello(
        val protocolVersion: Int,
        val device: DeviceId,
        val groups: List<GroupId>,
        val offersAllGroups: Boolean = false,
    ) : SyncMessage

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
        const val PROTOCOL_VERSION = 1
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
