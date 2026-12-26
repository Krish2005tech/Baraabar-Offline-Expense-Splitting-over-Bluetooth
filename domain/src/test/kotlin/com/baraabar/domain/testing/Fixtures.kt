package com.baraabar.domain.testing

import com.baraabar.crypto.SoftwareSigner
import com.baraabar.domain.event.EncodedEvent
import com.baraabar.domain.event.Event
import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.time.Hlc
import java.time.LocalDate

/** Readable, ordered test IDs: member(1) < member(2) < ... */
object TestIds {
    fun member(n: Int) = MemberId(hex16(n))
    fun device(n: Int) = DeviceId(hex16(n))
    fun group(n: Int) = GroupId(hex16(n))
    fun settlement(n: Int) = SettlementId(hex16(n))
    fun expense(n: Int) = ExpenseId(hex16(n))

    /** An expense ID whose first byte is [firstByte], to control the split rotation. */
    fun expenseWithFirstByte(firstByte: Int, n: Int = 0) =
        ExpenseId("%02x".format(firstByte) + "%030x".format(n))

    private fun hex16(n: Int) = "%032x".format(n)
}

val ALICE = TestIds.member(1)
val BOB = TestIds.member(2)
val CAROL = TestIds.member(3)
val DAVE = TestIds.member(4)

fun details(
    amount: Long,
    payers: Map<MemberId, Long>,
    split: SplitSpec,
    description: String = "Dinner",
    date: LocalDate = LocalDate.of(2026, 12, 1),
) = ExpenseDetails(
    description = description,
    amountMinor = amount,
    payers = payers,
    split = split,
    category = Category.FOOD,
    date = date,
    note = "",
)

/**
 * A simulated device that writes a correctly chained event stream (seq,
 * prev, HLC), the same way the real event writer does.
 */
class TestAuthor(
    val device: DeviceId,
    val group: GroupId,
    startWallMs: Long = 1_000_000L,
) {
    private var seq = 0L
    private var prev: EventId? = null
    private var wall = startWallMs
    val signer = SoftwareSigner.generate()
    val key: Blob = Blob.of(signer.publicKey)

    /** A `MemberAdded` that gives [member] this device, so its events count. */
    fun joinsAs(member: MemberId, name: String) = EventPayload.MemberAdded(member, name, device, key)

    fun emit(payload: EventPayload, hlc: Hlc? = null): Event = emitEncoded(payload, hlc).event

    fun emitEncoded(payload: EventPayload, hlc: Hlc? = null): EncodedEvent {
        seq += 1
        val stamp = hlc ?: Hlc(wall, 0).also { wall += 1_000 }
        val encoded = EventCodec.encode(EventBody(group, device, seq, prev, stamp, payload), signer)
        prev = encoded.event.id
        return encoded
    }
}

fun genesis(
    name: String = "Goa trip",
    creator: MemberId = ALICE,
    creatorName: String = "Alice",
    currency: CurrencySpec = CurrencySpec.INR,
    creatorKey: Blob = Blob("ab".repeat(91)),
) = EventPayload.GroupCreated(name, currency, creator, creatorName, creatorKey, Blob("01".repeat(16)), Blob("02".repeat(32)))
