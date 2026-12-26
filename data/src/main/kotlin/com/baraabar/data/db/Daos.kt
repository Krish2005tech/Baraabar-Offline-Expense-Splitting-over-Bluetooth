package com.baraabar.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface EventDao {
    /** Fails with a constraint error on a duplicate event ID or (group, author, seq). Events are never replaced. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: EventEntity)

    @Query("SELECT * FROM events WHERE group_id = :groupId")
    suspend fun forGroup(groupId: String): List<EventEntity>

    @Query("SELECT * FROM events WHERE group_id = :groupId")
    fun observeGroup(groupId: String): Flow<List<EventEntity>>

    @Query("SELECT * FROM events")
    fun observeAll(): Flow<List<EventEntity>>

    @Query("SELECT DISTINCT group_id FROM events")
    suspend fun groupIds(): List<String>

    /** The newest event per author. The unique index makes this an index lookup. */
    @Query(
        "SELECT e.author AS author, e.seq AS seq, e.event_id AS eventId FROM events e " +
            "INNER JOIN (SELECT author, MAX(seq) AS max_seq FROM events WHERE group_id = :groupId GROUP BY author) m " +
            "ON e.author = m.author AND e.seq = m.max_seq WHERE e.group_id = :groupId",
    )
    suspend fun heads(groupId: String): List<HeadRow>

    @Query("SELECT event_id FROM events WHERE group_id = :groupId AND author = :author AND seq = :seq")
    suspend fun eventIdAt(groupId: String, author: String, seq: Long): String?

    @Query(
        "SELECT * FROM events WHERE group_id = :groupId AND author = :author AND seq > :afterSeq " +
            "ORDER BY seq LIMIT :limit",
    )
    suspend fun eventsAfter(groupId: String, author: String, afterSeq: Long, limit: Int): List<EventEntity>

    @Query("SELECT MAX(seq) FROM events WHERE group_id = :groupId AND author = :author")
    fun observeHeadSeq(groupId: String, author: String): Flow<Long?>

    @Query(
        "SELECT hlc_wall_ms AS wallMs, hlc_counter AS counter FROM events " +
            "ORDER BY hlc_wall_ms DESC, hlc_counter DESC LIMIT 1",
    )
    suspend fun maxHlc(): HlcRow?

    @Query("SELECT COUNT(*) FROM events WHERE group_id = :groupId")
    suspend fun count(groupId: String): Int
}

@Dao
interface LocalDao {
    @Query("SELECT * FROM local_device WHERE slot = 0")
    suspend fun device(): LocalDeviceEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDevice(device: LocalDeviceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMembership(membership: LocalMembershipEntity)

    @Query("SELECT * FROM local_membership WHERE group_id = :groupId")
    suspend fun membership(groupId: String): LocalMembershipEntity?

    @Query("SELECT * FROM local_membership")
    fun observeMemberships(): Flow<List<LocalMembershipEntity>>
}

@Dao
interface SyncStatusDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeer(peer: PeerSyncEntity)

    @Query("DELETE FROM peer_heads WHERE group_id = :groupId AND peer_device = :peer")
    suspend fun clearPeerHeads(groupId: String, peer: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPeerHeads(heads: List<PeerHeadEntity>)

    @Query("SELECT * FROM peer_sync WHERE group_id = :groupId")
    fun observePeers(groupId: String): Flow<List<PeerSyncEntity>>

    @Query("SELECT * FROM peer_heads WHERE group_id = :groupId AND author = :author")
    fun observePeerHeadsFor(groupId: String, author: String): Flow<List<PeerHeadEntity>>
}
