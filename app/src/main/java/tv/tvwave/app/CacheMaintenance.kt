package tv.tvwave.app

import android.database.sqlite.SQLiteDatabase
import java.io.File

enum class CleanupStage { PREPARING, EXPIRED, REBUILD, FILTER }

data class CleanupProgress(val stage: CleanupStage, val percent: Int? = null) {
    fun label(): String = when (stage) {
        CleanupStage.PREPARING -> tr("cleaning_old_programme_data")
        CleanupStage.EXPIRED -> tr("cleanup_expired")
        CleanupStage.REBUILD -> tr("cleanup_rebuild")
        CleanupStage.FILTER -> tr("cleanup_filter")
    }
}

/** Disposable data only. Run on IO, serialized with configuration saves / EPG installs. */
object CacheMaintenance {
    private const val MIB=1024L*1024
    fun create(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS epg_storage_policy (id INTEGER PRIMARY KEY)")
        db.execSQL("CREATE TABLE IF NOT EXISTS cache_maintenance (id INTEGER PRIMARY KEY, last_success INTEGER NOT NULL)")
    }
    fun lastSuccess(db:SQLiteDatabase):Long = db.rawQuery("SELECT last_success FROM cache_maintenance WHERE id=1",null).use {
        if(it.moveToFirst())it.getLong(0)else 0L
    }
    fun clean(db:SQLiteDatabase,state:AppState,now:Long,force:Boolean=false,
              onProgress:(CleanupProgress)->Unit={}):Boolean {
        if(!force&&!EpgRetention.due(lastSuccess(db),now))return false
        onProgress(CleanupProgress(CleanupStage.PREPARING))
        db.beginTransaction()
        try {
            val stored=db.rawQuery("SELECT source FROM guide_meta UNION SELECT source FROM guide_catalog UNION SELECT source FROM guide_programme UNION SELECT source FROM guide_link",null).use { c->
                buildList { while(c.moveToNext())add(c.getString(0)) }
            }
            val active=state.sources.map{it.id}.toSet()
            stored.filter{it !in active}.forEach{EpgCache.remove(db,it)}
            val cutoff=EpgRetention.storageCutoff(now,state.epgOffsets.values)
            val expired=deleteExpired(db,cutoff,onProgress)
            if(expired>0)db.execSQL("UPDATE guide_http SET oldest=MAX(oldest,?)",arrayOf(cutoff))
            if(expired>0 && state.sources.size>1) {
                onProgress(CleanupProgress(CleanupStage.REBUILD))
                val catalogs=state.sources.associate { it.id to EpgCache.catalog(db,it.id) }
                EpgMerge.rebuild(db,EpgLinks.ranked(state,catalogs)) { percent ->
                    onProgress(CleanupProgress(CleanupStage.REBUILD,percent))
                }
            }
            db.delete("guide_summary",null,null)
            // Filtering commits separately. If the process stops between stages,
            // the next update must still run it even though the weekly scan is done.
            db.delete("epg_storage_policy","id=1",null)
            db.execSQL("INSERT OR REPLACE INTO cache_maintenance VALUES (1,?)",arrayOf(now))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return true
    }
    /** Walk disjoint ranges of the primary rowid index. The denominator includes
     * retained rows: progress measures records checked against the cutoff. */
    private fun deleteExpired(db: SQLiteDatabase, cutoff: Long, onProgress: (CleanupProgress) -> Unit): Long {
        val total = android.database.DatabaseUtils.queryNumEntries(db, "guide_programme")
        var checked = 0L
        var removed = 0L
        var after = Long.MIN_VALUE
        if (total > 0) onProgress(CleanupProgress(CleanupStage.EXPIRED, 0))
        while (checked < total) {
            val (last, count) = db.rawQuery(
                "SELECT MAX(id), COUNT(*) FROM (SELECT rowid AS id FROM guide_programme WHERE rowid > ? ORDER BY rowid LIMIT 4096)",
                arrayOf(after.toString())
            ).use { cursor ->
                cursor.moveToFirst()
                cursor.getLong(0) to cursor.getLong(1)
            }
            check(count > 0) { "Unexpected end of guide rows during cleanup" }
            removed += db.delete("guide_programme", "rowid > ? AND rowid <= ? AND end <= ?",
                arrayOf(after.toString(), last.toString(), cutoff.toString()))
            after = last
            checked += count
            onProgress(CleanupProgress(CleanupStage.EXPIRED, (checked * 100 / total).toInt()))
        }
        return removed
    }

    /** One-time pruning for existing installations, then alongside weekly cleanup.
     * The marker is committed with the deletion: interrupted migration retries safely. */
    fun filterSchedules(db:SQLiteDatabase,state:AppState,force:Boolean=false,onStart:()->Unit={}):Boolean {
        val done=db.rawQuery("SELECT id FROM epg_storage_policy WHERE id=1",null).use{it.moveToFirst()}
        if(done&&!force)return false
        onStart()
        db.beginTransaction()
        try {
            EpgCache.pruneUnused(db,state)
            db.execSQL("INSERT OR IGNORE INTO epg_storage_policy VALUES (1)")
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
        return true
    }
    /** Optional offline compaction, never on the startup or routine update path.
     * SQLite reuses free pages on import.
     * VACUUM needs up to twice the database size in additional free space. */
    fun compactIfUseful(db:SQLiteDatabase,availableBytes:Long=File(db.path).parentFile?.usableSpace?:0):Boolean {
        fun pragma(name:String)=db.rawQuery("PRAGMA $name",null).use{it.moveToFirst();it.getLong(0)}
        val pages=pragma("page_count");val free=pragma("freelist_count");val size=pragma("page_size")
        if(free*size<32*MIB || free*4<pages || availableBytes<pages*size*2+16*MIB)return false
        db.execSQL("VACUUM")
        return true
    }
    /** Age guard and exact allowlist protect active imports, logos and user backups. */
    fun cleanAbandonedFiles(dir:File,now:Long):Int {
        val names=Regex("epg-(download-[a-zA-Z0-9-]+\\.tmp|staged-[a-zA-Z0-9-]+\\.db(?:-journal|-wal|-shm)?|download\\.tmp|staged\\.db(?:-journal|-wal|-shm)?)")
        return dir.listFiles().orEmpty().count { file->
            file.isFile && names.matches(file.name) && now-file.lastModified()>86400000L && file.delete()
        }
    }
}
