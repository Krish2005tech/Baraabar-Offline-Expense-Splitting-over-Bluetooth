package com.baraabar.domain.event

import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EVENT_ID_BYTES
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.id.SHORT_ID_BYTES
import com.baraabar.domain.id.SettlementId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.time.Hlc
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import java.security.MessageDigest
import java.time.LocalDate

/** An event and the exact bytes its ID was computed from. Store and send these bytes. */
class EncodedEvent(val event: Event, val bytes: ByteArray)

sealed interface DecodeResult {
    data class Ok(val event: Event) : DecodeResult
    data class UnsupportedVersion(val version: Int) : DecodeResult
    data class UnknownType(val code: Int) : DecodeResult
    data class Malformed(val reason: String) : DecodeResult
}

/**
 * Converts events to and from bytes.
 *
 * Principle: **the bytes are the truth.** An event's ID is `SHA-256(bytes)`.
 * Later phases sign those same bytes, and peers store and forward them
 * unchanged. So the encoding doesn't have to be canonical across library
 * versions; only the bytes received matter. This encoder is deterministic
 * anyway (sorted entries), so local tests can compare bytes.
 */
object EventCodec {
    const val FORMAT_VERSION = 1

    private val proto = ProtoBuf

    fun encode(body: EventBody): EncodedEvent {
        val wire = WireBody(
            version = FORMAT_VERSION,
            groupId = body.groupId.toBytes(),
            author = body.author.toBytes(),
            seq = body.seq,
            prev = body.prev?.toBytes() ?: EMPTY_BYTES,
            hlcWallMs = body.hlc.wallMs,
            hlcCounter = body.hlc.counter,
            type = body.payload.type.code,
            payload = encodePayload(body.payload),
        )
        val bytes = proto.encodeToByteArray(wire)
        return EncodedEvent(Event(idOf(bytes), body), bytes)
    }

    fun decode(bytes: ByteArray): DecodeResult = try {
        val wire = proto.decodeFromByteArray<WireBody>(bytes)
        when {
            wire.version != FORMAT_VERSION -> DecodeResult.UnsupportedVersion(wire.version)
            else -> {
                val type = EventType.fromCode(wire.type)
                if (type == null) {
                    DecodeResult.UnknownType(wire.type)
                } else {
                    val body = EventBody(
                        groupId = GroupId.fromBytes(exact(wire.groupId, SHORT_ID_BYTES, "groupId")),
                        author = DeviceId.fromBytes(exact(wire.author, SHORT_ID_BYTES, "author")),
                        seq = wire.seq,
                        prev = if (wire.prev.isEmpty()) null else EventId.fromBytes(exact(wire.prev, EVENT_ID_BYTES, "prev")),
                        hlc = Hlc(wire.hlcWallMs, wire.hlcCounter),
                        payload = decodePayload(type, wire.payload),
                    )
                    DecodeResult.Ok(Event(idOf(bytes), body))
                }
            }
        }
    } catch (e: SerializationException) {
        DecodeResult.Malformed(e.message ?: "invalid protobuf")
    } catch (e: IllegalArgumentException) {
        // Thrown by our own require() checks: ID lengths, seq/prev rules, field ranges.
        DecodeResult.Malformed(e.message ?: "invalid field")
    } catch (e: RuntimeException) {
        // The bytes may come from another phone, so decoding must never crash
        // the app, whatever the input. Anything unexpected is reported as malformed.
        DecodeResult.Malformed("${e::class.simpleName}: ${e.message}")
    }

    /** The content address of an encoded body. */
    fun idOf(bytes: ByteArray): EventId =
        EventId.fromBytes(MessageDigest.getInstance("SHA-256").digest(bytes))

    // ---- payloads ----------------------------------------------------------

    private fun encodePayload(payload: EventPayload): ByteArray = when (payload) {
        is EventPayload.GroupCreated -> proto.encodeToByteArray(
            WireGroupCreated(
                name = payload.name,
                currencyCode = payload.currency.code,
                fractionDigits = payload.currency.fractionDigits,
                creator = payload.creator.toBytes(),
                creatorName = payload.creatorName,
            ),
        )
        is EventPayload.GroupRenamed -> proto.encodeToByteArray(WireGroupRenamed(payload.name))
        is EventPayload.MemberAdded -> proto.encodeToByteArray(
            WireMemberAdded(payload.member.toBytes(), payload.displayName),
        )
        is EventPayload.ExpenseCreated -> proto.encodeToByteArray(
            WireExpenseCreated(payload.expenseId.toBytes(), encodeDetails(payload.details)),
        )
        is EventPayload.ExpenseEdited -> proto.encodeToByteArray(
            WireExpenseEdited(payload.expenseId.toBytes(), payload.base.toBytes(), encodeDetails(payload.details)),
        )
        is EventPayload.ExpenseDeleted -> proto.encodeToByteArray(
            WireExpenseRef(payload.expenseId.toBytes(), payload.base.toBytes()),
        )
        is EventPayload.ExpenseRestored -> proto.encodeToByteArray(
            WireExpenseRef(payload.expenseId.toBytes(), payload.base.toBytes()),
        )
        is EventPayload.SettlementRecorded -> proto.encodeToByteArray(
            WireSettlementRecorded(
                settlementId = payload.settlementId.toBytes(),
                from = payload.settlement.from.toBytes(),
                to = payload.settlement.to.toBytes(),
                amountMinor = payload.settlement.amountMinor,
                epochDay = payload.settlement.date.toEpochDay(),
                note = payload.settlement.note,
            ),
        )
        is EventPayload.SettlementDeleted -> proto.encodeToByteArray(
            WireSettlementDeleted(payload.settlementId.toBytes(), payload.base.toBytes()),
        )
    }

    private fun decodePayload(type: EventType, bytes: ByteArray): EventPayload = when (type) {
        EventType.GROUP_CREATED -> proto.decodeFromByteArray<WireGroupCreated>(bytes).let {
            EventPayload.GroupCreated(
                name = it.name,
                currency = CurrencySpec(it.currencyCode, it.fractionDigits),
                creator = memberId(it.creator),
                creatorName = it.creatorName,
            )
        }
        EventType.GROUP_RENAMED -> EventPayload.GroupRenamed(proto.decodeFromByteArray<WireGroupRenamed>(bytes).name)
        EventType.MEMBER_ADDED -> proto.decodeFromByteArray<WireMemberAdded>(bytes).let {
            EventPayload.MemberAdded(memberId(it.member), it.displayName)
        }
        EventType.EXPENSE_CREATED -> proto.decodeFromByteArray<WireExpenseCreated>(bytes).let {
            EventPayload.ExpenseCreated(expenseId(it.expenseId), decodeDetails(it.details))
        }
        EventType.EXPENSE_EDITED -> proto.decodeFromByteArray<WireExpenseEdited>(bytes).let {
            EventPayload.ExpenseEdited(expenseId(it.expenseId), eventId(it.base), decodeDetails(it.details))
        }
        EventType.EXPENSE_DELETED -> proto.decodeFromByteArray<WireExpenseRef>(bytes).let {
            EventPayload.ExpenseDeleted(expenseId(it.expenseId), eventId(it.base))
        }
        EventType.EXPENSE_RESTORED -> proto.decodeFromByteArray<WireExpenseRef>(bytes).let {
            EventPayload.ExpenseRestored(expenseId(it.expenseId), eventId(it.base))
        }
        EventType.SETTLEMENT_RECORDED -> proto.decodeFromByteArray<WireSettlementRecorded>(bytes).let {
            EventPayload.SettlementRecorded(
                settlementId = SettlementId.fromBytes(exact(it.settlementId, SHORT_ID_BYTES, "settlementId")),
                settlement = Settlement(
                    from = memberId(it.from),
                    to = memberId(it.to),
                    amountMinor = it.amountMinor,
                    date = epochDay(it.epochDay),
                    note = it.note,
                ),
            )
        }
        EventType.SETTLEMENT_DELETED -> proto.decodeFromByteArray<WireSettlementDeleted>(bytes).let {
            EventPayload.SettlementDeleted(
                SettlementId.fromBytes(exact(it.settlementId, SHORT_ID_BYTES, "settlementId")),
                eventId(it.base),
            )
        }
    }

    private fun encodeDetails(d: ExpenseDetails): WireExpenseDetails {
        val (kind, entries) = when (val s = d.split) {
            is SplitSpec.Equal -> SplitKind.EQUAL to s.participants.associateWith { 1L }
            is SplitSpec.Exact -> SplitKind.EXACT to s.amounts
            is SplitSpec.Percentage -> SplitKind.PERCENTAGE to s.basisPoints.mapValues { it.value.toLong() }
            is SplitSpec.Shares -> SplitKind.SHARES to s.weights.mapValues { it.value.toLong() }
        }
        return WireExpenseDetails(
            description = d.description,
            amountMinor = d.amountMinor,
            payers = entries(d.payers),
            splitKind = kind,
            split = entries(entries),
            category = d.category.name,
            epochDay = d.date.toEpochDay(),
            note = d.note,
        )
    }

    private fun decodeDetails(w: WireExpenseDetails): ExpenseDetails {
        val splitEntries = entryMap(w.split, "split")
        val split = when (w.splitKind) {
            SplitKind.EQUAL -> SplitSpec.Equal(splitEntries.keys)
            SplitKind.EXACT -> SplitSpec.Exact(splitEntries)
            SplitKind.PERCENTAGE -> SplitSpec.Percentage(splitEntries.mapValues { toInt(it.value) })
            SplitKind.SHARES -> SplitSpec.Shares(splitEntries.mapValues { toInt(it.value) })
            else -> throw IllegalArgumentException("Unknown split kind ${w.splitKind}")
        }
        return ExpenseDetails(
            description = w.description,
            amountMinor = w.amountMinor,
            payers = entryMap(w.payers, "payers"),
            split = split,
            // A newer app version may add categories; older phones show them as OTHER.
            category = Category.entries.firstOrNull { it.name == w.category } ?: Category.OTHER,
            date = epochDay(w.epochDay),
            note = w.note,
        )
    }

    private fun entries(map: Map<MemberId, Long>): List<WireEntry> =
        map.entries.sortedBy { it.key }.map { WireEntry(it.key.toBytes(), it.value) }

    private fun entryMap(list: List<WireEntry>, field: String): Map<MemberId, Long> {
        val map = sortedMapOf<MemberId, Long>()
        for (e in list) {
            val id = memberId(e.member)
            require(map.put(id, e.value) == null) { "Duplicate member in $field" }
        }
        return map
    }

    private fun toInt(value: Long): Int {
        require(value in Int.MIN_VALUE..Int.MAX_VALUE) { "Value out of Int range" }
        return value.toInt()
    }

    private fun epochDay(day: Long): LocalDate {
        // Keep dates in a sane range so LocalDate never throws DateTimeException.
        require(day in MIN_EPOCH_DAY..MAX_EPOCH_DAY) { "Date out of range" }
        return LocalDate.ofEpochDay(day)
    }

    private fun memberId(b: ByteArray) = MemberId.fromBytes(exact(b, SHORT_ID_BYTES, "memberId"))
    private fun expenseId(b: ByteArray) = ExpenseId.fromBytes(exact(b, SHORT_ID_BYTES, "expenseId"))
    private fun eventId(b: ByteArray) = EventId.fromBytes(exact(b, EVENT_ID_BYTES, "eventId"))

    private fun exact(bytes: ByteArray, size: Int, field: String): ByteArray {
        require(bytes.size == size) { "$field must be $size bytes, was ${bytes.size}" }
        return bytes
    }

    // 1900-01-01 .. 2999-12-31
    private val MIN_EPOCH_DAY = LocalDate.of(1900, 1, 1).toEpochDay()
    private val MAX_EPOCH_DAY = LocalDate.of(2999, 12, 31).toEpochDay()
}
