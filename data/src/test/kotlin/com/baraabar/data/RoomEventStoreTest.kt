package com.baraabar.data

import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.sync.store.EventStore
import com.baraabar.sync.testing.EventStoreContract
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The same contract the in-memory store passes, run against Room through Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomEventStoreTest : EventStoreContract() {
    private val opened = mutableListOf<BaraabarDatabase>()

    override fun newStore(): EventStore {
        val data = TestData.inMemory()
        opened += data.db
        return data.store
    }

    @After
    fun close() = opened.forEach { it.close() }
}
