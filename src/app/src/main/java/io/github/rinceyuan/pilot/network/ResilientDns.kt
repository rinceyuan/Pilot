package io.github.rinceyuan.pilot.network

import android.util.Log
import okhttp3.Dns
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Resilient OkHttp [Dns] wrapper that rides out transient Android cellular / Wi-Fi handoff
 * `UnknownHostException` spikes — including across process cold starts:
 * 1. Performs a normal [delegate] lookup and caches resolved IPs in memory and optionally on disk
 *    ([cacheFile], bounded LRU, numeric IP literals only — no secrets).
 * 2. On [UnknownHostException], retries [delegate] once after a brief backoff ([retryDelayMs]) to
 *    absorb Android interface-switch DNS settling races.
 * 3. If the retry still fails and a previously resolved IP list exists within [staleTtlMs], returns
 *    the cached addresses as an emergency fallback (TLS SNI + certificate validation still verify
 *    the endpoint cryptographically).
 */
class ResilientDns internal constructor(
    private val delegate: Dns = Dns.SYSTEM,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleeper: (Long) -> Unit = Thread::sleep,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val staleTtlMs: Long = DEFAULT_STALE_TTL_MS,
    private val maxEntries: Int = MAX_CACHE_ENTRIES,
    private val cacheFile: File? = null,
    private val onDiagEvent: ((tag: String, message: String) -> Unit)? = null
) : Dns {

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val resolvedAtMs: Long
    )

    private val lock = Any()
    private val diskLock = Any()
    private var lastPersistedAtMs: Long = 0L
    private val cache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > maxEntries
    }

    init {
        loadFromDisk()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.trim().lowercase()
        try {
            return lookupAndCache(hostname, key)
        } catch (firstErr: UnknownHostException) {
            onDiagEvent?.invoke("NetDiag", "dns miss host=$key retryIn=${retryDelayMs}ms err=${firstErr.message}")
            if (retryDelayMs > 0L) {
                try {
                    sleeper(retryDelayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw firstErr
                }
            }
            try {
                val recovered = lookupAndCache(hostname, key)
                onDiagEvent?.invoke("NetDiag", "dns retry ok host=$key ips=${recovered.size}")
                return recovered
            } catch (secondErr: UnknownHostException) {
                val fallback = getStaleFallback(key)
                if (fallback != null) {
                    val msg = "dns fallback host=$key cachedIps=${fallback.size} err=${secondErr.message}"
                    onDiagEvent?.invoke("NetDiag", msg)
                    runCatching { Log.w(TAG, msg) }
                    return fallback
                }
                onDiagEvent?.invoke("NetDiag", "dns failed host=$key noCache err=${secondErr.message}")
                throw secondErr
            }
        }
    }

    fun clearCache() {
        // diskLock first (as persistToDisk): a write in progress would otherwise put the old file back.
        synchronized(diskLock) {
            synchronized(lock) {
                cache.clear()
                lastPersistedAtMs = 0L
                runCatching { cacheFile?.delete() }
            }
        }
    }

    private fun lookupAndCache(hostname: String, key: String): List<InetAddress> {
        val resolved = orderPreferIpv4(delegate.lookup(hostname))
        if (resolved.isNotEmpty()) {
            val now = clockMs()
            val resolvedList = resolved.toList()
            var shouldPersist = false
            synchronized(lock) {
                val prev = cache[key]
                val ipsChanged = prev == null ||
                    prev.addresses.map { it.hostAddress } != resolvedList.map { it.hostAddress }
                cache[key] = CacheEntry(addresses = resolvedList, resolvedAtMs = now)
                if (cacheFile != null && (ipsChanged || now - lastPersistedAtMs >= DISK_PERSIST_MIN_INTERVAL_MS)) {
                    shouldPersist = true
                    lastPersistedAtMs = now
                }
            }
            if (shouldPersist) {
                persistToDisk()
            }
        }
        return resolved
    }

    private fun getStaleFallback(key: String): List<InetAddress>? {
        val now = clockMs()
        return synchronized(lock) {
            val entry = cache[key] ?: return@synchronized null
            if (now - entry.resolvedAtMs <= staleTtlMs && entry.addresses.isNotEmpty()) {
                entry.addresses
            } else {
                cache.remove(key)
                null
            }
        }
    }

    private fun loadFromDisk() {
        val file = cacheFile ?: return
        if (!file.isFile) return
        val now = clockMs()
        runCatching {
            val lines = file.readLines(Charsets.UTF_8)
            synchronized(lock) {
                for (line in lines) {
                    val parts = line.split('\t')
                    if (parts.size != 3) continue
                    val host = parts[0].trim().lowercase()
                    val ts = parts[1].toLongOrNull() ?: continue
                    if (host.isEmpty() || now - ts > staleTtlMs) continue
                    val addrs = orderPreferIpv4(
                        parts[2].split(',')
                            .mapNotNull { ip -> parseNumericIp(host, ip.trim()) }
                    )
                    if (addrs.isNotEmpty()) {
                        cache[host] = CacheEntry(addresses = addrs, resolvedAtMs = ts)
                    }
                }
            }
        }
    }

    private fun persistToDisk() {
        val file = cacheFile ?: return
        synchronized(diskLock) {
            val snapshot = synchronized(lock) {
                cache.entries.map { (host, entry) ->
                    val ips = entry.addresses.mapNotNull { it.hostAddress }.joinToString(",")
                    "$host\t${entry.resolvedAtMs}\t$ips"
                }
            }
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(snapshot.joinToString("\n") + "\n", Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(snapshot.joinToString("\n") + "\n", Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun parseNumericIp(host: String, literal: String): InetAddress? {
        if (literal.isEmpty()) return null
        // Strict numeric IPv4/IPv6 literal check so InetAddress.getByName never performs DNS I/O.
        val isIpv4 = IPV4_REGEX.matches(literal)
        val isIpv6 = literal.contains(':') && literal.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        if (!isIpv4 && !isIpv6) return null
        return runCatching {
            val raw = InetAddress.getByName(literal)
            InetAddress.getByAddress(host, raw.address)
        }.getOrNull()
    }

    companion object {
        private const val TAG = "ResilientDns"
        internal const val DEFAULT_RETRY_DELAY_MS = 250L
        internal const val DEFAULT_STALE_TTL_MS = 24L * 60L * 60L * 1000L
        internal const val MAX_CACHE_ENTRIES = 32
        private const val DISK_PERSIST_MIN_INTERVAL_MS = 60_000L
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        internal fun orderPreferIpv4(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val ipv4 = ArrayList<InetAddress>(addresses.size)
            val other = ArrayList<InetAddress>(addresses.size)
            for (addr in addresses) {
                if (addr is Inet4Address) ipv4.add(addr) else other.add(addr)
            }
            if (ipv4.isEmpty() || other.isEmpty()) return addresses
            ipv4.addAll(other)
            return ipv4
        }
    }
}
