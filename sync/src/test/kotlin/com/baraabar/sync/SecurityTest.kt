package com.baraabar.sync

import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.keys.InviteCodec
import com.baraabar.sync.session.FailureReason
import com.baraabar.sync.session.SyncOutcome
import com.baraabar.sync.testing.InMemoryLinkPair
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.TestKeys
import com.baraabar.sync.testing.runBoth
import com.baraabar.sync.testing.syncPair
import com.baraabar.sync.transport.Link
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The threat model's session-level cases (design §8): who can join, who can
 * sync, what a removed member keeps, and what an attacker on the radio can do.
 */
class SecurityTest {
    private val time = SimTime()
    private val alice = SimIds.member(1)
    private val bob = SimIds.member(2)
    private val carol = SimIds.member(3)
    private val a = SimPhone("A", 1, time)
    private val b = SimPhone("B", 2, time)
    private val c = SimPhone("C", 3, time)
    private val mallory = SimPhone("M", 13, time)
    private val group: GroupId = a.groupId()

    private suspend fun groupWithBob() {
        a.createGroup(alice)
        a.addMember(group, bob)
        a.addExpense(group, SimIds.expense(1), 900, alice, setOf(alice, bob))
        b.joinFrom(a, group)
    }

    @Test
    fun `an invite survives the QR text round trip`() {
        val invite = com.baraabar.sync.keys.Invite(group, TestKeys.secret(group, 0), 2, a.device, Blob("ab".repeat(16)), bob)
        val text = InviteCodec.encode(invite)
        assertTrue(text.length < 260, "${text.length} chars")
        assertEquals(InviteCodec.Result.Ok(invite), InviteCodec.decode(text))
        assertEquals(InviteCodec.Result.Ok(invite.copy(member = null)), InviteCodec.decode(InviteCodec.encode(invite.copy(member = null))))
        for (bad in listOf("", "hello", "baraabar:j?v=1", "baraabar:j?v=9&g=00", text.replace("&e=2", "&e=x"), text.dropLast(3), "$text&g=00")) {
            assertTrue(InviteCodec.decode(bad) is InviteCodec.Result.Invalid, bad)
        }
    }

    @Test
    fun `a stranger with no secret learns nothing and gets nothing`() = runTest {
        groupWithBob()
        mallory.createGroup(SimIds.member(9))
        val (rm, ra) = syncPair(mallory, a)
        assertTrue(rm.isSuccess && ra.isSuccess)
        assertTrue(rm.groups.isEmpty() && ra.groups.isEmpty())
        assertNull(mallory.state(group))
    }

    @Test
    fun `knowing the secret is not enough - the device must be a member`() = runTest {
        groupWithBob()
        // Mallory photographed the QR code but never joined: her token matches,
        // but A doesn't know her device, so A doesn't accept the group.
        mallory.keyring.addSecret(group, 0, TestKeys.secret(group, 0))
        val (rm, ra) = syncPair(mallory, a)
        assertTrue(rm.isSuccess && ra.isSuccess)
        assertTrue(ra.groups.isEmpty())
        assertNull(mallory.state(group))
    }

    @Test
    fun `an invite works once`() = runTest {
        groupWithBob()
        val invite = a.invite(group)
        c.scan(invite)
        assertEquals(group, syncPair(c, a).first.joinedGroup)
        // Mallory got a copy of the same QR code.
        mallory.scan(invite)
        val (rm, _) = syncPair(mallory, a)
        assertTrue(rm.joinRejected)
        assertNull(mallory.state(group))
    }

    @Test
    fun `an expired invite is refused`() = runTest {
        groupWithBob()
        c.scan(a.invite(group, validForMs = 60_000))
        time.nowMs += 60_001
        val (rc, _) = syncPair(c, a)
        assertTrue(rc.joinRejected)
        assertNull(c.state(group))
        assertTrue(c.keyring.secrets().isEmpty())
    }

    @Test
    fun `a joiner only joins with the inviting device`() = runTest {
        groupWithBob()
        // A forged invite names Mallory as the inviter but carries the real secret.
        val real = a.invite(group)
        c.scan(real.copy(inviter = mallory.device))
        mallory.keyring.addSecret(group, 0, real.secret)
        val (rc, _) = syncPair(c, mallory)
        assertNull(rc.joinedGroup)
        assertNull(c.state(group))
        // And a joiner never syncs the invite's group with another member either.
        c.keyring.removePendingJoin(group)
        c.scan(real)
        val (rcb, _) = syncPair(c, b)
        assertNull(rcb.joinedGroup)
        assertNull(c.state(group))
        assertEquals(group, syncPair(c, a).first.joinedGroup, "the real inviter still works")
    }

    @Test
    fun `an invite with a wrong secret is refused`() = runTest {
        groupWithBob()
        val invite = a.invite(group)
        c.scan(invite.copy(secret = TestKeys.secret(group, 7)))
        val (rc, _) = syncPair(c, a)
        assertTrue(rc.joinRejected)
        assertNull(c.state(group))
    }

    @Test
    fun `after removal and rotation the removed member gets nothing new, others get the new secret`() = runTest {
        a.createGroup(alice)
        a.addMember(group, bob)
        a.addMember(group, carol)
        b.joinFrom(a, group)
        c.joinFrom(a, group)
        syncPair(b, c)

        a.removeMember(group, bob)
        val epoch = a.rotateSecret(group)
        a.addExpense(group, SimIds.expense(2), 300, alice, setOf(alice, carol))

        // Bob still holds the old secret, so his token matches, but A now knows he's removed.
        val (rb, ra) = syncPair(b, a)
        assertTrue(rb.isSuccess && ra.isSuccess)
        assertTrue(ra.groups.isEmpty(), "A doesn't sync with a removed member")
        assertNull(b.state(group)!!.expense(SimIds.expense(2)))
        assertFalse(epoch in b.keyring.secrets().getValue(group))

        // Carol is active: she gets the events and the new secret, checked against the log.
        val (rc, _) = syncPair(c, a)
        assertEquals(1, rc.groups.single().secretsReceived)
        assertEquals(TestKeys.secret(group, epoch), c.keyring.secrets().getValue(group)[epoch])
        assertEquals(a.state(group), c.state(group))

        // Carol now refuses Bob too, and doesn't pass him the secret.
        val (rb2, _) = syncPair(b, c)
        assertTrue(rb2.groups.isEmpty())
        assertFalse(epoch in b.keyring.secrets().getValue(group))
    }

    @Test
    fun `a member who missed the rotation catches up from any active member`() = runTest {
        a.createGroup(alice)
        a.addMember(group, bob)
        a.addMember(group, carol)
        b.joinFrom(a, group)
        c.joinFrom(a, group)
        val epoch = a.rotateSecret(group)
        syncPair(a, b) // B gets the rotation event and the secret from A
        val (rc, _) = syncPair(c, b) // C only meets B
        assertEquals(1, rc.groups.single().secretsReceived)
        assertEquals(epoch, c.state(group)!!.secretEpoch)
        assertEquals(TestKeys.secret(group, epoch), c.keyring.secrets().getValue(group)[epoch])
    }

    /** Relays bytes between two links and lets the test alter them. */
    private class Relay(private val inner: Link, private val tamper: (Int, ByteArray) -> ByteArray) : Link by inner {
        private var n = 0
        override suspend fun send(message: ByteArray) = inner.send(tamper(n++, message))
    }

    @Test
    fun `tampering with any message after the handshake aborts the session and stores nothing`() = runTest {
        groupWithBob()
        a.addExpense(group, SimIds.expense(2), 100, alice, setOf(alice, bob))
        // A sends HS1, HS3, Hello, Accept, Summary, then Events. Altering any of
        // messages 2-5 must stop the session before the expense is stored.
        // (Messages already authenticated before a tampered one count normally.)
        for (target in 2..5) {
            val pair = InMemoryLinkPair()
            val tampered = Relay(pair.a) { i, bytes -> if (i == target) bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } else bytes }
            val (ra, rb) = runBoth(a.session(), tampered, b.session(), pair.b)
            assertFalse(ra.isSuccess && rb.isSuccess, "message $target")
            val reasons = listOf(ra.outcome, rb.outcome).filterIsInstance<SyncOutcome.Failed>().map { it.reason }
            assertTrue(reasons.any { it == FailureReason.PROTOCOL_ERROR || it == FailureReason.HANDSHAKE_FAILED }, "message $target: $reasons")
        }
        assertNull(b.state(group)!!.expense(SimIds.expense(2)), "nothing from a tampered session was stored")
        assertTrue(syncPair(a, b).first.isSuccess, "an honest session still works")
    }

    @Test
    fun `a recorded session replayed to a phone fails the handshake`() = runTest {
        groupWithBob()
        // Record everything A sends to B in one session.
        val recorded = mutableListOf<ByteArray>()
        val pair = InMemoryLinkPair()
        val recording = Relay(pair.a) { _, bytes -> bytes.also { recorded += it.copyOf() } }
        runBoth(a.session(), recording, b.session(), pair.b)

        // Replay A's handshake messages to B as a new session. B's fresh ephemeral key
        // changes the transcript, so A's recorded signature and keys no longer fit.
        val replay = InMemoryLinkPair()
        val session = async { b.session().run(replay.b, initiator = false) }
        replay.a.send(recorded[0])
        replay.a.receive()
        replay.a.send(recorded[1])
        assertEquals(FailureReason.HANDSHAKE_FAILED, (session.await().outcome as SyncOutcome.Failed).reason)
    }
}
