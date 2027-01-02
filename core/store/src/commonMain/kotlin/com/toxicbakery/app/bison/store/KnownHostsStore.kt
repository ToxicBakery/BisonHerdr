package com.toxicbakery.app.bison.store

import com.toxicbakery.app.bison.model.KnownHost
import com.toxicbakery.logging.Arbor
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Atomic, coroutine-safe persistent store for the SSH host keys that the user accepted (`known_hosts.json`).
 *
 * - Keeps one [KnownHost] for each `host:port`. See [KnownHost.isFor].
 * - Exposes [knownHosts] and [isLoaded] as reactive [StateFlow]s.
 * - Guards disk persistence behind [initialLoad] ([awaitLoaded]) and a coroutine [Mutex].
 * - Writes atomically via [StoreIOProvider.writeAtomic] and quarantines a corrupt JSON file via
 *   [StoreIOProvider.moveCorruptAside]. After a quarantine the store is empty, so each host asks again.
 */
class KnownHostsStore(
    private val storeIOProvider: StoreIOProvider,
    private val json: Json = appJson,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + storeIoDispatcher),
) {
    constructor(
        storeIOProvider: StoreIOProvider,
        json: Json = appJson,
        dispatcher: CoroutineDispatcher,
    ) : this(
        storeIOProvider = storeIOProvider,
        json = json,
        scope = CoroutineScope(SupervisorJob() + dispatcher),
    )

    private data class HostPortKey(val normalizedHost: String, val port: Int)

    private val mutex = Mutex()
    private var writesBlocked = false
    private var lastPersistedKnownHosts: List<KnownHost>? = null
    private val initialLoad = CompletableDeferred<Unit>()

    private val _knownHosts = MutableStateFlow<List<KnownHost>>(emptyList())

    /** The accepted host keys, in the order that the user accepted them. */
    val knownHosts: StateFlow<List<KnownHost>> = _knownHosts.asStateFlow()

    @Volatile
    private var knownHostsByKey: Map<HostPortKey, KnownHost> = emptyMap()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    init {
        scope.launch {
            loadKnownHostsFromDisk()
        }
    }

    /**
     * Suspends until the initial disk read of `known_hosts.json` has completed.
     *
     * Call this function before a host key check. Before the load, [find] returns null for each host.
     */
    suspend fun awaitLoaded() {
        initialLoad.await()
    }

    /**
     * Returns the [KnownHost] for [host] and [port] from the current in-memory snapshot, or `null`.
     * This function does not block, so a JSch thread can call it.
     */
    fun find(host: String, port: Int): KnownHost? =
        knownHostsByKey[hostPortKey(host, port)]

    /**
     * Saves [entry] and persists `known_hosts.json` atomically. The entry replaces the entry
     * with the same `host:port`.
     */
    suspend fun put(entry: KnownHost) {
        initialLoad.await()
        val changed = updateKnownHosts { current ->
            val next = current.filterNot { it.isFor(entry.host, entry.port) } + entry
            if (next == current) current else next
        }
        if (changed) {
            persistKnownHosts()
        }
    }

    /**
     * Removes the entry for [host] and [port] and persists `known_hosts.json` atomically.
     * Returns `true` when the store had an entry for [host] and [port].
     */
    suspend fun remove(host: String, port: Int): Boolean {
        initialLoad.await()
        val removed = updateKnownHosts { current ->
            val remaining = current.filterNot { it.isFor(host, port) }
            if (remaining.size != current.size) remaining else current
        }
        if (removed) {
            persistKnownHosts()
        }
        return removed
    }

    /** Updates [_knownHosts] and [knownHostsByKey], and returns true when the list changes. */
    private fun updateKnownHosts(transform: (List<KnownHost>) -> List<KnownHost>): Boolean {
        var changed = false
        _knownHosts.update { current ->
            val next = transform(current)
            changed = next != current
            if (changed) {
                knownHostsByKey = buildKeyIndex(next)
                next
            } else {
                current
            }
        }
        return changed
    }

    private fun buildKeyIndex(entries: List<KnownHost>): Map<HostPortKey, KnownHost> {
        val index = LinkedHashMap<HostPortKey, KnownHost>(entries.size)
        for (entry in entries) {
            val key = hostPortKey(entry.host, entry.port)
            // Keep the first entry for each key.
            if (key !in index) {
                index[key] = entry
            }
        }
        return index
    }

    private fun hostPortKey(host: String, port: Int): HostPortKey =
        HostPortKey(host.trim().lowercase(), port)

    private suspend fun loadKnownHostsFromDisk() {
        try {
            mutex.withLock {
                val rawText = storeIOProvider.readText(KNOWN_HOSTS_FILE_NAME)
                if (rawText != null) {
                    val loaded = try {
                        json.decodeFromString(knownHostsListSerializer, rawText)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.e(e) { "Corrupt $KNOWN_HOSTS_FILE_NAME detected; moving aside." }
                        quarantineCorruptFile()
                        null
                    }
                    if (loaded != null) {
                        updateKnownHosts { loaded }
                        lastPersistedKnownHosts = loaded
                    }
                }
            }
        } finally {
            _isLoaded.value = true
            initialLoad.complete(Unit)
        }
    }

    private suspend fun persistKnownHosts() {
        withContext(scope.coroutineContext) {
            mutex.withLock {
                if (writesBlocked) {
                    log.e { "Skipping $KNOWN_HOSTS_FILE_NAME write because corrupt file could not be moved aside." }
                    return@withLock
                }
                val snapshot = _knownHosts.value
                if (snapshot == lastPersistedKnownHosts) return@withLock
                val encoded = json.encodeToString(knownHostsListSerializer, snapshot)
                storeIOProvider.writeAtomic(KNOWN_HOSTS_FILE_NAME, encoded)
                lastPersistedKnownHosts = snapshot
            }
        }
    }

    private fun quarantineCorruptFile() {
        try {
            storeIOProvider.moveCorruptAside(KNOWN_HOSTS_FILE_NAME)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            writesBlocked = true
            log.e(e) { "Failed to move corrupt $KNOWN_HOSTS_FILE_NAME aside; blocking further writes." }
        }
    }

    companion object {
        const val KNOWN_HOSTS_FILE_NAME: String = "known_hosts.json"

        private val log = Arbor.tag("KnownHostsStore")
        private val knownHostsListSerializer = ListSerializer(KnownHost.serializer())
    }
}
