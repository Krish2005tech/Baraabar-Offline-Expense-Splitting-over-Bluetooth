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

    @Query("SELECT * FROM events WHERE group_id = :groupId AND author = :author ORDER BY seq DESC LIMIT 1")
    suspend fun latestBy(groupId: String, author: String): EventEntity?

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
