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

/** This phone's identity. There's exactly one row, with slot = 0. */
@Entity(tableName = "local_device")
class LocalDeviceEntity(
    @PrimaryKey
    @ColumnInfo(name = "slot")
    val slot: Int = 0,
    @ColumnInfo(name = "device_id")
    val deviceId: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

/** Which member of each group is the person using this phone. */
@Entity(tableName = "local_membership")
class LocalMembershipEntity(
    @PrimaryKey
    @ColumnInfo(name = "group_id")
    val groupId: String,
    @ColumnInfo(name = "member_id")
    val memberId: String,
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
