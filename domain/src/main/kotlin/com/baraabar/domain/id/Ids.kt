package com.baraabar.domain.id

/**
 * Identifiers are fixed-length byte strings shown as lowercase hex.
 *
 * Every phone compares identifiers by their hex string, which is the same as
 * comparing the unsigned bytes, so a sort by ID gives the same order
 * everywhere. Split remainders and debt simplification depend on that order.
 */
internal object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        bytes.forEachIndexed { i, b ->
            val v = b.toInt() and 0xff
            out[i * 2] = DIGITS[v ushr 4]
            out[i * 2 + 1] = DIGITS[v and 0x0f]
        }
        return String(out)
    }

    fun decode(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string has odd length" }
        return ByteArray(hex.length / 2) { i ->
            ((digit(hex[i * 2]) shl 4) or digit(hex[i * 2 + 1])).toByte()
        }
    }

    fun isLowerHex(value: String, byteLength: Int): Boolean =
        value.length == byteLength * 2 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> throw IllegalArgumentException("Not a lowercase hex digit: '$c'")
    }
}

/** Length in bytes of group, member, expense, settlement and device IDs. */
const val SHORT_ID_BYTES = 16

/** Length in bytes of an event ID (a SHA-256 digest). */
const val EVENT_ID_BYTES = 32

@JvmInline
value class GroupId(val hex: String) : Comparable<GroupId> {
    init {
        require(Hex.isLowerHex(hex, SHORT_ID_BYTES)) { "Invalid GroupId: '$hex'" }
    }

    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun compareTo(other: GroupId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun fromBytes(bytes: ByteArray): GroupId = GroupId(Hex.encode(bytes))
    }
}

@JvmInline
value class MemberId(val hex: String) : Comparable<MemberId> {
    init {
        require(Hex.isLowerHex(hex, SHORT_ID_BYTES)) { "Invalid MemberId: '$hex'" }
    }

    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun compareTo(other: MemberId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun fromBytes(bytes: ByteArray): MemberId = MemberId(Hex.encode(bytes))
    }
}

@JvmInline
value class ExpenseId(val hex: String) : Comparable<ExpenseId> {
    init {
        require(Hex.isLowerHex(hex, SHORT_ID_BYTES)) { "Invalid ExpenseId: '$hex'" }
    }

    /** First byte as 0..255; it seeds the split tie-break rotation (assumption A7). */
    val firstByte: Int get() = Hex.decode(hex.substring(0, 2))[0].toInt() and 0xff

    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun compareTo(other: ExpenseId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun fromBytes(bytes: ByteArray): ExpenseId = ExpenseId(Hex.encode(bytes))
    }
}

@JvmInline
value class SettlementId(val hex: String) : Comparable<SettlementId> {
    init {
        require(Hex.isLowerHex(hex, SHORT_ID_BYTES)) { "Invalid SettlementId: '$hex'" }
    }

    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun compareTo(other: SettlementId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun fromBytes(bytes: ByteArray): SettlementId = SettlementId(Hex.encode(bytes))
    }
}

@JvmInline
value class DeviceId(val hex: String) : Comparable<DeviceId> {
    init {
        require(Hex.isLowerHex(hex, SHORT_ID_BYTES)) { "Invalid DeviceId: '$hex'" }
    }

    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun compareTo(other: DeviceId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun fromBytes(bytes: ByteArray): DeviceId = DeviceId(Hex.encode(bytes))
    }
}

/** SHA-256 of an event body. The event's content address. */
@JvmInline
value class EventId(val hex: String) : Comparable<EventId> {
    init {
        require(Hex.isLowerHex(hex, EVENT_ID_BYTES)) { "Invalid EventId: '$hex'" }
    }

    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun compareTo(other: EventId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun fromBytes(bytes: ByteArray): EventId = EventId(Hex.encode(bytes))
    }
}

/**
 * Opaque bytes carried in events (public keys, nonces, commitments), as
 * lowercase hex so that payloads compare by content.
 */
@JvmInline
value class Blob(val hex: String) {
    init {
        require(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid Blob" }
    }

    val size: Int get() = hex.length / 2
    fun toBytes(): ByteArray = Hex.decode(hex)
    override fun toString(): String = if (hex.length <= 16) hex else hex.take(16) + "…"

    companion object {
        fun of(bytes: ByteArray): Blob = Blob(Hex.encode(bytes))
    }
}

/**
 * How identifiers are bound to keys (design §2):
 *  - a device ID is the first 16 bytes of SHA-256 of its public key, so a
 *    device can't claim an ID it doesn't hold the key for;
 *  - a group ID is derived from the creator's public key and a random nonce,
 *    so nobody else can write a valid `GroupCreated` for that group.
 */
object KeyIds {
    private val DEVICE = "baraabar/device-id/v1".toByteArray(Charsets.US_ASCII)
    private val GROUP = "baraabar/group-id/v1".toByteArray(Charsets.US_ASCII)

    fun deviceId(publicKey: ByteArray): DeviceId = DeviceId.fromBytes(sha256(DEVICE, publicKey).copyOf(SHORT_ID_BYTES))

    fun groupId(creatorKey: ByteArray, nonce: ByteArray): GroupId =
        GroupId.fromBytes(sha256(GROUP, creatorKey, nonce).copyOf(SHORT_ID_BYTES))

    /** A device ID as four groups of eight hex digits, for people to compare by eye. */
    fun fingerprint(device: DeviceId): String = device.hex.chunked(8).joinToString(" ")

    private fun sha256(vararg parts: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").run {
            parts.forEach(::update)
            digest()
        }
}
