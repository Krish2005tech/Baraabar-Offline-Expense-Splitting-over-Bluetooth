package com.baraabar.sync.coordinator

import com.baraabar.sync.advert.Advert
import kotlin.math.min
import kotlin.random.Random

/**
 * Exponential backoff with jitter: 1 s, 2 s, 4 s … up to 60 s, each ±20%
 * (design §6, Resuming and retries). Jitter stops two phones that failed
 * together from retrying in lockstep.
 */
class Backoff(
    private val baseMs: Long = 1_000,
    private val maxMs: Long = 60_000,
    private val jitter: Double = 0.2,
    private val random: Random = Random.Default,
) {
    init {
        require(baseMs > 0 && maxMs >= baseMs && jitter in 0.0..1.0)
    }

    /** Wait before the next attempt after [failures] consecutive failures (at least 1). */
    fun delayMs(failures: Int): Long {
        require(failures >= 1)
        val shift = min(failures - 1, 30)
        val raw = min(maxMs, baseMs shl shift)
        val factor = 1.0 + (random.nextDouble() * 2 - 1) * jitter
        return (raw * factor).toLong().coerceAtLeast(1)
    }
}

/**
 * Who connects to whom (design §6, Who connects).
 *
 * When two phones see each other, the one whose advert bytes are smaller
 * connects at once. The other waits a fallback delay, which covers one-way
 * discovery and phones that can't advertise. A phone that isn't advertising
 * can't be connected to, so it connects at once. If both do connect, the two
 * sessions are harmless: sync is idempotent.
 */
object ConnectionPolicy {
    fun isExpectedCentral(mine: Advert?, theirs: Advert): Boolean =
        mine == null || Advert.BYTE_ORDER.compare(mine, theirs) < 0

    fun initiateDelayMs(mine: Advert?, theirs: Advert, fallbackMs: Long): Long =
        if (isExpectedCentral(mine, theirs)) 0 else fallbackMs
}
