package io.hiki.app.accounts

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.accounts.AppSessionPersistence
import io.hiki.storage.accounts.AppSessionRecord
import io.hiki.storage.openAndroidStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android's app-session tokens (A3): AES-256-GCM with a key that never leaves the AndroidKeyStore (platform APIs only,
 * no Jetpack Security dependency); the ciphertext (`iv ‖ ciphertext`, Base64) lives in the private SharedPreferences
 * file `hiki-app-sessions`, one entry per server. The token is never logged.
 */
class AndroidKeystoreTokenStore(context: Context) : SecureTokenStore {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun read(serverKey: String): AppSessionRecord? = withContext(Dispatchers.IO) {
        val stored = preferences.getString(serverKey, null) ?: return@withContext null
        try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
            json.decodeFromString(AppSessionRecord.serializer(), plain.decodeToString())
        } catch (failure: GeneralSecurityException) {
            null
        } catch (failure: IllegalArgumentException) {
            null
        } catch (failure: SerializationException) {
            null
        }
    }

    override fun persistenceFor(serverKey: String): AppSessionPersistence = object : AppSessionPersistence {
        override suspend fun save(record: AppSessionRecord) = withContext(Dispatchers.IO) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.iv + cipher.doFinal(json.encodeToString(AppSessionRecord.serializer(), record).encodeToByteArray())
            // commit(), not apply(): the token must be durable before it is used.
            if (!preferences.edit().putString(serverKey, Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()) {
                throw IOException("could not store the session")
            }
        }

        override suspend fun clear() = withContext(Dispatchers.IO) {
            preferences.edit().remove(serverKey).commit()
            Unit
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFERENCES_NAME = "hiki-app-sessions"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "hiki-app-sessions"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * The browser's way back into the app on Android (A36): the custom scheme `io.hiki:/callback` (the server accepts it
 * for any host). App Links (`https://<host>/app-callback`) need `assetlinks.json` on each host and an intent filter
 * naming the host at build time, which a self-hosted server's address can't be, so the app uses the custom scheme
 * (G13). Another app claiming `io.hiki:` could receive the code but can't exchange it without the PKCE verifier.
 *
 * `MainActivity` forwards every `io.hiki:` intent to [deliver].
 */
object AndroidSignInCallbacks {
    const val REDIRECT_URI = "io.hiki:/callback"

    private var pending: CompletableDeferred<Map<String, String>>? = null

    /** Called by the activity for an incoming `io.hiki:/callback?…` intent; false if nothing waits for one. */
    fun deliver(uri: Uri): Boolean {
        if (uri.scheme != "io.hiki" || uri.path != "/callback") return false
        val waiting = pending ?: return false
        val parameters = uri.queryParameterNames.associateWith { name -> uri.getQueryParameter(name).orEmpty() }
        return waiting.complete(parameters)
    }

    internal fun start(): SignInRedirect {
        val deferred = CompletableDeferred<Map<String, String>>()
        pending?.cancel()
        pending = deferred
        return object : SignInRedirect {
            override val redirectUri: String = REDIRECT_URI

            override suspend fun awaitCallback(): Map<String, String> = deferred.await()

            override fun close() {
                if (pending === deferred) pending = null
            }
        }
    }
}

/** Android's [BrowserSignInPlatform]: `SecureRandom`, the `io.hiki:` callback, the default browser. */
class AndroidSignInPlatform(private val context: Context) : BrowserSignInPlatform {
    private val random = SecureRandom()

    override val deviceName: String = "Hiki on ${Build.MODEL}"

    override fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    override suspend fun openRedirect(serverOrigin: String): SignInRedirect = AndroidSignInCallbacks.start()

    override fun openBrowser(url: String): Boolean = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (failure: Exception) {
        false
    }
}

/** The app's private database directory (`client.db`, `client-<serverKey>-<workspaceId>.db`). */
class AndroidDatabaseFiles(private val context: Context) : ClientDatabaseFiles {
    private fun fileOf(name: String): File = context.getDatabasePath(name)

    override suspend fun exists(name: String): Boolean = withContext(Dispatchers.IO) { fileOf(name).isFile }

    override suspend fun delete(name: String): Boolean = withContext(Dispatchers.IO) { context.deleteDatabase(name) || !fileOf(name).exists() }

    override suspend fun rename(from: String, to: String): Boolean = withContext(Dispatchers.IO) {
        val target = fileOf(to)
        if (target.exists()) return@withContext false
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val journal = fileOf(from + suffix)
            if (journal.exists() && !journal.renameTo(fileOf(to + suffix))) return@withContext false
        }
        fileOf(from).renameTo(target)
    }

    override suspend fun hasPendingJournal(name: String): Boolean = withContext(Dispatchers.IO) {
        fileOf("$name-wal").let { it.isFile && it.length() > 0 }
    }

    override suspend fun storedWorkspaceId(name: String): String? {
        val store = openAndroidStore(context, name) as? SqliteHikiStore ?: return null
        return try {
            store.syncStorage.syncState().workspaceId
        } finally {
            store.close()
        }
    }

    override suspend fun storedOwnerUserId(name: String): String? {
        val store = openAndroidStore(context, name) as? SqliteHikiStore ?: return null
        return try {
            store.syncStorage.ownerUserId()
        } finally {
            store.close()
        }
    }
}
