package tv.tvwave.app

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteTableLockedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** UI queries use the same gate as imports and maintenance, including the status
 * query that can rebuild a daily summary. A lock from another connection is
 * transient. Keep the last UI value until the read succeeds or the screen leaves. */
internal suspend fun <T> readGuide(block: CoroutineScope.() -> T): T {
    var retryMs = 100L
    while (true) {
        try {
            return withContext(Dispatchers.IO) {
                EpgUpdateService.stateLock.withLock { block() }
            }
        } catch (_: SQLiteDatabaseLockedException) {
            // SQLITE_BUSY
        } catch (_: SQLiteTableLockedException) {
            // SQLITE_LOCKED
        }
        delay(retryMs)
        retryMs = (retryMs * 2).coerceAtMost(1000L)
    }
}
