package com.baraabar.domain.event

import com.baraabar.crypto.SoftwareSigner
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.testing.ALICE
import com.baraabar.domain.testing.BOB
import com.baraabar.domain.testing.CAROL
import com.baraabar.domain.testing.TestIds
import com.baraabar.domain.time.Hlc
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class EventCodecTest {
    private val group = TestIds.group(1)
    private val device = TestIds.device(9)
    private val signer = SoftwareSigner.generate()
    private val key = Blob.of(signer.publicKey)
    private val nonce = Blob("11".repeat(16))
    private val commitment = Blob("22".repeat(32))

    /** Wraps a hand-built body in an envelope signed by [signer]. */
    private fun wrap(body: ByteArray): ByteArray =
        ProtoBuf.encodeToByteArray(WireSigned(body, signer.sign("baraabar/event/v1".toByteArray() + body)))
    private val someEvent = EventId("ab".repeat(32))

    private val details = ExpenseDetails(
        description = "Dinner at Thalassa 🍤",
        amountMinor = 456_789,
        payers = mapOf(ALICE to 400_000L, BOB to 56_789L),
        split = SplitSpec.Percentage(mapOf(ALICE to 5000, BOB to 2500, CAROL to 2500)),
        category = Category.FOOD,
        date = LocalDate.of(2026, 12, 24),
        note = "Includes tip",
    )

    private val allPayloads: List<EventPayload> = listOf(
        EventPayload.GroupCreated("Goa", CurrencySpec.INR, ALICE, "Alice", key, nonce, commitment),
        EventPayload.GroupCreated("Tokyo", CurrencySpec.of("JPY"), ALICE, "Alice", key, nonce, commitment),
        EventPayload.GroupRenamed("Goa 2026"),
        EventPayload.MemberAdded(BOB, "Bob"),
        EventPayload.MemberAdded(CAROL, "Carol", DeviceId("cd".repeat(16)), key),
        EventPayload.DeviceLinked(BOB, DeviceId("ef".repeat(16)), key),
        EventPayload.MemberRemoved(BOB, mapOf(DeviceId("ef".repeat(16)) to 7L, TestIds.device(3) to 0L)),
        EventPayload.MemberRemoved(CAROL, emptyMap()),
        EventPayload.DeviceRevoked(TestIds.device(3), 12),
        EventPayload.SecretRotated(1, commitment),
        EventPayload.ExpenseCreated(TestIds.expense(1), details),
        EventPayload.ExpenseCreated(TestIds.expense(2), details.copy(split = SplitSpec.Equal(setOf(ALICE, BOB)))),
        EventPayload.ExpenseCreated(TestIds.expense(3), details.copy(split = SplitSpec.Exact(mapOf(ALICE to 456_789L)))),
        EventPayload.ExpenseCreated(TestIds.expense(4), details.copy(split = SplitSpec.Shares(mapOf(ALICE to 2, BOB to 1)), note = "")),
        EventPayload.ExpenseEdited(TestIds.expense(1), someEvent, details.copy(amountMinor = 1)),
        EventPayload.ExpenseDeleted(TestIds.expense(1), someEvent),
        EventPayload.ExpenseRestored(TestIds.expense(1), someEvent),
        EventPayload.SettlementRecorded(TestIds.settlement(1), Settlement(BOB, ALICE, 12_345, LocalDate.of(2026, 12, 25), "UPI")),
        EventPayload.SettlementDeleted(TestIds.settlement(1), someEvent),
    )

    @Test
    fun `every payload type round-trips`() {
        for ((i, payload) in allPayloads.withIndex()) {
            val body = EventBody(group, device, seq = i + 2L, prev = someEvent, hlc = Hlc(1_700_000_000_000 + i, i), payload = payload)
            val encoded = EventCodec.encode(body, signer)
            val decoded = EventCodec.decode(encoded.bytes)
            assertEquals(encoded.event, (decoded as DecodeResult.Ok).event, "payload $payload")
            assertEquals(body, decoded.event.body)
            assertTrue(EventCodec.verify(decoded, signer.publicKey))
        }
    }

    @Test
    fun `first event has no prev`() {
        val body = EventBody(group, device, 1, null, Hlc(1, 0), allPayloads.first())
        val decoded = EventCodec.decode(EventCodec.encode(body, signer).bytes) as DecodeResult.Ok
        assertEquals(null, decoded.event.body.prev)
    }

    @Test
    fun `event id is the sha-256 of the signed body, not of the envelope`() {
        val encoded = EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), allPayloads.first()), signer)
        val decoded = EventCodec.decode(encoded.bytes) as DecodeResult.Ok
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(decoded.body)
        assertEquals(EventId.fromBytes(digest), encoded.event.id)
        // ECDSA is randomised: a second signature changes the envelope but not the ID.
        val again = EventCodec.encode(encoded.event.body, signer)
        assertEquals(encoded.event.id, again.event.id)
    }

    @Test
    fun `signatures are checked against the right key and the exact body`() {
        val encoded = EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), EventPayload.GroupRenamed("A")), signer)
        val ok = EventCodec.decode(encoded.bytes) as DecodeResult.Ok
        assertTrue(EventCodec.verify(ok, signer.publicKey))
        assertFalse(EventCodec.verify(ok, SoftwareSigner.generate().publicKey), "another device's key")

        // Swap in a different body under the same signature: decodes, but the signature fails.
        val other = EventCodec.decode(EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), EventPayload.GroupRenamed("B")), signer).bytes) as DecodeResult.Ok
        val forged = ProtoBuf.encodeToByteArray(WireSigned(other.body, ok.signature))
        val forgedOk = EventCodec.decode(forged) as DecodeResult.Ok
        assertFalse(EventCodec.verify(forgedOk, signer.publicKey))
    }

    @Test
    fun `encoding is deterministic regardless of map insertion order`() {
        val a = details.copy(payers = linkedMapOf(ALICE to 400_000L, BOB to 56_789L))
        val b = details.copy(payers = linkedMapOf(BOB to 56_789L, ALICE to 400_000L))
        val ea = EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), EventPayload.ExpenseCreated(TestIds.expense(1), a)), signer)
        val eb = EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), EventPayload.ExpenseCreated(TestIds.expense(1), b)), signer)
        // The signed body is identical; the envelope differs only by the randomised signature.
        assertArrayEquals((EventCodec.decode(ea.bytes) as DecodeResult.Ok).body, (EventCodec.decode(eb.bytes) as DecodeResult.Ok).body)
        assertEquals(ea.event.id, eb.event.id)
    }

    @Test
    fun `different content gives a different id`() {
        val e1 = EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), EventPayload.GroupRenamed("A")), signer)
        val e2 = EventCodec.encode(EventBody(group, device, 1, null, Hlc(1, 0), EventPayload.GroupRenamed("B")), signer)
        assertNotEquals(e1.event.id, e2.event.id)
    }

    @Test
    fun `garbage and truncated input are reported as malformed, never thrown`() {
        val good = EventCodec.encode(EventBody(group, device, 2, someEvent, Hlc(1, 0), allPayloads[4]), signer).bytes
        assertTrue(EventCodec.decode(byteArrayOf()) is DecodeResult.Malformed)
        assertTrue(EventCodec.decode(byteArrayOf(0x7f, 0x7f, 0x7f)) is DecodeResult.Malformed)
        for (cut in 1 until good.size) {
            val result = EventCodec.decode(good.copyOf(cut))
            assertTrue(result !is DecodeResult.Ok || cut == good.size, "truncated at $cut decoded as $result")
        }
    }

    @Test
    fun `unknown type and version are reported`() {
        val proto = ProtoBuf
        val unknownType = proto.encodeToByteArray(
            WireBody(1, group.toBytes(), device.toBytes(), 1, EMPTY_BYTES, 1, 0, type = 999, payload = byteArrayOf()),
        )
        assertEquals(DecodeResult.UnknownType(999), EventCodec.decode(wrap(unknownType)))

        val futureVersion = proto.encodeToByteArray(
            WireBody(2, group.toBytes(), device.toBytes(), 1, EMPTY_BYTES, 1, 0, type = 1, payload = byteArrayOf()),
        )
        assertEquals(DecodeResult.UnsupportedVersion(2), EventCodec.decode(wrap(futureVersion)))
    }

    @Test
    fun `wrong id lengths and invalid seq-prev combinations are malformed`() {
        val proto = ProtoBuf
        val shortGroup = proto.encodeToByteArray(
            WireBody(1, byteArrayOf(1, 2, 3), device.toBytes(), 1, EMPTY_BYTES, 1, 0, 2, proto.encodeToByteArray(WireGroupRenamed("x"))),
        )
        assertTrue(EventCodec.decode(wrap(shortGroup)) is DecodeResult.Malformed)

        val seqTwoWithoutPrev = proto.encodeToByteArray(
            WireBody(1, group.toBytes(), device.toBytes(), 2, EMPTY_BYTES, 1, 0, 2, proto.encodeToByteArray(WireGroupRenamed("x"))),
        )
        assertTrue(EventCodec.decode(wrap(seqTwoWithoutPrev)) is DecodeResult.Malformed)
    }

    @Test
    fun `duplicate members in a split are malformed`() {
        val proto = ProtoBuf
        val wireDetails = WireExpenseDetails(
            description = "x",
            amountMinor = 100,
            payers = listOf(WireEntry(ALICE.toBytes(), 100)),
            splitKind = SplitKind.EXACT,
            split = listOf(WireEntry(ALICE.toBytes(), 50), WireEntry(ALICE.toBytes(), 50)),
            category = "FOOD",
            epochDay = 20_000,
        )
        val payload = proto.encodeToByteArray(WireExpenseCreated(TestIds.expense(1).toBytes(), wireDetails))
        val bytes = proto.encodeToByteArray(WireBody(1, group.toBytes(), device.toBytes(), 1, EMPTY_BYTES, 1, 0, 10, payload))
        assertTrue(EventCodec.decode(wrap(bytes)) is DecodeResult.Malformed)
    }

    @Test
    fun `unknown category from a newer app decodes as OTHER`() {
        val proto = ProtoBuf
        val wireDetails = WireExpenseDetails(
            description = "x",
            amountMinor = 100,
            payers = listOf(WireEntry(ALICE.toBytes(), 100)),
            splitKind = SplitKind.EQUAL,
            split = listOf(WireEntry(ALICE.toBytes(), 1)),
            category = "PETS",
            epochDay = 20_000,
        )
        val payload = proto.encodeToByteArray(WireExpenseCreated(TestIds.expense(1).toBytes(), wireDetails))
        val bytes = proto.encodeToByteArray(WireBody(1, group.toBytes(), device.toBytes(), 1, EMPTY_BYTES, 1, 0, 10, payload))
        val event = (EventCodec.decode(wrap(bytes)) as DecodeResult.Ok).event
        assertEquals(Category.OTHER, (event.payload as EventPayload.ExpenseCreated).details.category)
    }

    @Test
    fun `a typical expense event is compact`() {
        val bytes = EventCodec.encode(EventBody(group, device, 2, someEvent, Hlc(1_766_700_000_000, 0), allPayloads[4]), signer).bytes
        // Budget for BLE: the body plus a ~72-byte DER signature and envelope tags.
        assertTrue(bytes.size < 380, "expense event is ${bytes.size} bytes")
        println("EVENT-SIZE typical expense event: ${bytes.size} bytes signed")
    }
}
