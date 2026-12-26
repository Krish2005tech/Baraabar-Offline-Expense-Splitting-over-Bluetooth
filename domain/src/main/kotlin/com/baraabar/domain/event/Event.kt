package com.baraabar.domain.event

import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.time.Hlc

/**
 * The signed part of an event: everything except the signature. The stored
 * and sent bytes are a signature envelope around the encoded body (see
 * [EventCodec]).
 *
 * @property seq this device's sequence number in this group: 1, 2, 3 and so on,
 *   with no gaps (assumption A12)
 * @property prev the [EventId] of this device's event `seq − 1` in this group,
 *   or `null` for `seq == 1`. This makes each device's events a hash chain.
 */
data class EventBody(
    val groupId: GroupId,
    val author: DeviceId,
    val seq: Long,
    val prev: EventId?,
    val hlc: Hlc,
    val payload: EventPayload,
) {
    init {
        require(seq >= 1) { "seq starts at 1" }
        require((seq == 1L) == (prev == null)) { "prev must be null exactly when seq == 1" }
    }
}

/** An event body together with its content address `SHA-256(encoded body)`. */
data class Event(val id: EventId, val body: EventBody) {
    val groupId: GroupId get() = body.groupId
    val author: DeviceId get() = body.author
    val seq: Long get() = body.seq
    val hlc: Hlc get() = body.hlc
    val payload: EventPayload get() = body.payload
}

/**
 * What changed. Every payload is immutable. An edit is a new event pointing at
 * the version it replaces ([base]), never a change to an old event.
 */
sealed interface EventPayload {
    val type: EventType

    /**
     * The genesis. The author is the creator's device.
     *
     * @property creatorKey the author's public key. The author's device ID
     *   must be derived from it, and the group ID from it and [groupNonce]
     *   (`KeyIds`), so no one else can create a genesis for this group.
     * @property secretCommitment `SHA-256` commitment to the epoch-0 group
     *   secret; the secret itself is never in the log.
     */
    data class GroupCreated(
        val name: String,
        val currency: CurrencySpec,
        val creator: MemberId,
        val creatorName: String,
        val creatorKey: Blob,
        val groupNonce: Blob,
        val secretCommitment: Blob,
    ) : EventPayload {
        override val type get() = EventType.GROUP_CREATED
    }

    data class GroupRenamed(val name: String) : EventPayload {
        override val type get() = EventType.GROUP_RENAMED
    }

    /**
     * Adds a person. [device] and [deviceKey] are set when they joined with
     * their phone (QR invite), and both null for someone without the app, who
     * can still take part in expenses (assumption A31).
     */
    data class MemberAdded(
        val member: MemberId,
        val displayName: String,
        val device: DeviceId? = null,
        val deviceKey: Blob? = null,
    ) : EventPayload {
        init {
            require((device == null) == (deviceKey == null)) { "device and deviceKey go together" }
        }

        override val type get() = EventType.MEMBER_ADDED
    }

    /**
     * Gives an existing member another device: a second phone, a phone
     * restored from backup, or the first phone of someone added without one.
     */
    data class DeviceLinked(val member: MemberId, val device: DeviceId, val deviceKey: Blob) : EventPayload {
        override val type get() = EventType.DEVICE_LINKED
    }

    /**
     * A member leaves (written by their own device) or is removed. Their
     * balance stays in the group. [cutoffs] gives, for each of the member's
     * devices, the last seq that still counts: what the author had received
     * from it. Later events by those devices are ignored. A device missing
     * from the map gets cutoff 0. The removal event itself always counts.
     */
    data class MemberRemoved(val member: MemberId, val cutoffs: Map<DeviceId, Long>) : EventPayload {
        override val type get() = EventType.MEMBER_REMOVED
    }

    /** One lost or replaced device stops counting after [cutoff]; the member stays. */
    data class DeviceRevoked(val device: DeviceId, val cutoff: Long) : EventPayload {
        override val type get() = EventType.DEVICE_REVOKED
    }

    /**
     * A new group secret, so removed members can no longer find or sync with
     * the group. The log holds only the commitment; the secret spreads over
     * authenticated sessions to active members.
     */
    data class SecretRotated(val epoch: Int, val commitment: Blob) : EventPayload {
        override val type get() = EventType.SECRET_ROTATED
    }

    data class ExpenseCreated(val expenseId: ExpenseId, val details: ExpenseDetails) : EventPayload {
        override val type get() = EventType.EXPENSE_CREATED
    }

    /** [base] is the event whose version this edit replaces; it's used to detect concurrent edits. */
    data class ExpenseEdited(val expenseId: ExpenseId, val base: EventId, val details: ExpenseDetails) : EventPayload {
        override val type get() = EventType.EXPENSE_EDITED
    }

    /** [base] is the version that was current when the user deleted the expense. */
    data class ExpenseDeleted(val expenseId: ExpenseId, val base: EventId) : EventPayload {
        override val type get() = EventType.EXPENSE_DELETED
    }

    /** [base] is the delete event this restore undoes. */
    data class ExpenseRestored(val expenseId: ExpenseId, val base: EventId) : EventPayload {
        override val type get() = EventType.EXPENSE_RESTORED
    }

    data class SettlementRecorded(val settlementId: SettlementId, val settlement: Settlement) : EventPayload {
        override val type get() = EventType.SETTLEMENT_RECORDED
    }

    /** [base] is the event that recorded the settlement. */
    data class SettlementDeleted(val settlementId: SettlementId, val base: EventId) : EventPayload {
        override val type get() = EventType.SETTLEMENT_DELETED
    }
}

/**
 * Event type codes on the wire. These numbers are permanent: never reuse or
 * renumber them, because old events must stay readable.
 */
enum class EventType(val code: Int) {
    GROUP_CREATED(1),
    GROUP_RENAMED(2),
    MEMBER_ADDED(3),
    MEMBER_REMOVED(4),
    DEVICE_LINKED(5),
    DEVICE_REVOKED(6),
    SECRET_ROTATED(7),
    EXPENSE_CREATED(10),
    EXPENSE_EDITED(11),
    EXPENSE_DELETED(12),
    EXPENSE_RESTORED(13),
    SETTLEMENT_RECORDED(20),
    SETTLEMENT_DELETED(21),
    ;

    /** Events that change who is in the group or how they're authenticated. */
    val isMembership: Boolean
        get() = this == GROUP_CREATED || this == MEMBER_ADDED || this == MEMBER_REMOVED ||
            this == DEVICE_LINKED || this == DEVICE_REVOKED || this == SECRET_ROTATED

    /** Events that introduce a device public key. */
    val introducesKey: Boolean get() = this == GROUP_CREATED || this == MEMBER_ADDED || this == DEVICE_LINKED

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): EventType? = byCode[code]
    }
}
