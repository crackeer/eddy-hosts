package app.eddy.browser.network

import android.util.Log
import app.eddy.browser.data.database.HostMapping
import app.eddy.browser.data.database.HostMappingDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/**
 * The saved host mappings, mirrored in memory so the SOCKS relay thread can answer synchronously.
 *
 * [changes] fires after every reload, so the relay can be put in or taken out of WebView's request path
 * when the list, a target or a switch changes.
 */
class HostMappings(private val dao: HostMappingDao, private val scope: CoroutineScope) {
    @Volatile private var rules: List<HostRule> = emptyList()

    // Replayed so a collector that starts after the first load still learns the relay is needed.
    private val _changes = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    val changes: SharedFlow<Unit> = _changes

    init {
        scope.launch {
            dao.all().collect { rows ->
                rules = rows.map { HostRule(it.host, it.ip, it.port, it.enabled) }
                _changes.tryEmit(Unit)
            }
        }
    }

    /** True when at least one mapping is switched on, so the relay has to stay in the request path. */
    val active: Boolean get() = rules.any { it.enabled }

    fun ipFor(host: String, port: Int): String? = rules.ipFor(host, port)

    fun rows(): Flow<List<HostMapping>> = dao.all()

    /** Inserts a new mapping, or updates the one [mapping] already has an id for. */
    fun save(mapping: HostMapping) = scope.launch {
        dao.insert(mapping.copy(host = cleanHost(mapping.host), ip = mapping.ip.trim()))
        Log.d(TAG, "saved ${cleanHost(mapping.host)} -> ${mapping.ip}")
    }

    fun setEnabled(mapping: HostMapping, enabled: Boolean) = scope.launch { dao.setEnabled(mapping.id, enabled) }

    fun remove(mapping: HostMapping) = scope.launch { dao.delete(mapping.id) }

    private companion object {
        const val TAG = "EddyHosts"
    }
}
