package com.example.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.model.SavedFileRef
import java.io.File

/**
 * Local SQLite database storing TextPad's persistent Recent Files history.
 * Independent of Telegram or other third-party apps so entries survive
 * restarts, cache sweeps, and temporary URI permission expiration.
 */
class RecentFilesDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {

    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_RECENT (
                $COL_ID TEXT PRIMARY KEY,
                $COL_NAME TEXT NOT NULL,
                $COL_IS_DIR INTEGER NOT NULL DEFAULT 0,
                $COL_SIZE_BYTES INTEGER NOT NULL DEFAULT 0,
                $COL_MODIFIED_MS INTEGER NOT NULL DEFAULT 0,
                $COL_LOCAL_PATH TEXT,
                $COL_CONTENT_URI TEXT,
                $COL_SOURCE_URI TEXT,
                $COL_MIME_TYPE TEXT,
                $COL_LOCATION_HINT TEXT,
                $COL_CONTENT_HASH TEXT,
                $COL_OPENED_AT_MS INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_recent_opened_at ON $TABLE_RECENT ($COL_OPENED_AT_MS DESC)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    @Synchronized
    fun getAllRecents(): List<SavedFileRef> {
        val db = readableDatabase
        val result = ArrayList<SavedFileRef>()
        db.query(
            TABLE_RECENT,
            null,
            null,
            null,
            null,
            null,
            "$COL_OPENED_AT_MS DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readCursorRow(cursor))
            }
        }
        return result
    }

    @Synchronized
    fun importLegacyIfEmpty(legacyRefs: List<SavedFileRef>) {
        if (legacyRefs.isEmpty()) return
        val existing = getAllRecents()
        if (existing.isNotEmpty()) return
        for (ref in legacyRefs.asReversed()) {
            upsertRecent(ref, preserveOpenedAt = true)
        }
    }

    @Synchronized
    fun upsertRecent(
        ref: SavedFileRef,
        maxEntries: Int = MAX_RECENT_ENTRIES,
        preserveOpenedAt: Boolean = false
    ): List<SavedFileRef> {
        val db = writableDatabase
        val nowMillis = if (preserveOpenedAt && ref.openedAtMillis > 0L) {
            ref.openedAtMillis
        } else {
            System.currentTimeMillis()
        }

        db.beginTransaction()
        try {
            val allCurrent = readAllInternal(db)
            val duplicates = allCurrent.filter { existing -> isSameFileRef(existing, ref) }
            val merged = mergeWithExisting(ref, duplicates, nowMillis)

            for (dup in duplicates) {
                db.delete(TABLE_RECENT, "$COL_ID = ?", arrayOf(dup.id))
            }
            db.delete(TABLE_RECENT, "$COL_ID = ?", arrayOf(merged.id))

            val cv = toContentValues(merged)
            db.insertWithOnConflict(TABLE_RECENT, null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            val afterInsert = readAllInternal(db)
            if (afterInsert.size > maxEntries) {
                val overflow = afterInsert.drop(maxEntries)
                for (victim in overflow) {
                    db.delete(TABLE_RECENT, "$COL_ID = ?", arrayOf(victim.id))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        return getAllRecents()
    }

    @Synchronized
    fun removeRecentById(id: String): List<SavedFileRef> {
        val db = writableDatabase
        db.delete(TABLE_RECENT, "$COL_ID = ?", arrayOf(id))
        return getAllRecents()
    }

    @Synchronized
    fun clearRecents(): List<SavedFileRef> {
        val db = writableDatabase
        db.delete(TABLE_RECENT, null, null)
        return emptyList()
    }

    /**
     * Removes any app-private received_files copies that are no longer referenced
     * by either Recent history or Favorites.
     */
    fun pruneUnreferencedReceivedFiles(protectedPaths: Set<String>) {
        val receivedRoot = File(appContext.filesDir, StorageRepository.RECEIVED_FILES_DIR_NAME)
        if (!receivedRoot.exists() || !receivedRoot.isDirectory) return
        val normalizedProtected = protectedPaths.mapNotNull { raw ->
            runCatching { File(raw).canonicalPath }.getOrNull()
        }.toSet()

        receivedRoot.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                val files = child.listFiles().orEmpty()
                val anyReferenced = files.any { f ->
                    val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                    canon in normalizedProtected || f.absolutePath in protectedPaths
                }
                if (!anyReferenced) {
                    runCatching { child.deleteRecursively() }
                }
            } else {
                val canon = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                if (canon !in normalizedProtected && child.absolutePath !in protectedPaths) {
                    runCatching { child.delete() }
                }
            }
        }
    }

    private fun readAllInternal(db: SQLiteDatabase): List<SavedFileRef> {
        val result = ArrayList<SavedFileRef>()
        db.query(
            TABLE_RECENT,
            null,
            null,
            null,
            null,
            null,
            "$COL_OPENED_AT_MS DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readCursorRow(cursor))
            }
        }
        return result
    }

    private fun isSameFileRef(a: SavedFileRef, b: SavedFileRef): Boolean {
        if (a.id == b.id) return true
        if (!a.localPath.isNullOrBlank() && a.localPath == b.localPath) return true
        if (!a.contentUriString.isNullOrBlank() && a.contentUriString == b.contentUriString) return true
        if (!a.sourceUriString.isNullOrBlank() && a.sourceUriString == b.sourceUriString) return true
        if (!a.contentHash.isNullOrBlank() &&
            a.contentHash == b.contentHash &&
            a.name.equals(b.name, ignoreCase = true) &&
            a.sizeBytes == b.sizeBytes
        ) {
            return true
        }
        return false
    }

    private fun mergeWithExisting(
        incoming: SavedFileRef,
        duplicates: List<SavedFileRef>,
        openedAtMillis: Long
    ): SavedFileRef {
        val firstMatch = duplicates.firstOrNull()
        return incoming.copy(
            localPath = incoming.localPath ?: firstMatch?.localPath,
            contentUriString = incoming.contentUriString ?: firstMatch?.contentUriString,
            sourceUriString = incoming.sourceUriString ?: firstMatch?.sourceUriString,
            mimeType = incoming.mimeType ?: firstMatch?.mimeType,
            locationHint = incoming.locationHint ?: firstMatch?.locationHint,
            contentHash = incoming.contentHash ?: firstMatch?.contentHash,
            sizeBytes = if (incoming.sizeBytes > 0L) incoming.sizeBytes else (firstMatch?.sizeBytes ?: 0L),
            openedAtMillis = openedAtMillis
        )
    }

    private fun toContentValues(ref: SavedFileRef): ContentValues {
        return ContentValues().apply {
            put(COL_ID, ref.id)
            put(COL_NAME, ref.name)
            put(COL_IS_DIR, if (ref.isDirectory) 1 else 0)
            put(COL_SIZE_BYTES, ref.sizeBytes)
            put(COL_MODIFIED_MS, ref.lastModifiedMillis)
            put(COL_LOCAL_PATH, ref.localPath)
            put(COL_CONTENT_URI, ref.contentUriString)
            put(COL_SOURCE_URI, ref.sourceUriString)
            put(COL_MIME_TYPE, ref.mimeType)
            put(COL_LOCATION_HINT, ref.locationHint)
            put(COL_CONTENT_HASH, ref.contentHash)
            put(COL_OPENED_AT_MS, ref.openedAtMillis)
        }
    }

    private fun readCursorRow(cursor: Cursor): SavedFileRef {
        fun optStr(col: String): String? {
            val idx = cursor.getColumnIndex(col)
            if (idx < 0 || cursor.isNull(idx)) return null
            return cursor.getString(idx)?.takeIf { it.isNotEmpty() }
        }
        return SavedFileRef(
            id = cursor.getString(cursor.getColumnIndexOrThrow(COL_ID)),
            name = cursor.getString(cursor.getColumnIndexOrThrow(COL_NAME)),
            isDirectory = cursor.getInt(cursor.getColumnIndexOrThrow(COL_IS_DIR)) != 0,
            sizeBytes = cursor.getLong(cursor.getColumnIndexOrThrow(COL_SIZE_BYTES)),
            lastModifiedMillis = cursor.getLong(cursor.getColumnIndexOrThrow(COL_MODIFIED_MS)),
            localPath = optStr(COL_LOCAL_PATH),
            contentUriString = optStr(COL_CONTENT_URI),
            openedAtMillis = cursor.getLong(cursor.getColumnIndexOrThrow(COL_OPENED_AT_MS)),
            mimeType = optStr(COL_MIME_TYPE),
            locationHint = optStr(COL_LOCATION_HINT),
            sourceUriString = optStr(COL_SOURCE_URI),
            contentHash = optStr(COL_CONTENT_HASH)
        )
    }

    companion object {
        private const val DATABASE_NAME = "textpad_recent.db"
        private const val DATABASE_VERSION = 1
        private const val TABLE_RECENT = "recent_files"
        private const val MAX_RECENT_ENTRIES = 50

        private const val COL_ID = "id"
        private const val COL_NAME = "name"
        private const val COL_IS_DIR = "is_directory"
        private const val COL_SIZE_BYTES = "size_bytes"
        private const val COL_MODIFIED_MS = "last_modified_ms"
        private const val COL_LOCAL_PATH = "local_path"
        private const val COL_CONTENT_URI = "content_uri"
        private const val COL_SOURCE_URI = "source_uri"
        private const val COL_MIME_TYPE = "mime_type"
        private const val COL_LOCATION_HINT = "location_hint"
        private const val COL_CONTENT_HASH = "content_hash"
        private const val COL_OPENED_AT_MS = "opened_at_ms"
    }
}
