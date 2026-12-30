package app.eddy.browser.network

import android.util.Log
import app.eddy.browser.data.database.HostMapping
import app.eddy.browser.data.database.HostMappingDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress

/**
 * The saved host mappings, mirrored in memory so the SOCKS relay thread can answer synchronously.
 *
 * Nothing here is allowed to take the app or the relay down: a row that cannot be used is logged and skipped,
 * a write that fails is logged, and a failed read keeps the last good list. [changes] fires after every reload,
 * so the relay can be put in or taken out of WebView's request path when the list, a target or a switch changes.
 */
class HostMappings(private val dao: HostMappingDao, private val scope: CoroutineScope) {
    @Volatile private var rules: List<HostRule> = emptyList()

    // Replayed so a collector that starts after the first load still learns the relay is needed.
    private val _changes = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    val changes: SharedFlow<Unit> = _changes

    init {
        scope.launch {
            dao.all()
                .catch { error -> Log.e(TAG, "could not read the host mappings", error) }
                .collect { rows ->
                    rules = rows.mapNotNull(::ruleOf)
                    Log.d(TAG, "${rules.size} of ${rows.size} host mappings active")
                    _changes.tryEmit(Unit)
                }
        }
    }

    /** True when at least one mapping is switched on, so the relay has to stay in the request path. */
    val active: Boolean get() = rules.any { it.enabled }

    fun ipFor(host: String, port: Int): String? = rules.ipFor(host, port)

    /** The address [host]:[port] must be dialled at, or null when no usable mapping answers. */
    fun addressFor(host: String, port: Int): InetAddress? = rules.addressFor(host, port)

    fun rows(): Flow<List<HostMapping>> = dao.all()

    /** Inserts a new mapping, or updates the one [mapping] already has an id for. */
    fun save(mapping: HostMapping) = write("save") {
        val host = cleanHost(mapping.host)
        val ip = mapping.ip.trim().removeSurrounding("[", "]")
        if (!isDomainPattern(host) || !isIpLiteral(ip)) {
            // The dialog checks both, so this only catches restored or hand-edited rows.
            Log.w(TAG, "not saving ${mapping.host} -> ${mapping.ip}: need a domain and an address")
            return@write
        }
        val port = if (mapping.port in 1..65535) mapping.port else 0
        dao.insert(mapping.copy(host = host, ip = ip, port = port))
        Log.d(TAG, "saved $host -> $ip${if (port == 0) "" else ":$port"}")
    }

    fun setEnabled(mapping: HostMapping, enabled: Boolean) = write("switch ${mapping.host}") {
        dao.setEnabled(mapping.id, enabled)
    }

    /**
     * Writes a whole hosts file in one transaction: the list either gains every entry or stays as it was.
     * Entries carry no port, so they replace existing all-ports mappings with the same domain and leave
     * mappings limited to one port alone. Returns how many rows landed, or a readable reason it failed.
     */
    suspend fun import(candidates: List<HostsCandidate>): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val rows = candidates.map { HostMapping(host = cleanHost(it.host), ip = it.ip.trim(), port = 0) }
            dao.importWithoutPort(rows)
            Log.d(TAG, "imported ${rows.size} host mappings")
            rows.size
        }.onFailure { Log.e(TAG, "could not import host mappings", it) }
    }

    fun remove(mapping: HostMapping) = write("delete ${mapping.host}") {
        dao.delete(mapping.id)
    }

    /** One stored row as a rule; an unusable name or address is reported and skipped instead of breaking the list. */
    private fun ruleOf(row: HostMapping): HostRule? {
        val host = cleanHost(row.host)
        val ip = row.ip.trim().removeSurrounding("[", "]")
        if (host.isEmpty() || ip.isEmpty()) {
            Log.w(TAG, "ignoring host mapping ${row.id}: empty ${if (host.isEmpty()) "domain" else "address"}")
            return null
        }
        if (!isIpLiteral(ip)) Log.w(TAG, "host mapping $host -> $ip is not an address, connections to it will fail")
        val port = if (row.port in 1..65535) row.port else 0
        if (port != row.port) Log.w(TAG, "host mapping $host has port ${row.port}, treating it as every port")
        return HostRule(host, ip, port, row.enabled)
    }

    /** Runs a database write without letting a failure escape a scope that would report it as a crash. */
    private fun write(what: String, block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "could not $what", e)
        }
    }

    private companion object {
        const val TAG = "EddyHosts"
    }
}
