package com.baraabar.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.RoomEventStore
import com.baraabar.data.db.RoomSyncStatusStore
import com.baraabar.data.db.StoredEvents
import com.baraabar.data.keys.RoomGroupKeyring
import com.baraabar.data.keys.SoftwareSecretWrapper
import com.baraabar.data.repository.CommandResult
import com.baraabar.data.repository.GroupRepository
import com.baraabar.domain.event.Event
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.IdGenerator
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.log.LocalIdentity
import com.baraabar.sync.session.SyncSession
import com.baraabar.sync.store.StoredEventDecoder
import com.baraabar.sync.testing.TestKeys
import kotlinx.coroutines.Dispatchers

/** A wall clock that tests can set, including moving it backwards. */
class MutableWallClock(var now: Long = 1_766_700_000_000L) : () -> Long {
    override fun invoke(): Long = now
}

/**
 * Wires the data layer the way the app's container does, with a software
 * device key and secret wrapper in place of the Keystore (Robolectric has no
 * Keystore). The same [seed] gives the same device across reopenings.
 */
class TestData(
    val db: BaraabarDatabase,
    val wall: MutableWallClock = MutableWallClock(),
    seed: Int = 100,
) {
    val identity = LocalIdentity { TestKeys.signer(seed) }
    val keyring = RoomGroupKeyring(db, SoftwareSecretWrapper(ByteArray(32) { (it + seed).toByte() }))
    val clock = HlcClock(wall)
    val store = RoomEventStore(db, wall)
    val status = RoomSyncStatusStore(db)
    val writer = LocalEventWriter(store, identity, clock)
    val repo = GroupRepository(db, writer, identity, keyring, IdGenerator(), wall, Dispatchers.Unconfined)

    fun session() = SyncSession(identity, store, keyring, writer, clock, wall, status)

    suspend fun events(groupId: GroupId): List<Event> =
        StoredEventDecoder.decode(StoredEvents.fromEntities(db.events().forGroup(groupId.hex))).events.sortedBy { it.seq }

    companion object {
        fun context(): Context = ApplicationProvider.getApplicationContext()

        fun inMemory(wall: MutableWallClock = MutableWallClock()) = TestData(
            Room.inMemoryDatabaseBuilder(context(), BaraabarDatabase::class.java).allowMainThreadQueries().build(),
            wall,
        )

        fun onDisk(fileName: String, wall: MutableWallClock = MutableWallClock()) =
            TestData(BaraabarDatabase.open(context(), fileName), wall)
    }
}

fun <T> CommandResult<T>.value(): T = when (this) {
    is CommandResult.Ok -> value
    is CommandResult.Rejected -> throw AssertionError("Command rejected: $error")
}
