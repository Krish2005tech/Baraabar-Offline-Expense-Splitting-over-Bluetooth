package com.baraabar.sync.advert

import com.baraabar.crypto.GroupKeys
import com.baraabar.crypto.Hashes
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.GroupId
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * The 9 bytes a phone broadcasts: `flags(1) ‖ nonce(4) ‖ tag(4)`.
 *
 * It contains no name, device ID or group ID. Only a phone that knows the
 * group's advert key can tell that [tag] belongs to that group. [nonce]
 * rotates every few minutes, so the bytes can't be used to follow a phone for
 * long. (The BLE address rotates on its own as well.)
 *
 * The low 4 bits of [flags] are the advert version; the high 4 bits are
 * reserved and sent as zero.
 */
data class Advert(val flags: Int, val nonce: Int, val tag: Int) {
    init {
        require(flags in 0..0xff) { "flags must fit in one byte" }
    }

    val version: Int get() = flags and VERSION_MASK

    fun toBytes(): ByteArray = ByteBuffer.allocate(SIZE).put(flags.toByte()).putInt(nonce).putInt(tag).array()

    companion object {
        const val SIZE = 9
        const val VERSION = 1
        private const val VERSION_MASK = 0x0f

        /** Null if [bytes] isn't a 9-byte advert. The version isn't checked here; see [AdvertTags.isCompatible]. */
        fun fromBytes(bytes: ByteArray?): Advert? {
            if (bytes == null || bytes.size != SIZE) return null
            val buf = ByteBuffer.wrap(bytes)
            return Advert(buf.get().toInt() and 0xff, buf.int, buf.int)
        }

        /** Unsigned byte order of the encoded adverts, used to decide who connects (see `ConnectionPolicy`). */
        val BYTE_ORDER: Comparator<Advert> = Comparator { a, b ->
            val x = a.toBytes()
            val y = b.toBytes()
            for (i in 0 until SIZE) {
                val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
                if (c != 0) return@Comparator c
            }
            0
        }
    }
}

/**
 * A group as discovery sees it: the advert keys of every secret epoch this
 * phone holds, newest first. A phone advertises with the newest and
 * recognises peers by any, so a peer that hasn't received a rotated secret
 * yet is still found (and then gets the new secret in the session).
 */
class AdvertGroup(val groupId: GroupId, val keys: List<ByteArray>) {
    init {
        require(keys.isNotEmpty()) { "a group needs at least one advert key" }
    }

    companion object {
        /** From epoch → secret, as a `GroupKeyring` holds them. */
        fun of(groupId: GroupId, secrets: Map<Int, Blob>): AdvertGroup =
            AdvertGroup(
                groupId,
                secrets.entries.sortedByDescending { it.key }.map { (epoch, s) -> GroupKeys.advertKey(s.toBytes(), groupId.toBytes(), epoch) },
            )
    }
}

/**
 * Advert tags: `HMAC-SHA256(advertKey, nonce)`, truncated to 4 bytes. The
 * advert key is derived from the group secret and its epoch
 * (`GroupKeys.advertKey`), so only members can tell which group an advert
 * belongs to, and a removed member stops recognising the group after the
 * next rotation.
 */
object AdvertTags {
    fun tag(key: ByteArray, nonce: Int): Int =
        ByteBuffer.wrap(Hashes.hmacSha256(key, ByteBuffer.allocate(4).putInt(nonce).array())).int

    /** The group of ours that [advert]'s tag belongs to, if any. A false match only costs a session that finds nothing shared. */
    fun matchingGroup(advert: Advert, groups: Collection<AdvertGroup>): GroupId? =
        groups.firstOrNull { g -> g.keys.any { tag(it, advert.nonce) == advert.tag } }?.groupId

    fun isCompatible(advert: Advert): Boolean = advert.version == Advert.VERSION
}

/**
 * Decides what to broadcast at a given moment (design §6, Discovery):
 *  - the nonce is random and replaced every [nonceRotationMs];
 *  - a phone in several groups advertises each in turn for [groupCycleMs];
 *  - with no groups, the tag is random, so it matches nothing.
 *
 * Times come from a monotonic clock, so a wrong or changed wall clock has no effect.
 */
class AdvertSchedule(
    private val random: Random = Random.Default,
    private val nonceRotationMs: Long = 5 * 60_000L,
    private val groupCycleMs: Long = 15_000L,
) {
    private var nonce = random.nextInt()
    private var noGroupTag = random.nextInt()
    private var nonceSetAtMs: Long? = null

    fun advertAt(monotonicMs: Long, groups: List<AdvertGroup>): Advert {
        val setAt = nonceSetAtMs
        if (setAt == null || monotonicMs - setAt >= nonceRotationMs || monotonicMs < setAt) {
            if (setAt != null) {
                nonce = random.nextInt()
                noGroupTag = random.nextInt()
            }
            nonceSetAtMs = monotonicMs
        }
        val sorted = groups.distinctBy { it.groupId }.sortedBy { it.groupId }
        val tag = if (sorted.isEmpty()) {
            noGroupTag
        } else {
            val slot = Math.floorMod(monotonicMs / groupCycleMs, sorted.size.toLong()).toInt()
            AdvertTags.tag(sorted[slot].keys.first(), nonce)
        }
        return Advert(Advert.VERSION, nonce, tag)
    }
}
