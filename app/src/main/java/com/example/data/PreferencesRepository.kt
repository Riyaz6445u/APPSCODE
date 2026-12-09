package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.EditorSettings
import com.example.model.FileEntry
import com.example.model.SavedFileRef
import com.example.model.SortField
import com.example.model.SortOrder
import com.example.model.ThemeMode
import com.example.util.ExternalAppHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "textpad_prefs")

class PreferencesRepository(private val context: Context) {

    private val recentDb = RecentFilesDatabase(context)
    private val recentMutex = Mutex()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _recentFiles = MutableStateFlow<List<SavedFileRef>>(emptyList())

    private object Keys {
        val FONT_SIZE = floatPreferencesKey("editor_font_size")
        val WORD_WRAP = booleanPreferencesKey("editor_word_wrap")
        val AUTO_INDENT = booleanPreferencesKey("editor_auto_indent")
        val INDENT_SIZE = intPreferencesKey("editor_indent_size")
        val SHOW_LINE_NUMBERS = booleanPreferencesKey("editor_line_numbers")
        val AUTO_SAVE = booleanPreferencesKey("editor_auto_save")
        val BACKUP_BEFORE_SAVE = booleanPreferencesKey("editor_backup_before_save")
        val SHOW_HIDDEN_FILES = booleanPreferencesKey("browser_show_hidden_files")
        val THEME_MODE = intPreferencesKey("app_theme_mode")
        val SORT_FIELD = stringPreferencesKey("browser_sort_field")
        val SORT_ORDER = stringPreferencesKey("browser_sort_order")
        val SAF_TREE_URIS = stringSetPreferencesKey("saf_tree_uris")
        val SD_CARD_TREE_MAP_JSON = stringPreferencesKey("sd_card_tree_map_json")
        val RECENT_FILES_JSON = stringPreferencesKey("recent_files_json")
        val RECENT_DB_MIGRATED = booleanPreferencesKey("recent_db_migrated")
        val FAVORITES_JSON = stringPreferencesKey("favorites_json")
        val FIRST_PERMISSION_PROMPTED = booleanPreferencesKey("first_permission_prompted")
    }

    init {
        repoScope.launch {
            ensureRecentDbLoadedAndMigrated()
        }
    }

    private suspend fun ensureRecentDbLoadedAndMigrated() {
        recentMutex.withLock {
            val prefs = context.dataStore.data.first()
            val migrated = prefs[Keys.RECENT_DB_MIGRATED] ?: false
            if (!migrated) {
                val legacy = decodeFileRefs(prefs[Keys.RECENT_FILES_JSON])
                if (legacy.isNotEmpty()) {
                    recentDb.importLegacyIfEmpty(legacy)
                }
                context.dataStore.edit { it[Keys.RECENT_DB_MIGRATED] = true }
            }
            _recentFiles.value = recentDb.getAllRecents()
        }
    }

    val editorSettings: Flow<EditorSettings> = context.dataStore.data.map { prefs ->
        EditorSettings(
            fontSizeSp = prefs[Keys.FONT_SIZE] ?: 14f,
            wordWrap = prefs[Keys.WORD_WRAP] ?: true,
            autoIndent = prefs[Keys.AUTO_INDENT] ?: true,
            indentSize = (prefs[Keys.INDENT_SIZE] ?: 4).coerceIn(2, 8),
            showLineNumbers = prefs[Keys.SHOW_LINE_NUMBERS] ?: true,
            autoSave = prefs[Keys.AUTO_SAVE] ?: false,
            backupBeforeSave = prefs[Keys.BACKUP_BEFORE_SAVE] ?: false,
            showHiddenFiles = prefs[Keys.SHOW_HIDDEN_FILES] ?: false,
            themeMode = ThemeMode.fromValue(prefs[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.value)
        )
    }

    val sortPreferences: Flow<Pair<SortField, SortOrder>> = context.dataStore.data.map { prefs ->
        val field = runCatching {
            SortField.valueOf(prefs[Keys.SORT_FIELD] ?: SortField.NAME.name)
        }.getOrDefault(SortField.NAME)
        val order = runCatching {
            SortOrder.valueOf(prefs[Keys.SORT_ORDER] ?: SortOrder.ASCENDING.name)
        }.getOrDefault(SortOrder.ASCENDING)
        field to order
    }

    val recentFiles: Flow<List<SavedFileRef>> = _recentFiles.asStateFlow()

    val favoriteFiles: Flow<List<SavedFileRef>> = context.dataStore.data.map { prefs ->
        decodeFileRefs(prefs[Keys.FAVORITES_JSON])
    }

    val mountedSafTrees: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.SAF_TREE_URIS] ?: emptySet()
    }

    val sdCardTreeMap: Flow<Map<String, String>> = context.dataStore.data.map { prefs ->
        decodeStringMap(prefs[Keys.SD_CARD_TREE_MAP_JSON])
    }

    suspend fun getSdCardTreeMapSync(): Map<String, String> {
        val raw = context.dataStore.data.first()[Keys.SD_CARD_TREE_MAP_JSON]
        return decodeStringMap(raw)
    }

    suspend fun saveSdCardTreeUri(volumeKey: String, treeUriString: String) {
        context.dataStore.edit { prefs ->
            val map = decodeStringMap(prefs[Keys.SD_CARD_TREE_MAP_JSON]).toMutableMap()
            map[volumeKey] = treeUriString
            prefs[Keys.SD_CARD_TREE_MAP_JSON] = encodeStringMap(map)

            val set = (prefs[Keys.SAF_TREE_URIS] ?: emptySet()).toMutableSet()
            set.add(treeUriString)
            prefs[Keys.SAF_TREE_URIS] = set
        }
    }

    suspend fun removeSdCardTreeUri(volumeKey: String) {
        context.dataStore.edit { prefs ->
            val map = decodeStringMap(prefs[Keys.SD_CARD_TREE_MAP_JSON]).toMutableMap()
            val removed = map.remove(volumeKey)
            prefs[Keys.SD_CARD_TREE_MAP_JSON] = encodeStringMap(map)
            if (removed != null) {
                val set = (prefs[Keys.SAF_TREE_URIS] ?: emptySet()).toMutableSet()
                set.remove(removed)
                prefs[Keys.SAF_TREE_URIS] = set
            }
        }
    }

    suspend fun removeSdCardTreeUriByValue(treeUriString: String) {
        context.dataStore.edit { prefs ->
            val map = decodeStringMap(prefs[Keys.SD_CARD_TREE_MAP_JSON]).toMutableMap()
            val keysToRemove = map.entries.filter { it.value == treeUriString }.map { it.key }
            keysToRemove.forEach { map.remove(it) }
            prefs[Keys.SD_CARD_TREE_MAP_JSON] = encodeStringMap(map)

            val set = (prefs[Keys.SAF_TREE_URIS] ?: emptySet()).toMutableSet()
            set.remove(treeUriString)
            prefs[Keys.SAF_TREE_URIS] = set
        }
    }

    suspend fun getThemeModeSync(): ThemeMode {
        val value = context.dataStore.data.first()[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.value
        return ThemeMode.fromValue(value)
    }

    suspend fun wasFirstPermissionPrompted(): Boolean {
        return context.dataStore.data.first()[Keys.FIRST_PERMISSION_PROMPTED] ?: false
    }

    suspend fun markFirstPermissionPrompted() {
        context.dataStore.edit { it[Keys.FIRST_PERMISSION_PROMPTED] = true }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.value }
    }

    suspend fun setFontSize(sizeSp: Float) {
        context.dataStore.edit { it[Keys.FONT_SIZE] = sizeSp.coerceIn(8f, 32f) }
    }

    suspend fun setWordWrap(enabled: Boolean) {
        context.dataStore.edit { it[Keys.WORD_WRAP] = enabled }
    }

    suspend fun setAutoIndent(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_INDENT] = enabled }
    }

    suspend fun setIndentSize(size: Int) {
        context.dataStore.edit { it[Keys.INDENT_SIZE] = size.coerceIn(2, 8) }
    }

    suspend fun setShowLineNumbers(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_LINE_NUMBERS] = enabled }
    }

    suspend fun setAutoSave(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_SAVE] = enabled }
    }

    suspend fun setBackupBeforeSave(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BACKUP_BEFORE_SAVE] = enabled }
    }

    suspend fun setShowHiddenFiles(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_HIDDEN_FILES] = enabled }
    }

    suspend fun setSortPreferences(field: SortField, order: SortOrder) {
        context.dataStore.edit {
            it[Keys.SORT_FIELD] = field.name
            it[Keys.SORT_ORDER] = order.name
        }
    }

    suspend fun addRecentFile(ref: SavedFileRef) {
        withContext(Dispatchers.IO) {
            ensureRecentDbLoadedAndMigrated()
            recentMutex.withLock {
                val updated = recentDb.upsertRecent(ref)
                _recentFiles.value = updated
                val favorites = decodeFileRefs(context.dataStore.data.first()[Keys.FAVORITES_JSON])
                val protectedPaths = (updated.mapNotNull { it.localPath } + favorites.mapNotNull { it.localPath }).toSet()
                recentDb.pruneUnreferencedReceivedFiles(protectedPaths)
            }
        }
    }

    suspend fun recordFileOpened(entry: FileEntry) {
        if (entry.isDirectory || entry.isInsideArchive) return
        val resolvedMime = entry.mimeType ?: ExternalAppHelper.getAccurateMimeType(entry.name)
        val resolvedLocation = entry.displayLocationHint
            ?: entry.localPath?.let { File(it).parent }
            ?: entry.sourceUriString
            ?: entry.contentUri?.toString()
        val hasPersistentLocalCopy = entry.localPath != null && File(entry.localPath).exists()
        val ref = SavedFileRef(
            id = entry.id,
            name = entry.name,
            isDirectory = false,
            sizeBytes = entry.sizeBytes,
            lastModifiedMillis = entry.lastModifiedMillis,
            localPath = entry.localPath,
            // For received files copied to app-private storage, rely on localPath rather than expiring content:// URI
            contentUriString = if (hasPersistentLocalCopy && entry.sourceUriString != null) {
                null
            } else {
                entry.contentUri?.toString()
            },
            openedAtMillis = System.currentTimeMillis(),
            mimeType = resolvedMime,
            locationHint = resolvedLocation,
            sourceUriString = entry.sourceUriString ?: entry.contentUri?.toString(),
            contentHash = entry.contentHash
        )
        addRecentFile(ref)
    }

    suspend fun removeRecentFile(id: String) {
        withContext(Dispatchers.IO) {
            ensureRecentDbLoadedAndMigrated()
            recentMutex.withLock {
                val updated = recentDb.removeRecentById(id)
                _recentFiles.value = updated
                val favorites = decodeFileRefs(context.dataStore.data.first()[Keys.FAVORITES_JSON])
                val protectedPaths = (updated.mapNotNull { it.localPath } + favorites.mapNotNull { it.localPath }).toSet()
                recentDb.pruneUnreferencedReceivedFiles(protectedPaths)
            }
        }
    }

    suspend fun clearRecentFiles() {
        withContext(Dispatchers.IO) {
            recentMutex.withLock {
                recentDb.clearRecents()
                _recentFiles.value = emptyList()
                val favorites = decodeFileRefs(context.dataStore.data.first()[Keys.FAVORITES_JSON])
                val protectedPaths = favorites.mapNotNull { it.localPath }.toSet()
                recentDb.pruneUnreferencedReceivedFiles(protectedPaths)
            }
            context.dataStore.edit { prefs ->
                prefs[Keys.RECENT_FILES_JSON] = "[]"
                prefs[Keys.RECENT_DB_MIGRATED] = true
            }
        }
    }

    suspend fun toggleFavorite(entry: FileEntry): Boolean {
        var added = false
        context.dataStore.edit { prefs ->
            val current = decodeFileRefs(prefs[Keys.FAVORITES_JSON]).toMutableList()
            val existingIdx = current.indexOfFirst { it.id == entry.id }
            if (existingIdx >= 0) {
                current.removeAt(existingIdx)
                added = false
            } else {
                current.add(
                    0,
                    SavedFileRef(
                        id = entry.id,
                        name = entry.name,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.sizeBytes,
                        lastModifiedMillis = entry.lastModifiedMillis,
                        localPath = entry.localPath,
                        contentUriString = entry.contentUri?.toString(),
                        mimeType = entry.mimeType,
                        locationHint = entry.displayLocationHint,
                        sourceUriString = entry.sourceUriString,
                        contentHash = entry.contentHash
                    )
                )
                added = true
            }
            prefs[Keys.FAVORITES_JSON] = encodeFileRefs(current)
        }
        return added
    }

    suspend fun removeFavorite(id: String) {
        context.dataStore.edit { prefs ->
            val current = decodeFileRefs(prefs[Keys.FAVORITES_JSON]).toMutableList()
            current.removeAll { it.id == id }
            prefs[Keys.FAVORITES_JSON] = encodeFileRefs(current)
        }
    }

    private fun encodeFileRefs(items: List<SavedFileRef>): String {
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("name", item.name)
            obj.put("isDir", item.isDirectory)
            obj.put("size", item.sizeBytes)
            obj.put("mod", item.lastModifiedMillis)
            if (item.localPath != null) obj.put("path", item.localPath)
            if (item.contentUriString != null) obj.put("uri", item.contentUriString)
            if (item.sourceUriString != null) obj.put("srcUri", item.sourceUriString)
            if (item.mimeType != null) obj.put("mime", item.mimeType)
            if (item.locationHint != null) obj.put("loc", item.locationHint)
            if (item.contentHash != null) obj.put("hash", item.contentHash)
            obj.put("opened", item.openedAtMillis)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeFileRefs(json: String?): List<SavedFileRef> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val result = ArrayList<SavedFileRef>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    SavedFileRef(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        isDirectory = obj.optBoolean("isDir", false),
                        sizeBytes = obj.optLong("size", 0L),
                        lastModifiedMillis = obj.optLong("mod", 0L),
                        localPath = obj.optString("path").takeIf { it.isNotEmpty() },
                        contentUriString = obj.optString("uri").takeIf { it.isNotEmpty() },
                        openedAtMillis = obj.optLong("opened", 0L),
                        mimeType = obj.optString("mime").takeIf { it.isNotEmpty() },
                        locationHint = obj.optString("loc").takeIf { it.isNotEmpty() },
                        sourceUriString = obj.optString("srcUri").takeIf { it.isNotEmpty() },
                        contentHash = obj.optString("hash").takeIf { it.isNotEmpty() }
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }

    private fun encodeStringMap(map: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun decodeStringMap(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            val result = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.optString(key)
                if (key.isNotBlank() && value.isNotBlank()) {
                    result[key] = value
                }
            }
            result
        }.getOrDefault(emptyMap())
    }
}
