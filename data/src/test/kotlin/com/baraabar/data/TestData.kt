package com.baraabar.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.identity.StoredDeviceIdentity
import com.baraabar.data.repository.CommandResult
import com.baraabar.data.repository.GroupRepository
import com.baraabar.data.repository.LocalEventWriter
import com.baraabar.domain.id.IdGenerator
import com.baraabar.domain.time.HlcClock
import kotlinx.coroutines.Dispatchers

/** A wall clock that tests can set, including moving it backwards. */
class MutableWallClock(var now: Long = 1_766_700_000_000L) : () -> Long {
    override fun invoke(): Long = now
}

/** Wires the data layer the same way the app's container will (Phase 5). */
class TestData(
    val db: BaraabarDatabase,
    val wall: MutableWallClock = MutableWallClock(),
) {
    val identity = StoredDeviceIdentity(db, IdGenerator(), wall)
    val clock = HlcClock(wall)
    val writer = LocalEventWriter(db, identity, clock, wall)
    val repo = GroupRepository(db, writer, IdGenerator(), Dispatchers.Unconfined)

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
