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
        private const val MASTER_KEY_ALIAS = "pilot_master_key"
        private const val MASTER_KEY_URI = "android-keystore://$MASTER_KEY_ALIAS"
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

        /**
         * Failures that no retry can fix: the master key was permanently invalidated, is gone while its keyset is still
         * stored, or no longer opens the keyset. UnrecoverableKeyException is not one of them: on Android 12+ every
         * other Keystore error code (including transient SYSTEM_ERROR) surfaces as it, and Tink's "exists but is
         * unusable" only wraps such a cause.
         */
        internal fun isPermanentKeystoreFailure(error: Throwable): Boolean {
            var cause: Throwable? = error
            var depth = 0
            while (cause != null && depth++ < 10) {
                if (cause.javaClass.name.endsWith("KeyPermanentlyInvalidatedException") ||
                    cause is javax.crypto.AEADBadTagException ||
                    (cause is java.security.InvalidKeyException && cause.message?.contains("cannot load the key", ignoreCase = true) == true)
                ) return true
                cause = cause.cause?.takeIf { it !== cause }
            }
            return false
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
                            // Only a master key that can never work again (OS security reset, lock screen removed)
                            // justifies dropping the keyset; wiping on a longer transient error lost a token that
                            // would have decrypted on the next start.
                            if (!isPermanentKeystoreFailure(secondError)) throw secondError
                            Log.w(TAG, "Keystore master key unusable, recreating it with a new keyset: ${secondError.message}")
                            // The unusable alias must go too: Tink reuses an existing alias instead of generating a
                            // new key, so clearing only the keyset failed again on every start.
                            runCatching {
                                java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                                    .deleteEntry(MASTER_KEY_ALIAS)
                            }
                            // Commit synchronously before AndroidKeysetManager re-reads this pref file.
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
