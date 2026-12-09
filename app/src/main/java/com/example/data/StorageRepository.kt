package com.example.data

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.example.archive.ArchiveBrowseEntry
import com.example.archive.ArchiveManager
import com.example.archive.ConflictAction
import com.example.archive.ConflictDecision
import com.example.model.BrowserLocation
import com.example.model.EditorDocument
import com.example.model.EditorLanguage
import com.example.model.ExternalSdCardInfo
import com.example.model.FileEntry
import com.example.model.FileProperties
import com.example.model.LineEnding
import com.example.model.StorageStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

sealed class LoadedDocument {
    data class EditableText(
        val document: EditorDocument,
        val content: String
    ) : LoadedDocument()

    data class LargeReadOnly(
        val document: EditorDocument,
        val lineIndex: LargeFileLineIndex
    ) : LoadedDocument()

    data class BinaryFile(
        val document: EditorDocument
    ) : LoadedDocument()
}

class StorageRepository(private val context: Context) {

    companion object {
        const val EDITABLE_SOFT_LIMIT_BYTES = 512 * 1024L // 512 KB
        const val EDITABLE_HARD_LIMIT_BYTES = 3 * 1024 * 1024L // 3 MB
        const val RECEIVED_FILES_DIR_NAME = "received_files"

        private val KNOWN_BINARY_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico", "heic", "avif",
            "mp3", "wav", "ogg", "flac", "aac", "m4a",
            "mp4", "mkv", "avi", "mov", "webm", "3gp",
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz",
            "apk", "aab", "dex", "so", "jar", "aar", "class", "o", "a",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "ttf", "otf", "woff", "woff2", "eot",
            "exe", "dll", "bin", "iso", "img", "db", "sqlite"
        )

        private val KNOWN_TEXT_EXTENSIONS = setOf(
            "txt", "text", "log", "md", "markdown", "json", "json5", "geojson",
            "xml", "xsd", "xsl", "svg", "html", "htm", "xhtml", "css", "scss", "less",
            "js", "mjs", "cjs", "ts", "jsx", "tsx", "py", "pyw", "pyi",
            "kt", "kts", "java", "c", "cpp", "cc", "h", "hpp", "cs", "go", "rs",
            "rb", "php", "pl", "swift", "dart", "scala", "groovy", "gradle",
            "sh", "bash", "zsh", "fish", "bat", "cmd", "ps1",
            "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env",
            "sql", "csv", "tsv", "gitignore", "dockerfile", "makefile", "cmake"
        )

        fun guessMimeTypeSafe(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext.isEmpty()) return "text/plain"
            return when (ext) {
                "json", "json5" -> "application/json"
                "xml", "xsd", "xsl" -> "application/xml"
                "html", "htm" -> "text/html"
                "css" -> "text/css"
                "js", "mjs", "ts" -> "application/javascript"
                "md", "markdown" -> "text/markdown"
                "kt", "kts", "java", "py", "sh", "yaml", "yml", "sql", "ini", "conf", "log" -> "text/plain"
                else -> runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
                    ?: "text/plain"
            }
        }

        fun toLocalFileEntry(file: File): FileEntry {
            val ext = if (file.isDirectory) "" else file.name.substringAfterLast('.', "").lowercase(Locale.US)
            val childCount = if (file.isDirectory) {
                runCatching { file.list()?.size?.toLong() ?: 0L }.getOrDefault(0L)
            } else {
                runCatching { file.length() }.getOrDefault(0L)
            }
            return FileEntry(
                id = file.absolutePath,
                name = file.name,
                isDirectory = file.isDirectory,
                sizeBytes = childCount,
                lastModifiedMillis = runCatching { file.lastModified() }.getOrDefault(0L),
                mimeType = if (file.isDirectory) null else guessMimeTypeSafe(file.name),
                extension = ext,
                isWritable = runCatching { file.canWrite() }.getOrDefault(false),
                localPath = file.absolutePath
            )
        }

        fun parseExternalStorageDocIdRelativePath(docId: String): Pair<String, String>? {
            val colonIdx = docId.indexOf(':')
            if (colonIdx <= 0) return null
            val volId = docId.substring(0, colonIdx)
            val relPath = docId.substring(colonIdx + 1)
            if (volId.equals("primary", ignoreCase = true) ||
                volId.contains('/') ||
                volId.contains("..")
            ) {
                return null
            }
            return volId to relPath
        }

        fun matchesSearchQuery(fileName: String, query: String): Boolean {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return true

            // Support glob wildcards like *.txt, report_*.pdf, *config*
            if (trimmed.contains('*') || trimmed.contains('?')) {
                if (trimmed == "*" || trimmed == "*.*") return true
                if (trimmed.startsWith("*.") && !trimmed.substring(2).contains('*') && !trimmed.substring(2).contains('?')) {
                    val extSuffix = trimmed.substring(1) // ".txt"
                    if (extSuffix == ".") return fileName.contains('.')
                    return fileName.endsWith(extSuffix, ignoreCase = true)
                }
                val regex = buildGlobRegex(trimmed)
                return regex.containsMatchIn(fileName)
            }

            // Extension query with leading dot, e.g. ".apk" or ".kt"
            if (trimmed.startsWith(".") && trimmed.length > 1) {
                return fileName.endsWith(trimmed, ignoreCase = true) ||
                    fileName.contains(trimmed, ignoreCase = true)
            }

            // Standard filename or partial-name match (also naturally matches extension chars like "apk", "kt")
            return fileName.contains(trimmed, ignoreCase = true)
        }

        private fun buildGlobRegex(glob: String): Regex {
            val sb = StringBuilder("^")
            var prevStar = false
            for (ch in glob) {
                when (ch) {
                    '*' -> {
                        if (!prevStar) {
                            sb.append(".*")
                            prevStar = true
                        }
                    }
                    '?' -> {
                        prevStar = false
                        sb.append('.')
                    }
                    else -> {
                        prevStar = false
                        sb.append(Regex.escape(ch.toString()))
                    }
                }
            }
            sb.append("$")
            return Regex(sb.toString(), RegexOption.IGNORE_CASE)
        }

        private val DEFERRED_SEARCH_DIRS = setOf(
            "android", ".thumbnails", "thumbnails", "cache", "code_cache"
        )

        private fun isSymlinkSafe(file: File): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
            }
            return runCatching {
                val canon = file.canonicalPath
                val parentCanon = file.parentFile?.canonicalPath
                if (parentCanon != null) {
                    canon != File(parentCanon, file.name).absolutePath
                } else {
                    false
                }
            }.getOrDefault(false)
        }

        /**
         * Iterative, cancellation-safe, symlink-safe directory search for files and folders.
         * Prioritizes user-facing directories over heavy app-cache trees (e.g. Android/data) so
         * results appear rapidly and search quotas are not exhausted by cache subdirectories.
         */
        suspend fun searchLocalTree(
            rootDir: File,
            query: String,
            showHiddenFiles: Boolean,
            maxResults: Int = 500,
            maxVisitedDirs: Int = 8000,
            locationLabelPrefix: String? = null,
            seenIds: MutableSet<String> = HashSet(128),
            existingResults: MutableList<FileEntry> = ArrayList(64),
            onPartialResults: (suspend (List<FileEntry>) -> Unit)? = null
        ): List<FileEntry> {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return emptyList()
            if (!runCatching { rootDir.exists() && rootDir.isDirectory && rootDir.canRead() }.getOrDefault(false)) {
                return existingResults
            }

            data class DirNode(val dir: File, val relPath: String)

            val rootPathNorm = rootDir.absolutePath.trimEnd(File.separatorChar)
            val alreadyInsideAndroid = rootPathNorm.endsWith("/Android", ignoreCase = true) ||
                rootPathNorm.contains("/Android/", ignoreCase = true)

            val visitedPaths = HashSet<String>(256)
            val primaryQueue = ArrayDeque<DirNode>()
            val deferredQueue = ArrayDeque<DirNode>()

            visitedPaths.add(rootPathNorm)
            primaryQueue.add(DirNode(rootDir, ""))

            var dirsVisited = 0
            var lastEmitTime = System.currentTimeMillis()
            var lastEmittedSize = existingResults.size

            while ((primaryQueue.isNotEmpty() || deferredQueue.isNotEmpty()) &&
                existingResults.size < maxResults &&
                dirsVisited < maxVisitedDirs
            ) {
                currentCoroutineContext().ensureActive()
                val node = if (primaryQueue.isNotEmpty()) primaryQueue.removeFirst() else deferredQueue.removeFirst()
                dirsVisited++

                val children = try {
                    node.dir.listFiles()
                } catch (_: Throwable) {
                    null
                } ?: continue
                val hintForDir = when {
                    locationLabelPrefix == null -> null
                    node.relPath.isEmpty() -> locationLabelPrefix
                    else -> "$locationLabelPrefix/${node.relPath}"
                }

                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    val childName = child.name.ifBlank { continue }
                    if (!showHiddenFiles && childName.startsWith(".")) continue

                    if (matchesSearchQuery(childName, trimmed)) {
                        val rawEntry = runCatching { toLocalFileEntry(child) }.getOrNull()
                        if (rawEntry != null && seenIds.add(rawEntry.id)) {
                            val entry = if (hintForDir != null) {
                                rawEntry.copy(displayLocationHint = hintForDir)
                            } else {
                                rawEntry
                            }
                            existingResults.add(entry)
                            val now = System.currentTimeMillis()
                            if (onPartialResults != null &&
                                (existingResults.size - lastEmittedSize >= 15 || now - lastEmitTime >= 100L)
                            ) {
                                lastEmittedSize = existingResults.size
                                lastEmitTime = now
                                onPartialResults(existingResults.toList())
                            }
                            if (existingResults.size >= maxResults) break
                        }
                    }

                    if (child.isDirectory) {
                        if (isSymlinkSafe(child)) continue
                        val absKey = child.absolutePath
                        if (visitedPaths.add(absKey)) {
                            val childRel = if (node.relPath.isEmpty()) childName else "${node.relPath}/$childName"
                            val lowerName = childName.lowercase(Locale.US)
                            val shouldDefer = !alreadyInsideAndroid &&
                                node.relPath.isEmpty() &&
                                lowerName in DEFERRED_SEARCH_DIRS
                            if (shouldDefer) {
                                deferredQueue.addLast(DirNode(child, childRel))
                            } else {
                                primaryQueue.addLast(DirNode(child, childRel))
                            }
                        }
                    }
                }
            }
            return existingResults
        }

        fun isRemovableExternalVolumeCandidate(
            isPrimary: Boolean,
            isRemovable: Boolean,
            isEmulated: Boolean,
            hasUuid: Boolean,
            state: String?
        ): Boolean {
            if (isPrimary) return false
            val mounted = state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
            if (!mounted) return false
            return isRemovable || (!isEmulated && hasUuid)
        }

        fun computeStorageStats(totalBytes: Long, availableBytes: Long): StorageStats {
            val safeTotal = totalBytes.coerceAtLeast(0L)
            val safeAvail = availableBytes.coerceIn(0L, safeTotal)
            val safeUsed = (safeTotal - safeAvail).coerceAtLeast(0L)
            return StorageStats(
                usedBytes = safeUsed,
                totalBytes = safeTotal,
                availableBytes = safeAvail
            )
        }

        fun extractStorageRootAndUuid(appSpecificPath: String): Pair<String, String?> {
            val rootPath = appSpecificPath.substringBefore("/Android/data/", appSpecificPath)
                .trimEnd('/')
                .ifBlank { appSpecificPath }
            val tail = rootPath.substringAfterLast('/')
            val uuid = tail.takeIf {
                it.isNotBlank() &&
                    !it.equals("0", ignoreCase = true) &&
                    !it.equals("emulated", ignoreCase = true) &&
                    !it.equals("sdcard0", ignoreCase = true)
            }
            return rootPath to uuid
        }
    }

    fun hasInternalStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val readGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val writeGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            readGranted && writeGranted
        }
    }

    @Suppress("DEPRECATION")
    fun getInternalStorageRoot(): BrowserLocation.LocalDirectory {
        val extDir = Environment.getExternalStorageDirectory()
        val path = extDir?.absolutePath ?: "/storage/emulated/0"
        return BrowserLocation.LocalDirectory(
            path = path,
            rootPath = path,
            rootTitle = path
        )
    }

    fun getStatsForPath(path: String): StorageStats {
        return runCatching {
            val stat = StatFs(path)
            computeStorageStats(stat.totalBytes, stat.availableBytes)
        }.getOrDefault(StorageStats())
    }

    @Suppress("DEPRECATION")
    fun getInternalStorageStats(): StorageStats {
        val path = Environment.getExternalStorageDirectory()?.path ?: "/storage/emulated/0"
        return getStatsForPath(path)
    }

    fun detectExternalSdCard(savedTreeMap: Map<String, String> = emptyMap()): ExternalSdCardInfo? {
        val storageManager = runCatching {
            context.getSystemService(StorageManager::class.java)
        }.getOrNull()
        val persistedPerms = runCatching { context.contentResolver.persistedUriPermissions }
            .getOrNull().orEmpty()
        val extDirs: List<File> = runCatching { context.getExternalFilesDirs(null) }
            .getOrNull()?.filterNotNull().orEmpty()
        val internalRoot = getInternalStorageRoot().rootPath

        // 1. Primary path: Android StorageManager.storageVolumes (works dynamically even when UUID changes)
        val volumes = runCatching { storageManager?.storageVolumes }.getOrNull().orEmpty()
        val volumeCandidates = volumes.filter { vol ->
            val volUuid = runCatching { vol.uuid }.getOrNull()
            isRemovableExternalVolumeCandidate(
                isPrimary = vol.isPrimary,
                isRemovable = vol.isRemovable,
                isEmulated = vol.isEmulated,
                hasUuid = !volUuid.isNullOrBlank(),
                state = vol.state
            )
        }.sortedWith(
            compareByDescending<StorageVolume> { it.isRemovable }
                .thenByDescending { !it.isEmulated }
                .thenByDescending {
                    val desc = runCatching { it.getDescription(context) }.getOrNull().orEmpty()
                    !desc.contains("usb", ignoreCase = true)
                }
        )

        for (volume in volumeCandidates) {
            return buildSdCardInfoFromVolume(
                volume = volume,
                extDirs = extDirs,
                savedTreeMap = savedTreeMap,
                persistedPerms = persistedPerms
            )
        }

        // 2. Android 10+ (API 29+) MediaStore external volume discovery fallback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val volNames = runCatching { MediaStore.getExternalVolumeNames(context) }.getOrNull().orEmpty()
            for (volName in volNames) {
                if (volName.equals(MediaStore.VOLUME_EXTERNAL_PRIMARY, ignoreCase = true) ||
                    volName.equals(MediaStore.VOLUME_EXTERNAL, ignoreCase = true)
                ) {
                    continue
                }
                val resolvedVol = runCatching {
                    storageManager?.getStorageVolume(MediaStore.Files.getContentUri(volName))
                }.getOrNull()
                if (resolvedVol != null && !resolvedVol.isPrimary) {
                    return buildSdCardInfoFromVolume(
                        volume = resolvedVol,
                        extDirs = extDirs,
                        savedTreeMap = savedTreeMap,
                        persistedPerms = persistedPerms,
                        fallbackUuid = volName
                    )
                }
                val matchingExtDir = extDirs.firstOrNull { dir ->
                    val path = dir.absolutePath
                    !path.startsWith(internalRoot) &&
                        path.contains(volName, ignoreCase = true) &&
                        isMountedState(runCatching { Environment.getExternalStorageState(dir) }.getOrNull())
                }
                val dirPath = matchingExtDir?.let { extractStorageRootAndUuid(it.absolutePath).first }
                    ?: "/storage/$volName"
                val stats = resolveSdStats(
                    dirPath = dirPath,
                    matchingAppDir = matchingExtDir,
                    uuid = volName,
                    treeUriStr = null
                )
                val treeMatch = findValidSafTreeUriForVolume(
                    volumeId = volName,
                    uuid = volName,
                    savedTreeMap = savedTreeMap,
                    persistedPerms = persistedPerms
                )
                val finalStats = if (stats.totalBytes > 0L) {
                    stats
                } else {
                    resolveSdStats(dirPath, matchingExtDir, volName, treeMatch?.first)
                }
                return ExternalSdCardInfo(
                    volumeId = volName,
                    label = "SD Card ($volName)",
                    uuid = volName,
                    directoryPath = dirPath,
                    stats = finalStats,
                    treeUriString = treeMatch?.first,
                    hasSafAccess = treeMatch != null,
                    isReadOnly = treeMatch?.second == false
                )
            }
        }

        // 3. Fallback via getExternalFilesDirs(null) for secondary non-emulated volumes
        for (appDir in extDirs) {
            val absPath = appDir.absolutePath
            if (absPath.startsWith(internalRoot) || absPath.startsWith("/storage/emulated/")) continue

            val mounted = runCatching { Environment.getExternalStorageState(appDir) }.getOrNull()
            if (!isMountedState(mounted)) continue

            val isRemovable = runCatching { Environment.isExternalStorageRemovable(appDir) }.getOrDefault(false)
            val isEmulated = runCatching { Environment.isExternalStorageEmulated(appDir) }.getOrDefault(true)
            if (!isRemovable && isEmulated) continue

            val (rootPath, uuid) = extractStorageRootAndUuid(absPath)
            val volumeId = uuid ?: rootPath
            val treeMatch = findValidSafTreeUriForVolume(
                volumeId = volumeId,
                uuid = uuid,
                savedTreeMap = savedTreeMap,
                persistedPerms = persistedPerms
            )
            val stats = resolveSdStats(
                dirPath = rootPath,
                matchingAppDir = appDir,
                uuid = uuid,
                treeUriStr = treeMatch?.first
            )
            return ExternalSdCardInfo(
                volumeId = volumeId,
                label = if (uuid != null) "SD Card ($uuid)" else "SD Card",
                uuid = uuid,
                directoryPath = rootPath,
                stats = stats,
                treeUriString = treeMatch?.first,
                hasSafAccess = treeMatch != null,
                isReadOnly = (mounted == Environment.MEDIA_MOUNTED_READ_ONLY) || (treeMatch?.second == false)
            )
        }

        // 4. Direct /storage scan fallback (e.g. when All Files Access is granted and HAL didn't report volume)
        val storageChildren = runCatching { File("/storage").listFiles() }.getOrNull().orEmpty()
        for (candidate in storageChildren) {
            if (!candidate.isDirectory) continue
            val name = candidate.name
            if (name.equals("emulated", ignoreCase = true) ||
                name.equals("self", ignoreCase = true) ||
                name.equals("enc_emulated", ignoreCase = true) ||
                name.equals("knox-emulated", ignoreCase = true)
            ) {
                continue
            }
            if (candidate.absolutePath == internalRoot) continue
            val mounted = runCatching { Environment.getExternalStorageState(candidate) }.getOrNull()
            if (!isMountedState(mounted)) continue
            val isEmulated = runCatching { Environment.isExternalStorageEmulated(candidate) }.getOrDefault(false)
            if (isEmulated) continue
            val stats = getStatsForPath(candidate.absolutePath)
            if (stats.totalBytes <= 0L) continue

            val treeMatch = findValidSafTreeUriForVolume(
                volumeId = name,
                uuid = name,
                savedTreeMap = savedTreeMap,
                persistedPerms = persistedPerms
            )
            return ExternalSdCardInfo(
                volumeId = name,
                label = "SD Card ($name)",
                uuid = name,
                directoryPath = candidate.absolutePath,
                stats = stats,
                treeUriString = treeMatch?.first,
                hasSafAccess = treeMatch != null,
                isReadOnly = (mounted == Environment.MEDIA_MOUNTED_READ_ONLY) || (treeMatch?.second == false)
            )
        }

        return null
    }

    private fun isMountedState(state: String?): Boolean {
        return state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
    }

    private fun buildSdCardInfoFromVolume(
        volume: StorageVolume,
        extDirs: List<File>,
        savedTreeMap: Map<String, String>,
        persistedPerms: List<android.content.UriPermission>,
        fallbackUuid: String? = null
    ): ExternalSdCardInfo {
        val uuid = runCatching { volume.uuid }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackUuid
        val label = runCatching { volume.getDescription(context) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "SD Card"
        val dirPath = resolveVolumeDirectoryPath(volume, uuid, extDirs)
        val matchingAppDir = findMatchingAppDir(extDirs, uuid, dirPath)
        val volumeId = uuid ?: dirPath ?: label
        val treeMatch = findValidSafTreeUriForVolume(
            volumeId = volumeId,
            uuid = uuid,
            savedTreeMap = savedTreeMap,
            persistedPerms = persistedPerms
        )
        val stats = resolveSdStats(
            dirPath = dirPath,
            matchingAppDir = matchingAppDir,
            uuid = uuid,
            treeUriStr = treeMatch?.first
        )
        val isVolumeReadOnly = volume.state == Environment.MEDIA_MOUNTED_READ_ONLY
        return ExternalSdCardInfo(
            volumeId = volumeId,
            label = label,
            uuid = uuid,
            directoryPath = dirPath,
            stats = stats,
            treeUriString = treeMatch?.first,
            hasSafAccess = treeMatch != null,
            isReadOnly = isVolumeReadOnly || (treeMatch?.second == false)
        )
    }

    private fun findMatchingAppDir(extDirs: List<File>, uuid: String?, dirPath: String?): File? {
        val internalRoot = getInternalStorageRoot().rootPath
        for (file in extDirs) {
            val abs = file.absolutePath
            if (abs.startsWith(internalRoot) || abs.startsWith("/storage/emulated/")) continue
            if (uuid != null && abs.contains(uuid, ignoreCase = true)) return file
            if (dirPath != null && abs.startsWith(dirPath)) return file
        }
        return extDirs.drop(1).firstOrNull {
            !it.absolutePath.startsWith(internalRoot) && !it.absolutePath.startsWith("/storage/emulated/")
        }
    }

    private fun resolveSdStats(
        dirPath: String?,
        matchingAppDir: File?,
        uuid: String?,
        treeUriStr: String?
    ): StorageStats {
        // Prefer app-specific external files dir first because it works on Android 10+ even without MANAGE_EXTERNAL_STORAGE
        if (matchingAppDir != null) {
            val appStats = getStatsForPath(matchingAppDir.absolutePath)
            if (appStats.totalBytes > 0L) return appStats
        }
        if (dirPath != null) {
            val directStats = getStatsForPath(dirPath)
            if (directStats.totalBytes > 0L) return directStats
        }
        if (!uuid.isNullOrBlank()) {
            for (candidate in listOf("/storage/$uuid", "/mnt/media_rw/$uuid")) {
                val s = getStatsForPath(candidate)
                if (s.totalBytes > 0L) return s
            }
        }
        if (treeUriStr != null) {
            val safStats = getStatsFromSafTree(treeUriStr)
            if (safStats.totalBytes > 0L) return safStats
        }
        return StorageStats()
    }

    private fun getStatsFromSafTree(treeUriStr: String): StorageStats {
        return runCatching {
            val treeUri = Uri.parse(treeUriStr)
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            context.contentResolver.openFileDescriptor(docUri, "r")?.use { pfd ->
                val vfs = Os.fstatvfs(pfd.fileDescriptor)
                val blockSize = vfs.f_frsize.takeIf { it > 0L } ?: vfs.f_bsize
                val total = vfs.f_blocks * blockSize
                val avail = vfs.f_bavail * blockSize
                computeStorageStats(total, avail)
            } ?: StorageStats()
        }.getOrDefault(StorageStats())
    }

    private fun resolveVolumeDirectoryPath(
        volume: StorageVolume,
        uuid: String?,
        extDirs: List<File>
    ): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dir = runCatching { volume.directory }.getOrNull()
            if (dir != null && dir.path.isNotBlank()) return dir.absolutePath
        }
        if (!uuid.isNullOrBlank()) {
            val direct = File("/storage/$uuid")
            if (direct.exists()) return direct.absolutePath
        }
        val matchingAppDir = findMatchingAppDir(extDirs, uuid, null)
        if (matchingAppDir != null) {
            return extractStorageRootAndUuid(matchingAppDir.absolutePath).first
        }
        if (!uuid.isNullOrBlank()) {
            return "/storage/$uuid"
        }
        return null
    }

    /**
     * Returns (treeUriString, isWritableGrant) if a persisted SAF grant exists and is still readable.
     */
    private fun findValidSafTreeUriForVolume(
        volumeId: String,
        uuid: String?,
        savedTreeMap: Map<String, String>,
        persistedPerms: List<android.content.UriPermission>
    ): Pair<String, Boolean>? {
        val mapped = savedTreeMap[volumeId]
            ?: uuid?.let { targetUuid ->
                savedTreeMap.entries.firstOrNull { (_, uriStr) ->
                    val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return@firstOrNull false
                    val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                    docId != null && docId.startsWith("$targetUuid:", ignoreCase = true)
                }?.value
            }

        if (mapped != null) {
            val matchingPerm = persistedPerms.firstOrNull { it.uri.toString() == mapped && it.isReadPermission }
            if (matchingPerm != null && isTreeDocumentReadable(matchingPerm.uri)) {
                return mapped to matchingPerm.isWritePermission
            }
        }

        // Prefer root-level grant ("UUID:") over subfolder grant if multiple persisted permissions exist
        val sortedPerms = persistedPerms.sortedBy { perm ->
            val docId = runCatching { DocumentsContract.getTreeDocumentId(perm.uri) }.getOrNull().orEmpty()
            val afterColon = docId.substringAfter(':', "")
            if (afterColon.isEmpty()) 0 else 1
        }
        for (perm in sortedPerms) {
            if (!perm.isReadPermission) continue
            val uri = perm.uri
            val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: continue
            if (docId.startsWith("primary:", ignoreCase = true)) continue
            val matchesUuid = uuid != null && docId.startsWith("$uuid:", ignoreCase = true)
            if (matchesUuid || uuid == null) {
                if (isTreeDocumentReadable(uri)) {
                    return uri.toString() to perm.isWritePermission
                }
            }
        }
        return null
    }

    fun isPersistedTreeUriAccessible(
        treeUriString: String,
        persistedPerms: List<android.content.UriPermission> = runCatching {
            context.contentResolver.persistedUriPermissions
        }.getOrNull().orEmpty()
    ): Boolean {
        val uri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return false
        val hasPerm = persistedPerms.any { it.uri == uri && it.isReadPermission }
        if (!hasPerm) return false
        return isTreeDocumentReadable(uri)
    }

    private fun isTreeDocumentReadable(treeUri: Uri): Boolean {
        val docReadable = runCatching {
            val doc = DocumentFile.fromTreeUri(context, treeUri)
            doc != null && doc.exists() && doc.canRead()
        }.getOrDefault(false)
        if (docReadable) return true

        // Fallback: query root children cursor directly in case DocumentFile.canRead() is conservative on some OEMs
        return runCatching {
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { true } ?: false
        }.getOrDefault(false)
    }

    fun createSdCardRootLocation(sdCard: ExternalSdCardInfo): BrowserLocation.SafDirectory? {
        val treeUriStr = sdCard.treeUriString ?: return null
        val treeUri = runCatching { Uri.parse(treeUriStr) }.getOrNull() ?: return null
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        return BrowserLocation.SafDirectory(
            uriString = rootDocUri.toString(),
            treeUriString = treeUriStr,
            folderName = sdCard.label,
            pathSegments = listOf(sdCard.label),
            rootLabel = sdCard.label,
            parentUriStack = emptyList()
        )
    }

    @Suppress("DEPRECATION")
    fun createOpenSdCardTreeIntent(sdCard: ExternalSdCardInfo?): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val storageManager = runCatching {
                context.getSystemService(StorageManager::class.java)
            }.getOrNull()
            val volumes = runCatching { storageManager?.storageVolumes }.getOrNull().orEmpty()
            val targetVolume = volumes.firstOrNull { vol ->
                val volUuid = runCatching { vol.uuid }.getOrNull()
                isRemovableExternalVolumeCandidate(
                    isPrimary = vol.isPrimary,
                    isRemovable = vol.isRemovable,
                    isEmulated = vol.isEmulated,
                    hasUuid = !volUuid.isNullOrBlank(),
                    state = vol.state
                ) && (sdCard?.uuid == null || volUuid.equals(sdCard.uuid, ignoreCase = true))
            }
            if (targetVolume != null) {
                val intent = runCatching { targetVolume.createOpenDocumentTreeIntent() }.getOrNull()
                if (intent != null) {
                    intent.addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                    )
                    return intent
                }
            }
        }
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !sdCard?.uuid.isNullOrBlank()) {
                runCatching {
                    val rootUri = DocumentsContract.buildRootUri(
                        "com.android.externalstorage.documents",
                        sdCard?.uuid
                    )
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, rootUri)
                }
            }
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
    }

    suspend fun listDirectory(location: BrowserLocation): Result<List<FileEntry>> =
        withContext(Dispatchers.IO) {
            try {
                val list = when (location) {
                    is BrowserLocation.LocalDirectory -> listLocalDirectory(File(location.path))
                    is BrowserLocation.SafDirectory -> listSafDirectory(
                        dirUri = Uri.parse(location.uriString),
                        treeUri = Uri.parse(location.treeUriString)
                    )
                    is BrowserLocation.ArchiveDirectory -> listArchiveLocation(location)
                }
                Result.success(list)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    private suspend fun listArchiveLocation(location: BrowserLocation.ArchiveDirectory): List<FileEntry> {
        val archiveFile = File(location.cachedArchivePath)
        if (!archiveFile.exists()) {
            throw IllegalStateException("Archive file is no longer available")
        }
        val listing = ArchiveManager.listArchiveDirectory(
            archiveFile = archiveFile,
            displayName = location.archiveEntry.name,
            innerPath = location.innerPath,
            password = location.password
        ).getOrThrow()

        return listing.entries.map { item ->
            mapArchiveBrowseEntryToFileEntry(item, location)
        }
    }

    private fun mapArchiveBrowseEntryToFileEntry(
        item: ArchiveBrowseEntry,
        location: BrowserLocation.ArchiveDirectory,
        locationHint: String? = null
    ): FileEntry {
        val ext = if (item.isDirectory) "" else item.name.substringAfterLast('.', "").lowercase(Locale.US)
        return FileEntry(
            id = "archive://${location.cachedArchivePath}#${item.entryPath}",
            name = item.name,
            isDirectory = item.isDirectory,
            sizeBytes = item.sizeBytes,
            lastModifiedMillis = item.lastModifiedMillis,
            mimeType = if (item.isDirectory) null else guessMimeTypeSafe(item.name),
            extension = ext,
            isWritable = location.isZipWritable,
            displayLocationHint = locationHint,
            archivePath = location.cachedArchivePath,
            archiveEntryPath = item.entryPath,
            archiveDisplayName = location.archiveEntry.name,
            archiveSourceUri = location.archiveEntry.contentUri,
            archivePassword = location.password,
            isArchiveWritable = location.isZipWritable
        )
    }

    private fun listLocalDirectory(dir: File): List<FileEntry> {
        if (!dir.exists() || !dir.isDirectory) {
            throw IllegalStateException("Directory does not exist")
        }
        val files = dir.listFiles() ?: throw IllegalStateException("Internal storage permission required")
        return files.map { file -> toLocalFileEntry(file) }
    }

    suspend fun searchAllStorages(
        internalRoot: BrowserLocation.LocalDirectory,
        sdCardRoot: BrowserLocation.SafDirectory?,
        currentLocation: BrowserLocation?,
        query: String,
        showHiddenFiles: Boolean,
        maxResults: Int = 500,
        maxVisitedDirs: Int = 8000,
        onPartialResults: (suspend (List<FileEntry>) -> Unit)? = null
    ): Result<List<FileEntry>> = withContext(Dispatchers.IO) {
        try {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext Result.success(emptyList())

            // When browsing inside an archive, search all entries inside that archive directly
            if (currentLocation is BrowserLocation.ArchiveDirectory) {
                val archiveFile = File(currentLocation.cachedArchivePath)
                if (!archiveFile.exists()) {
                    return@withContext Result.failure(IllegalStateException("Archive is unavailable"))
                }
                val matches = ArchiveManager.searchArchiveEntries(
                    archiveFile = archiveFile,
                    displayName = currentLocation.archiveEntry.name,
                    query = trimmed,
                    showHiddenFiles = showHiddenFiles,
                    password = currentLocation.password,
                    matcher = ::matchesSearchQuery
                ).getOrThrow()

                val entries = matches.take(maxResults).map { item ->
                    val parentFolder = item.entryPath.substringBeforeLast('/', "")
                    val hint = if (parentFolder.isEmpty()) {
                        currentLocation.archiveEntry.name
                    } else {
                        "${currentLocation.archiveEntry.name}/$parentFolder"
                    }
                    mapArchiveBrowseEntryToFileEntry(item, currentLocation, hint)
                }
                return@withContext Result.success(entries)
            }

            val hasInternalPerm = hasInternalStoragePermission()
            val hasSdSaf = sdCardRoot != null && isPersistedTreeUriAccessible(sdCardRoot.treeUriString)

            if (!hasInternalPerm && !hasSdSaf) {
                return@withContext Result.failure(
                    SecurityException("Grant Internal Storage or SD Card permission to search files")
                )
            }

            val results = ArrayList<FileEntry>(64)
            val seenIds = HashSet<String>(128)

            // 1. Prioritize the active location first so matches in the current folder appear rapidly
            if (currentLocation is BrowserLocation.SafDirectory && hasSdSaf) {
                searchSafTree(
                    startLocation = currentLocation,
                    query = trimmed,
                    showHiddenFiles = showHiddenFiles,
                    maxResults = maxResults,
                    maxVisitedDirs = maxVisitedDirs / 2,
                    seenIds = seenIds,
                    existingResults = results,
                    onPartialResults = onPartialResults
                )
            } else if (currentLocation is BrowserLocation.LocalDirectory &&
                hasInternalPerm &&
                currentLocation.path != internalRoot.path
            ) {
                searchLocalTree(
                    rootDir = File(currentLocation.path),
                    query = trimmed,
                    showHiddenFiles = showHiddenFiles,
                    maxResults = maxResults,
                    maxVisitedDirs = maxVisitedDirs / 2,
                    locationLabelPrefix = "Internal/${currentLocation.path.removePrefix(internalRoot.rootPath).trimStart('/')}"
                        .trimEnd('/'),
                    seenIds = seenIds,
                    existingResults = results,
                    onPartialResults = onPartialResults
                )
            }

            // 2. Search full Internal Storage
            if (hasInternalPerm && results.size < maxResults) {
                searchLocalTree(
                    rootDir = File(internalRoot.rootPath),
                    query = trimmed,
                    showHiddenFiles = showHiddenFiles,
                    maxResults = maxResults,
                    maxVisitedDirs = maxVisitedDirs,
                    locationLabelPrefix = "Internal",
                    seenIds = seenIds,
                    existingResults = results,
                    onPartialResults = onPartialResults
                )
            }

            // 3. Search full External SD Card (if mounted and granted)
            if (hasSdSaf && sdCardRoot != null && results.size < maxResults) {
                searchSafTree(
                    startLocation = sdCardRoot,
                    query = trimmed,
                    showHiddenFiles = showHiddenFiles,
                    maxResults = maxResults,
                    maxVisitedDirs = maxVisitedDirs,
                    seenIds = seenIds,
                    existingResults = results,
                    onPartialResults = onPartialResults
                )
            }

            Result.success(results)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun searchSafTree(
        startLocation: BrowserLocation.SafDirectory,
        query: String,
        showHiddenFiles: Boolean,
        maxResults: Int,
        maxVisitedDirs: Int,
        seenIds: MutableSet<String>,
        existingResults: MutableList<FileEntry>,
        onPartialResults: (suspend (List<FileEntry>) -> Unit)?
    ) {
        val treeUri = runCatching { Uri.parse(startLocation.treeUriString) }.getOrNull() ?: return
        val startUri = runCatching { Uri.parse(startLocation.uriString) }.getOrNull() ?: return

        data class SafNode(
            val uri: Uri,
            val segments: List<String>,
            val parentStack: List<Pair<String, String>>
        )

        val visitedDocIds = HashSet<String>(128)
        val queue = ArrayDeque<SafNode>()
        val startDocId = resolveSafDocumentId(startUri, treeUri)
        visitedDocIds.add(startDocId)
        queue.add(SafNode(startUri, startLocation.pathSegments, startLocation.parentUriStack))

        var dirsVisited = 0
        var lastEmitTime = System.currentTimeMillis()
        var lastEmittedSize = existingResults.size

        while (queue.isNotEmpty() && existingResults.size < maxResults && dirsVisited < maxVisitedDirs) {
            currentCoroutineContext().ensureActive()
            val node = queue.removeFirst()
            dirsVisited++

            val children = runCatching {
                listSafDirectory(node.uri, treeUri, includeDirChildCounts = false)
            }.getOrNull() ?: continue
            val currentFolderHint = node.segments.joinToString("/")

            for (child in children) {
                currentCoroutineContext().ensureActive()
                val childName = child.name.ifBlank { continue }
                if (!showHiddenFiles && childName.startsWith(".")) continue

                val childSegments = node.segments + childName
                val childParentStack = node.parentStack + (node.uri.toString() to (node.segments.lastOrNull() ?: startLocation.rootLabel))
                val childDocId = if (child.isDirectory && child.contentUri != null) {
                    runCatching { resolveSafDocumentId(child.contentUri, treeUri) }.getOrNull()
                } else {
                    null
                }

                if (matchesSearchQuery(childName, query) && seenIds.add(child.id)) {
                    val resolvedCount = if (child.isDirectory && childDocId != null) {
                        countSafDirectoryChildren(treeUri, childDocId)
                    } else {
                        child.sizeBytes
                    }
                    val enriched = child.copy(
                        sizeBytes = resolvedCount,
                        displayLocationHint = currentFolderHint,
                        safPathSegments = if (child.isDirectory) childSegments else null,
                        safParentStack = if (child.isDirectory) childParentStack else null
                    )
                    existingResults.add(enriched)
                    val now = System.currentTimeMillis()
                    if (onPartialResults != null &&
                        (existingResults.size - lastEmittedSize >= 20 || now - lastEmitTime >= 120L)
                    ) {
                        lastEmittedSize = existingResults.size
                        lastEmitTime = now
                        onPartialResults(existingResults.toList())
                    }
                    if (existingResults.size >= maxResults) break
                }

                if (childDocId != null && visitedDocIds.add(childDocId)) {
                    queue.addLast(SafNode(child.contentUri!!, childSegments, childParentStack))
                }
            }
        }
    }

    fun matchesSearchQuery(fileName: String, query: String): Boolean {
        return Companion.matchesSearchQuery(fileName, query)
    }

    private fun resolveSafDocumentId(dirUri: Uri, treeUri: Uri): String {
        return when {
            DocumentsContract.isDocumentUri(context, dirUri) -> DocumentsContract.getDocumentId(dirUri)
            DocumentsContract.isTreeUri(dirUri) -> DocumentsContract.getTreeDocumentId(dirUri)
            else -> DocumentsContract.getTreeDocumentId(treeUri)
        }
    }

    private fun countSafDirectoryChildren(treeUri: Uri, childDocId: String): Long {
        parseExternalStorageDocIdRelativePath(childDocId)?.let { (volId, relPath) ->
            val directDir = if (relPath.isEmpty()) {
                File("/storage/$volId")
            } else {
                File("/storage/$volId", relPath)
            }
            val listed = runCatching {
                if (directDir.isDirectory) directDir.list() else null
            }.getOrNull()
            if (listed != null) {
                return listed.size.toLong()
            }
        }

        val cursorCount = runCatching {
            val subChildrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, childDocId)
            context.contentResolver.query(
                subChildrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { cursor ->
                val rawCount = cursor.count
                if (rawCount >= 0) {
                    rawCount.toLong()
                } else {
                    var n = 0L
                    while (cursor.moveToNext()) n++
                    n
                }
            }
        }.getOrNull()
        if (cursorCount != null) return cursorCount

        return runCatching {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
            DocumentFile.fromTreeUri(context, docUri)?.listFiles()?.size?.toLong() ?: 0L
        }.getOrDefault(0L)
    }

    internal fun listSafDirectory(
        dirUri: Uri,
        treeUri: Uri,
        includeDirChildCounts: Boolean = true
    ): List<FileEntry> {
        val docId = resolveSafDocumentId(dirUri, treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS
        )

        val entries = ArrayList<FileEntry>()
        val resolver = context.contentResolver
        try {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)

                while (cursor.moveToNext()) {
                    val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "Unnamed" else "Unnamed"
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = when {
                        isDir && includeDirChildCounts -> countSafDirectoryChildren(treeUri, childId)
                        isDir -> 0L
                        sizeIdx >= 0 && !cursor.isNull(sizeIdx) -> cursor.getLong(sizeIdx)
                        else -> 0L
                    }
                    val modified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    val flags = if (flagsIdx >= 0 && !cursor.isNull(flagsIdx)) cursor.getInt(flagsIdx) else 0
                    val writableFlags = DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                        DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                        DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                    val writable = (flags and writableFlags) != 0
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.US)

                    entries.add(
                        FileEntry(
                            id = childUri.toString(),
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = size,
                            lastModifiedMillis = modified,
                            mimeType = if (isDir) null else (mime ?: guessMimeTypeSafe(name)),
                            extension = ext,
                            isWritable = writable,
                            contentUri = childUri,
                            parentTreeUri = treeUri
                        )
                    )
                }
                return entries
            }
        } catch (_: Exception) {
            // Fall through to DocumentFile
        }

        val normalizedDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val docDir = DocumentFile.fromTreeUri(context, normalizedDirUri)
            ?: DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("Unable to access SD Card folder")
        return docDir.listFiles().map { doc ->
            val name = doc.name ?: "Unnamed"
            val isDir = doc.isDirectory
            val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.US)
            val countOrSize = if (isDir) {
                if (includeDirChildCounts) {
                    runCatching { doc.listFiles().size.toLong() }.getOrDefault(0L)
                } else {
                    0L
                }
            } else {
                doc.length()
            }
            FileEntry(
                id = doc.uri.toString(),
                name = name,
                isDirectory = isDir,
                sizeBytes = countOrSize,
                lastModifiedMillis = doc.lastModified(),
                mimeType = if (isDir) null else (doc.type ?: guessMimeTypeSafe(name)),
                extension = ext,
                isWritable = doc.canWrite(),
                contentUri = doc.uri,
                parentTreeUri = treeUri
            )
        }
    }

    private fun findSafChildByName(parentDirUri: Uri, treeUri: Uri, targetName: String): FileEntry? {
        return runCatching {
            listSafDirectory(parentDirUri, treeUri, includeDirChildCounts = false).firstOrNull {
                it.name.equals(targetName, ignoreCase = false)
            }
        }.getOrNull()
    }

    private fun resolveUniqueSafName(
        parentDirUri: Uri,
        treeUri: Uri,
        originalName: String,
        isDirectory: Boolean
    ): String {
        val existingNames = runCatching {
            listSafDirectory(parentDirUri, treeUri, includeDirChildCounts = false).map { it.name }.toHashSet()
        }.getOrDefault(emptySet())
        if (originalName !in existingNames) return originalName

        val dotIndex = if (isDirectory) -1 else originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val suffix = if (dotIndex > 0) originalName.substring(dotIndex) else ""

        var counter = 1
        var candidate = "$base ($counter)$suffix"
        while (candidate in existingNames) {
            counter++
            candidate = "$base ($counter)$suffix"
        }
        return candidate
    }

    suspend fun createTextFile(
        location: BrowserLocation,
        fileName: String
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = fileName.trim()
            require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains('\\')) {
                "Invalid file name"
            }
            when (location) {
                is BrowserLocation.LocalDirectory -> {
                    val target = File(location.path, cleanName)
                    if (target.exists()) throw IllegalStateException("File already exists")
                    if (!target.createNewFile()) throw IllegalStateException("Could not create file")
                    val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                    FileEntry(
                        id = target.absolutePath,
                        name = target.name,
                        isDirectory = false,
                        sizeBytes = 0L,
                        lastModifiedMillis = target.lastModified(),
                        mimeType = guessMimeType(cleanName),
                        extension = ext,
                        isWritable = target.canWrite(),
                        localPath = target.absolutePath
                    )
                }

                is BrowserLocation.SafDirectory -> {
                    val parentUri = Uri.parse(location.uriString)
                    val treeUri = Uri.parse(location.treeUriString)
                    if (findSafChildByName(parentUri, treeUri, cleanName) != null) {
                        throw IllegalStateException("File already exists")
                    }
                    val mime = guessMimeType(cleanName)
                    val createdUri = DocumentsContract.createDocument(
                        context.contentResolver,
                        parentUri,
                        mime,
                        cleanName
                    ) ?: throw IllegalStateException("Could not create file on SD Card")
                    val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                    FileEntry(
                        id = createdUri.toString(),
                        name = cleanName,
                        isDirectory = false,
                        sizeBytes = 0L,
                        lastModifiedMillis = System.currentTimeMillis(),
                        mimeType = mime,
                        extension = ext,
                        isWritable = true,
                        contentUri = createdUri,
                        parentTreeUri = treeUri
                    )
                }
                is BrowserLocation.ArchiveDirectory -> {
                    throw IllegalStateException("Extract files or copy to storage to create new files outside the archive.")
                }
            }
        }
    }

    suspend fun createFolder(
        location: BrowserLocation,
        folderName: String
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = folderName.trim()
            require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains('\\')) {
                "Invalid folder name"
            }
            when (location) {
                is BrowserLocation.LocalDirectory -> {
                    val target = File(location.path, cleanName)
                    if (target.exists()) throw IllegalStateException("Folder already exists")
                    if (!target.mkdir()) throw IllegalStateException("Could not create folder")
                    toLocalFileEntry(target)
                }

                is BrowserLocation.SafDirectory -> {
                    val parentUri = Uri.parse(location.uriString)
                    val treeUri = Uri.parse(location.treeUriString)
                    if (findSafChildByName(parentUri, treeUri, cleanName) != null) {
                        throw IllegalStateException("Folder already exists")
                    }
                    val createdUri = DocumentsContract.createDocument(
                        context.contentResolver,
                        parentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        cleanName
                    ) ?: throw IllegalStateException("Could not create folder on SD Card")
                    FileEntry(
                        id = createdUri.toString(),
                        name = cleanName,
                        isDirectory = true,
                        sizeBytes = 0L,
                        lastModifiedMillis = System.currentTimeMillis(),
                        mimeType = null,
                        extension = "",
                        isWritable = true,
                        contentUri = createdUri,
                        parentTreeUri = treeUri
                    )
                }

                is BrowserLocation.ArchiveDirectory -> {
                    throw IllegalStateException("Cannot create folders directly inside an archive view.")
                }
            }
        }
    }

    suspend fun renameEntry(entry: FileEntry, newName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanName = newName.trim()
                require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains('\\')) {
                    "Invalid name"
                }
                if (entry.localPath != null) {
                    val src = File(entry.localPath)
                    val dst = File(src.parentFile, cleanName)
                    if (dst.exists()) throw IllegalStateException("A file with that name already exists")
                    if (!src.renameTo(dst)) throw IllegalStateException("Rename failed")
                } else if (entry.contentUri != null) {
                    DocumentsContract.renameDocument(
                        context.contentResolver,
                        entry.contentUri,
                        cleanName
                    ) ?: throw IllegalStateException("Rename failed on SD Card")
                } else {
                    throw IllegalStateException("Unsupported file target")
                }
                Unit
            }
        }

    suspend fun deleteEntry(entry: FileEntry): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (entry.localPath != null) {
                    val file = File(entry.localPath)
                    val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                    if (!deleted) throw IllegalStateException("Delete failed")
                } else if (entry.contentUri != null) {
                    val deleted = runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, entry.contentUri)
                    }.getOrDefault(false) || runCatching {
                        DocumentFile.fromSingleUri(context, entry.contentUri)?.delete() ?: false
                    }.getOrDefault(false)
                    if (!deleted) throw IllegalStateException("Delete failed on SD Card")
                } else {
                    throw IllegalStateException("Unsupported file target")
                }
                Unit
            }
        }

    suspend fun copyOrMoveEntry(
        entry: FileEntry,
        destinationLocation: BrowserLocation,
        move: Boolean
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        try {
            val resultEntry = when (destinationLocation) {
                is BrowserLocation.LocalDirectory -> copyOrMoveToLocal(entry, destinationLocation, move)
                is BrowserLocation.SafDirectory -> copyOrMoveToSaf(entry, destinationLocation, move)
                is BrowserLocation.ArchiveDirectory -> {
                    throw IllegalStateException("Navigate to a storage folder to paste or extract files.")
                }
            }
            Result.success(resultEntry)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun copyOrMoveToLocal(
        entry: FileEntry,
        localDest: BrowserLocation.LocalDirectory,
        move: Boolean
    ): FileEntry {
        val destDir = File(localDest.path)
        if (!destDir.exists() || !destDir.isDirectory) {
            throw IllegalStateException("Destination folder does not exist")
        }

        val destFile: File = when {
            entry.localPath != null -> {
                val src = File(entry.localPath)
                if (!src.exists()) throw IllegalStateException("Source no longer exists")
                val srcCanonical = src.canonicalPath
                val destDirCanonical = destDir.canonicalPath
                if (src.isDirectory &&
                    (destDirCanonical == srcCanonical ||
                        destDirCanonical.startsWith(srcCanonical + File.separator))
                ) {
                    throw IllegalStateException("Cannot place a folder inside itself")
                }

                if (move) {
                    if (src.parentFile?.canonicalPath == destDirCanonical) {
                        throw IllegalStateException("Already in this folder")
                    }
                    val target = File(destDir, src.name)
                    if (target.exists()) {
                        throw IllegalStateException("\"${src.name}\" already exists in destination")
                    }
                    if (!src.renameTo(target)) {
                        if (src.isDirectory) {
                            if (!src.copyRecursively(target, overwrite = false)) {
                                throw IllegalStateException("Failed to copy folder")
                            }
                            if (!src.deleteRecursively()) {
                                throw IllegalStateException("Copied folder, but failed to remove original")
                            }
                        } else {
                            src.copyTo(target, overwrite = false)
                            if (!src.delete()) {
                                throw IllegalStateException("Copied file, but failed to remove original")
                            }
                        }
                    }
                    target
                } else {
                    val target = resolveUniqueTarget(destDir, src.name, src.isDirectory)
                    if (src.isDirectory) {
                        if (!src.copyRecursively(target, overwrite = false)) {
                            throw IllegalStateException("Failed to copy folder")
                        }
                    } else {
                        src.copyTo(target, overwrite = false)
                    }
                    target
                }
            }

            entry.contentUri != null -> {
                val target = if (move) {
                    val direct = File(destDir, entry.name)
                    if (direct.exists()) {
                        throw IllegalStateException("\"${entry.name}\" already exists in destination")
                    }
                    direct
                } else {
                    resolveUniqueTarget(destDir, entry.name, entry.isDirectory)
                }

                if (entry.isDirectory) {
                    val srcTree = entry.parentTreeUri
                        ?: throw IllegalStateException("Missing SD Card tree reference for folder")
                    copySafDirectoryToLocal(entry.contentUri, srcTree, target)
                } else {
                    openInputStream(null, entry.contentUri).use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                }

                if (move) {
                    val deleted = runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, entry.contentUri)
                    }.getOrDefault(false)
                    if (!deleted) {
                        throw IllegalStateException("Copied item, but source could not be deleted from SD Card")
                    }
                }
                target
            }

            entry.isInsideArchive -> {
                if (move) throw IllegalStateException("Moving out of an archive is not supported; use Copy instead.")
                val archiveFile = File(entry.archivePath!!)
                val entryPath = entry.archiveEntryPath!!
                val displayName = entry.archiveDisplayName ?: archiveFile.name
                val baseInner = entryPath.substringBeforeLast('/', "")
                val target = resolveUniqueTarget(destDir, entry.name, entry.isDirectory)
                if (entry.isDirectory) {
                    val tempStage = File(context.cacheDir, "arch_copy_${System.nanoTime()}").apply { mkdirs() }
                    try {
                        ArchiveManager.extractSelectedArchiveEntries(
                            archiveFile = archiveFile,
                            displayName = displayName,
                            selectedPaths = listOf(entryPath to true),
                            baseInnerPath = baseInner,
                            destDir = tempStage,
                            password = entry.archivePassword,
                            onConflict = null,
                            onProgress = {}
                        ).getOrThrow()
                        val extractedDir = File(tempStage, entry.name)
                        if (extractedDir.exists()) {
                            extractedDir.copyRecursively(target, overwrite = true)
                        } else {
                            target.mkdirs()
                        }
                    } finally {
                        runCatching { tempStage.deleteRecursively() }
                    }
                } else {
                    ArchiveManager.extractArchiveEntryToFile(
                        archiveFile = archiveFile,
                        displayName = displayName,
                        entryPath = entryPath,
                        destFile = target,
                        password = entry.archivePassword
                    ).getOrThrow()
                }
                target
            }

            else -> throw IllegalStateException("Unsupported source item")
        }

        return toLocalFileEntry(destFile)
    }

    private suspend fun copySafDirectoryToLocal(
        sourceDirUri: Uri,
        sourceTreeUri: Uri,
        destLocalDir: File
    ) {
        currentCoroutineContext().ensureActive()
        if (!destLocalDir.exists() && !destLocalDir.mkdirs()) {
            throw IllegalStateException("Could not create folder ${destLocalDir.name}")
        }
        val children = listSafDirectory(sourceDirUri, sourceTreeUri, includeDirChildCounts = false)
        for (child in children) {
            currentCoroutineContext().ensureActive()
            val childTarget = File(destLocalDir, child.name)
            if (child.isDirectory) {
                val childUri = child.contentUri ?: continue
                copySafDirectoryToLocal(childUri, sourceTreeUri, childTarget)
            } else {
                val childUri = child.contentUri ?: continue
                openInputStream(null, childUri).use { input ->
                    FileOutputStream(childTarget).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
            }
        }
    }

    private suspend fun copyOrMoveToSaf(
        entry: FileEntry,
        destSaf: BrowserLocation.SafDirectory,
        move: Boolean
    ): FileEntry {
        val destDirUri = Uri.parse(destSaf.uriString)
        val destTreeUri = Uri.parse(destSaf.treeUriString)

        if (entry.contentUri != null && entry.isDirectory) {
            val srcDocId = resolveSafDocumentId(entry.contentUri, entry.parentTreeUri ?: destTreeUri)
            val destDocId = resolveSafDocumentId(destDirUri, destTreeUri)
            if (srcDocId == destDocId ||
                destDocId.startsWith("$srcDocId/") ||
                destSaf.parentUriStack.any { it.first == entry.contentUri.toString() }
            ) {
                throw IllegalStateException("Cannot place a folder inside itself")
            }
        }

        val targetName = if (move) {
            if (findSafChildByName(destDirUri, destTreeUri, entry.name) != null) {
                throw IllegalStateException("\"${entry.name}\" already exists in destination")
            }
            entry.name
        } else {
            resolveUniqueSafName(destDirUri, destTreeUri, entry.name, entry.isDirectory)
        }

        val createdEntry = when {
            entry.localPath != null -> {
                val srcFile = File(entry.localPath)
                if (!srcFile.exists()) throw IllegalStateException("Source no longer exists")
                val res = copyLocalItemToSaf(srcFile, destDirUri, destTreeUri, targetName)
                if (move) {
                    val deleted = if (srcFile.isDirectory) srcFile.deleteRecursively() else srcFile.delete()
                    if (!deleted) {
                        throw IllegalStateException("Copied to SD Card, but failed to remove original")
                    }
                }
                res
            }

            entry.contentUri != null -> {
                if (move && isSameSafParent(entry.contentUri, destDirUri, entry.parentTreeUri ?: destTreeUri)) {
                    throw IllegalStateException("Already in this folder")
                }
                val res = if (entry.isDirectory) {
                    val srcTree = entry.parentTreeUri ?: destTreeUri
                    copySafDirectoryToSaf(entry.contentUri, srcTree, destDirUri, destTreeUri, targetName)
                } else {
                    copySafFileToSaf(entry.contentUri, entry.mimeType ?: guessMimeTypeSafe(targetName), destDirUri, destTreeUri, targetName)
                }
                if (move) {
                    val deleted = runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, entry.contentUri)
                    }.getOrDefault(false)
                    if (!deleted) {
                        throw IllegalStateException("Copied item, but source could not be deleted")
                    }
                }
                res
            }

            entry.isInsideArchive -> {
                if (move) throw IllegalStateException("Moving out of an archive is not supported; use Copy instead.")
                val archiveFile = File(entry.archivePath!!)
                val entryPath = entry.archiveEntryPath!!
                val displayName = entry.archiveDisplayName ?: archiveFile.name
                val baseInner = entryPath.substringBeforeLast('/', "")
                val tempStage = File(context.cacheDir, "arch_saf_copy_${System.nanoTime()}").apply { mkdirs() }
                try {
                    if (entry.isDirectory) {
                        ArchiveManager.extractSelectedArchiveEntries(
                            archiveFile = archiveFile,
                            displayName = displayName,
                            selectedPaths = listOf(entryPath to true),
                            baseInnerPath = baseInner,
                            destDir = tempStage,
                            password = entry.archivePassword,
                            onConflict = null,
                            onProgress = {}
                        ).getOrThrow()
                        val extractedDir = File(tempStage, entry.name).apply { if (!exists()) mkdirs() }
                        copyLocalItemToSaf(extractedDir, destDirUri, destTreeUri, targetName)
                    } else {
                        val tempFile = File(tempStage, entry.name)
                        ArchiveManager.extractArchiveEntryToFile(
                            archiveFile = archiveFile,
                            displayName = displayName,
                            entryPath = entryPath,
                            destFile = tempFile,
                            password = entry.archivePassword
                        ).getOrThrow()
                        copyLocalItemToSaf(tempFile, destDirUri, destTreeUri, targetName)
                    }
                } finally {
                    runCatching { tempStage.deleteRecursively() }
                }
            }

            else -> throw IllegalStateException("Unsupported source item")
        }

        return createdEntry
    }

    private fun isSameSafParent(itemUri: Uri, destDirUri: Uri, treeUri: Uri): Boolean {
        val itemDocId = runCatching { resolveSafDocumentId(itemUri, treeUri) }.getOrNull() ?: return false
        val destDocId = runCatching { resolveSafDocumentId(destDirUri, treeUri) }.getOrNull() ?: return false
        val parentDocId = itemDocId.substringBeforeLast('/', "")
        val normalizedDest = destDocId.trimEnd('/')
        return parentDocId == normalizedDest
    }

    private suspend fun copyLocalItemToSaf(
        src: File,
        destParentUri: Uri,
        destTreeUri: Uri,
        targetName: String
    ): FileEntry {
        currentCoroutineContext().ensureActive()
        if (src.isDirectory) {
            val newDirUri = DocumentsContract.createDocument(
                context.contentResolver,
                destParentUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                targetName
            ) ?: throw IllegalStateException("Could not create folder \"$targetName\" on SD Card")
            val children = src.listFiles().orEmpty()
            for (child in children) {
                copyLocalItemToSaf(child, newDirUri, destTreeUri, child.name)
            }
            return FileEntry(
                id = newDirUri.toString(),
                name = targetName,
                isDirectory = true,
                sizeBytes = children.size.toLong(),
                lastModifiedMillis = System.currentTimeMillis(),
                mimeType = null,
                extension = "",
                isWritable = true,
                contentUri = newDirUri,
                parentTreeUri = destTreeUri
            )
        } else {
            val mime = guessMimeTypeSafe(targetName)
            val newFileUri = DocumentsContract.createDocument(
                context.contentResolver,
                destParentUri,
                mime,
                targetName
            ) ?: throw IllegalStateException("Could not create \"$targetName\" on SD Card")
            src.inputStream().use { input ->
                openOutputStreamSafely(context.contentResolver, newFileUri).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            val ext = targetName.substringAfterLast('.', "").lowercase(Locale.US)
            return FileEntry(
                id = newFileUri.toString(),
                name = targetName,
                isDirectory = false,
                sizeBytes = src.length(),
                lastModifiedMillis = System.currentTimeMillis(),
                mimeType = mime,
                extension = ext,
                isWritable = true,
                contentUri = newFileUri,
                parentTreeUri = destTreeUri
            )
        }
    }

    private suspend fun copySafDirectoryToSaf(
        srcDirUri: Uri,
        srcTreeUri: Uri,
        destParentUri: Uri,
        destTreeUri: Uri,
        targetName: String
    ): FileEntry {
        currentCoroutineContext().ensureActive()
        val newDirUri = DocumentsContract.createDocument(
            context.contentResolver,
            destParentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            targetName
        ) ?: throw IllegalStateException("Could not create folder \"$targetName\" on SD Card")

        val children = listSafDirectory(srcDirUri, srcTreeUri, includeDirChildCounts = false)
        for (child in children) {
            val childUri = child.contentUri ?: continue
            if (child.isDirectory) {
                copySafDirectoryToSaf(childUri, srcTreeUri, newDirUri, destTreeUri, child.name)
            } else {
                copySafFileToSaf(
                    childUri,
                    child.mimeType ?: guessMimeTypeSafe(child.name),
                    newDirUri,
                    destTreeUri,
                    child.name
                )
            }
        }
        return FileEntry(
            id = newDirUri.toString(),
            name = targetName,
            isDirectory = true,
            sizeBytes = children.size.toLong(),
            lastModifiedMillis = System.currentTimeMillis(),
            mimeType = null,
            extension = "",
            isWritable = true,
            contentUri = newDirUri,
            parentTreeUri = destTreeUri
        )
    }

    private fun copySafFileToSaf(
        srcFileUri: Uri,
        mime: String,
        destParentUri: Uri,
        destTreeUri: Uri,
        targetName: String
    ): FileEntry {
        val newFileUri = DocumentsContract.createDocument(
            context.contentResolver,
            destParentUri,
            mime,
            targetName
        ) ?: throw IllegalStateException("Could not create \"$targetName\" on SD Card")
        openInputStream(null, srcFileUri).use { input ->
            openOutputStreamSafely(context.contentResolver, newFileUri).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        val ext = targetName.substringAfterLast('.', "").lowercase(Locale.US)
        return FileEntry(
            id = newFileUri.toString(),
            name = targetName,
            isDirectory = false,
            sizeBytes = 0L,
            lastModifiedMillis = System.currentTimeMillis(),
            mimeType = mime,
            extension = ext,
            isWritable = true,
            contentUri = newFileUri,
            parentTreeUri = destTreeUri
        )
    }

    suspend fun stageEntriesForCompression(
        entries: List<FileEntry>,
        stagingDir: File
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        try {
            if (!stagingDir.exists()) stagingDir.mkdirs()
            val sources = ArrayList<File>(entries.size)
            for (entry in entries) {
                currentCoroutineContext().ensureActive()
                if (entry.localPath != null) {
                    val f = File(entry.localPath)
                    if (f.exists()) sources.add(f)
                } else if (entry.contentUri != null) {
                    val target = File(stagingDir, entry.name)
                    if (entry.isDirectory) {
                        val tree = entry.parentTreeUri
                            ?: throw IllegalStateException("Missing SD Card tree reference")
                        copySafDirectoryToLocal(entry.contentUri, tree, target)
                    } else {
                        openInputStream(null, entry.contentUri).use { input ->
                            FileOutputStream(target).use { output ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        }
                    }
                    sources.add(target)
                }
            }
            Result.success(sources)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun writeArchiveFileToSaf(
        archiveFile: File,
        destSaf: BrowserLocation.SafDirectory,
        requestedName: String
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        try {
            val parentUri = Uri.parse(destSaf.uriString)
            val treeUri = Uri.parse(destSaf.treeUriString)
            val uniqueName = resolveUniqueSafName(parentUri, treeUri, requestedName, isDirectory = false)
            val mime = com.example.util.ExternalAppHelper.getAccurateMimeType(uniqueName)
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                mime,
                uniqueName
            ) ?: throw IllegalStateException("Could not create archive on SD Card")
            archiveFile.inputStream().use { input ->
                openOutputStreamSafely(context.contentResolver, createdUri).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            val ext = uniqueName.substringAfterLast('.', "").lowercase(Locale.US)
            Result.success(
                FileEntry(
                    id = createdUri.toString(),
                    name = uniqueName,
                    isDirectory = false,
                    sizeBytes = archiveFile.length(),
                    lastModifiedMillis = System.currentTimeMillis(),
                    mimeType = mime,
                    extension = ext,
                    isWritable = true,
                    contentUri = createdUri,
                    parentTreeUri = treeUri
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun copyExtractedTreeToSaf(
        stagingRoot: File,
        destSaf: BrowserLocation.SafDirectory,
        onConflict: (suspend (existingName: String, displayPath: String) -> ConflictDecision)? = null,
        onProgress: ((currentItem: String, writtenCount: Int, totalCount: Int) -> Unit)? = null
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val allFiles = stagingRoot.walkTopDown().filter { it.isFile }.toList()
            val totalFiles = allFiles.size.coerceAtLeast(1)
            var applyAllAction: ConflictAction? = null
            var written = 0

            suspend fun copyDirChildren(localDir: File, safDirUri: Uri, treeUri: Uri, relPrefix: String) {
                currentCoroutineContext().ensureActive()
                val existing = listSafDirectory(safDirUri, treeUri, includeDirChildCounts = false)
                    .associateBy { it.name }
                    .toMutableMap()
                val children = localDir.listFiles().orEmpty()
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    val relPath = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                    if (child.isDirectory) {
                        val existingDir = existing[child.name]?.takeIf { it.isDirectory }
                        val targetDirUri = existingDir?.contentUri
                            ?: DocumentsContract.createDocument(
                                context.contentResolver,
                                safDirUri,
                                DocumentsContract.Document.MIME_TYPE_DIR,
                                child.name
                            )
                            ?: throw IllegalStateException("Could not create folder ${child.name} on SD Card")
                        copyDirChildren(child, targetDirUri, treeUri, relPath)
                    } else {
                        val existingMatch = existing[child.name]
                        var finalName = child.name
                        var replaceExistingUri: Uri? = null

                        if (existingMatch != null && !existingMatch.isDirectory) {
                            val chosen = applyAllAction ?: run {
                                val cb = onConflict
                                if (cb != null) {
                                    val dec = cb(child.name, "${destSaf.displayPath}/$relPath")
                                    if (dec.applyToAll) applyAllAction = dec.action
                                    dec.action
                                } else {
                                    ConflictAction.REPLACE
                                }
                            }
                            when (chosen) {
                                ConflictAction.SKIP -> continue
                                ConflictAction.REPLACE -> replaceExistingUri = existingMatch.contentUri
                                ConflictAction.RENAME -> {
                                    finalName = resolveUniqueSafName(safDirUri, treeUri, child.name, isDirectory = false)
                                }
                            }
                        }

                        val destUri = replaceExistingUri ?: DocumentsContract.createDocument(
                            context.contentResolver,
                            safDirUri,
                            guessMimeTypeSafe(finalName),
                            finalName
                        ) ?: throw IllegalStateException("Could not write $finalName to SD Card")

                        child.inputStream().use { input ->
                            openOutputStreamSafely(context.contentResolver, destUri).use { output ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        }
                        written++
                        onProgress?.invoke(relPath, written, totalFiles)
                    }
                }
            }

            copyDirChildren(
                localDir = stagingRoot,
                safDirUri = Uri.parse(destSaf.uriString),
                treeUri = Uri.parse(destSaf.treeUriString),
                relPrefix = ""
            )
            Result.success(written)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun resolveUniqueTarget(destDir: File, originalName: String, isDirectory: Boolean): File {
        var candidate = File(destDir, originalName)
        if (!candidate.exists()) return candidate

        val dotIndex = if (isDirectory) -1 else originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val suffix = if (dotIndex > 0) originalName.substring(dotIndex) else ""

        var counter = 1
        while (candidate.exists()) {
            candidate = File(destDir, "$base ($counter)$suffix")
            counter++
        }
        return candidate
    }

    suspend fun getDetailedProperties(entry: FileEntry): FileProperties = withContext(Dispatchers.IO) {
        val typeLabel = com.example.util.ExternalAppHelper.describeFileType(entry)
        val mime = if (entry.isDirectory) {
            "inode/directory"
        } else {
            com.example.util.ExternalAppHelper.getAccurateMimeType(entry.name, entry.mimeType)
        }

        if (entry.isInsideArchive) {
            return@withContext FileProperties(
                name = entry.name,
                fileType = typeLabel,
                sizeBytes = entry.sizeBytes,
                folderItemCount = if (entry.isDirectory) entry.sizeBytes.toInt() else 0,
                createdMillis = 0L,
                modifiedMillis = entry.lastModifiedMillis,
                location = "${entry.archiveDisplayName ?: "Archive"}/${entry.archiveEntryPath}",
                mimeType = mime,
                isDirectory = entry.isDirectory,
                isWritable = entry.isArchiveWritable && !entry.isDirectory
            )
        }

        val location = entry.localPath ?: entry.contentUri?.toString() ?: "—"

        if (entry.localPath != null) {
            val file = File(entry.localPath)
            var createdMillis = 0L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && file.exists()) {
                createdMillis = runCatching {
                    val attrs = java.nio.file.Files.readAttributes(
                        file.toPath(),
                        java.nio.file.attribute.BasicFileAttributes::class.java
                    )
                    attrs.creationTime().toMillis()
                }.getOrDefault(0L)
            }
            var totalBytes = if (file.isFile) file.length() else 0L
            var itemCount = 0
            if (file.isDirectory) {
                val stats = measureDirectoryStats(file)
                totalBytes = stats.first
                itemCount = stats.second
            }
            FileProperties(
                name = entry.name,
                fileType = typeLabel,
                sizeBytes = totalBytes,
                folderItemCount = itemCount,
                createdMillis = createdMillis,
                modifiedMillis = if (file.exists()) file.lastModified() else entry.lastModifiedMillis,
                location = file.absolutePath,
                mimeType = mime,
                isDirectory = entry.isDirectory,
                isWritable = file.canWrite()
            )
        } else {
            var totalBytes = entry.sizeBytes
            var itemCount = if (entry.isDirectory) entry.sizeBytes.toInt() else 0
            if (entry.isDirectory && entry.contentUri != null && entry.parentTreeUri != null) {
                val children = runCatching {
                    listSafDirectory(entry.contentUri, entry.parentTreeUri, includeDirChildCounts = false)
                }.getOrNull()
                if (children != null) {
                    itemCount = children.size
                    totalBytes = children.filterNot { it.isDirectory }.sumOf { it.sizeBytes }
                }
            }
            FileProperties(
                name = entry.name,
                fileType = typeLabel,
                sizeBytes = totalBytes,
                folderItemCount = itemCount,
                createdMillis = 0L,
                modifiedMillis = entry.lastModifiedMillis,
                location = location,
                mimeType = mime,
                isDirectory = entry.isDirectory,
                isWritable = entry.isWritable
            )
        }
    }

    private fun measureDirectoryStats(dir: File): Pair<Long, Int> {
        var totalSize = 0L
        var count = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        var visitedDirs = 0
        while (stack.isNotEmpty() && visitedDirs < 4000) {
            val current = stack.removeFirst()
            visitedDirs++
            val children = current.listFiles() ?: continue
            for (child in children) {
                count++
                if (child.isDirectory) {
                    stack.add(child)
                } else {
                    totalSize += child.length()
                }
            }
        }
        return totalSize to count
    }

    suspend fun materializeToCacheFile(entry: FileEntry, prefix: String = "cache_"): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (entry.isInsideArchive) {
                    val archiveFile = File(entry.archivePath!!)
                    if (!archiveFile.exists()) throw IllegalStateException("Archive file does not exist")
                    val entryPath = entry.archiveEntryPath!!
                    val safeName = entry.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.tmp" }
                    val subDir = File(context.cacheDir, "temp_files/${System.nanoTime()}").apply { mkdirs() }
                    val destFile = File(subDir, safeName)
                    ArchiveManager.extractArchiveEntryToFile(
                        archiveFile = archiveFile,
                        displayName = entry.archiveDisplayName ?: archiveFile.name,
                        entryPath = entryPath,
                        destFile = destFile,
                        password = entry.archivePassword
                    ).getOrThrow()
                    return@runCatching destFile
                }
                if (entry.localPath != null) {
                    val local = File(entry.localPath)
                    if (!local.exists()) throw IllegalStateException("File does not exist")
                    return@runCatching local
                }
                val uri = entry.contentUri ?: throw IllegalStateException("No file source")
                val safeExt = entry.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ".tmp"
                val cacheDir = File(context.cacheDir, "temp_files").apply { mkdirs() }
                val temp = File.createTempFile(prefix, safeExt, cacheDir)
                openInputStream(null, uri).use { input ->
                    FileOutputStream(temp).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                temp
            }
        }

    suspend fun copyIncomingUriToCache(
        uri: Uri,
        intentMimeHint: String? = null,
        sourcePackageHint: String? = null
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            var displayName: String? = null
            var declaredSize = 0L

            if (uri.scheme == ContentResolver.SCHEME_FILE && uri.path != null) {
                val srcFile = File(uri.path!!)
                displayName = srcFile.name
                if (srcFile.exists()) {
                    declaredSize = srcFile.length()
                }
            } else {
                runCatching {
                    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                                displayName = cursor.getString(nameIdx)
                            }
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                declaredSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                }
                if (displayName.isNullOrBlank()) {
                    displayName = runCatching { DocumentFile.fromSingleUri(context, uri)?.name }.getOrNull()
                }
            }

            val rawMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "*/*" && it != "application/octet-stream" }
                ?: intentMimeHint?.takeIf { it.isNotBlank() && it != "*/*" }
            var cleanName = (displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
                ?: run {
                    val ext = rawMime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
                    if (!ext.isNullOrBlank()) "shared_file.$ext" else "shared_file"
                }).replace('/', '_').replace('\\', '_')

            val stageDir = File(context.cacheDir, "incoming_stage").apply { mkdirs() }
            val tempStageFile = File.createTempFile("stage_", ".tmp", stageDir)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                openInputStream(null, uri).use { input ->
                    FileOutputStream(tempStageFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                        }
                    }
                }

                val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }

                // If name has no recognizable extension (common with some messaging apps), infer from MIME / magic bytes
                val currentExt = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                val needsExtensionInference = !cleanName.contains('.') ||
                    currentExt.isEmpty() ||
                    currentExt == "dat" ||
                    currentExt == "bin" ||
                    currentExt == "tmp"
                if (needsExtensionInference) {
                    val inferredExt = inferExtensionFromMimeOrBytes(rawMime, tempStageFile)
                    if (!inferredExt.isNullOrBlank() && inferredExt != currentExt) {
                        val base = if (cleanName.contains('.') &&
                            (currentExt == "dat" || currentExt == "bin" || currentExt == "tmp")
                        ) {
                            cleanName.substringBeforeLast('.')
                        } else {
                            cleanName
                        }
                        cleanName = "$base.$inferredExt"
                    }
                }

                val receivedRoot = File(context.filesDir, RECEIVED_FILES_DIR_NAME).apply { mkdirs() }
                val bucketDir = File(receivedRoot, sha256Hex.take(16)).apply { mkdirs() }
                val resolvedFile = File(bucketDir, cleanName)
                if (!resolvedFile.exists() ||
                    resolvedFile.length() != tempStageFile.length() ||
                    resolvedFile.length() == 0L
                ) {
                    if (!tempStageFile.renameTo(resolvedFile)) {
                        tempStageFile.inputStream().use { inp ->
                            FileOutputStream(resolvedFile).use { out ->
                                inp.copyTo(out, bufferSize = 64 * 1024)
                            }
                        }
                    }
                }

                val finalSize = if (resolvedFile.length() > 0L) resolvedFile.length() else declaredSize
                val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                val resolvedMime = com.example.util.ExternalAppHelper.getAccurateMimeType(cleanName, rawMime)
                val locationHint = resolveIncomingLocationHint(uri, sourcePackageHint)

                FileEntry(
                    id = resolvedFile.absolutePath,
                    name = cleanName,
                    isDirectory = false,
                    sizeBytes = finalSize,
                    lastModifiedMillis = System.currentTimeMillis(),
                    mimeType = resolvedMime,
                    extension = ext,
                    isWritable = true,
                    localPath = resolvedFile.absolutePath,
                    contentUri = uri,
                    displayLocationHint = locationHint,
                    sourceUriString = uri.toString(),
                    contentHash = sha256Hex
                )
            } finally {
                runCatching { tempStageFile.delete() }
            }
        }
    }

    suspend fun buildFileEntryForSafUri(uri: Uri): FileEntry? = withContext(Dispatchers.IO) {
        runCatching {
            var displayName: String? = null
            var sizeBytes = 0L
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)
                        }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            }
            val docFile = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (displayName.isNullOrBlank()) {
                displayName = docFile?.name
            }
            val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
                ?: "document"
            val lastModified = docFile?.lastModified()?.takeIf { it > 0L } ?: System.currentTimeMillis()
            if (sizeBytes <= 0L) {
                sizeBytes = docFile?.length() ?: 0L
            }
            val rawMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            val resolvedMime = com.example.util.ExternalAppHelper.getAccurateMimeType(cleanName, rawMime)
            val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
            val locationHint = resolveFriendlySourceApp(uri, null)?.let { "$it (SAF)" } ?: "Document Picker"
            FileEntry(
                id = uri.toString(),
                name = cleanName,
                isDirectory = false,
                sizeBytes = sizeBytes,
                lastModifiedMillis = lastModified,
                mimeType = resolvedMime,
                extension = ext,
                isWritable = docFile?.canWrite() ?: false,
                localPath = null,
                contentUri = uri,
                displayLocationHint = locationHint,
                sourceUriString = uri.toString()
            )
        }.getOrNull()
    }

    private fun resolveIncomingLocationHint(uri: Uri, sourcePackageHint: String?): String {
        if (uri.scheme == ContentResolver.SCHEME_FILE && !uri.path.isNullOrBlank()) {
            return File(uri.path!!).parent ?: "Device Storage"
        }
        val sourceAppLabel = resolveFriendlySourceApp(uri, sourcePackageHint)
        return if (sourceAppLabel != null) {
            "$sourceAppLabel • TextPad Storage"
        } else {
            "Shared • TextPad Storage"
        }
    }

    private fun resolveFriendlySourceApp(uri: Uri, sourcePackageHint: String?): String? {
        val hint = sourcePackageHint?.trim()?.takeIf { it.isNotEmpty() && it != context.packageName }
        val authority = uri.authority.orEmpty().lowercase(Locale.US)
        val hintLower = hint.orEmpty().lowercase(Locale.US)
        when {
            hintLower.contains("telegram") ||
                authority.contains("telegram") ||
                authority.contains("org.thunderdog") ||
                authority.contains("nekogram") ->
                return "Telegram"
            hintLower.contains("whatsapp") || authority.contains("whatsapp") ->
                return "WhatsApp"
            hintLower.contains("gmail") || authority.contains("android.gm") ->
                return "Gmail"
            authority.contains("android.externalstorage.documents") ->
                return "Device Storage"
            authority.contains("android.providers.downloads") ->
                return "Downloads"
            authority.contains("google.android.apps.docs") ->
                return "Google Drive"
        }
        if (hint != null) {
            val pm = context.packageManager
            val label = runCatching {
                val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(hint, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(hint, 0)
                }
                pm.getApplicationLabel(appInfo)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
            if (label != null) return label
        }
        return authority.takeIf { it.isNotBlank() }
            ?.substringBefore(".provider")
            ?.substringAfterLast('.')
            ?.replaceFirstChar {
                if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString()
            }
    }

    private fun inferExtensionFromMimeOrBytes(rawMime: String?, file: File): String? {
        val normalizedMime = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        if (!normalizedMime.isNullOrBlank() &&
            normalizedMime != "application/octet-stream" &&
            normalizedMime != "*/*"
        ) {
            val fromMime = when (normalizedMime) {
                "application/pdf" -> "pdf"
                "application/zip", "application/x-zip", "application/x-zip-compressed", "multipart/x-zip" -> "zip"
                "application/rar", "application/x-rar", "application/x-rar-compressed", "application/vnd.rar" -> "rar"
                "application/7z", "application/x-7z", "application/x-7z-compressed" -> "7z"
                "application/tar", "application/x-tar", "application/x-gtar" -> "tar"
                "application/x-compressed-tar" -> "tar.gz"
                "application/gzip", "application/x-gzip" -> "gz"
                "application/x-bzip2", "application/bzip2" -> "bz2"
                "application/x-xz", "application/xz" -> "xz"
                "application/vnd.android.package-archive" -> "apk"
                "application/xapk-package-archive" -> "xapk"
                "application/vnd.apkm" -> "apkm"
                "application/apks", "application/vnd.android.apks" -> "apks"
                "application/msword" -> "doc"
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
                "application/vnd.ms-excel" -> "xls"
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
                "application/vnd.ms-powerpoint" -> "ppt"
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
                "application/rtf", "text/rtf" -> "rtf"
                "text/plain" -> "txt"
                "text/markdown" -> "md"
                "text/csv" -> "csv"
                "application/json" -> "json"
                "application/xml", "text/xml" -> "xml"
                else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(normalizedMime)
            }
            if (!fromMime.isNullOrBlank()) return fromMime
        }

        val header = ByteArray(512)
        val n = runCatching {
            file.inputStream().use { it.read(header) }
        }.getOrDefault(0)
        if (n <= 0) return null

        fun startsWithBytes(vararg bytes: Int): Boolean {
            if (n < bytes.size) return false
            for (i in bytes.indices) {
                if ((header[i].toInt() and 0xFF) != bytes[i]) return false
            }
            return true
        }

        if (startsWithBytes(0x25, 0x50, 0x44, 0x46, 0x2D)) return "pdf" // %PDF-
        if (startsWithBytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) return "png"
        if (startsWithBytes(0xFF, 0xD8, 0xFF)) return "jpg"
        if (startsWithBytes(0x47, 0x49, 0x46, 0x38)) return "gif"
        if (startsWithBytes(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) return "rar"
        if (startsWithBytes(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return "7z"
        if (startsWithBytes(0x1F, 0x8B, 0x08)) return "gz"
        if (startsWithBytes(0x42, 0x5A, 0x68)) return "bz2"
        if (startsWithBytes(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) return "xz"
        if (startsWithBytes(0x7B, 0x5C, 0x72, 0x74, 0x66)) return "rtf" // {\rtf
        if (startsWithBytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)) return "doc"
        if (n >= 12 && startsWithBytes(0x52, 0x49, 0x46, 0x46)) { // RIFF
            val sub = String(header, 8, 4, StandardCharsets.US_ASCII)
            if (sub == "WEBP") return "webp"
            if (sub == "WAVE") return "wav"
            if (sub == "AVI ") return "avi"
        }
        if (n >= 12 && header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
        ) {
            val brand = String(header, 8, 4, StandardCharsets.US_ASCII)
            return if (brand == "M4A ") "m4a" else "mp4"
        }
        if (startsWithBytes(0x49, 0x44, 0x33) || startsWithBytes(0xFF, 0xFB) || startsWithBytes(0xFF, 0xF3)) return "mp3"
        if (startsWithBytes(0x4F, 0x67, 0x67, 0x53)) return "ogg"
        if (startsWithBytes(0x66, 0x4C, 0x61, 0x43)) return "flac"
        if (n >= 263 && String(header, 257, 5, StandardCharsets.US_ASCII) == "ustar") return "tar"
        if (startsWithBytes(0x50, 0x4B, 0x05, 0x06)) return "zip"
        if (startsWithBytes(0x50, 0x4B, 0x03, 0x04)) {
            val zipInspect = runCatching {
                val headers = net.lingala.zip4j.ZipFile(file).fileHeaders
                when {
                    headers.any { it.fileName == "AndroidManifest.xml" } -> "apk"
                    headers.any { it.fileName == "manifest.json" } &&
                        headers.any { it.fileName.endsWith(".apk", ignoreCase = true) } -> "xapk"
                    headers.any { it.fileName == "word/document.xml" } -> "docx"
                    headers.any { it.fileName == "xl/workbook.xml" } -> "xlsx"
                    headers.any { it.fileName == "ppt/presentation.xml" } -> "pptx"
                    else -> "zip"
                }
            }.getOrDefault("zip")
            return zipInspect
        }
        val likelyBinary = file.inputStream().use { isLikelyBinary(it) }
        return if (likelyBinary) null else "txt"
    }

    suspend fun saveCachedFileToLocation(
        sourceFile: File,
        displayName: String,
        destinationLocation: BrowserLocation
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceFile.exists()) throw IllegalStateException("Shared file is no longer available")
            when (destinationLocation) {
                is BrowserLocation.LocalDirectory -> {
                    val destDir = File(destinationLocation.path)
                    if (!destDir.exists() && !destDir.mkdirs()) {
                        throw IllegalStateException("Destination folder is unavailable")
                    }
                    val target = resolveUniqueTarget(destDir, displayName, isDirectory = false)
                    sourceFile.inputStream().use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    toLocalFileEntry(target)
                }

                is BrowserLocation.SafDirectory -> {
                    val parentUri = Uri.parse(destinationLocation.uriString)
                    val treeUri = Uri.parse(destinationLocation.treeUriString)
                    val uniqueName = resolveUniqueSafName(parentUri, treeUri, displayName, isDirectory = false)
                    copyLocalItemToSaf(sourceFile, parentUri, treeUri, uniqueName)
                }

                is BrowserLocation.ArchiveDirectory -> {
                    throw IllegalStateException("Select a storage folder on Internal Storage or SD Card.")
                }
            }
        }
    }

    suspend fun loadArchiveDocument(
        archivePath: String,
        entryPath: String,
        archiveDisplayName: String,
        archiveSourceUri: Uri?,
        password: String?,
        forceEditable: Boolean = false
    ): Result<LoadedDocument> = withContext(Dispatchers.IO) {
        val archiveFile = File(archivePath)
        val entryName = entryPath.substringAfterLast('/')
        val extractedFile = File(
            File(context.cacheDir, "archive_edit_${System.nanoTime()}").apply { mkdirs() },
            entryName.ifBlank { "entry.txt" }
        )
        runCatching {
            ArchiveManager.extractArchiveEntryToFile(
                archiveFile = archiveFile,
                displayName = archiveDisplayName,
                entryPath = entryPath,
                destFile = extractedFile,
                password = password
            ).getOrThrow()

            val canWriteZip = ArchiveManager.isEditableZipFormat(archiveDisplayName) &&
                (archiveSourceUri != null || archiveFile.canWrite())
            val meta = resolveMetadata(extractedFile.absolutePath, null).copy(
                displayName = entryName,
                locationLabel = "$archiveDisplayName/$entryPath",
                localPath = null,
                contentUri = null,
                language = EditorLanguage.fromFileName(entryName),
                mimeType = guessMimeType(entryName),
                isWritable = canWriteZip,
                archivePath = archivePath,
                archiveEntryPath = entryPath,
                archiveSourceUri = archiveSourceUri,
                archivePassword = password
            )
            val ext = entryName.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext in KNOWN_BINARY_EXTENSIONS && ext !in KNOWN_TEXT_EXTENSIONS) {
                return@runCatching LoadedDocument.BinaryFile(meta.copy(isBinary = true, isReadOnly = true))
            }

            val isBinary = extractedFile.inputStream().use { isLikelyBinary(it) }
            if (isBinary) {
                return@runCatching LoadedDocument.BinaryFile(meta.copy(isBinary = true, isReadOnly = true))
            }

            val size = extractedFile.length()
            if (!forceEditable && size > EDITABLE_SOFT_LIMIT_BYTES) {
                val index = LargeFileLineIndex.build(extractedFile, deleteBackingOnClose = true)
                return@runCatching LoadedDocument.LargeReadOnly(
                    document = meta.copy(
                        isLargeFile = true,
                        isReadOnly = true,
                        lineCount = index.lineCount,
                        sizeBytes = index.fileSizeBytes
                    ),
                    lineIndex = index
                )
            }

            if (forceEditable && size > EDITABLE_HARD_LIMIT_BYTES) {
                throw IllegalStateException("File is too large for full edit buffer (> 3 MB)")
            }

            val rawBytes = extractedFile.readBytes()
            val hasBom = rawBytes.size >= 3 &&
                rawBytes[0] == 0xEF.toByte() &&
                rawBytes[1] == 0xBB.toByte() &&
                rawBytes[2] == 0xBF.toByte()
            val offset = if (hasBom) 3 else 0
            val rawString = String(rawBytes, offset, rawBytes.size - offset, StandardCharsets.UTF_8)
            val lineEnding = if (rawString.contains("\r\n")) LineEnding.CRLF else LineEnding.LF
            val normalized = if (lineEnding == LineEnding.CRLF) rawString.replace("\r\n", "\n") else rawString
            val lines = if (normalized.isEmpty()) 1 else normalized.count { it == '\n' } + 1

            runCatching { extractedFile.parentFile?.deleteRecursively() }

            LoadedDocument.EditableText(
                document = meta.copy(
                    hasUtf8Bom = hasBom,
                    lineEnding = lineEnding,
                    sizeBytes = rawBytes.size.toLong(),
                    lineCount = lines,
                    charCount = normalized.length,
                    isReadOnly = !canWriteZip,
                    isLargeFile = size > EDITABLE_SOFT_LIMIT_BYTES
                ),
                content = normalized
            )
        }.onFailure {
            runCatching { extractedFile.parentFile?.deleteRecursively() }
        }
    }

    suspend fun loadDocument(
        localPath: String?,
        contentUri: Uri?,
        forceEditable: Boolean = false,
        isSharedCopy: Boolean = false
    ): Result<LoadedDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val rawMeta = resolveMetadata(localPath, contentUri)
            val meta = if (isSharedCopy) {
                rawMeta.copy(
                    isWritable = true,
                    isSharedUnsavedCopy = true,
                    locationLabel = "Shared file (${rawMeta.displayName})"
                )
            } else {
                rawMeta
            }
            val ext = meta.displayName.substringAfterLast('.', "").lowercase(Locale.US)

            if (ext in KNOWN_BINARY_EXTENSIONS && ext !in KNOWN_TEXT_EXTENSIONS) {
                return@runCatching LoadedDocument.BinaryFile(meta.copy(isBinary = true, isReadOnly = true))
            }

            val isBinary = openInputStream(localPath, contentUri).use { stream ->
                isLikelyBinary(stream)
            }
            if (isBinary) {
                return@runCatching LoadedDocument.BinaryFile(meta.copy(isBinary = true, isReadOnly = true))
            }

            val size = meta.sizeBytes
            if (!forceEditable && size > EDITABLE_SOFT_LIMIT_BYTES) {
                val lineIndex = buildLargeFileIndex(localPath, contentUri)
                return@runCatching LoadedDocument.LargeReadOnly(
                    document = meta.copy(
                        isLargeFile = true,
                        isReadOnly = true,
                        lineCount = lineIndex.lineCount,
                        sizeBytes = lineIndex.fileSizeBytes
                    ),
                    lineIndex = lineIndex
                )
            }

            if (forceEditable && size > EDITABLE_HARD_LIMIT_BYTES) {
                throw IllegalStateException("File is too large for full edit buffer (> 3 MB)")
            }

            val rawBytes = openInputStream(localPath, contentUri).use { it.readBytes() }
            val hasBom = rawBytes.size >= 3 &&
                rawBytes[0] == 0xEF.toByte() &&
                rawBytes[1] == 0xBB.toByte() &&
                rawBytes[2] == 0xBF.toByte()
            val offset = if (hasBom) 3 else 0
            val rawString = String(rawBytes, offset, rawBytes.size - offset, StandardCharsets.UTF_8)
            val lineEnding = if (rawString.contains("\r\n")) LineEnding.CRLF else LineEnding.LF
            val normalized = if (lineEnding == LineEnding.CRLF) {
                rawString.replace("\r\n", "\n")
            } else {
                rawString
            }
            val lines = if (normalized.isEmpty()) 1 else normalized.count { it == '\n' } + 1

            LoadedDocument.EditableText(
                document = meta.copy(
                    hasUtf8Bom = hasBom,
                    lineEnding = lineEnding,
                    sizeBytes = rawBytes.size.toLong(),
                    lineCount = lines,
                    charCount = normalized.length,
                    isReadOnly = !meta.isWritable,
                    isLargeFile = size > EDITABLE_SOFT_LIMIT_BYTES
                ),
                content = normalized
            )
        }
    }

    suspend fun saveDocument(
        document: EditorDocument,
        text: String,
        createBackup: Boolean = false
    ): Result<EditorDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildOutputBytes(text, document.lineEnding, document.hasUtf8Bom)
            when {
                document.archivePath != null && document.archiveEntryPath != null -> {
                    val archiveFile = File(document.archivePath)
                    if (!archiveFile.exists()) throw IllegalStateException("Archive file is no longer available")
                    if (createBackup && document.archiveSourceUri == null && archiveFile.length() > 0L) {
                        val backupFile = File(archiveFile.parentFile, "${archiveFile.name}.bak")
                        runCatching { archiveFile.copyTo(backupFile, overwrite = true) }
                    }
                    ArchiveManager.updateZipEntry(
                        archiveFile = archiveFile,
                        entryPath = document.archiveEntryPath,
                        contentBytes = payload,
                        password = document.archivePassword
                    ).getOrThrow()

                    // Sync updated cached archive back to SD Card SAF URI if archive lives on SAF
                    if (document.archiveSourceUri != null) {
                        archiveFile.inputStream().use { input ->
                            openOutputStreamSafely(context.contentResolver, document.archiveSourceUri).use { out ->
                                input.copyTo(out, bufferSize = 64 * 1024)
                            }
                        }
                    }

                    document.copy(
                        sizeBytes = payload.size.toLong(),
                        lastModifiedMillis = System.currentTimeMillis(),
                        charCount = text.length,
                        lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                        isDirty = false,
                        isNewUntitled = false
                    )
                }

                document.localPath != null -> {
                    val file = File(document.localPath)
                    if (createBackup && file.exists() && file.length() > 0L) {
                        val backupFile = File(file.parentFile, "${file.name}.bak")
                        runCatching { file.copyTo(backupFile, overwrite = true) }
                    }
                    FileOutputStream(file, false).use { out ->
                        BufferedOutputStream(out).use { bos ->
                            bos.write(payload)
                            bos.flush()
                        }
                    }
                    document.copy(
                        sizeBytes = payload.size.toLong(),
                        lastModifiedMillis = file.lastModified(),
                        charCount = text.length,
                        lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                        isDirty = false,
                        isNewUntitled = false
                    )
                }

                document.contentUri != null -> {
                    openOutputStreamSafely(context.contentResolver, document.contentUri).use { out ->
                        BufferedOutputStream(out).use { bos ->
                            bos.write(payload)
                            bos.flush()
                        }
                    }
                    val refreshed = resolveMetadata(null, document.contentUri)
                    document.copy(
                        displayName = refreshed.displayName,
                        locationLabel = refreshed.locationLabel,
                        sizeBytes = payload.size.toLong(),
                        lastModifiedMillis = System.currentTimeMillis(),
                        charCount = text.length,
                        lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                        isWritable = true,
                        isDirty = false,
                        isNewUntitled = false
                    )
                }

                else -> throw IllegalStateException("No save destination selected")
            }
        }
    }

    suspend fun saveAsUri(
        targetUri: Uri,
        document: EditorDocument,
        text: String
    ): Result<EditorDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildOutputBytes(text, document.lineEnding, document.hasUtf8Bom)
            openOutputStreamSafely(context.contentResolver, targetUri).use { out ->
                BufferedOutputStream(out).use { bos ->
                    bos.write(payload)
                    bos.flush()
                }
            }
            val meta = resolveMetadata(null, targetUri)
            meta.copy(
                hasUtf8Bom = document.hasUtf8Bom,
                lineEnding = document.lineEnding,
                sizeBytes = payload.size.toLong(),
                lastModifiedMillis = System.currentTimeMillis(),
                charCount = text.length,
                lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                isWritable = true,
                isReadOnly = false,
                isDirty = false,
                isNewUntitled = false
            )
        }
    }

    private fun buildOutputBytes(
        text: String,
        lineEnding: LineEnding,
        hasUtf8Bom: Boolean
    ): ByteArray {
        val normalized = if (lineEnding == LineEnding.CRLF) {
            text.replace("\n", "\r\n")
        } else {
            text
        }
        val contentBytes = normalized.toByteArray(StandardCharsets.UTF_8)
        if (!hasUtf8Bom) return contentBytes
        val out = ByteArrayOutputStream(contentBytes.size + 3)
        out.write(0xEF)
        out.write(0xBB)
        out.write(0xBF)
        out.write(contentBytes)
        return out.toByteArray()
    }

    private fun buildLargeFileIndex(localPath: String?, contentUri: Uri?): LargeFileLineIndex {
        if (localPath != null) {
            val file = File(localPath)
            return LargeFileLineIndex.build(file, deleteBackingOnClose = false)
        }
        requireNotNull(contentUri)
        val tempFile = File.createTempFile("textpad_view_", ".tmp", context.cacheDir)
        openInputStream(null, contentUri).use { input ->
            FileOutputStream(tempFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        return LargeFileLineIndex.build(tempFile, deleteBackingOnClose = true)
    }

    private fun resolveMetadata(localPath: String?, contentUri: Uri?): EditorDocument {
        if (localPath != null) {
            val file = File(localPath)
            val name = file.name
            return EditorDocument(
                displayName = name,
                locationLabel = file.absolutePath,
                localPath = file.absolutePath,
                language = EditorLanguage.fromFileName(name),
                sizeBytes = file.length(),
                lastModifiedMillis = file.lastModified(),
                mimeType = guessMimeType(name),
                isWritable = file.canWrite()
            )
        }

        requireNotNull(contentUri)
        var name = "Document.txt"
        var size = 0L
        var modified = 0L
        val mime = context.contentResolver.getType(contentUri) ?: "text/plain"

        context.contentResolver.query(contentUri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    name = cursor.getString(nameIdx)
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
                if (modIdx >= 0 && !cursor.isNull(modIdx)) {
                    modified = cursor.getLong(modIdx)
                }
            }
        }

        val doc = DocumentFile.fromSingleUri(context, contentUri)
        if (size == 0L && doc != null) {
            size = doc.length()
        }
        if (modified == 0L && doc != null) {
            modified = doc.lastModified()
        }
        val canWrite = doc?.canWrite() ?: true

        return EditorDocument(
            displayName = name,
            locationLabel = contentUri.toString(),
            contentUri = contentUri,
            language = EditorLanguage.fromFileName(name),
            sizeBytes = size,
            lastModifiedMillis = modified,
            mimeType = mime,
            isWritable = canWrite
        )
    }

    internal fun openInputStream(localPath: String?, contentUri: Uri?): InputStream {
        return when {
            localPath != null -> File(localPath).inputStream()
            contentUri != null -> {
                if (contentUri.scheme == ContentResolver.SCHEME_FILE && contentUri.path != null) {
                    val f = File(contentUri.path!!)
                    if (f.exists() && f.canRead()) {
                        return f.inputStream()
                    }
                }
                var lastErr: Throwable? = null
                val direct = try {
                    context.contentResolver.openInputStream(contentUri)
                } catch (t: Throwable) {
                    lastErr = t
                    null
                }
                if (direct != null) return direct

                val afd = try {
                    context.contentResolver.openAssetFileDescriptor(contentUri, "r")?.createInputStream()
                } catch (t: Throwable) {
                    if (lastErr == null) lastErr = t
                    null
                }
                if (afd != null) return afd

                val typedAfd = try {
                    context.contentResolver.openTypedAssetFileDescriptor(contentUri, "*/*", null)?.createInputStream()
                } catch (t: Throwable) {
                    if (lastErr == null) lastErr = t
                    null
                }
                if (typedAfd != null) return typedAfd

                if (lastErr is SecurityException) {
                    throw SecurityException("Permission denied opening shared URI: ${lastErr.message}", lastErr)
                }
                throw IllegalStateException("Cannot open input stream for $contentUri", lastErr)
            }
            else -> throw IllegalStateException("No file source")
        }
    }

    private fun openOutputStreamSafely(resolver: ContentResolver, uri: Uri): OutputStream {
        val modes = listOf("wt", "rwt", "w")
        var lastError: Exception? = null
        for (mode in modes) {
            try {
                val stream = resolver.openOutputStream(uri, mode)
                if (stream != null) return stream
            } catch (e: Exception) {
                lastError = e
            }
        }
        try {
            val stream = resolver.openOutputStream(uri)
            if (stream != null) return stream
        } catch (e: Exception) {
            lastError = e
        }
        throw lastError ?: IllegalStateException("Unable to open output stream")
    }

    private fun isLikelyBinary(inputStream: InputStream): Boolean {
        val sample = ByteArray(8192)
        val bis = BufferedInputStream(inputStream)
        val read = bis.read(sample)
        if (read <= 0) return false

        var start = 0
        if (read >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            start = 3
        }

        var suspiciousControlCount = 0
        val checked = read - start
        if (checked <= 0) return false

        for (i in start until read) {
            val b = sample[i].toInt() and 0xFF
            if (b == 0) return true
            val isAllowedControl = b == 0x09 || b == 0x0A || b == 0x0D || b == 0x0C
            if (b < 0x20 && !isAllowedControl) {
                suspiciousControlCount++
            }
        }
        return suspiciousControlCount.toFloat() / checked > 0.15f
    }

    fun guessMimeType(fileName: String): String = guessMimeTypeSafe(fileName)
}
