package io.hiki.storage

import android.content.Context
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * Opens an Android client database in the app's private database directory: [fileName] is
 * `client-<serverKey>-<workspaceId>.db` since M8.4b, `client.db` before (the default, kept until it is moved).
 */
suspend fun openAndroidStore(context: Context, fileName: String = "client.db"): HikiStore {
    val path = context.getDatabasePath(fileName)
    path.parentFile?.mkdirs()
    return SqliteHikiStore.open(BundledSQLiteDriver(), path.absolutePath)
}
