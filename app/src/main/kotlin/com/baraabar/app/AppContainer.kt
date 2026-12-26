package com.baraabar.app

import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.baraabar.ble.BleTransport
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.RoomEventStore
import com.baraabar.data.db.RoomSyncStatusStore
import com.baraabar.data.keys.AndroidKeystore
import com.baraabar.data.keys.RoomGroupKeyring
import com.baraabar.data.repository.GroupRepository
import com.baraabar.domain.id.IdGenerator
import com.baraabar.domain.time.HlcClock
import com.baraabar.sync.coordinator.SyncCoordinator
import com.baraabar.sync.log.LocalEventWriter
import com.baraabar.sync.keys.advertGroups
import com.baraabar.sync.session.SyncSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Manual dependency injection (design §7: no DI framework). One instance per
 * process. The same writer, clock and store serve both local edits and sync,
 * so their timestamps and sequence numbers can never disagree.
 */
class AppContainer(context: Context) {
    private val wallClock: () -> Long = System::currentTimeMillis

    /** Lives as long as the process; sync runs here so it isn't tied to one screen. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val database = BaraabarDatabase.open(context)

    /** The device key is made in the Keystore on first use, not at startup. */
    val identity = AndroidKeystore.deviceIdentity()
    val keyring = RoomGroupKeyring(database, AndroidKeystore.secretWrapper())
    private val clock = HlcClock(wallClock)
    private val store = RoomEventStore(database, wallClock)
    private val syncStatus = RoomSyncStatusStore(database)
    private val writer = LocalEventWriter(store, identity, clock)
    val repository = GroupRepository(database, writer, identity, keyring, IdGenerator(), wallClock)

    val ble = BleTransport(context)

    val coordinator = SyncCoordinator(
        transport = ble,
        sessions = { SyncSession(identity, store, keyring, writer, clock, wallClock, syncStatus) },
        groups = { keyring.advertGroups() },
        monotonicMs = SystemClock::elapsedRealtime,
        wallMs = wallClock,
    )

    private var engine: Job? = null

    /** Starts the sync engine if it isn't running. Call only once Bluetooth is ready. */
    fun startSync() {
        if (engine?.isActive != true) engine = appScope.launch { coordinator.run() }
    }

    fun stopSync() {
        engine?.cancel()
        engine = null
    }
}

class BaraabarApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
