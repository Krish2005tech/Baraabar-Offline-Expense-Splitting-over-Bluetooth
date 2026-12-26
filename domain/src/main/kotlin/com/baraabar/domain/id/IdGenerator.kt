package com.baraabar.domain.id

import java.security.SecureRandom

/** Source of random bytes, injectable so tests can be deterministic. */
fun interface RandomBytes {
    fun next(size: Int): ByteArray
}

/** Cryptographically secure randomness for production IDs. */
object SecureRandomBytes : RandomBytes {
    private val rng = SecureRandom()

    override fun next(size: Int): ByteArray = ByteArray(size).also(rng::nextBytes)
}

/**
 * Creates new random identifiers. 128 random bits make collisions negligible,
 * so phones can create IDs offline without coordinating.
 */
class IdGenerator(private val random: RandomBytes = SecureRandomBytes) {
    fun groupId(): GroupId = GroupId.fromBytes(random.next(SHORT_ID_BYTES))
    fun memberId(): MemberId = MemberId.fromBytes(random.next(SHORT_ID_BYTES))
    fun expenseId(): ExpenseId = ExpenseId.fromBytes(random.next(SHORT_ID_BYTES))
    fun settlementId(): SettlementId = SettlementId.fromBytes(random.next(SHORT_ID_BYTES))
    fun deviceId(): DeviceId = DeviceId.fromBytes(random.next(SHORT_ID_BYTES))
}
