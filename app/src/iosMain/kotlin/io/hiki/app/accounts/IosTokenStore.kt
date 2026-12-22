@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.hiki.app.accounts

import io.hiki.app.toByteArray
import io.hiki.app.toNSData
import io.hiki.storage.accounts.AppSessionPersistence
import io.hiki.storage.accounts.AppSessionRecord
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/**
 * iOS's app-session tokens (A3): one generic password per account in the Keychain, readable after the first unlock and
 * only on this device (never in a backup or iCloud Keychain). The token is never logged.
 */
internal class IosKeychainTokenStore : SecureTokenStore {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun read(serverKey: String): AppSessionRecord? = withContext(Dispatchers.IO) {
        val stored = memScoped {
            val result = alloc<CFTypeRefVar>()
            val status = withItem(serverKey) { query ->
                CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
                CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
                SecItemCopyMatching(query, result.ptr)
            }
            if (status != errSecSuccess) {
                if (status != errSecItemNotFound) println("Hiki: could not read a session from the Keychain (status $status)")
                return@withContext null
            }
            CFBridgingRelease(result.value) as? NSData
        } ?: return@withContext null
        try {
            json.decodeFromString(AppSessionRecord.serializer(), stored.toByteArray().decodeToString())
        } catch (failure: SerializationException) {
            null
        }
    }

    override fun persistenceFor(serverKey: String): AppSessionPersistence = object : AppSessionPersistence {
        override suspend fun save(record: AppSessionRecord) = withContext(Dispatchers.IO) {
            val data = json.encodeToString(AppSessionRecord.serializer(), record).encodeToByteArray().toNSData()
            val updated = withItem(serverKey) { query -> withDictionary { changes -> addValue(changes, data); SecItemUpdate(query, changes) } }
            val status = if (updated == errSecItemNotFound) {
                withItem(serverKey) { item -> addValue(item, data); SecItemAdd(item, null) }
            } else {
                updated
            }
            check(status == errSecSuccess) { "could not store the session in the Keychain (status $status)" }
        }

        override suspend fun clear() = withContext(Dispatchers.IO) {
            withItem(serverKey) { query -> SecItemDelete(query) }
            Unit
        }
    }

    private fun addValue(dictionary: CFMutableDictionaryRef?, data: NSData) {
        dictionary.putObject(kSecValueData, data)
        CFDictionaryAddValue(dictionary, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
    }

    private inline fun <Result> withItem(account: String, block: (CFMutableDictionaryRef?) -> Result): Result = withDictionary { query ->
        CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
        query.putObject(kSecAttrService, SERVICE)
        query.putObject(kSecAttrAccount, account)
        block(query)
    }

    private inline fun <Result> withDictionary(block: (CFMutableDictionaryRef?) -> Result): Result {
        val dictionary = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        try {
            return block(dictionary)
        } finally {
            CFRelease(dictionary)
        }
    }

    /** Adds a Foundation object (the dictionary keeps its own reference). */
    private fun CFMutableDictionaryRef?.putObject(key: CFStringRef?, value: Any) {
        val reference: CFTypeRef? = CFBridgingRetain(value)
        CFDictionaryAddValue(this, key, reference)
        CFRelease(reference)
    }

    private companion object {
        const val SERVICE = "hiki-app-sessions"
    }
}
