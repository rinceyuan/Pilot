package io.github.rinceyuan.pilot.crypto

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.util.Base64

interface TokenCipher {
    fun encrypt(plaintext: String): String?
    fun decrypt(ciphertext: String): String?
}

/**
 * AEAD token cipher backed by Google Tink (`AES256_GCM`).
 * On Android, keys are wrapped by hardware-backed Android Keystore via [AndroidKeysetManager].
 */
class TinkAeadTokenCipher(
    private val aead: Aead,
    private val associatedData: ByteArray = DEFAULT_AAD
) : TokenCipher {

    override fun encrypt(plaintext: String): String? = runCatching {
        val ciphertext = aead.encrypt(plaintext.toByteArray(Charsets.UTF_8), associatedData)
        Base64.getEncoder().encodeToString(ciphertext)
    }.getOrNull()

    override fun decrypt(ciphertext: String): String? = runCatching {
        val raw = Base64.getDecoder().decode(ciphertext)
        String(aead.decrypt(raw, associatedData), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        private const val TAG = "TokenCipher"
        private const val KEYSET_NAME = "pilot_aead_keyset"
        private const val KEYSET_PREF_FILE = "pilot_keystore_prefs"
        private const val MASTER_KEY_URI = "android-keystore://pilot_master_key"
        internal val DEFAULT_AAD: ByteArray =
            "io.github.rinceyuan.pilot:oauth_token:v1".toByteArray(Charsets.UTF_8)

        @Volatile
        private var registered = false

        // TokenStore and the snapshot cache share one keyset. Building it once means a transient Keystore error
        // in the second caller can no longer wipe the keyset that already protects the stored OAuth token.
        @Volatile
        private var sharedAead: Aead? = null

        private fun ensureRegistered() {
            if (!registered) {
                synchronized(this) {
                    if (!registered) {
                        AeadConfig.register()
                        registered = true
                    }
                }
            }
        }

        private fun buildAndroidAead(appContext: Context): Aead {
            ensureRegistered()
            val handle = AndroidKeysetManager.Builder()
                .withSharedPref(appContext, KEYSET_NAME, KEYSET_PREF_FILE)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
            return handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }

        @SuppressLint("ApplySharedPref")
        fun createAndroidKeystoreCipher(
            context: Context,
            associatedData: ByteArray = DEFAULT_AAD
        ): TokenCipher? {
            val appContext = context.applicationContext
            return runCatching {
                synchronized(this) {
                    val aead = sharedAead ?: runCatching { buildAndroidAead(appContext) }
                        .recoverCatching { firstError ->
                            // Keystore hiccups (busy / transient errors) must not cost the user their login.
                            Log.w(TAG, "Keystore keyset load failed, retrying once: ${firstError.message}")
                            Thread.sleep(200L)
                            buildAndroidAead(appContext)
                        }
                        .recoverCatching { secondError ->
                            // Recover from invalidated Keystore master key (e.g. OS security reset);
                            // commit synchronously before AndroidKeysetManager re-reads this pref file.
                            Log.w(TAG, "Keystore keyset load failed twice, recreating keyset: ${secondError.message}")
                            appContext.getSharedPreferences(KEYSET_PREF_FILE, Context.MODE_PRIVATE)
                                .edit(commit = true) { clear() }
                            buildAndroidAead(appContext)
                        }
                        .getOrThrow()
                    sharedAead = aead
                    TinkAeadTokenCipher(aead, associatedData)
                }
            }.onFailure { err ->
                Log.w(TAG, "Android Keystore AEAD unavailable: ${err.message}")
            }.getOrNull()
        }
    }
}
