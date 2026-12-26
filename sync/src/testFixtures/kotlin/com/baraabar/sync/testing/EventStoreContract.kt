package com.baraabar.sync.testing

import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.time.Hlc
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.store.EventStore
import com.baraabar.sync.store.Head
import com.baraabar.sync.store.IngestRejection
import com.baraabar.sync.store.StoredEvent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Behaviour every [EventStore] must have. It runs against the in-memory fake
 * (in :sync) and the Room store (in :data, through Robolectric), so the
 * simulations test the same semantics the app has.
 */
abstract class EventStoreContract {
    abstract fun newStore(): EventStore

    private val group = SimIds.group(1)
    private val otherGroup = SimIds.group(2)
    private val alice = EventFactory(group, SimIds.device(1))
    private val bob = EventFactory(group, SimIds.device(2), wall = 1_005)

    private val genesis = EventPayload.GroupCreated("Trip", CurrencySpec.INR, SimIds.member(1), "Alice")
    private fun rename(n: Int) = EventPayload.GroupRenamed("Trip $n")

    @Test
    fun emptyStoreHasNothing() = runTest {
        val store = newStore()
        store.transaction {
            assertEquals(emptySet<Any>(), groupIds())
            assertEquals(emptyMap<Any, Any>(), heads(group))
            assertNull(maxHlc())
            assertNull(eventIdAt(group, alice.author, 1))
        }
    }

    @Test
    fun insertedEventsAreReadBackExactly() = runTest {
        val store = newStore()
        val e1 = alice.next(genesis)
        val e2 = alice.next(rename(2))
        val e3 = bob.next(rename(3))
        store.transaction { listOf(e1, e2, e3).forEach { insert(StoredEvent.of(it)) } }

        store.transaction {
            assertEquals(setOf(group), groupIds())
            assertEquals(
                mapOf(alice.author to Head(2, e2.event.id), bob.author to Head(1, e3.event.id)),
                heads(group),
            )
            assertEquals(e1.event.id, eventIdAt(group, alice.author, 1))
            val after = eventsAfter(group, alice.author, 0, 10)
            assertEquals(listOf(1L, 2L), after.map { it.seq })
            assertArrayEquals(e2.bytes, after[1].bytes)
            assertEquals(listOf(2L), eventsAfter(group, alice.author, 1, 10).map { it.seq })
            assertEquals(listOf(1L), eventsAfter(group, alice.author, 0, 1).map { it.seq })
            assertEquals(3, allEvents(group).size)
            assertEquals(0, allEvents(otherGroup).size)
            assertEquals(listOf(e1, e2, e3).maxOf { it.event.hlc }, maxHlc())
        }
    }

    @Test
    fun transactionRollsBackOnException() = runTest {
        val store = newStore()
        try {
            store.transaction {
                insert(StoredEvent.of(alice.next(genesis)))
                throw IllegalStateException("boom")
            }
            @Suppress("UNREACHABLE_CODE")
            fail("expected exception")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        store.transaction { assertEquals(emptyMap<Any, Any>(), heads(group)) }
    }

    @Test
    fun duplicateAuthorSeqCannotBeStored() = runTest {
        val store = newStore()
        val e1 = alice.next(genesis)
        store.transaction { insert(StoredEvent.of(e1)) }
        val fork = alice.custom(seq = 1, prev = null, payload = rename(9))
        val failed = runCatching { store.transaction { insert(StoredEvent.of(fork)) } }.isFailure
        assertTrue("a second event at the same (author, seq) must be refused", failed)
        store.transaction { assertEquals(e1.event.id, eventIdAt(group, alice.author, 1)) }
    }

    @Test
    fun ingestAcceptsValidChainsAndIsIdempotent() = runTest {
        val store = newStore()
        val events = listOf(alice.next(genesis), bob.next(rename(1)), alice.next(rename(2)), bob.next(rename(3)))
        val first = EventIngestor.ingest(store, group, events.map { it.bytes })
        assertEquals(4, first.accepted.size)
        assertEquals(0, first.rejected.size)

        val again = EventIngestor.ingest(store, group, events.map { it.bytes })
        assertEquals(0, again.accepted.size)
        assertEquals(4, again.duplicates)
        assertEquals(0, again.rejected.size)
    }

    @Test
    fun ingestRejectsGapsBrokenChainsEquivocationAndGarbage() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        val a2 = alice.next(rename(2))
        val a3 = alice.next(rename(3))
        EventIngestor.ingest(store, group, listOf(a1.bytes))

        val skipped = EventIngestor.ingest(store, group, listOf(a3.bytes))
        assertEquals(IngestRejection.GAP, skipped.rejected.single().reason)

        val wrongPrev = alice.custom(seq = 2, prev = a3.event.id, payload = rename(4))
        assertEquals(IngestRejection.BROKEN_CHAIN, EventIngestor.ingest(store, group, listOf(wrongPrev.bytes)).rejected.single().reason)

        val forkedFirst = alice.custom(seq = 1, prev = null, payload = rename(5))
        assertEquals(IngestRejection.EQUIVOCATION, EventIngestor.ingest(store, group, listOf(forkedFirst.bytes)).rejected.single().reason)

        assertEquals(IngestRejection.MALFORMED, EventIngestor.ingest(store, group, listOf(byteArrayOf(1, 2, 3))).rejected.single().reason)

        val elsewhere = EventFactory(otherGroup, SimIds.device(3)).next(genesis)
        assertEquals(IngestRejection.WRONG_GROUP, EventIngestor.ingest(store, group, listOf(elsewhere.bytes)).rejected.single().reason)

        // The valid continuation still goes in, and later events in the same batch build on it.
        val ok = EventIngestor.ingest(store, group, listOf(a2.bytes, a3.bytes))
        assertEquals(listOf(2L, 3L), ok.accepted.map { it.seq })
        store.transaction { assertEquals(3L, heads(group).getValue(alice.author).seq) }
    }

    @Test
    fun tamperedBytesNeverMatchTheOriginalId() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        EventIngestor.ingest(store, group, listOf(a1.bytes))
        // Flip one byte of a valid event. Its ID changes, so it's treated as a different event.
        val tampered = a1.bytes.copyOf().also { it[it.size - 2] = (it[it.size - 2].toInt() xor 0x01).toByte() }
        val report = EventIngestor.ingest(store, group, listOf(tampered))
        assertEquals(0, report.accepted.size)
        assertEquals(0, report.duplicates)
        assertTrue(report.rejected.single().reason in setOf(IngestRejection.MALFORMED, IngestRejection.EQUIVOCATION))
    }

    @Test
    fun maxHlcSpansGroups() = runTest {
        val store = newStore()
        val late = EventFactory(otherGroup, SimIds.device(3)).next(genesis, Hlc(99_999, 3))
        store.transaction {
            insert(StoredEvent.of(alice.next(genesis)))
            insert(StoredEvent.of(late))
        }
        store.transaction { assertEquals(Hlc(99_999, 3), maxHlc()) }
    }
}
