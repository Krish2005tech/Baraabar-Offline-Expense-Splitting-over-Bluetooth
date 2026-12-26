package com.baraabar.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * The only on-disk store. It lives in app-private storage, which Android's
 * file-based encryption protects at rest. Before the first release the schema
 * stays at version 1 (assumption A16); after that, every change gets a migration.
 */
@Database(
    entities = [
        EventEntity::class,
        LocalDeviceEntity::class,
        LocalMembershipEntity::class,
        PeerSyncEntity::class,
        PeerHeadEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class BaraabarDatabase : RoomDatabase() {
    abstract fun events(): EventDao
    abstract fun local(): LocalDao
    abstract fun syncStatus(): SyncStatusDao

    companion object {
        const val FILE_NAME = "baraabar.db"

        fun open(context: Context, fileName: String = FILE_NAME): BaraabarDatabase =
            Room.databaseBuilder(context.applicationContext, BaraabarDatabase::class.java, fileName).build()
    }
}
