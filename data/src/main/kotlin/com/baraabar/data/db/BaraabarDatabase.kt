package com.baraabar.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * The only on-disk store. It lives in app-private storage, which Android's
 * file-based encryption protects at rest; group secrets are additionally
 * encrypted with a Keystore key.
 *
 * Version 2 (Phase 4) signs every event, so version-1 data from Phase 1–3
 * debug builds can't be read and is dropped (assumption A16). From the first
 * release on, every schema change gets a real migration.
 */
@Database(
    entities = [
        EventEntity::class,
        GroupSecretEntity::class,
        IssuedInviteEntity::class,
        PendingJoinEntity::class,
        ProofEntity::class,
        PeerSyncEntity::class,
        PeerHeadEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class BaraabarDatabase : RoomDatabase() {
    abstract fun events(): EventDao
    abstract fun keyring(): KeyringDao
    abstract fun syncStatus(): SyncStatusDao

    companion object {
        const val FILE_NAME = "baraabar.db"

        fun open(context: Context, fileName: String = FILE_NAME): BaraabarDatabase =
            Room.databaseBuilder(context.applicationContext, BaraabarDatabase::class.java, fileName)
                .fallbackToDestructiveMigrationFrom(1)
                .build()
    }
}
