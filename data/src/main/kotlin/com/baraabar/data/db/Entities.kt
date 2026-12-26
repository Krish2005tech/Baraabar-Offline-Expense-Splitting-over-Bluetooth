package com.baraabar.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One immutable event. [body] holds the exact encoded bytes; the other columns
 * are copies of fields inside the body, kept so they can be indexed and queried.
 *
 * Why the unique index matters: a device must never have two different events
 * with the same (group, author, seq). The database enforces that, so a bug
 * can't write a fork into the log.
 */
@Entity(
    tableName = "events",
    indices = [Index(value = ["group_id", "author", "seq"], unique = true)],
)
class EventEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "author")
    val author: String,
    @ColumnInfo(name = "seq")
    val seq: Long,
    @ColumnInfo(name = "hlc_wall_ms")
    val hlcWallMs: Long,
    @ColumnInfo(name = "hlc_counter")
    val hlcCounter: Int,
    @ColumnInfo(name = "type")
    val type: Int,
    @ColumnInfo(name = "body", typeAffinity = ColumnInfo.BLOB)
    val body: ByteArray,
    /** When this phone stored the event: local information only, never synced. */
    @ColumnInfo(name = "stored_at_ms")
    val storedAtMs: Long,
)

/**
 * One group secret epoch, encrypted by a Keystore key (`SecretWrapper`). The
 * plain secret never reaches the database.
 */
@Entity(tableName = "group_secrets", primaryKeys = ["group_id", "epoch"])
class GroupSecretEntity(
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "epoch")
    val epoch: Int,
    @ColumnInfo(name = "wrapped", typeAffinity = ColumnInfo.BLOB)
    val wrapped: ByteArray,
)

/** An invite this phone showed. Single-use; [used] flips once, atomically, in `useInvite`. */
@Entity(tableName = "issued_invites")
class IssuedInviteEntity(
    @PrimaryKey
    @ColumnInfo(name = "invite_id")
    val inviteId: String,
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "epoch")
    val epoch: Int,
    @ColumnInfo(name = "inviter")
    val inviter: String,
    @ColumnInfo(name = "member_id")
    val memberId: String?,
    @ColumnInfo(name = "wrapped_secret", typeAffinity = ColumnInfo.BLOB)
    val wrappedSecret: ByteArray,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
    @ColumnInfo(name = "used")
    val used: Boolean,
)

/** An invite this phone scanned; the join completes in a session with the inviter. */
@Entity(tableName = "pending_joins")
class PendingJoinEntity(
    @PrimaryKey
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "epoch")
    val epoch: Int,
    @ColumnInfo(name = "inviter")
    val inviter: String,
    @ColumnInfo(name = "invite_id")
    val inviteId: String,
    @ColumnInfo(name = "member_id")
    val memberId: String?,
    @ColumnInfo(name = "wrapped_secret", typeAffinity = ColumnInfo.BLOB)
    val wrappedSecret: ByteArray,
    @ColumnInfo(name = "display_name")
    val displayName: String,
)

/** Two signed events by one author at one seq: proof of equivocation, kept and relayed. */
@Entity(tableName = "equivocation_proofs", primaryKeys = ["group_id", "author", "seq"])
class ProofEntity(
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "author")
    val author: String,
    @ColumnInfo(name = "seq")
    val seq: Long,
    @ColumnInfo(name = "first", typeAffinity = ColumnInfo.BLOB)
    val first: ByteArray,
    @ColumnInfo(name = "second", typeAffinity = ColumnInfo.BLOB)
    val second: ByteArray,
)

/** When we last completed a sync of a group with a peer device. Local only, never synced. */
@Entity(tableName = "peer_sync", primaryKeys = ["group_id", "peer_device"])
class PeerSyncEntity(
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "peer_device")
    val peerDevice: String,
    @ColumnInfo(name = "last_synced_ms")
    val lastSyncedMs: Long,
)

/** What that peer held per author at the end of the sync: the basis of "not yet shared". */
@Entity(tableName = "peer_heads", primaryKeys = ["group_id", "peer_device", "author"])
class PeerHeadEntity(
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "peer_device")
    val peerDevice: String,
    @ColumnInfo(name = "author")
    val author: String,
    @ColumnInfo(name = "seq")
    val seq: Long,
)

/** Result row for [EventDao.maxHlc]. */
data class HlcRow(val wallMs: Long, val counter: Int)

/** Result row for [EventDao.heads]. */
data class HeadRow(val author: String, val seq: Long, val eventId: String)

/** Result row for [EventDao.observeForks]: where a device was first proven to fork. */
data class ForkRow(val groupId: String, val author: String, val seq: Long)
