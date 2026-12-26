package com.baraabar.domain.event

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

/*
 * Protobuf wire schema for events. It's kept separate from the domain classes
 * so that renaming a Kotlin property can't change the bytes on the wire.
 *
 * Rules:
 *  - Field numbers are permanent. Add new fields with new numbers; never reuse one.
 *  - A field with no default is required: it's always encoded, and decoding
 *    fails without it.
 *  - Member lists are encoded sorted by member ID, so the same content always
 *    gives the same bytes and therefore the same event ID.
 */

internal val EMPTY_BYTES = ByteArray(0)

@Serializable
internal class WireBody(
    @ProtoNumber(1) val version: Int,
    @ProtoNumber(2) val groupId: ByteArray,
    @ProtoNumber(3) val author: ByteArray,
    @ProtoNumber(4) val seq: Long,
    @ProtoNumber(5) val prev: ByteArray = EMPTY_BYTES,
    @ProtoNumber(6) val hlcWallMs: Long,
    @ProtoNumber(7) val hlcCounter: Int,
    @ProtoNumber(8) val type: Int,
    @ProtoNumber(9) val payload: ByteArray,
)

@Serializable
internal class WireEntry(
    @ProtoNumber(1) val member: ByteArray,
    @ProtoNumber(2) val value: Long,
)

@Serializable
internal class WireExpenseDetails(
    @ProtoNumber(1) val description: String,
    @ProtoNumber(2) val amountMinor: Long,
    @ProtoNumber(3) val payers: List<WireEntry> = emptyList(),
    @ProtoNumber(4) val splitKind: Int,
    @ProtoNumber(5) val split: List<WireEntry> = emptyList(),
    @ProtoNumber(6) val category: String,
    @ProtoNumber(7) val epochDay: Long,
    @ProtoNumber(8) val note: String = "",
)

@Serializable
internal class WireGroupCreated(
    @ProtoNumber(1) val name: String,
    @ProtoNumber(2) val currencyCode: String,
    @ProtoNumber(3) val fractionDigits: Int,
    @ProtoNumber(4) val creator: ByteArray,
    @ProtoNumber(5) val creatorName: String,
)

@Serializable
internal class WireGroupRenamed(
    @ProtoNumber(1) val name: String,
)

@Serializable
internal class WireMemberAdded(
    @ProtoNumber(1) val member: ByteArray,
    @ProtoNumber(2) val displayName: String,
)

@Serializable
internal class WireExpenseCreated(
    @ProtoNumber(1) val expenseId: ByteArray,
    @ProtoNumber(2) val details: WireExpenseDetails,
)

@Serializable
internal class WireExpenseEdited(
    @ProtoNumber(1) val expenseId: ByteArray,
    @ProtoNumber(2) val base: ByteArray,
    @ProtoNumber(3) val details: WireExpenseDetails,
)

/** Used for both ExpenseDeleted and ExpenseRestored. */
@Serializable
internal class WireExpenseRef(
    @ProtoNumber(1) val expenseId: ByteArray,
    @ProtoNumber(2) val base: ByteArray,
)

@Serializable
internal class WireSettlementRecorded(
    @ProtoNumber(1) val settlementId: ByteArray,
    @ProtoNumber(2) val from: ByteArray,
    @ProtoNumber(3) val to: ByteArray,
    @ProtoNumber(4) val amountMinor: Long,
    @ProtoNumber(5) val epochDay: Long,
    @ProtoNumber(6) val note: String = "",
)

@Serializable
internal class WireSettlementDeleted(
    @ProtoNumber(1) val settlementId: ByteArray,
    @ProtoNumber(2) val base: ByteArray,
)

/** Split kind codes on the wire. These numbers are permanent. */
internal object SplitKind {
    const val EQUAL = 1
    const val EXACT = 2
    const val PERCENTAGE = 3
    const val SHARES = 4
}
