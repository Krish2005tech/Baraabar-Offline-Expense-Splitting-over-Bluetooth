package com.baraabar.sync

import com.baraabar.sync.advert.Advert
import com.baraabar.sync.advert.AdvertGroup
import com.baraabar.sync.advert.AdvertSchedule
import com.baraabar.sync.advert.AdvertTags
import com.baraabar.sync.coordinator.Backoff
import com.baraabar.sync.coordinator.ConnectionPolicy
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.testing.TestKeys
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class AdvertTest {
    private val g1 = TestKeys.group(1)
    private val g2 = TestKeys.group(2)
    private val g3 = TestKeys.group(3)
    private fun group(id: GroupId, vararg epochs: Int) = AdvertGroup.of(id, epochs.associateWith { TestKeys.secret(id, it) })
    private val a1 = group(g1, 0)
    private val a2 = group(g2, 0)
    private val a3 = group(g3, 0)

    @Test
    fun `advert is 9 bytes and round-trips`() {
        val advert = Advert(Advert.VERSION, -5, 0x7fffffff)
        val bytes = advert.toBytes()
        assertEquals(9, bytes.size)
        assertEquals(advert, Advert.fromBytes(bytes))
        assertEquals(1, advert.version)
        assertNull(Advert.fromBytes(ByteArray(8)))
        assertNull(Advert.fromBytes(ByteArray(10)))
        assertNull(Advert.fromBytes(null))
    }

    @Test
    fun `fits in one legacy BLE advert with no scan response`() {
        // Flags field (3) + service data with a 128-bit UUID: length(1) + type(1) + uuid(16) + data.
        assertEquals(30, 3 + 2 + 16 + Advert.SIZE)
        assertTrue(3 + 2 + 16 + Advert.SIZE <= 31)
    }

    @Test
    fun `tag identifies the group only to phones that hold its secret`() {
        val schedule = AdvertSchedule(Random(1))
        val advert = schedule.advertAt(0, listOf(a1))
        assertEquals(g1, AdvertTags.matchingGroup(advert, listOf(a2, a1, a3)))
        assertNull(AdvertTags.matchingGroup(advert, listOf(a2, a3)))
        // Knowing the group ID alone is not enough: the key comes from the secret.
        val guessed = AdvertGroup(g1, listOf(g1.toBytes() + ByteArray(16)))
        assertNull(AdvertTags.matchingGroup(advert, listOf(guessed)))
        assertFalse(advert.toBytes().toList().windowed(4).any { w -> g1.toBytes().toList().windowed(4).contains(w) },
            "no 4-byte run of the group ID appears in the advert")
    }

    @Test
    fun `after a rotation, phones advertise the new key and still recognise the old one`() {
        val rotated = group(g1, 0, 1)
        val advert = AdvertSchedule(Random(5)).advertAt(0, listOf(rotated))
        assertNull(AdvertTags.matchingGroup(advert, listOf(a1)), "a phone with only the old secret, such as a removed member, no longer recognises it")
        val lagging = AdvertSchedule(Random(6)).advertAt(0, listOf(a1))
        assertEquals(g1, AdvertTags.matchingGroup(lagging, listOf(rotated)), "a member who missed the rotation is still found")
    }

    @Test
    fun `nonce rotates every 5 minutes, and immediately if the clock goes backwards`() {
        val s = AdvertSchedule(Random(2))
        val first = s.advertAt(1_000_000, listOf(a1))
        assertEquals(first, s.advertAt(1_000_000 + 299_999, listOf(a1)).copy())
        val rotated = s.advertAt(1_000_000 + 300_000, listOf(a1))
        assertNotEquals(first.nonce, rotated.nonce)
        assertEquals(g1, AdvertTags.matchingGroup(rotated, listOf(a1)))
        val back = s.advertAt(5, listOf(a1))
        assertNotEquals(rotated.nonce, back.nonce)
    }

    @Test
    fun `phone in several groups advertises each in turn every 15 seconds`() {
        val s = AdvertSchedule(Random(3))
        val groups = listOf(a3, a1, a2)
        val seen = (0 until 6).map { slot -> AdvertTags.matchingGroup(s.advertAt(slot * 15_000L + 7, groups), groups) }
        val order = listOf(g1, g2, g3).sorted()
        assertEquals(order + order, seen, "sorted order, one slot each")
    }

    @Test
    fun `phone with no groups advertises a tag that matches nothing`() {
        val advert = AdvertSchedule(Random(4)).advertAt(0, emptyList())
        assertNull(AdvertTags.matchingGroup(advert, listOf(a1, a2, a3)))
        assertTrue(AdvertTags.isCompatible(advert))
        assertFalse(AdvertTags.isCompatible(advert.copy(flags = 2)))
    }

    @Test
    fun `byte order compares unsigned bytes`() {
        val low = Advert(0x01, 0, 0)
        val high = Advert(0x81, 0, 0)
        assertTrue(Advert.BYTE_ORDER.compare(low, high) < 0)
        assertTrue(Advert.BYTE_ORDER.compare(Advert(1, -1, 0), Advert(1, 1, 0)) > 0, "0xffffffff sorts after 1")
    }
}

class PoliciesTest {
    @Test
    fun `backoff doubles from 1 s to a 60 s cap`() {
        val exact = Backoff(jitter = 0.0)
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000), (1..8).map(exact::delayMs))
        assertEquals(60_000L, exact.delayMs(10_000), "no overflow after many failures")
    }

    @Test
    fun `backoff jitter stays within 20 percent`() {
        val jittered = Backoff(random = Random(5))
        for (n in 1..10) {
            val base = minOf(60_000L, 1_000L shl (n - 1))
            repeat(50) {
                val d = jittered.delayMs(n)
                assertTrue(d in (base * 0.8).toLong()..(base * 1.2).toLong(), "attempt $n: $d")
            }
        }
    }

    @Test
    fun `exactly one of two advertising phones is the expected central`(): Unit = runBlocking {
        checkAll(500, Arb.int(), Arb.int(), Arb.int(), Arb.int()) { n1, t1, n2, t2 ->
            val a = Advert(1, n1, t1)
            val b = Advert(1, n2, t2)
            if (a != b) {
                assertTrue(ConnectionPolicy.isExpectedCentral(a, b) xor ConnectionPolicy.isExpectedCentral(b, a))
                assertEquals(0L, minOf(ConnectionPolicy.initiateDelayMs(a, b, 3_000), ConnectionPolicy.initiateDelayMs(b, a, 3_000)))
            }
        }
    }

    @Test
    fun `a phone that can't advertise always connects itself`() {
        assertTrue(ConnectionPolicy.isExpectedCentral(null, Advert(1, 0, 0)))
    }
}
