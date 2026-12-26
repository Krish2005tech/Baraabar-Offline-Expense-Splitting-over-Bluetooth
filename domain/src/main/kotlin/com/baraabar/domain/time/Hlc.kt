package com.baraabar.domain.time

/**
 * A hybrid logical clock (HLC) timestamp: wall-clock milliseconds plus a
 * counter that orders events within the same millisecond, or while the wall
 * clock appears to stand still or go backwards.
 *
 * HLC's guarantee: if event B was created after its device had seen event A,
 * then `B.hlc > A.hlc`, even if B's wall clock is behind A's. So the total
 * order used for conflict resolution never contradicts cause and effect.
 */
data class Hlc(val wallMs: Long, val counter: Int) : Comparable<Hlc> {
    init {
        require(wallMs >= 0) { "wallMs must be non-negative" }
        require(counter >= 0) { "counter must be non-negative" }
    }

    override fun compareTo(other: Hlc): Int =
        compareValuesBy(this, other, Hlc::wallMs, Hlc::counter)

    override fun toString(): String = "$wallMs.$counter"

    companion object {
        val ZERO = Hlc(0, 0)
    }
}

/**
 * One device's HLC. It's thread-safe; every method is serialised.
 *
 * Wrong clocks (assumption A6): the clock never refuses a remote timestamp,
 * however far ahead it is. Refusing would make acceptance depend on each
 * phone's own clock, and phones would diverge. Callers can compare a remote
 * timestamp with [wallClock] to warn about skew.
 */
class HlcClock(
    private val wallClock: () -> Long,
    initial: Hlc = Hlc.ZERO,
) {
    private var last: Hlc = initial

    /** The most recent timestamp issued or observed. */
    @get:Synchronized
    val current: Hlc get() = last

    /** Timestamp for a new local event; always greater than every earlier one. */
    @Synchronized
    fun tick(): Hlc {
        val physical = wallClock()
        last = if (physical > last.wallMs) Hlc(physical, 0) else increment(last.wallMs, last.counter)
        return last
    }

    /**
     * Merges a timestamp from someone else's event, so that our next [tick]
     * orders after it.
     */
    @Synchronized
    fun observe(remote: Hlc): Hlc {
        val physical = wallClock()
        val wall = maxOf(physical, last.wallMs, remote.wallMs)
        last = when {
            wall == last.wallMs && wall == remote.wallMs -> increment(wall, maxOf(last.counter, remote.counter))
            wall == last.wallMs -> increment(wall, last.counter)
            wall == remote.wallMs -> increment(wall, remote.counter)
            else -> Hlc(wall, 0)
        }
        return last
    }

    private fun increment(wall: Long, counter: Int): Hlc =
        if (counter == Int.MAX_VALUE) Hlc(wall + 1, 0) else Hlc(wall, counter + 1)
}
