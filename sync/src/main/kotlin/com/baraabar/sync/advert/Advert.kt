package com.baraabar.sync.advert

import com.baraabar.domain.id.GroupId
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * The 9 bytes a phone broadcasts: `flags(1) ‖ nonce(4) ‖ tag(4)`.
 *
 * It contains no name, device ID or group ID. Only a phone that knows the
 * group's advert key can tell that [tag] belongs to that group. [nonce]
 * rotates every few minutes, so the bytes can't be used to follow a phone for
 * long. (The BLE address rotates on its own as well.)
 *
 * The low 4 bits of [flags] are the advert version; [FLAG_OPEN] marks a phone
 * offering all its groups for debug joining (assumption A28).
 */
data class Advert(val flags: Int, val nonce: Int, val tag: Int) {
    init {
        require(flags in 0..0xff) { "flags must fit in one byte" }
    }

    val version: Int get() = flags and VERSION_MASK
    val isOpen: Boolean get() = flags and FLAG_OPEN != 0

    fun toBytes(): ByteArray = ByteBuffer.allocate(SIZE).put(flags.toByte()).putInt(nonce).putInt(tag).array()

    companion object {
        const val SIZE = 9
        const val VERSION = 1
        const val FLAG_OPEN = 0x80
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
 * Advert tags: `HMAC-SHA256(advertKey, nonce)`, truncated to 4 bytes.
 *
 * Phase 3 stand-in (assumption A28): the advert key is
 * `SHA-256("baraabar/advert-key/v0" ‖ groupId)`. Group IDs are not secret
 * yet (Phase 3 sends them in the clear in `Hello`), so this only filters out
 * unrelated phones; it doesn't hide anything from an attacker. Phase 4 derives
 * the key from the group secret and its epoch, with no change to the format.
 * Both primitives come from the platform's JCA provider.
 */
object AdvertTags {
    private val LABEL = "baraabar/advert-key/v0".toByteArray(Charsets.US_ASCII)

    fun keyFor(groupId: GroupId): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update(LABEL)
            update(groupId.toBytes())
            digest()
        }

    fun tag(key: ByteArray, nonce: Int): Int {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return ByteBuffer.wrap(mac.doFinal(ByteBuffer.allocate(4).putInt(nonce).array())).int
    }

    /** The group of ours that [advert]'s tag belongs to, if any. A false match only costs a session that finds nothing shared. */
    fun matchingGroup(advert: Advert, groups: Collection<GroupId>): GroupId? =
        groups.firstOrNull { tag(keyFor(it), advert.nonce) == advert.tag }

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

    fun advertAt(monotonicMs: Long, groups: List<GroupId>, open: Boolean): Advert {
        val setAt = nonceSetAtMs
        if (setAt == null || monotonicMs - setAt >= nonceRotationMs || monotonicMs < setAt) {
            if (setAt != null) {
                nonce = random.nextInt()
                noGroupTag = random.nextInt()
            }
            nonceSetAtMs = monotonicMs
        }
        val sorted = groups.distinct().sorted()
        val tag = if (sorted.isEmpty()) {
            noGroupTag
        } else {
            val slot = Math.floorMod(monotonicMs / groupCycleMs, sorted.size.toLong()).toInt()
            AdvertTags.tag(AdvertTags.keyFor(sorted[slot]), nonce)
        }
        val flags = Advert.VERSION or (if (open) Advert.FLAG_OPEN else 0)
        return Advert(flags, nonce, tag)
    }
}
