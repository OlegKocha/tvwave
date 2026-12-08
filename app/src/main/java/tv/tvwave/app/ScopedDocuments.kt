package tv.tvwave.app

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns

internal data class ScopedDocument(val uri: Uri, val name: String)

internal object ScopedDocuments {
    const val DIRECTORY = "Download/TVWave"
    fun name(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun backups(resolver: ContentResolver): List<ScopedDocument> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return buildList {
            resolver.query(downloads, arrayOf("_id", OpenableColumns.DISPLAY_NAME),
                "relative_path = ? AND is_pending = 0", arrayOf("$DIRECTORY/"), "date_added DESC, _id DESC")?.use { rows ->
                while (rows.moveToNext()) {
                    val name = rows.getString(1)
                    if (BackupFile.accepts(name)) add(ScopedDocument(ContentUris.withAppendedId(downloads,rows.getLong(0)),name))
                }
            }
        }
    }
}
