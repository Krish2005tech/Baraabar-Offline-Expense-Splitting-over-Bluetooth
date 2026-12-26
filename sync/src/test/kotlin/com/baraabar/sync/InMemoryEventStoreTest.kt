package com.baraabar.sync

import com.baraabar.sync.store.EventStore
import com.baraabar.sync.testing.EventStoreContract
import com.baraabar.sync.testing.InMemoryEventStore

/** Runs the shared store contract against the in-memory fake; :data runs it against Room. */
class InMemoryEventStoreTest : EventStoreContract() {
    override fun newStore(): EventStore = InMemoryEventStore()
}
