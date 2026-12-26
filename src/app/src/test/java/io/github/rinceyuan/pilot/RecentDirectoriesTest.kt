package io.github.rinceyuan.pilot

import android.content.SharedPreferences
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.ui.MainUiState
import io.github.rinceyuan.pilot.ui.formatCompactDirectoryLabel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentDirectoriesTest {

    @Test
    fun normalizeDirectoryForStorage_handlesRootsAndTrailingSlashes() {
        assertNull(TokenStore.normalizeDirectoryForStorage(null))
        assertNull(TokenStore.normalizeDirectoryForStorage("   "))
        assertEquals("/", TokenStore.normalizeDirectoryForStorage("/"))
        assertEquals("C:\\", TokenStore.normalizeDirectoryForStorage("c:/"))
        assertEquals("D:\\", TokenStore.normalizeDirectoryForStorage("D:\\"))
        assertEquals("C:\\Users\\demo\\Pilot", TokenStore.normalizeDirectoryForStorage("  C:\\Users\\demo\\Pilot\\  "))
        assertEquals("C:\\Users\\demo", TokenStore.normalizeDirectoryForStorage("\\\\?\\C:\\Users\\demo\\"))
        assertEquals("\\\\server\\share\\repo", TokenStore.normalizeDirectoryForStorage("\\\\?\\UNC\\server\\share\\repo\\"))
        assertEquals("/home/dev/pilot", TokenStore.normalizeDirectoryForStorage("/home/dev/pilot/"))
    }

    @Test
    fun normalizeRemoteDirectoryPath_stripsWindowsVerbatimPrefixes() {
        assertEquals("C:\\Users\\demo", AhpParser.normalizeRemoteDirectoryPath("\\\\?\\C:\\Users\\demo"))
        assertEquals("C:/Users/demo", AhpParser.normalizeRemoteDirectoryPath("//?/C:/Users/demo"))
        assertEquals("\\\\server\\share\\proj", AhpParser.normalizeRemoteDirectoryPath("\\\\?\\UNC\\server\\share\\proj"))
        assertEquals("C:\\Users\\demo", AhpParser.normalizeRemoteDirectoryPath("file:///\\\\?\\C:\\Users\\demo"))
    }

    @Test
    fun mergeUniqueDirectories_dedupsWindowsCaseAndSeparators_preservesLinuxCase() {
        val mergedWin = TokenStore.mergeUniqueDirectories(
            listOf(
                "C:\\Users\\Dev\\Pilot\\",
                "c:/users/dev/pilot",
                "C:\\Users\\Dev\\Other"
            )
        )
        assertEquals(listOf("C:\\Users\\Dev\\Pilot", "C:\\Users\\Dev\\Other"), mergedWin)

        val mergedLinux = TokenStore.mergeUniqueDirectories(
            listOf("/home/dev/Pilot/", "/home/dev/pilot")
        )
        assertEquals(listOf("/home/dev/Pilot", "/home/dev/pilot"), mergedLinux)
    }

    @Test
    fun tokenStore_recordsPersistsReordersAndCapsRecentDirectories() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs = prefs, cipher = null)

        store.recordRecentDirectory("env-1", "C:\\work\\alpha\\")
        store.recordRecentDirectory("env-1", "C:\\work\\beta")
        store.recordRecentDirectory("env-1", "c:/work/alpha")

        assertEquals(
            listOf("c:/work/alpha", "C:\\work\\beta"),
            store.getRecentDirectories()["env-1"]
        )

        // Verify per-host cap (15)
        val many = (1..20).map { "/repo/$it" }
        store.recordRecentDirectories("env-2", many)
        val env2Dirs = store.getRecentDirectories()["env-2"].orEmpty()
        assertEquals(15, env2Dirs.size)
        assertEquals("/repo/1", env2Dirs.first())

        // Re-read through a fresh TokenStore backed by the same prefs to confirm JSON persistence
        val reloaded = TokenStore(prefs = prefs, cipher = null)
        assertEquals(listOf("c:/work/alpha", "C:\\work\\beta"), reloaded.getRecentDirectories()["env-1"])
    }

    @Test
    fun tokenStore_parkedConnectionConfigDefaultsAndClamps() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs = prefs, cipher = null)
        assertEquals(2, store.getParkedConnectionLimit())
        assertEquals(30, store.getParkedConnectionMinutes())

        store.setParkedConnectionConfig(limit = 0, minutes = 60)
        assertEquals(0, store.getParkedConnectionLimit())
        assertEquals(60, store.getParkedConnectionMinutes())

        store.setParkedConnectionConfig(limit = 8, minutes = 60)
        assertEquals(8, store.getParkedConnectionLimit())
        assertEquals(60, store.getParkedConnectionMinutes())

        store.setParkedConnectionConfig(limit = 16, minutes = 999)
        val reloaded = TokenStore(prefs = prefs, cipher = null)
        assertEquals(TokenStore.MAX_PARKED_CONNECTION_LIMIT, reloaded.getParkedConnectionLimit())
        assertEquals(TokenStore.MAX_PARKED_CONNECTION_MINUTES, reloaded.getParkedConnectionMinutes())
    }

    @Test
    fun parseHostListSessions_extractsWorkingDirectoryAndDecodesFileUri() {
        val env = EnvironmentInfo(id = "env-1", name = "DevBox", kind = "user-local", status = "online")
        val payload = Json.parseToJsonElement(
            """
            {
              "items": [
                {
                  "resource": "ahp-session:/s1",
                  "title": "Fix bug",
                  "status": 1,
                  "workingDirectory": "file:///C:/Users/dev/My%20Repo/"
                },
                {
                  "resource": "ahp-session:/s2",
                  "title": "Second",
                  "status": 2,
                  "_meta": {
                    "copilot.context": {
                      "cwd": "/workspace/service"
                    }
                  }
                },
                {
                  "resource": "ahp-session:/s3",
                  "title": "No dir",
                  "status": 1
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val sessions = AhpParser.parseHostListSessions(payload, env)
        assertEquals(3, sessions.size)
        assertEquals("C:/Users/dev/My Repo/", sessions[0].workingDirectory)
        assertEquals("/workspace/service", sessions[1].workingDirectory)
        assertNull(sessions[2].workingDirectory)
    }

    @Test
    fun mainUiState_recentDirectoriesForHost_mergesPersistedAndSessionsWithoutDuplicates() {
        val state = MainUiState(
            recentDirectoriesByHost = mapOf(
                "env-1" to listOf("C:\\work\\Pilot", "C:\\work\\Old"),
                "env-2" to listOf("/srv/other")
            ),
            sessions = listOf(
                SessionSummary(id = "1", environmentId = "env-1", workingDirectory = "c:/work/pilot/"),
                SessionSummary(id = "2", environmentId = "env-1", workingDirectory = "C:\\work\\FromSession"),
                SessionSummary(id = "3", environmentId = "env-2", workingDirectory = "/srv/env2-only")
            )
        )

        assertEquals(
            listOf("C:\\work\\Pilot", "C:\\work\\Old", "C:\\work\\FromSession"),
            state.recentDirectoriesForHost("env-1")
        )
        assertEquals(
            listOf("/srv/other", "/srv/env2-only"),
            state.recentDirectoriesForHost("env-2")
        )
    }

    @Test
    fun formatCompactDirectoryLabel_shortensDeepPaths() {
        assertEquals("…/dev/Pilot", formatCompactDirectoryLabel("C:\\Users\\dev\\Pilot\\"))
        assertEquals("…/workspace/api", formatCompactDirectoryLabel("/home/user/workspace/api"))
        assertEquals("C:\\Pilot", formatCompactDirectoryLabel("C:\\Pilot"))
        assertEquals("/", formatCompactDirectoryLabel("/"))
    }

    @Test
    fun tokenWithoutWorkingKeystore_isKeptInMemoryNeverWrittenInPlaintext() {
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs = prefs, cipher = null)
        store.token = "gho_secret"
        assertEquals("gho_secret", store.token)
        assertTrue("nothing persisted: ${prefs.all}", prefs.all.values.none { it == "gho_secret" })
        // A recreated activity (new TokenStore, same process) still has it.
        assertEquals("gho_secret", TokenStore(prefs = prefs, cipher = null).token)
        store.clear()
        assertNull(store.token)
        assertNull(TokenStore(prefs = prefs, cipher = null).token)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
