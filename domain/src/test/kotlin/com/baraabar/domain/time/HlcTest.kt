package com.baraabar.domain.time

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HlcTest {
    private class FakeWall(var now: Long) : () -> Long {
        override fun invoke() = now
    }

    @Test
    fun `tick follows the wall clock when it advances`() {
        val wall = FakeWall(1_000)
        val clock = HlcClock(wall)
        assertEquals(Hlc(1_000, 0), clock.tick())
        wall.now = 2_000
        assertEquals(Hlc(2_000, 0), clock.tick())
    }

    @Test
    fun `tick in the same millisecond bumps the counter`() {
        val clock = HlcClock(FakeWall(1_000))
        assertEquals(Hlc(1_000, 0), clock.tick())
        assertEquals(Hlc(1_000, 1), clock.tick())
        assertEquals(Hlc(1_000, 2), clock.tick())
    }

    @Test
    fun `wall clock going backwards never makes time go backwards`() {
        val wall = FakeWall(5_000)
        val clock = HlcClock(wall)
        val first = clock.tick()
        wall.now = 1_000 // the user changed the phone's clock
        val second = clock.tick()
        assertTrue(second > first)
        assertEquals(Hlc(5_000, 1), second)
    }

    @Test
    fun `observing a remote timestamp ahead of us moves our clock past it`() {
        val clock = HlcClock(FakeWall(1_000))
        clock.observe(Hlc(9_000, 4)) // the peer's clock is far ahead
        val next = clock.tick()
        assertTrue(next > Hlc(9_000, 4), "a later local event must order after what we've seen")
    }

    @Test
    fun `observe merges counters when wall times are equal`() {
        val clock = HlcClock(FakeWall(1_000), initial = Hlc(3_000, 2))
        assertEquals(Hlc(3_000, 8), clock.observe(Hlc(3_000, 7)))
    }

    @Test
    fun `observe of an older timestamp keeps our own time`() {
        val clock = HlcClock(FakeWall(1_000), initial = Hlc(3_000, 2))
        assertEquals(Hlc(3_000, 3), clock.observe(Hlc(2_000, 9)))
    }

    @Test
    fun `fresh wall time resets the counter`() {
        val clock = HlcClock(FakeWall(10_000), initial = Hlc(3_000, 2))
        assertEquals(Hlc(10_000, 0), clock.observe(Hlc(2_000, 9)))
    }

    @Test
    fun `counter overflow advances the wall component`() {
        val clock = HlcClock(FakeWall(0), initial = Hlc(5, Int.MAX_VALUE))
        assertEquals(Hlc(6, 0), clock.tick())
    }

    @Test
    fun `ordering compares wall time then counter`() {
        assertTrue(Hlc(1, 9) < Hlc(2, 0))
        assertTrue(Hlc(2, 0) < Hlc(2, 1))
    }
}
