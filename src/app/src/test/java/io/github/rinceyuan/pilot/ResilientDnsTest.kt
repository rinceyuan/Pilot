package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.ResilientDns
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class ResilientDnsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun retriesOnceOnTransientUnknownHostException_andSucceeds() {
        var calls = 0
        val expected = listOf(InetAddress.getByAddress("api.github.com", byteArrayOf(140.toByte(), 82, 114, 6)))
        val delegate = Dns {
            calls += 1
            if (calls == 1) throw UnknownHostException("transient handoff miss")
            expected
        }
        val slept = mutableListOf<Long>()
        val events = mutableListOf<String>()
        val dns = ResilientDns(
            delegate = delegate,
            sleeper = { slept.add(it) },
            retryDelayMs = 250L,
            onDiagEvent = { tag, msg -> events.add("$tag:$msg") }
        )

        assertEquals(expected, dns.lookup("api.github.com"))
        assertEquals(2, calls)
        assertEquals(listOf(250L), slept)
        assertTrue(events.any { it.contains("dns miss") })
        assertTrue(events.any { it.contains("dns retry ok") })
    }

    @Test
    fun fallsBackToCachedIpsWhenSystemDnsFailsRepeatedly_andRespectsStaleTtl() {
        var nowMs = 1_000L
        var shouldFail = false
        val expected = listOf(InetAddress.getByAddress("api.github.com", byteArrayOf(140.toByte(), 82, 114, 6)))
        val delegate = Dns {
            if (shouldFail) throw UnknownHostException("carrier DNS down")
            expected
        }
        val dns = ResilientDns(
            delegate = delegate,
            clockMs = { nowMs },
            sleeper = {},
            retryDelayMs = 0L,
            staleTtlMs = 60_000L
        )

        // Prime cache
        assertEquals(expected, dns.lookup("api.github.com"))

        // System DNS fails -> returns cached IPs within stale TTL
        shouldFail = true
        nowMs = 30_000L
        assertEquals(expected, dns.lookup("API.GITHUB.COM"))

        // After stale TTL expires -> propagates UnknownHostException
        nowMs = 100_000L
        var threw = false
        try {
            dns.lookup("api.github.com")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun persistsCacheAcrossColdStarts_andClearCacheRemovesFile() {
        val cacheFile = File(tempFolder.newFolder("diag"), "dns_cache.txt")
        var nowMs = 10_000L
        val expected = listOf(InetAddress.getByAddress("api.github.com", byteArrayOf(140.toByte(), 82, 114, 6)))

        // Instance 1 resolves and persists to disk
        val dns1 = ResilientDns(
            delegate = Dns { expected },
            clockMs = { nowMs },
            sleeper = {},
            retryDelayMs = 0L,
            staleTtlMs = 60_000L,
            cacheFile = cacheFile
        )
        assertEquals(expected, dns1.lookup("api.github.com"))
        assertTrue(cacheFile.isFile)

        // Instance 2 simulates a cold start with broken cellular DNS -> falls back to persisted IP
        nowMs = 40_000L
        val events = mutableListOf<String>()
        val dns2 = ResilientDns(
            delegate = Dns { throw UnknownHostException("cold start 4G DNS failure") },
            clockMs = { nowMs },
            sleeper = {},
            retryDelayMs = 0L,
            staleTtlMs = 60_000L,
            cacheFile = cacheFile,
            onDiagEvent = { tag, msg -> events.add("$tag:$msg") }
        )
        val resolved = dns2.lookup("api.github.com")
        assertEquals(listOf("140.82.114.6"), resolved.map { it.hostAddress })
        assertTrue(events.any { it.contains("dns fallback") })

        // Clearing cache removes the file and evicts entries
        dns2.clearCache()
        assertFalse(cacheFile.exists())
        var threw = false
        try {
            dns2.lookup("api.github.com")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun propagatesUnknownHostExceptionWhenCacheIsCold() {
        val dns = ResilientDns(
            delegate = Dns { throw UnknownHostException("offline") },
            sleeper = {},
            retryDelayMs = 0L
        )
        var threw = false
        try {
            dns.lookup("api.github.com")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun prefersIpv4AheadOfIpv6_whilePreservingIpv6Fallback() {
        val v6a = InetAddress.getByName("2603:1030:10:4::117")
        val v4a = InetAddress.getByAddress("api.github.com", byteArrayOf(140.toByte(), 82, 114, 6))
        val v6b = InetAddress.getByName("2603:1030:10:4::118")
        val v4b = InetAddress.getByAddress("api.github.com", byteArrayOf(140.toByte(), 82, 114, 5))
        val dns = ResilientDns(
            delegate = Dns { listOf(v6a, v4a, v6b, v4b) },
            sleeper = {},
            retryDelayMs = 0L
        )
        assertEquals(listOf(v4a, v4b, v6a, v6b), dns.lookup("api.github.com"))

        // IPv6-only networks still receive IPv6 addresses untouched
        val v6OnlyDns = ResilientDns(
            delegate = Dns { listOf(v6a, v6b) },
            sleeper = {},
            retryDelayMs = 0L
        )
        assertEquals(listOf(v6a, v6b), v6OnlyDns.lookup("api.github.com"))
    }

    @Test
    fun isTransientRetryableIoException_matchesOnlyTransientNetworkErrors() {
        assertTrue(CmcApiClient.isTransientRetryableIoException(UnknownHostException("dns")))
        assertTrue(CmcApiClient.isTransientRetryableIoException(SocketTimeoutException("timeout")))
        assertTrue(CmcApiClient.isTransientRetryableIoException(ConnectException("refused")))
        assertTrue(CmcApiClient.isTransientRetryableIoException(EOFException("eof")))
        assertFalse(CmcApiClient.isTransientRetryableIoException(SSLHandshakeException("cert")))
        assertTrue(CmcApiClient.isTransientRetryableIoException(SSLHandshakeException("connection closed")))
        assertFalse(CmcApiClient.isTransientRetryableIoException(IOException("generic")))
        assertTrue(CmcApiClient.isTransientRetryableIoException(IOException("Required SETTINGS preface not received")))
        assertTrue(CmcApiClient.isTransientRetryableIoException(java.net.SocketException("Connection reset")))
    }
}
