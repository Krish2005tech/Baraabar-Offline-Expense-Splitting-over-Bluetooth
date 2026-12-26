package com.baraabar.data.identity

import androidx.room.withTransaction
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.LocalDeviceEntity
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.IdGenerator
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** This phone's identity as an event author. */
interface DeviceIdentity {
    suspend fun deviceId(): DeviceId
}

/**
 * Phase 1 identity: 16 random bytes created on first use and stored in Room
 * (assumption A17). Phase 4 replaces this with an ID derived from the
 * Android Keystore public key, behind the same interface.
 */
class StoredDeviceIdentity(
    private val db: BaraabarDatabase,
    private val ids: IdGenerator,
    private val wallClock: () -> Long,
) : DeviceIdentity {
    private val mutex = Mutex()

    @Volatile
    private var cached: DeviceId? = null

    override suspend fun deviceId(): DeviceId = cached ?: mutex.withLock {
        cached ?: db.withTransaction {
            val existing = db.local().device()
            if (existing != null) {
                DeviceId(existing.deviceId)
            } else {
                val created = ids.deviceId()
                db.local().insertDevice(LocalDeviceEntity(deviceId = created.hex, createdAtMs = wallClock()))
                created
            }
        }.also { cached = it }
    }
}
