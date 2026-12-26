package com.baraabar.sync.testing

import com.baraabar.crypto.DeviceSigner
import com.baraabar.crypto.GroupKeys
import com.baraabar.crypto.P256
import com.baraabar.crypto.SoftwareSigner
import com.baraabar.domain.event.EncodedEvent
import com.baraabar.domain.event.EventBody
import com.baraabar.domain.event.EventCodec
import com.baraabar.domain.event.EventPayload
import com.baraabar.domain.expense.Category
import com.baraabar.domain.expense.ExpenseDetails
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.EventId
import com.baraabar.domain.id.ExpenseId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.KeyIds
import com.baraabar.domain.id.MemberId
import com.baraabar.domain.money.CurrencySpec
import com.baraabar.domain.projection.GroupState
import com.baraabar.domain.split.SplitSpec
import com.baraabar.domain.time.Hlc
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.advert.AdvertGroup
import com.baraabar.sync.keys.Invite
import com.baraabar.sync.keys.advertGroups
import com.baraabar.sync.keys.IssuedInvite
import com.baraabar.sync.keys.PendingJoin
import com.baraabar.sync.log.Decision
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.log.LocalIdentity
import com.baraabar.sync.session.SyncConfig
import com.baraabar.sync.session.SyncResult
import com.baraabar.sync.session.SyncSession
import com.baraabar.sync.store.projectGroup
import com.baraabar.sync.store.seqs
import com.baraabar.sync.transport.Link
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.security.SecureRandom
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** Readable, ordered IDs for sync tests. Device and group IDs come from keys; see [TestKeys] and [SimPhone.groupId]. */
object SimIds {
    fun member(n: Int) = MemberId("%032x".format(0x1000 + n))
    fun expense(n: Int) = ExpenseId("%032x".format(0x3000 + n))
}

/**
 * Deterministic device keys, so a phone with the same seed has the same
 * device ID in every run. Seeded `SHA1PRNG` only picks the key; signing still
 * uses fresh randomness.
 */
object TestKeys {
    private val cache = ConcurrentHashMap<Int, SoftwareSigner>()

    fun signer(seed: Int): SoftwareSigner = cache.getOrPut(seed) {
        val random = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(seed.toLong() * 7919 + 17) }
        SoftwareSigner(P256.generateKeyPair(random))
    }

    fun device(seed: Int): DeviceId = KeyIds.deviceId(signer(seed).publicKey)

    /** The nonce a [SimPhone] uses for its [n]th group. */
    fun groupNonce(n: Int): Blob = Blob("%032x".format(0x2000 + n))

    /** The ID of group [n] created by the phone with [creatorSeed]. */
    fun group(creatorSeed: Int, n: Int = 1): GroupId = KeyIds.groupId(signer(creatorSeed).publicKey, groupNonce(n).toBytes())

    /** A deterministic group secret, so tests can reason about it. */
    fun secret(group: GroupId, epoch: Int): Blob = Blob.of(GroupKeys.commitment((group.hex + epoch).toByteArray()))
}

/** A shared, manually advanced "real time" that each phone sees through its own clock offset. */
class SimTime(var nowMs: Long = 1_766_700_000_000L)

/**
 * A simulated phone: the real [LocalEventWriter], [SyncSession] with its
 * handshake and encryption, HLC and projection, over an in-memory store and
 * keyring. Only storage and radio are fake.
 */
class SimPhone(
    val name: String,
    val seed: Int,
    private val time: SimTime,
    /** How wrong this phone's wall clock is. */
    var clockOffsetMs: Long = 0,
) {
    val signer: DeviceSigner = TestKeys.signer(seed)
    val device: DeviceId = KeyIds.deviceId(signer.publicKey)
    val key: Blob = Blob.of(signer.publicKey)
    val identity = LocalIdentity { signer }
    val store = InMemoryEventStore()
    val keyring = InMemoryGroupKeyring()
    val status = InMemorySyncStatusStore()
    val wall: () -> Long = { time.nowMs + clockOffsetMs }
    val clock = HlcClock(wall)
    val writer = LocalEventWriter(store, identity, clock)
    private var inviteCounter = 0

    fun session(config: SyncConfig = SyncConfig()) = SyncSession(identity, store, keyring, writer, clock, wall, status, config)

    suspend fun state(groupId: GroupId): GroupState? =
        store.transaction { projectGroup(groupId) }

    suspend fun heads(groupId: GroupId): Map<DeviceId, Long> = store.transaction { heads(groupId) }.seqs()

    /** The ID this phone's [n]th group gets (it's derived from the phone's key). */
    fun groupId(n: Int = 1): GroupId = TestKeys.group(seed, n)

    /** What this phone advertises and recognises: member groups plus invites it's joining with. */
    suspend fun advertGroups(): List<AdvertGroup> = keyring.advertGroups()

    // ---- Commands, written through the real writer ----------------------------

    /** Creates group [n] of this phone (see [groupId]) with its epoch-0 secret. */
    suspend fun createGroup(me: MemberId, name: String = "Trip", n: Int = 1, currency: CurrencySpec = CurrencySpec.INR): GroupId {
        val groupId = groupId(n)
        val secret = TestKeys.secret(groupId, 0)
        write(
            groupId,
            EventPayload.GroupCreated(
                name, currency, me, "Member ${me.hex.takeLast(2)}", key, TestKeys.groupNonce(n),
                Blob.of(GroupKeys.commitment(secret.toBytes())),
            ),
        )
        keyring.addSecret(groupId, 0, secret)
        return groupId
    }

    /** Adds someone without a phone; a phone can later join as them (see [joinFrom]). */
    suspend fun addMember(groupId: GroupId, member: MemberId) =
        write(groupId, EventPayload.MemberAdded(member, "Member ${member.hex.takeLast(2)}"))

    suspend fun addExpense(groupId: GroupId, id: ExpenseId, amount: Long, payer: MemberId, participants: Set<MemberId>) =
        write(groupId, EventPayload.ExpenseCreated(id, expense(amount, payer, participants)))

    /** Edits on top of the version this phone currently sees, like the real repository. */
    suspend fun editExpense(groupId: GroupId, id: ExpenseId, amount: Long, payer: MemberId, participants: Set<MemberId>): Boolean =
        writer.append(groupId) { state ->
            val record = state?.expense(id)
            if (record == null || record.isDeleted) Decision.NoWrite(false)
            else Decision.Append(EventPayload.ExpenseEdited(id, record.headEventId, expense(amount, payer, participants)), true)
        }

    suspend fun deleteExpense(groupId: GroupId, id: ExpenseId): Boolean = writer.append(groupId) { state ->
        val record = state?.expense(id)
        if (record == null || record.isDeleted) Decision.NoWrite(false)
        else Decision.Append(EventPayload.ExpenseDeleted(id, record.headEventId), true)
    }

    suspend fun restoreExpense(groupId: GroupId, id: ExpenseId): Boolean = writer.append(groupId) { state ->
        val delete = state?.expense(id)?.deleteEventId
        if (delete == null) Decision.NoWrite(false) else Decision.Append(EventPayload.ExpenseRestored(id, delete), true)
    }

    /** Removes [member], with cutoffs at what this phone holds from their devices. */
    suspend fun removeMember(groupId: GroupId, member: MemberId) = writer.appendSeeing(groupId) { state, heads ->
        val devices = state!!.devicesOf(member).filter { it.isActive }.map { it.id }
        Decision.Append(EventPayload.MemberRemoved(member, devices.associateWith { heads[it] ?: 0L }), Unit)
    }

    /** Rotates the group secret (after a removal), as the app does. */
    suspend fun rotateSecret(groupId: GroupId): Int {
        val epoch = state(groupId)!!.secretEpoch + 1
        val secret = TestKeys.secret(groupId, epoch)
        write(groupId, EventPayload.SecretRotated(epoch, Blob.of(GroupKeys.commitment(secret.toBytes()))))
        keyring.addSecret(groupId, epoch, secret)
        return epoch
    }

    // ---- Joining by QR ------------------------------------------------------------

    /** Shows an invite for [groupId], valid for [validForMs]. */
    suspend fun invite(groupId: GroupId, asMember: MemberId? = null, validForMs: Long = 15 * 60_000L): Invite {
        val (epoch, secret) = keyring.secrets().getValue(groupId).maxBy { it.key }
        val invite = Invite(groupId, secret, epoch, device, Blob("%032x".format(seed * 1000 + ++inviteCounter)), asMember)
        keyring.issue(IssuedInvite(invite, wall() + validForMs))
        return invite
    }

    /** Scans an invite: the join completes in the next session with the inviter. */
    suspend fun scan(invite: Invite, displayName: String = name) = keyring.addPendingJoin(PendingJoin(invite, displayName))

    /**
     * Joins [groupId] by QR from [inviter] and syncs with it once. By default
     * the phone joins as the first member who has no device yet (as a person
     * added by name would), or as a new member if there is none or
     * [asNewMember] is set.
     */
    suspend fun joinFrom(inviter: SimPhone, groupId: GroupId, asMember: MemberId? = null, asNewMember: Boolean = false): SyncResult {
        val member = if (asMember != null || asNewMember) asMember else defaultMember(inviter, groupId)
        scan(inviter.invite(groupId, member))
        val (mine, _) = syncPair(this, inviter)
        check(mine.joinedGroup == groupId) { "$name failed to join: $mine" }
        return mine
    }

    private suspend fun defaultMember(inviter: SimPhone, groupId: GroupId): MemberId? {
        val state = inviter.state(groupId) ?: return null
        return state.activeMembers.firstOrNull { m -> state.devicesOf(m.id).isEmpty() }?.id
    }

    private suspend fun write(groupId: GroupId, payload: EventPayload) =
        writer.append(groupId) { Decision.Append(payload, Unit) }

    override fun toString() = name

    companion object {
        fun expense(amount: Long, payer: MemberId, participants: Set<MemberId>) = ExpenseDetails(
            description = "Expense",
            amountMinor = amount,
            payers = mapOf(payer to amount),
            split = SplitSpec.Equal(participants),
            category = Category.OTHER,
            date = LocalDate.of(2026, 12, 1),
            note = "",
        )
    }
}

/** Runs one session between two phones over a fresh link pair, both sides concurrently. [a] initiates. */
suspend fun syncPair(
    a: SimPhone,
    b: SimPhone,
    faults: LinkFaults = LinkFaults.NONE,
    config: SyncConfig = SyncConfig(),
): Pair<SyncResult, SyncResult> {
    val pair = InMemoryLinkPair(faults)
    return runBoth(a.session(config), pair.a, b.session(config), pair.b)
}

/** Runs [sa] as the initiator on [la] and [sb] as the responder on [lb]. */
suspend fun runBoth(sa: SyncSession, la: Link, sb: SyncSession, lb: Link): Pair<SyncResult, SyncResult> = coroutineScope {
    val ra = async { sa.run(la, initiator = true) }
    val rb = async { sb.run(lb, initiator = false) }
    ra.await() to rb.await()
}

/**
 * Builds correctly chained, signed events for one author without a store,
 * for testing ingest validation directly.
 */
class EventFactory(val group: GroupId, val signer: DeviceSigner, private var wall: Long = 1_000) {
    constructor(group: GroupId, seed: Int, wall: Long = 1_000) : this(group, TestKeys.signer(seed), wall)

    val author: DeviceId = KeyIds.deviceId(signer.publicKey)
    val key: Blob = Blob.of(signer.publicKey)
    private var seq = 0L
    private var prev: EventId? = null

    fun next(payload: EventPayload, hlc: Hlc? = null): EncodedEvent {
        seq += 1
        val stamp = hlc ?: Hlc(wall, 0).also { wall += 10 }
        val encoded = EventCodec.encode(EventBody(group, author, seq, prev, stamp, payload), signer)
        prev = encoded.event.id
        return encoded
    }

    /** An event with a chosen seq and prev, for building invalid chains on purpose. */
    fun custom(seq: Long, prev: EventId?, payload: EventPayload, hlc: Hlc = Hlc(wall, 0)): EncodedEvent =
        EventCodec.encode(EventBody(group, author, seq, prev, hlc, payload), signer)

    /** A valid genesis for [group] by this author; [group] must be `TestKeys.group(seed, n)`. */
    fun genesis(n: Int = 1, name: String = "Trip", creator: MemberId = SimIds.member(1)) = EventPayload.GroupCreated(
        name, CurrencySpec.INR, creator, "Alice", key, TestKeys.groupNonce(n), Blob.of(GroupKeys.commitment(TestKeys.secret(group, 0).toBytes())),
    )

    /** A `MemberAdded` that introduces [other]'s device as [member]. */
    fun introduce(other: EventFactory, member: MemberId, name: String = "Member") =
        EventPayload.MemberAdded(member, name, other.author, other.key)
}
