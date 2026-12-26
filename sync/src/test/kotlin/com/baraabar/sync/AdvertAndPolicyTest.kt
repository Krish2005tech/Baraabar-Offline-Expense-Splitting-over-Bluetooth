package com.baraabar.sync

import com.baraabar.sync.advert.Advert
import com.baraabar.sync.advert.AdvertSchedule
import com.baraabar.sync.advert.AdvertTags
import com.baraabar.sync.coordinator.Backoff
import com.baraabar.sync.coordinator.ConnectionPolicy
import com.baraabar.sync.testing.SimIds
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
    private val g1 = SimIds.group(1)
    private val g2 = SimIds.group(2)
    private val g3 = SimIds.group(3)

    @Test
    fun `advert is 9 bytes and round-trips`() {
        val advert = Advert(Advert.VERSION or Advert.FLAG_OPEN, -5, 0x7fffffff)
        val bytes = advert.toBytes()
        assertEquals(9, bytes.size)
        assertEquals(advert, Advert.fromBytes(bytes))
        assertTrue(advert.isOpen)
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
    fun `tag identifies the group only to phones that know it`() {
        val schedule = AdvertSchedule(Random(1))
        val advert = schedule.advertAt(0, listOf(g1), open = false)
        assertEquals(g1, AdvertTags.matchingGroup(advert, listOf(g2, g1, g3)))
        assertNull(AdvertTags.matchingGroup(advert, listOf(g2, g3)))
        assertFalse(advert.toBytes().toList().windowed(4).any { w -> g1.toBytes().toList().windowed(4).contains(w) },
            "no 4-byte run of the group ID appears in the advert")
    }

    @Test
    fun `nonce rotates every 5 minutes, and immediately if the clock goes backwards`() {
        val s = AdvertSchedule(Random(2))
        val first = s.advertAt(1_000_000, listOf(g1), false)
        assertEquals(first, s.advertAt(1_000_000 + 299_999, listOf(g1), false).copy())
        val rotated = s.advertAt(1_000_000 + 300_000, listOf(g1), false)
        assertNotEquals(first.nonce, rotated.nonce)
        assertEquals(g1, AdvertTags.matchingGroup(rotated, listOf(g1)))
        val back = s.advertAt(5, listOf(g1), false)
        assertNotEquals(rotated.nonce, back.nonce)
    }

    @Test
    fun `phone in several groups advertises each in turn every 15 seconds`() {
        val s = AdvertSchedule(Random(3))
        val groups = listOf(g3, g1, g2)
        val seen = (0 until 6).map { slot -> AdvertTags.matchingGroup(s.advertAt(slot * 15_000L + 7, groups, false), groups) }
        assertEquals(listOf(g1, g2, g3, g1, g2, g3), seen, "sorted order, one slot each")
    }

    @Test
    fun `phone with no groups advertises a tag that matches nothing`() {
        val advert = AdvertSchedule(Random(4)).advertAt(0, emptyList(), open = true)
        assertNull(AdvertTags.matchingGroup(advert, listOf(g1, g2, g3)))
        assertTrue(advert.isOpen)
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
