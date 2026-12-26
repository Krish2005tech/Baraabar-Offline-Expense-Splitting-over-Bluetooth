package com.baraabar.sync

import com.baraabar.sync.protocol.MessageCodec
import com.baraabar.sync.protocol.SyncMessage
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.testing.InMemoryLinkPair
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.runBoth
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Debug joining (assumption A28), which stands in for QR join until Phase 4. */
class OfferAllGroupsTest {
    private val time = SimTime()
    private val g1 = SimIds.group(1)
    private val g2 = SimIds.group(2)

    private suspend fun sync(a: SimPhone, aOffers: Boolean, b: SimPhone, bOffers: Boolean) =
        InMemoryLinkPair().let { runBoth(a.session(SyncConfig(offerAllGroups = aOffers)), it.a, b.session(SyncConfig(offerAllGroups = bOffers)), it.b) }

    @Test
    fun `without offering, a phone with no groups gets nothing`() = runTest {
        val a = SimPhone("A", SimIds.device(1), time).apply { createGroup(g1, SimIds.member(1)) }
        val b = SimPhone("B", SimIds.device(2), time)
        val (ra, _) = sync(a, false, b, false)
        assertTrue(ra.isSuccess)
        assertNull(b.state(g1))
    }

    @Test
    fun `the offering side's groups go to the other phone`() = runTest {
        val a = SimPhone("A", SimIds.device(1), time).apply { createGroup(g1, SimIds.member(1)) }
        val b = SimPhone("B", SimIds.device(2), time).apply { createGroup(g2, SimIds.member(2)) }
        sync(a, true, b, false)
        assertEquals(a.state(g1), b.state(g1))
        assertNull(a.state(g2), "B didn't offer its group")
    }

    @Test
    fun `both offering exchanges everything`() = runTest {
        val a = SimPhone("A", SimIds.device(1), time).apply { createGroup(g1, SimIds.member(1)) }
        val b = SimPhone("B", SimIds.device(2), time).apply { createGroup(g2, SimIds.member(2)) }
        val (ra, rb) = sync(a, true, b, true)
        assertTrue(ra.isSuccess && rb.isSuccess)
        assertEquals(a.state(g1), b.state(g1))
        assertEquals(a.state(g2), b.state(g2))
    }

    @Test
    fun `offer flag survives the wire, and defaults to off`() {
        val hello = SyncMessage.Hello(SyncMessage.PROTOCOL_VERSION, SimIds.device(1), listOf(g1), offersAllGroups = true)
        assertEquals(hello, MessageCodec.decode(MessageCodec.encode(hello)))
        val plain = hello.copy(offersAllGroups = false)
        assertEquals(plain, MessageCodec.decode(MessageCodec.encode(plain)))
    }
}
