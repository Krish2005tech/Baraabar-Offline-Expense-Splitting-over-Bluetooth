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

    @Query("SELECT * FROM events WHERE group_id = :groupId AND type IN (:types)")
    suspend fun ofTypes(groupId: String, types: List<Int>): List<EventEntity>

    /** A second proof for the same (group, author, seq) is ignored. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProof(proof: ProofEntity)

    @Query("SELECT * FROM equivocation_proofs WHERE group_id = :groupId")
    suspend fun proofs(groupId: String): List<ProofEntity>

    @Query("SELECT * FROM equivocation_proofs WHERE group_id = :groupId")
    fun observeProofs(groupId: String): Flow<List<ProofEntity>>

    /** Only the columns needed to know who forked where. */
    @Query("SELECT group_id AS groupId, author, MIN(seq) AS seq FROM equivocation_proofs GROUP BY group_id, author")
    fun observeForks(): Flow<List<ForkRow>>
}

@Dao
interface KeyringDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSecret(secret: GroupSecretEntity)

    @Query("SELECT * FROM group_secrets")
    suspend fun secrets(): List<GroupSecretEntity>

    @Query("SELECT * FROM group_secrets")
    fun observeSecrets(): Flow<List<GroupSecretEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertInvite(invite: IssuedInviteEntity)

    @Query("SELECT * FROM issued_invites WHERE invite_id = :inviteId")
    suspend fun invite(inviteId: String): IssuedInviteEntity?

    /** Returns 1 only for the call that actually used the invite. */
    @Query("UPDATE issued_invites SET used = 1 WHERE invite_id = :inviteId AND used = 0 AND expires_at_ms > :nowMs")
    suspend fun markUsed(inviteId: String, nowMs: Long): Int

    @Query("DELETE FROM issued_invites WHERE expires_at_ms <= :nowMs OR used = 1")
    suspend fun deleteFinishedInvites(nowMs: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPendingJoin(join: PendingJoinEntity)

    @Query("SELECT * FROM pending_joins")
    suspend fun pendingJoins(): List<PendingJoinEntity>

    @Query("SELECT * FROM pending_joins")
    fun observePendingJoins(): Flow<List<PendingJoinEntity>>

    @Query("DELETE FROM pending_joins WHERE group_id = :groupId")
    suspend fun deletePendingJoin(groupId: String)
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
