package com.swiftconnect.comm

import android.os.SystemClock
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.ble.Peer
import com.swiftconnect.ble.Sighting
import com.swiftconnect.bluetooth.BluetoothController
import com.swiftconnect.data.DeviceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.UUID

/** What this phone currently believes about another registered phone. */
sealed interface PeerState {
    data object Offline : PeerState
    data object Nearby : PeerState
    data class Holds(val address: String, val accessoryName: String) : PeerState
}

/**
 * Keeps other phones' status fresh WITHOUT polling:
 *  - presence: their advertisements (seen recently = present, silent for 20 s = Offline)
 *  - change detection: a version byte in the advertisement; a query is sent only when it changes
 *  - queries back off when they fail
 * It only runs while the screen is visible (start/stop).
 */
class PeerStatusTracker(
    private val ble: BleTransport,
    private val bt: BluetoothController,
    private val repo: DeviceRepository,
    private val client: PeerClient,
    private val scope: CoroutineScope
) {
    private class Entry {
        var state: PeerState = PeerState.Offline
        var peer: Peer? = null
        var lastSeen = 0L
        var lastVersion = -1
        var needsRefresh = true
        var querying = false
        var nextQueryAt = 0L
        var failures = 0
    }

    private val lock = Any()
    private val entries = HashMap<UUID, Entry>()
    private var startedAt = 0L
    private var paused = false
    private var job: Job? = null

    private val _states = MutableStateFlow<Map<String, PeerState>>(emptyMap())
    /** Keyed by the registered phone's deviceId string. */
    val states: StateFlow<Map<String, PeerState>> = _states

    private val _syncing = MutableStateFlow(false)
    /** True during the first moments after the screen opens (max ~3 s). */
    val syncing: StateFlow<Boolean> = _syncing

    fun start() {
        if (job?.isActive == true) return
        synchronized(lock) {
            startedAt = SystemClock.elapsedRealtime()
            for (e in entries.values) {
                e.lastSeen = 0L
                e.needsRefresh = true
                e.failures = 0
                e.nextQueryAt = 0L
            }
        }
        _syncing.value = true
        job = scope.launch {
            launch { repo.mobiles.collect { list -> syncEntries(list.map { it.deviceId }) } }
            launch { scanLoop() }
            while (true) {
                delay(TICK_MS)
                evaluate()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        _syncing.value = false
    }

    /** Pause queries while a handoff or pairing uses the Bluetooth connections. */
    fun setPaused(value: Boolean) {
        synchronized(lock) {
            if (paused && !value) {
                // Things probably changed during the handoff: re-check everyone.
                for (e in entries.values) {
                    e.needsRefresh = true
                    e.nextQueryAt = 0L
                }
            }
            paused = value
        }
    }

    // ------------------------------------------------------------------ internals

    private fun syncEntries(ids: List<String>) {
        val wanted = ids.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.toSet()
        synchronized(lock) {
            for (id in wanted) entries.getOrPut(id) { Entry() }
            entries.keys.retainAll(wanted)
        }
        publish()
        checkSyncDone()
    }

    private suspend fun scanLoop() {
        // Scans only while our own Bluetooth is on; restarts if it is toggled.
        bt.bluetoothOn.collectLatest { on ->
            if (!on) return@collectLatest
            while (true) {
                try {
                    ble.observePeers().collect { onSighting(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // scan failed (e.g. started too often); try again shortly
                }
                delay(RESCAN_DELAY_MS)
            }
        }
    }

    private fun onSighting(s: Sighting) {
        var dirty = false
        synchronized(lock) {
            val e = entries[s.deviceId] ?: return // not one of our registered phones
            e.lastSeen = SystemClock.elapsedRealtime()
            e.peer = Peer(s.deviceId, s.device)
            if (e.state == PeerState.Offline) {
                e.state = PeerState.Nearby // seen; details come from the query
                dirty = true
            }
            if (e.lastVersion != s.version) {
                e.lastVersion = s.version
                e.needsRefresh = true
                e.failures = 0
                e.nextQueryAt = 0L
            }
        }
        if (dirty) publish()
        maybeQuery(s.deviceId)
    }

    /** Once a second, local only: expire silent phones, and retry queries that are due. */
    private fun evaluate() {
        val now = SystemClock.elapsedRealtime()
        val windowOpen = now - startedAt < SYNC_MS
        val due = ArrayList<UUID>()
        var dirty = false
        synchronized(lock) {
            for ((id, e) in entries) {
                val present = e.lastSeen > 0 && now - e.lastSeen <= PRESENCE_TIMEOUT_MS
                if (present) {
                    if (e.needsRefresh) due += id
                } else if (!windowOpen && e.state != PeerState.Offline) {
                    e.state = PeerState.Offline
                    e.needsRefresh = true
                    e.failures = 0
                    e.nextQueryAt = 0L
                    dirty = true
                }
            }
        }
        if (dirty) publish()
        due.forEach { maybeQuery(it) }
        checkSyncDone()
    }

    private fun maybeQuery(id: UUID) {
        val (peer, versionAtStart) = synchronized(lock) {
            val e = entries[id] ?: return
            val p = e.peer
            val now = SystemClock.elapsedRealtime()
            if (paused || e.querying || !e.needsRefresh || now < e.nextQueryAt || p == null) return
            e.querying = true
            p to e.lastVersion
        }

        scope.launch {
            val result = client.queryStatus(peer, QUERY_TIMEOUT_MS)
            synchronized(lock) {
                val e = entries[id] ?: return@launch
                e.querying = false
                when (result) {
                    is CallResult.Ok -> {
                        val s = Protocol.decodeStatus(result.message.body)
                        e.state = if (s != null && s.holds && s.address != null) {
                            PeerState.Holds(s.address, s.name ?: "earbuds")
                        } else {
                            PeerState.Nearby
                        }
                        // If its version changed while we were asking, ask again.
                        e.needsRefresh = e.lastVersion != versionAtStart
                        e.failures = 0
                        e.nextQueryAt = 0L
                    }
                    else -> {
                        e.failures++
                        e.nextQueryAt = SystemClock.elapsedRealtime() + backoffMs(e.failures)
                        if (e.state == PeerState.Offline) e.state = PeerState.Nearby
                    }
                }
            }
            publish()
            checkSyncDone()
        }
    }

    private fun checkSyncDone() {
        val windowOpen = SystemClock.elapsedRealtime() - startedAt < SYNC_MS
        val settled = synchronized(lock) {
            entries.values.all { it.lastSeen > 0 && !it.needsRefresh && !it.querying }
        }
        if (!windowOpen || settled) _syncing.value = false
    }

    private fun publish() {
        val snapshot = synchronized(lock) {
            entries.entries.associate { it.key.toString() to it.value.state }
        }
        _states.value = snapshot
    }

    /** 5 s, 10 s, 20 s, 40 s, then 60 s between attempts for a phone that keeps failing. */
    private fun backoffMs(failures: Int): Long =
        minOf(5_000L shl (failures - 1).coerceIn(0, 4), 60_000L)

    private companion object {
        const val SYNC_MS = 3_000L              // startup window (your spec: max 3 s)
        const val PRESENCE_TIMEOUT_MS = 20_000L // silent this long = Offline
        const val TICK_MS = 1_000L
        const val QUERY_TIMEOUT_MS = 4_000L
        const val RESCAN_DELAY_MS = 5_000L
    }
}