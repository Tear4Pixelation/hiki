@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask

/**
 * `Library/Application Support/Hiki` in the app's container, created on first use. Left out of iCloud and computer
 * backups (as `allowBackup="false"` on Android): a database restored onto a second device would sync with the first
 * one's device id. Everything synced comes back from the server.
 */
fun iosDataDirectory(): String {
    val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).first() as String
    val directory = "$support/Hiki"
    NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
    NSURL.fileURLWithPath(directory, isDirectory = true).setResourceValue(NSNumber(bool = true), forKey = NSURLIsExcludedFromBackupKey, error = null)
    return directory
}

/** Opens an iOS client database: [fileName] is `client-<serverKey>-<workspaceId>.db`, or `client.db` without a server. */
suspend fun openIosStore(fileName: String = "client.db"): HikiStore =
    SqliteHikiStore.open(BundledSQLiteDriver(), "${iosDataDirectory()}/$fileName")
