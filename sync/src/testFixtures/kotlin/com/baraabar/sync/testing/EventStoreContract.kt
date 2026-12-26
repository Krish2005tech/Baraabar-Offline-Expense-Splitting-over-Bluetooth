package com.baraabar.sync.testing

import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.event.EventType
import com.baraabar.domain.id.Blob
import com.baraabar.domain.time.Hlc
import com.baraabar.sync.store.EquivocationProof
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
 * Behaviour every [EventStore] must have, and the ingest checks on top of
 * it. It runs against the in-memory fake (in :sync) and the Room store (in
 * :data, through Robolectric), so the simulations test the same semantics
 * the app has.
 */
abstract class EventStoreContract {
    abstract fun newStore(): EventStore

    private val group = TestKeys.group(creatorSeed = 1, n = 1)
    private val otherGroup = TestKeys.group(creatorSeed = 3, n = 1)
    private val alice = EventFactory(group, seed = 1)
    private val bob = EventFactory(group, seed = 2, wall = 1_005)
    private val stranger = EventFactory(group, seed = 9, wall = 1_007)

    private val genesis = alice.genesis()
    private val addBob = alice.introduce(bob, SimIds.member(2), "Bob")
    private fun rename(n: Int) = EventPayload.GroupRenamed("Trip $n")

    @Test
    fun emptyStoreHasNothing() = runTest {
        val store = newStore()
        store.transaction {
            assertEquals(emptySet<Any>(), groupIds())
            assertEquals(emptyMap<Any, Any>(), heads(group))
            assertNull(maxHlc())
            assertNull(eventIdAt(group, alice.author, 1))
            assertEquals(0, proofs(group).size)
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
            assertEquals(listOf(e1.event.id), eventsOfTypes(group, setOf(EventType.GROUP_CREATED.code)).map { it.id })
            assertEquals(3, eventsOfTypes(group, setOf(EventType.GROUP_CREATED.code, EventType.GROUP_RENAMED.code)).size)
        }
    }

    @Test
    fun transactionRollsBackOnException() = runTest {
        val store = newStore()
        try {
            store.transaction {
                insert(StoredEvent.of(alice.next(genesis)))
                insertProof(EquivocationProof(group, alice.author, 1, byteArrayOf(1), byteArrayOf(2)))
                throw IllegalStateException("boom")
            }
            @Suppress("UNREACHABLE_CODE")
            fail("expected exception")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        store.transaction {
            assertEquals(emptyMap<Any, Any>(), heads(group))
            assertEquals(0, proofs(group).size)
        }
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
    fun proofsAreKeptOncePerAuthorAndSeq() = runTest {
        val store = newStore()
        store.transaction {
            insertProof(EquivocationProof(group, alice.author, 3, byteArrayOf(1), byteArrayOf(2)))
            insertProof(EquivocationProof(group, alice.author, 3, byteArrayOf(5), byteArrayOf(6)))
            insertProof(EquivocationProof(group, bob.author, 1, byteArrayOf(3), byteArrayOf(4)))
        }
        store.transaction {
            val proofs = proofs(group).sortedBy { it.author }
            assertEquals(2, proofs.size)
            assertArrayEquals(byteArrayOf(1), proofs.first { it.author == alice.author }.first)
            assertEquals(0, proofs(otherGroup).size)
        }
    }

    @Test
    fun ingestAcceptsValidChainsAndIsIdempotent() = runTest {
        val store = newStore()
        val events = listOf(alice.next(genesis), alice.next(addBob), bob.next(rename(1)), alice.next(rename(2)), bob.next(rename(3)))
        val first = EventIngestor.ingest(store, group, events.map { it.bytes })
        assertEquals(5, first.accepted.size)
        assertEquals(0, first.rejected.size)

        val again = EventIngestor.ingest(store, group, events.map { it.bytes })
        assertEquals(0, again.accepted.size)
        assertEquals(5, again.duplicates)
        assertEquals(0, again.rejected.size)
    }

    @Test
    fun ingestRejectsGapsBrokenChainsAndGarbage() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        val a2 = alice.next(rename(2))
        val a3 = alice.next(rename(3))
        EventIngestor.ingest(store, group, listOf(a1.bytes))

        val skipped = EventIngestor.ingest(store, group, listOf(a3.bytes))
        assertEquals(IngestRejection.GAP, skipped.rejected.single().reason)

        val wrongPrev = alice.custom(seq = 2, prev = a3.event.id, payload = rename(4))
        assertEquals(IngestRejection.BROKEN_CHAIN, EventIngestor.ingest(store, group, listOf(wrongPrev.bytes)).rejected.single().reason)

        assertEquals(IngestRejection.MALFORMED, EventIngestor.ingest(store, group, listOf(byteArrayOf(1, 2, 3))).rejected.single().reason)

        val elsewhere = EventFactory(otherGroup, seed = 3)
        assertEquals(IngestRejection.WRONG_GROUP, EventIngestor.ingest(store, group, listOf(elsewhere.next(elsewhere.genesis()).bytes)).rejected.single().reason)

        // The valid continuation still goes in, and later events in the same batch build on it.
        val ok = EventIngestor.ingest(store, group, listOf(a2.bytes, a3.bytes))
        assertEquals(listOf(2L, 3L), ok.accepted.map { it.seq })
        store.transaction { assertEquals(3L, heads(group).getValue(alice.author).seq) }
    }

    @Test
    fun equivocationIsRejectedAndKeptAsProof() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        val a2 = alice.next(rename(2))
        EventIngestor.ingest(store, group, listOf(a1.bytes, a2.bytes))

        val forked = alice.custom(seq = 2, prev = a1.event.id, payload = rename(5))
        val report = EventIngestor.ingest(store, group, listOf(forked.bytes))
        assertEquals(IngestRejection.EQUIVOCATION, report.rejected.single().reason)
        assertEquals(1, report.newProofs)
        val proof = store.transaction { proofs(group) }.single()
        assertEquals(alice.author, proof.author)
        assertEquals(2L, proof.seq)
        assertArrayEquals(a2.bytes, proof.first)
        assertArrayEquals(forked.bytes, proof.second)
    }

    @Test
    fun relayedEvidenceIsCheckedBeforeItIsKept() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        EventIngestor.ingest(store, group, listOf(a1.bytes, alice.next(addBob).bytes))
        // A proof about Bob, who we know, from a third party: two signed seq-1 events.
        val b1 = bob.custom(1, null, rename(1))
        val b1x = bob.custom(1, null, rename(2))
        assertEquals(1, EventIngestor.ingestEvidence(store, group, listOf(b1.bytes, b1x.bytes)))
        assertEquals("already known", 0, EventIngestor.ingestEvidence(store, group, listOf(b1.bytes, b1x.bytes)))

        // Not evidence: one event alone, the same event twice, or a forged pair from a stranger.
        // (Alice holds seq 1 and 2, so a new seq-3 event conflicts with nothing.)
        val a3 = alice.custom(3, a1.event.id, rename(3))
        assertEquals(0, EventIngestor.ingestEvidence(store, group, listOf(a3.bytes)))
        assertEquals(0, EventIngestor.ingestEvidence(store, group, listOf(a3.bytes, a3.bytes)))
        val s1 = stranger.custom(1, null, rename(1))
        val s1x = stranger.custom(1, null, rename(2))
        assertEquals(0, EventIngestor.ingestEvidence(store, group, listOf(s1.bytes, s1x.bytes)))
        assertEquals(1, store.transaction { proofs(group) }.size)
    }

    @Test
    fun eventsFromStrangersAreRejected() = runTest {
        val store = newStore()
        EventIngestor.ingest(store, group, listOf(alice.next(genesis).bytes))
        val report = EventIngestor.ingest(store, group, listOf(stranger.next(rename(1)).bytes))
        assertEquals(IngestRejection.UNKNOWN_AUTHOR, report.rejected.single().reason)
    }

    @Test
    fun aKeyIntroducedEarlierInTheBatchIsUsed() = runTest {
        val store = newStore()
        val report = EventIngestor.ingest(store, group, listOf(alice.next(genesis).bytes, alice.next(addBob).bytes, bob.next(rename(1)).bytes))
        assertEquals(3, report.accepted.size)
    }

    @Test
    fun forgedSignaturesAreRejected() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        EventIngestor.ingest(store, group, listOf(a1.bytes, alice.next(addBob).bytes))
        // Bob signs an event that claims to be Alice's next one.
        val head = store.transaction { heads(group) }.getValue(alice.author)
        val impersonation = EventCodec.encode(EventBody(group, alice.author, head.seq + 1, head.eventId, Hlc(5_000, 0), rename(7)), bob.signer)
        assertEquals(IngestRejection.BAD_SIGNATURE, EventIngestor.ingest(store, group, listOf(impersonation.bytes)).rejected.single().reason)
    }

    @Test
    fun tamperedBytesAreRejected() = runTest {
        val store = newStore()
        val a1 = alice.next(genesis)
        EventIngestor.ingest(store, group, listOf(a1.bytes))
        val a2 = alice.next(rename(2))
        // Flip every byte position of a valid event in turn: none may be stored.
        for (i in a2.bytes.indices) {
            val tampered = a2.bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            val report = EventIngestor.ingest(store, group, listOf(tampered))
            assertEquals("byte $i", 0, report.accepted.size)
        }
        assertEquals(1, EventIngestor.ingest(store, group, listOf(a2.bytes)).accepted.size)
    }

    @Test
    fun onlyTheRealCreatorCanWriteTheGenesis() = runTest {
        val store = newStore()
        // Bob writes a genesis for Alice's group ID with his own key: the ID isn't derived from it.
        val fake = EventFactory(group, bob.signer).let { it.next(it.genesis()) }
        assertEquals(IngestRejection.BAD_GENESIS, EventIngestor.ingest(store, group, listOf(fake.bytes)).rejected.single().reason)
        // Alice's own key but the wrong nonce.
        val wrongNonce = alice.custom(1, null, alice.genesis().copy(groupNonce = Blob("99".repeat(16))))
        assertEquals(IngestRejection.BAD_GENESIS, EventIngestor.ingest(store, group, listOf(wrongNonce.bytes)).rejected.single().reason)
        assertEquals(1, EventIngestor.ingest(store, group, listOf(alice.next(genesis).bytes)).accepted.size)
    }

    @Test
    fun aDeviceKeyMustMatchTheDeviceId() = runTest {
        val store = newStore()
        EventIngestor.ingest(store, group, listOf(alice.next(genesis).bytes))
        // Claims Bob's device ID with the stranger's key: Bob's ID isn't derived from it.
        val mismatched = alice.next(EventPayload.MemberAdded(SimIds.member(3), "Mallory", bob.author, stranger.key))
        assertEquals(IngestRejection.BAD_DEVICE_KEY, EventIngestor.ingest(store, group, listOf(mismatched.bytes)).rejected.single().reason)
    }

    @Test
    fun maxHlcSpansGroups() = runTest {
        val store = newStore()
        val other = EventFactory(otherGroup, seed = 3)
        val late = other.next(other.genesis(), Hlc(99_999, 3))
        store.transaction {
            insert(StoredEvent.of(alice.next(genesis)))
            insert(StoredEvent.of(late))
        }
        store.transaction { assertEquals(Hlc(99_999, 3), maxHlc()) }
    }
}
