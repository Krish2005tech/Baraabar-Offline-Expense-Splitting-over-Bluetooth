package com.baraabar.sync

import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.store.EventIngestor
import com.baraabar.sync.testing.EventFactory
import com.baraabar.sync.testing.InMemoryNetwork
import com.baraabar.sync.testing.LinkFaults
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.TestKeys
import com.baraabar.sync.testing.runBoth
import com.baraabar.sync.testing.syncPair
import com.baraabar.sync.transport.LinkClosedException
import com.baraabar.sync.transport.PeerHandle
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import kotlin.random.Random

/**
 * Several phones, real sync code, fake radio. The goal from the brief: all
 * phones reach identical balances once they've synced, whatever the order; no
 * expense is lost or counted twice; and events reach a phone through another.
 */
class SimulationTest {
    /** Every test's group is created by the phone with seed 1. */
    private val group = TestKeys.group(creatorSeed = 1)

    @Test
    fun `A reaches C only through B`() = runTest {
        val time = SimTime()
        val (a, b, c) = (1..3).map { SimPhone("P$it", it, time) }
        val members = (1..3).map { SimIds.member(it) }
        a.createGroup(members[0])
        members.drop(1).forEach { a.addMember(group, it) }
        b.joinFrom(a, group)
        c.joinFrom(a, group)

        a.addExpense(group, SimIds.expense(1), 900, members[0], members.toSet())
        c.addExpense(group, SimIds.expense(2), 600, members[2], members.toSet())

        // A and C are never in range of each other.
        syncPair(a, b)
        syncPair(b, c)
        syncPair(a, b)

        val stateA = a.state(group)!!
        assertEquals(stateA, b.state(group))
        assertEquals(stateA, c.state(group))
        assertEquals(2, stateA.activeExpenses.size)
        assertEquals(mapOf(members[0] to 400L, members[1] to -500L, members[2] to 100L), stateA.netBalances)
    }

    /**
     * Random histories on 3–4 phones in a line (P1–P2–P3–P4), so most changes
     * must be relayed. Includes concurrent edits and deletes of the same
     * expense, clocks that are hours or a day wrong, and links that drop
     * mid-transfer. After the radio "heals", every phone must agree exactly.
     */
    @ParameterizedTest(name = "seed {0}")
    @ValueSource(ints = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40])
    fun `random histories with drops and concurrent edits converge`(seed: Int) = runTest {
        val rnd = Random(seed)
        val time = SimTime()
        val n = 3 + rnd.nextInt(2)
        val clockErrors = listOf(0L, -3_600_000L, 7_200_000L, 86_400_000L, -86_400_000L)
        val phones = (1..n).map { SimPhone("P$it", it, time, clockOffsetMs = clockErrors.random(rnd)) }
        val members = (1..n).map { SimIds.member(it) }
        val links = (0 until n - 1).map { phones[it] to phones[it + 1] }
        val writes = IntArray(n)

        phones[0].createGroup(members[0])
        members.drop(1).forEach { phones[0].addMember(group, it) }
        writes[0] += n
        // Each phone joins by QR as one of the members; the inviter writes a DeviceLinked for each.
        phones.drop(1).forEach { it.joinFrom(phones[0], group) }
        writes[0] += n - 1

        var expenseCounter = 0
        val config = SyncConfig(maxBatchEvents = 4)

        repeat(120) {
            time.nowMs += rnd.nextLong(1, 60_000)
            val i = rnd.nextInt(n)
            val phone = phones[i]
            val known = phone.state(group)!!.expenses
            val wrote: Boolean = when (rnd.nextInt(10)) {
                0, 1, 2 -> {
                    val payer = members.random(rnd)
                    phone.addExpense(group, SimIds.expense(++expenseCounter), rnd.nextLong(1, 100_000), payer, members.shuffled(rnd).take(1 + rnd.nextInt(n)).toSet())
                    true
                }
                3, 4 -> known.randomOrNull(rnd)?.let {
                    phone.editExpense(group, it.id, rnd.nextLong(1, 100_000), members.random(rnd), members.toSet())
                } ?: false
                5 -> known.randomOrNull(rnd)?.let { phone.deleteExpense(group, it.id) } ?: false
                6 -> known.filter { it.isDeleted }.randomOrNull(rnd)?.let { phone.restoreExpense(group, it.id) } ?: false
                7 -> {
                    val from = members.random(rnd)
                    val to = (members - from).random(rnd)
                    phone.writer.append(group) {
                        com.baraabar.sync.log.Decision.Append(
                            EventPayload.SettlementRecorded(
                                com.baraabar.domain.id.SettlementId("%032x".format(0x9000 + it.hashCode() % 1000 + rnd.nextInt(1_000_000))),
                                Settlement(from, to, rnd.nextLong(1, 5_000), LocalDate.of(2026, 12, 1), ""),
                            ),
                            true,
                        )
                    }
                }
                else -> {
                    val (x, y) = links.random(rnd)
                    val faults = if (rnd.nextInt(3) == 0) LinkFaults(dropAfterMessages = rnd.nextInt(1, 12)) else LinkFaults.NONE
                    syncPair(x, y, faults, config)
                    false
                }
            }
            if (wrote) writes[i]++
        }

        // Heal: everyone comes back into range of their neighbours, with no faults, until nothing moves.
        var rounds = 0
        do {
            var moved = 0
            for ((x, y) in links + links.reversed()) {
                val (rx, ry) = syncPair(x, y, config = config)
                assertTrue(rx.isSuccess && ry.isSuccess, "heal sync failed: ${rx.outcome} / ${ry.outcome}")
                moved += rx.eventsReceived + ry.eventsReceived
            }
            rounds++
        } while (moved > 0 && rounds < 2 * n)

        val expected = phones[0].state(group)!!
        for (p in phones) {
            assertEquals(expected, p.state(group), "seed $seed: ${p.name} differs from P1")
            // No event lost or doubled: each phone holds exactly what was written, once.
            assertEquals(writes.sum(), p.store.count(group), "seed $seed: ${p.name} event count")
        }
        assertEquals(0L, expected.netBalances.values.sum())
    }

    @Test
    fun `the random simulation really produces conflicts`() = runTest {
        // A guard for the test above: two phones edit the same expense while
        // apart, and the merge flags it identically on both.
        val time = SimTime()
        val a = SimPhone("A", 1, time)
        val b = SimPhone("B", 2, time, clockOffsetMs = -86_400_000L) // B's clock is a day slow
        val m = listOf(SimIds.member(1), SimIds.member(2))
        a.createGroup(m[0]); a.addMember(group, m[1])
        b.joinFrom(a, group)
        a.addExpense(group, SimIds.expense(1), 1000, m[0], m.toSet())
        syncPair(a, b)

        // A minute passes, then both edit while apart. B's wall clock is a day
        // behind, so its HLC stays just above the last event it saw. A's
        // correct clock gives A's edit the later timestamp.
        time.nowMs += 60_000
        a.editExpense(group, SimIds.expense(1), 2000, m[0], m.toSet())
        b.editExpense(group, SimIds.expense(1), 3000, m[1], m.toSet())
        syncPair(a, b)

        val sa = a.state(group)!!
        assertEquals(sa, b.state(group))
        val record = sa.expense(SimIds.expense(1))!!
        assertTrue(record.hasConflict)
        assertEquals(2000L, record.current.amountMinor)
        assertEquals(3, record.versions.size)
    }

    @Test
    fun `5,000 events from 20 members sync to a new phone`() = runTest(timeout = 5.minutes) {
        val time = SimTime()
        val a = SimPhone("A", 1, time)
        val b = SimPhone("B", 2, time)
        val members: List<MemberId> = (1..20).map { SimIds.member(it) }
        a.createGroup(members[0])
        members.drop(1).forEach { a.addMember(group, it) }
        b.joinFrom(a, group)

        // Bulk-build 5,000 expense events from 20 authors, ingested directly,
        // because writing them one by one through the writer re-projects the group each time.
        // Each author is a device linked to one member; their clocks run after the links,
        // as a real device's would after it learned of its own introduction.
        val authors = (100 until 120).map { EventFactory(group, seed = it, wall = time.nowMs + 60_000) }
        authors.forEachIndexed { i, author ->
            a.writer.append(group) { com.baraabar.sync.log.Decision.Append(EventPayload.DeviceLinked(members[i], author.author, author.key), Unit) }
        }
        val started = System.nanoTime()
        val events = (0 until 5_000).map { i ->
            authors[i % authors.size].next(
                EventPayload.ExpenseCreated(SimIds.expense(i), SimPhone.expense(100L + i, members[i % 20], members.toSet())),
            )
        }
        val signed = System.nanoTime()
        EventIngestor.ingest(a.store, group, events.map { it.bytes })
        val ingested = System.nanoTime()

        val (ra, rb) = syncPair(a, b)
        val synced = System.nanoTime()
        // Real JVM time on the build machine, not phone figures (those are Phase 6).
        println("PERF-5000 sign=${(signed - started) / 1_000_000} ms ingest=${(ingested - signed) / 1_000_000} ms sync=${(synced - ingested) / 1_000_000} ms")
        assertTrue(ra.isSuccess && rb.isSuccess)
        assertEquals(5_000 + 20, rb.eventsReceived, "5,000 expenses plus the 20 DeviceLinked events B lacked")
        assertEquals(a.state(group), b.state(group))
        val avgMessageBytes = ra.bytesSent / ra.messagesSent
        assertTrue(avgMessageBytes < SyncConfig().maxBatchBytes, "average message $avgMessageBytes bytes")
    }

    @Test
    fun `two sessions at once on the same phone stay consistent`() = runTest {
        val time = SimTime()
        val (hub, x, y) = (1..3).map { SimPhone("P$it", it, time) }
        val m = (1..3).map { SimIds.member(it) }
        hub.createGroup(m[0]); m.drop(1).forEach { hub.addMember(group, it) }
        x.joinFrom(hub, group); y.joinFrom(hub, group)
        repeat(30) { x.addExpense(group, SimIds.expense(it), 100L + it, m[1], m.toSet()) }
        repeat(30) { y.addExpense(group, SimIds.expense(100 + it), 200L + it, m[2], m.toSet()) }

        val first = async { syncPair(hub, x, config = SyncConfig(maxBatchEvents = 3)) }
        val second = async { syncPair(hub, y, config = SyncConfig(maxBatchEvents = 3)) }
        first.await(); second.await()
        syncPair(hub, x); syncPair(hub, y)

        assertEquals(hub.state(group), x.state(group))
        assertEquals(hub.state(group), y.state(group))
        assertEquals(3 + 2 + 60, hub.store.count(group), "genesis, 2 members, 2 device links, 60 expenses")
    }

    @Test
    fun `in-memory network delivers links only between phones in range`() = runTest {
        val time = SimTime()
        val a = SimPhone("A", 1, time)
        val b = SimPhone("B", 2, time)
        a.createGroup(SimIds.member(1))
        b.joinFrom(a, group)
        a.addExpense(group, SimIds.expense(1), 100, SimIds.member(1), setOf(SimIds.member(1)))

        val network = InMemoryNetwork()
        val ta = network.transport("A")
        val tb = network.transport("B")
        val advertB = com.baraabar.sync.advert.Advert(1, 7, 9)
        tb.advertise(advertB)
        assertThrows<LinkClosedException> { ta.connect(PeerHandle("B", advertB)) }

        network.setInRange("A", "B", true)
        assertEquals(setOf(PeerHandle("B", advertB)), ta.nearby.first())
        val outgoing = ta.connect(PeerHandle("B", advertB))
        val incoming = tb.incoming.first()
        val (ra, rb) = runBoth(a.session(), outgoing, b.session(), incoming)
        assertTrue(ra.isSuccess && rb.isSuccess)
        assertEquals(a.state(group), b.state(group))

        assertEquals("B", outgoing.remoteHandleId)
        assertEquals("A", incoming.remoteHandleId)

        network.setInRange("A", "B", false)
        assertEquals(emptySet<PeerHandle>(), ta.nearby.first())
        network.setInRange("A", "B", true)
        tb.advertise(null)
        assertEquals(emptySet<PeerHandle>(), ta.nearby.first(), "a phone that stops advertising disappears")
    }

    @Test
    fun `currency and group metadata survive relay`() = runTest {
        val time = SimTime()
        val (a, b, c) = (1..3).map { SimPhone("P$it", it, time) }
        a.createGroup(SimIds.member(1), "Tokyo", currency = CurrencySpec.of("JPY"))
        b.joinFrom(a, group); c.joinFrom(b, group)
        syncPair(a, b); syncPair(b, c)
        assertEquals("JPY", c.state(group)!!.currency.code)
        assertEquals("Tokyo", c.state(group)!!.name)
    }
}
