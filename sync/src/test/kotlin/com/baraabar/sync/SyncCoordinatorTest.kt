package com.baraabar.sync

import com.baraabar.sync.advert.Advert
import com.baraabar.sync.advert.AdvertGroup
import com.baraabar.sync.advert.AdvertTags
import com.baraabar.sync.coordinator.CoordinatorConfig
import com.baraabar.sync.coordinator.Direction
import com.baraabar.sync.coordinator.SyncCoordinator
import com.baraabar.sync.testing.InMemoryNetwork
import com.baraabar.sync.testing.LinkFaults
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.TestKeys
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * The background engine over the in-memory network, in virtual time: who
 * connects, how often, backoff, cooldown, "Sync now" and joining by invite.
 */
class SyncCoordinatorTest {
    /** Created by node A (seed 1). */
    private val group = TestKeys.group(creatorSeed = 1)
    private val m1 = SimIds.member(1)
    private val m2 = SimIds.member(2)
    private val network = InMemoryNetwork()
    private val time = SimTime()

    private inner class Node(val name: String, n: Int, scope: TestScope, seed: Int = n) {
        val phone = SimPhone(name, n, time)
        var sessionFactoryCalls = 0
        var failNextSessionFactory = false
        val coordinator = SyncCoordinator(
            transport = network.transport(name),
            sessions = {
                sessionFactoryCalls++
                if (failNextSessionFactory) {
                    failNextSessionFactory = false
                    error("simulated bug")
                }
                phone.session()
            },
            groups = { phone.advertGroups() },
            monotonicMs = { scope.testScheduler.currentTime },
            wallMs = { scope.testScheduler.currentTime },
            random = Random(seed),
            config = CoordinatorConfig(),
        )
        var job: Job? = null
        fun start(scope: TestScope) {
            job = scope.launch { coordinator.run() }
        }
        fun stop() = job?.cancel()
        val log get() = coordinator.state.value.log
    }

    private fun TestScope.nodes(vararg names: String) = names.mapIndexed { i, n -> Node(n, i + 1, this) }

    private suspend fun SimPhone.setUpGroup() {
        check(createGroup(m1) == group)
        addMember(group, m2)
    }

    private fun sessionsBetween(a: String, b: String) = network.connections(a, b) + network.connections(b, a)

    @Test
    fun `two phones in range sync once, with no duplicate connection back`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        b.phone.joinFrom(a.phone, group)
        a.phone.addExpense(group, SimIds.expense(1), 500, m1, setOf(m1, m2))
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)

        delay(10_000)
        assertEquals(a.phone.state(group), b.phone.state(group))
        assertEquals(1, sessionsBetween("A", "B"), "the expected central connects; the other phone doesn't connect back")
        val outgoing = (a.log + b.log).filter { it.direction == Direction.OUTGOING }
        assertEquals(1, outgoing.size)
        assertTrue(outgoing.single().succeeded)

        delay(40_000)
        assertEquals(1, sessionsBetween("A", "B"), "no resync inside the 60 s cooldown")
        a.stop(); b.stop()
    }

    @Test
    fun `phones with no shared group never connect`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        b.phone.createGroup(m2)
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)
        delay(30_000)
        assertEquals(0, sessionsBetween("A", "B"))
        assertTrue(a.coordinator.state.value.nearby.single().let { !it.relevant && it.matchedGroup == null })
        a.stop(); b.stop()
    }

    @Test
    fun `a phone that scanned an invite finds the inviter and joins`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        a.phone.addExpense(group, SimIds.expense(1), 500, m1, setOf(m1, m2))
        b.phone.scan(a.phone.invite(group, asMember = m2), "Bea")
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)
        delay(10_000)
        assertEquals(a.phone.state(group), b.phone.state(group))
        assertEquals(m2, b.phone.state(group)!!.memberOf(b.phone.device)!!.id)
        assertTrue(b.phone.keyring.pendingJoins().isEmpty(), "the join completed")
        assertEquals(setOf(group), b.phone.keyring.secrets().keys)
        a.stop(); b.stop()
    }

    @Test
    fun `a phone holding nothing for our group is not even connected to`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)
        delay(30_000)
        assertEquals(0, sessionsBetween("A", "B"))
        assertEquals(null, b.phone.state(group))
        a.stop(); b.stop()
    }

    @Test
    fun `changes relay along a line of phones that are never all in range`() = runTest {
        val (a, b, c) = nodes("A", "B", "C")
        a.phone.setUpGroup()
        b.phone.joinFrom(a.phone, group)
        c.phone.joinFrom(a.phone, group)
        listOf(a, b, c).forEach { it.start(this) }
        network.setInRange("A", "B", true)
        network.setInRange("B", "C", true)
        delay(5_000)
        a.phone.addExpense(group, SimIds.expense(1), 900, m1, setOf(m1, m2))
        c.phone.addExpense(group, SimIds.expense(2), 300, m2, setOf(m1, m2))

        // The first round of syncs happened before these writes, so the next automatic round waits out the cooldown.
        delay(140_000)
        val expected = a.phone.state(group)
        assertEquals(2, expected!!.activeExpenses.size)
        assertEquals(expected, b.phone.state(group))
        assertEquals(expected, c.phone.state(group))
        assertEquals(0, sessionsBetween("A", "C"))
        listOf(a, b, c).forEach { it.stop() }
    }

    @Test
    fun `retries back off exponentially up to 60 seconds`() = runTest {
        val a = Node("A", 1, this)
        a.phone.setUpGroup()
        // B is a phone that advertises our group, but every link to it drops at once.
        val b = network.transport("B")
        val key = AdvertGroup.of(group, a.phone.keyring.secrets().getValue(group)).keys.first()
        b.advertise(Advert(Advert.VERSION, 42, AdvertTags.tag(key, 42)))
        network.faults = { _, _ -> LinkFaults(dropAfterMessages = 0) }
        a.start(this)
        network.setInRange("A", "B", true)

        delay(400_000)
        val starts = a.log.filter { it.direction == Direction.OUTGOING }.map { it.startedAtWallMs }.sorted()
        assertTrue(starts.size >= 8, "attempts: ${starts.size}")
        val gaps = starts.zipWithNext { x, y -> y - x }
        for (i in 0 until gaps.size - 2) assertTrue(gaps[i + 2] > gaps[i] || gaps[i] >= 48_000, "gaps grow: $gaps")
        assertTrue(gaps.all { it <= 73_000 }, "capped at 60 s + 20% + one tick: $gaps")
        assertTrue(gaps.takeLast(2).all { it >= 48_000 }, "reaches the cap: $gaps")
        assertEquals(starts.size, a.coordinator.state.value.nearby.single().consecutiveFailures)
        a.stop()
    }

    @Test
    fun `after failures clear, phones converge and the failure count resets`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        b.phone.joinFrom(a.phone, group)
        a.phone.addExpense(group, SimIds.expense(1), 500, m1, setOf(m1, m2))
        val links = AtomicInteger()
        network.faults = { _, _ -> if (links.incrementAndGet() <= 3) LinkFaults(dropAfterMessages = 1) else LinkFaults.NONE }
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)
        delay(60_000)
        assertEquals(a.phone.state(group), b.phone.state(group))
        assertTrue(links.get() > 3)
        val all = a.coordinator.state.value.nearby + b.coordinator.state.value.nearby
        assertTrue(all.all { it.consecutiveFailures == 0 }, "$all")
        a.stop(); b.stop()
    }

    @Test
    fun `sync now skips the cooldown`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        b.phone.joinFrom(a.phone, group)
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)
        delay(10_000)
        a.phone.addExpense(group, SimIds.expense(1), 500, m1, setOf(m1, m2))
        delay(20_000)
        assertEquals(0, b.phone.state(group)!!.activeExpenses.size, "cooldown still running")

        val before = sessionsBetween("A", "B")
        a.coordinator.syncNow()
        delay(3_000)
        assertEquals(a.phone.state(group), b.phone.state(group))
        delay(20_000)
        assertEquals(before + 1, sessionsBetween("A", "B"), "one sync per press, not a burst")
        a.stop(); b.stop()
    }

    @Test
    fun `a crash inside one session is logged and the engine keeps going`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        b.phone.joinFrom(a.phone, group)
        a.phone.addExpense(group, SimIds.expense(1), 500, m1, setOf(m1, m2))
        a.failNextSessionFactory = true
        b.failNextSessionFactory = true
        a.start(this); b.start(this)
        network.setInRange("A", "B", true)
        delay(30_000)
        assertTrue((a.log + b.log).any { it.connectError?.startsWith("internal error") == true })
        assertEquals(a.phone.state(group), b.phone.state(group))
        assertTrue(a.coordinator.state.value.running)
        a.stop(); b.stop()
    }

    @Test
    fun `stopping the engine stops advertising`() = runTest {
        val (a, b) = nodes("A", "B")
        a.phone.setUpGroup()
        a.start(this)
        network.setInRange("A", "B", true)
        delay(2_000)
        assertEquals(setOf("A"), network.transport("B").nearby.first().map { it.id }.toSet())
        a.stop()
        delay(100)
        assertEquals(emptySet<String>(), network.transport("B").nearby.first().map { it.id }.toSet())
        assertEquals(false, a.coordinator.state.value.running)
        b.stop()
    }

    @Test
    fun `a phone never syncs with itself`() = runTest {
        // Two transports, one phone: as if the radio reported our own advert.
        val a = Node("A", 1, this)
        a.phone.setUpGroup()
        val twin = SyncCoordinator(
            network.transport("A-twin"), { a.phone.session() }, { a.phone.advertGroups() },
            { testScheduler.currentTime }, { testScheduler.currentTime }, Random(9),
        )
        a.start(this)
        val twinJob = launch { twin.run() }
        network.setInRange("A", "A-twin", true)
        delay(120_000)
        assertTrue(sessionsBetween("A", "A-twin") <= 2, "detected once, then left alone: ${sessionsBetween("A", "A-twin")}")
        assertTrue((a.coordinator.state.value.nearby + twin.state.value.nearby).any { !it.relevant })
        a.stop(); twinJob.cancel()
    }
}
