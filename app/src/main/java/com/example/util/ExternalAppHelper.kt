package com.example.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.model.FileEntry
import java.io.File
import java.util.Locale

enum class FileCategory {
    FOLDER,
    TEXT_OR_CODE,
    PDF,
    AUDIO,
    IMAGE,
    VIDEO,
    APK,
    XAPK_BUNDLE,
    ARCHIVE,
    OTHER_BINARY
}

data class CompatibleApp(
    val label: String,
    val packageName: String,
    val activityName: String,
    val icon: Drawable,
    val effectiveMimeType: String
)

sealed class ExternalOpenResult {
    data object Launched : ExternalOpenResult()
    data class NoCompatibleApp(val message: String) : ExternalOpenResult()
    data class Error(val message: String) : ExternalOpenResult()
}

object ExternalAppHelper {

    private val AUDIO_EXTS = setOf(
        "mp3", "wav", "ogg", "flac", "aac", "m4a", "opus", "wma", "mid", "midi", "amr", "aiff"
    )
    private val IMAGE_EXTS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "ico"
    )
    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "flv", "wmv", "ts"
    )
    private val ARCHIVE_EXTS = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz",
        "lz4", "tlz4", "zst", "zstd", "tzst", "z"
    )
    private val XAPK_EXTS = setOf("xapk", "apks", "apkm")

    private val KNOWN_BINARY_OTHER = setOf(
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf", "odt", "ods", "odp",
        "ttf", "otf", "woff", "woff2", "eot",
        "exe", "dll", "bin", "iso", "img", "db", "sqlite",
        "aab", "dex", "so", "jar", "aar", "class", "o", "a"
    )

    fun getFileCategory(entry: FileEntry): FileCategory {
        if (entry.isDirectory) return FileCategory.FOLDER
        val lower = entry.name.lowercase(Locale.US)
        if (lower.endsWith(".tar.gz") ||
            lower.endsWith(".tar.bz2") ||
            lower.endsWith(".tar.xz") ||
            lower.endsWith(".tar.lz4") ||
            lower.endsWith(".tar.zst") ||
            lower.endsWith(".tar.zstd")
        ) {
            return FileCategory.ARCHIVE
        }
        return when (entry.extension.lowercase(Locale.US)) {
            "pdf" -> FileCategory.PDF
            in AUDIO_EXTS -> FileCategory.AUDIO
            in IMAGE_EXTS -> FileCategory.IMAGE
            in VIDEO_EXTS -> FileCategory.VIDEO
            "apk" -> FileCategory.APK
            in XAPK_EXTS -> FileCategory.XAPK_BUNDLE
            in ARCHIVE_EXTS -> FileCategory.ARCHIVE
            in KNOWN_BINARY_OTHER -> FileCategory.OTHER_BINARY
            else -> categoryFromMimeType(entry.mimeType) ?: FileCategory.TEXT_OR_CODE
        }
    }

    private fun categoryFromMimeType(rawMime: String?): FileCategory? {
        val mime = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.US)
            ?.takeIf { it.isNotEmpty() && it != "application/octet-stream" && it != "*/*" }
            ?: return null
        return when {
            mime == "application/pdf" -> FileCategory.PDF
            mime.startsWith("audio/") -> FileCategory.AUDIO
            mime.startsWith("image/") -> FileCategory.IMAGE
            mime.startsWith("video/") -> FileCategory.VIDEO
            mime == "application/vnd.android.package-archive" -> FileCategory.APK
            mime == "application/xapk-package-archive" ||
                mime == "application/vnd.apkm" ||
                mime == "application/apks" ||
                mime == "application/vnd.android.apks" -> FileCategory.XAPK_BUNDLE
            mime in setOf(
                "application/zip",
                "application/x-zip",
                "application/x-zip-compressed",
                "multipart/x-zip",
                "application/rar",
                "application/x-rar",
                "application/x-rar-compressed",
                "application/vnd.rar",
                "application/7z",
                "application/x-7z",
                "application/x-7z-compressed",
                "application/tar",
                "application/x-tar",
                "application/x-gtar",
                "application/gzip",
                "application/x-gzip",
                "application/x-compressed-tar",
                "application/x-bzip2",
                "application/bzip2",
                "application/x-xz",
                "application/xz",
                "application/x-lz4",
                "application/lz4",
                "application/zstd",
                "application/x-zstd"
            ) -> FileCategory.ARCHIVE
            mime == "application/msword" ||
                mime == "application/rtf" ||
                mime == "text/rtf" ||
                mime.startsWith("application/vnd.openxmlformats-officedocument.") ||
                mime.startsWith("application/vnd.ms-") ||
                mime.startsWith("application/vnd.oasis.opendocument.") -> FileCategory.OTHER_BINARY
            mime.startsWith("text/") ||
                mime == "application/json" ||
                mime == "application/xml" ||
                mime == "application/javascript" ||
                mime == "application/x-javascript" -> FileCategory.TEXT_OR_CODE
            else -> null
        }
    }

    fun isArchiveFile(entry: FileEntry): Boolean {
        val cat = getFileCategory(entry)
        return cat == FileCategory.ARCHIVE || cat == FileCategory.XAPK_BUNDLE
    }

    fun describeFileType(entry: FileEntry): String {
        if (entry.isDirectory) return "Folder"
        val ext = entry.extension.uppercase(Locale.US)
        return when (getFileCategory(entry)) {
            FileCategory.PDF -> "PDF Document"
            FileCategory.AUDIO -> if (ext.isNotEmpty()) "$ext Audio" else "Audio File"
            FileCategory.IMAGE -> if (ext.isNotEmpty()) "$ext Image" else "Image File"
            FileCategory.VIDEO -> if (ext.isNotEmpty()) "$ext Video" else "Video File"
            FileCategory.APK -> "Android Package (APK)"
            FileCategory.XAPK_BUNDLE -> "Android App Bundle (${ext.ifEmpty { "XAPK" }})"
            FileCategory.ARCHIVE -> if (ext.isNotEmpty()) "$ext Archive" else "Archive"
            FileCategory.OTHER_BINARY -> if (ext.isNotEmpty()) "$ext File" else "Binary File"
            FileCategory.TEXT_OR_CODE -> if (ext.isNotEmpty()) "$ext Text / Source" else "Plain Text"
            FileCategory.FOLDER -> "Folder"
        }
    }

    fun getAccurateMimeType(fileName: String, fallbackMime: String? = null): String {
        val lower = fileName.lowercase(Locale.US)
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return "application/gzip"
        if (lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2")) return "application/x-bzip2"
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) return "application/x-xz"
        if (lower.endsWith(".tar.lz4") || lower.endsWith(".tlz4")) return "application/x-lz4"
        if (lower.endsWith(".tar.zst") || lower.endsWith(".tar.zstd") || lower.endsWith(".tzst")) return "application/zstd"

        val ext = lower.substringAfterLast('.', "")
        if (ext.isEmpty()) return fallbackMime ?: "application/octet-stream"
        return when (ext) {
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "rtf" -> "application/rtf"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            "wma" -> "audio/x-ms-wma"
            "mid", "midi" -> "audio/midi"
            "amr" -> "audio/amr"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heif"
            "avif" -> "image/avif"
            "svg" -> "image/svg+xml"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "flv" -> "video/x-flv"
            "wmv" -> "video/x-ms-wmv"
            "apk" -> "application/vnd.android.package-archive"
            "xapk", "apks", "apkm", "zip" -> "application/zip"
            "rar" -> "application/x-rar-compressed"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            "bz2" -> "application/x-bzip2"
            "xz" -> "application/x-xz"
            "lz4", "tlz4" -> "application/x-lz4"
            "zst", "zstd", "tzst" -> "application/zstd"
            "json", "json5" -> "application/json"
            "xml", "xsd", "xsl" -> "application/xml"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "csv" -> "text/csv"
            "js", "mjs", "ts" -> "application/javascript"
            "md", "markdown" -> "text/markdown"
            "txt", "log", "kt", "kts", "java", "py", "sh", "yaml", "yml", "sql", "ini", "conf" -> "text/plain"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: fallbackMime
                ?: "application/octet-stream"
        }
    }

    fun getShareableUri(context: Context, entry: FileEntry): Uri? {
        if (entry.localPath != null) {
            val file = File(entry.localPath)
            if (!file.exists()) return null
            return runCatching {
                FileProvider.getUriForFile(
                    context,
                    "${BuildConfig.APPLICATION_ID}.fileprovider",
                    file
                )
            }.getOrNull()
        }
        return entry.contentUri
    }

    fun getShareableUriForFile(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            file
        )
    }

    fun queryCompatibleApps(
        context: Context,
        uri: Uri,
        mimeType: String,
        includeSelf: Boolean = false
    ): List<CompatibleApp> {
        val candidates = LinkedHashMap<String, CompatibleApp>()
        val pm = context.packageManager
        val selfPkg = context.packageName

        val mimeCandidates = buildList {
            add(mimeType)
            when {
                mimeType.startsWith("audio/") -> add("audio/*")
                mimeType.startsWith("image/") -> add("image/*")
                mimeType.startsWith("video/") -> add("video/*")
                mimeType.startsWith("text/") || mimeType == "application/json" ||
                    mimeType == "application/xml" || mimeType == "application/javascript" -> add("text/*")
                mimeType == "application/x-rar-compressed" -> {
                    add("application/vnd.rar")
                    add("application/zip")
                }
                mimeType == "application/x-7z-compressed" || mimeType == "application/x-tar" -> {
                    add("application/zip")
                }
            }
        }.distinct()

        for (candidateMime in mimeCandidates) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, candidateMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val resolves = queryActivitiesCompat(pm, intent)
            for (info in resolves) {
                val actInfo = info.activityInfo ?: continue
                val pkg = actInfo.packageName ?: continue
                if (pkg == "android" || pkg == "com.android.internal.app") continue
                if (!includeSelf && pkg == selfPkg) continue
                val key = "$pkg/${actInfo.name}"
                if (!candidates.containsKey(key)) {
                    val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
                    val icon = runCatching { info.loadIcon(pm) }.getOrElse { pm.defaultActivityIcon }
                    candidates[key] = CompatibleApp(
                        label = label,
                        packageName = pkg,
                        activityName = actInfo.name,
                        icon = icon,
                        effectiveMimeType = candidateMime
                    )
                }
            }
        }
        return candidates.values.toList()
    }

    fun openFileWithDefaultSystemFlow(
        context: Context,
        file: File,
        displayName: String = file.name,
        mimeType: String? = null
    ): ExternalOpenResult {
        val uri = runCatching { getShareableUriForFile(context, file) }.getOrNull()
            ?: return ExternalOpenResult.Error("File cannot be shared.")
        val entryHint = FileEntry(
            id = file.absolutePath,
            name = displayName,
            isDirectory = false,
            sizeBytes = file.length(),
            lastModifiedMillis = file.lastModified(),
            mimeType = mimeType,
            extension = displayName.substringAfterLast('.', "").lowercase(Locale.US),
            isWritable = file.canWrite(),
            localPath = file.absolutePath
        )
        return openUriWithDetectedExternalApps(
            context = context,
            uri = uri,
            displayName = displayName,
            rawMimeType = mimeType,
            category = getFileCategory(entryHint)
        )
    }

    fun openWithDefaultSystemFlow(context: Context, entry: FileEntry): ExternalOpenResult {
        val uri = getShareableUri(context, entry)
            ?: return ExternalOpenResult.Error("File is unavailable or cannot be shared.")
        return openUriWithDetectedExternalApps(
            context = context,
            uri = uri,
            displayName = entry.name,
            rawMimeType = entry.mimeType,
            category = getFileCategory(entry)
        )
    }

    private fun openUriWithDetectedExternalApps(
        context: Context,
        uri: Uri,
        displayName: String,
        rawMimeType: String?,
        category: FileCategory
    ): ExternalOpenResult {
        val mime = getAccurateMimeType(displayName, rawMimeType)
        val apps = queryCompatibleApps(context, uri, mime, includeSelf = false)
        if (apps.isEmpty() && category != FileCategory.APK) {
            val message = when (category) {
                FileCategory.PDF ->
                    "No installed PDF reader app found to open \"$displayName\". Please install a PDF reader app and try again."
                FileCategory.AUDIO ->
                    "No installed music player app found to open \"$displayName\". Please install a music or audio player app and try again."
                FileCategory.IMAGE ->
                    "No installed gallery or photo viewer app found to open \"$displayName\". Please install a gallery or photo viewer app and try again."
                FileCategory.VIDEO ->
                    "No installed video player app found to open \"$displayName\". Please install a video player app and try again."
                FileCategory.ARCHIVE, FileCategory.XAPK_BUNDLE ->
                    "No installed archive manager app found to open \"$displayName\"."
                else ->
                    "No installed compatible app found to open \"$displayName\"."
            }
            return ExternalOpenResult.NoCompatibleApp(message)
        }

        if (apps.size == 1) {
            return openWithSpecificApp(context, uri, apps.first())
        }

        val launchMime = apps.firstOrNull { it.effectiveMimeType == mime }?.effectiveMimeType
            ?: apps.firstOrNull()?.effectiveMimeType
            ?: mime

        val isNonActivity = context !is android.app.Activity
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, launchMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (isNonActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val pm = context.packageManager
        val resolvedDefault = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(viewIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(viewIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val resolvedPkg = resolvedDefault?.activityInfo?.packageName
        val isExternalDefault = resolvedPkg != null &&
            resolvedPkg != context.packageName &&
            resolvedPkg != "android" &&
            resolvedPkg != "com.android.internal.app" &&
            !resolvedPkg.contains("resolver", ignoreCase = true)

        return try {
            if (isExternalDefault) {
                context.startActivity(viewIntent)
            } else {
                val chooser = Intent.createChooser(viewIntent, "Open \"$displayName\" with").apply {
                    if (isNonActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(
                        Intent.EXTRA_EXCLUDE_COMPONENTS,
                        arrayOf(ComponentName(context.packageName, "com.example.MainActivity"))
                    )
                }
                context.startActivity(chooser)
            }
            ExternalOpenResult.Launched
        } catch (_: ActivityNotFoundException) {
            ExternalOpenResult.NoCompatibleApp("No installed app can open \"$displayName\".")
        } catch (e: Exception) {
            ExternalOpenResult.Error(e.message ?: "Unable to open file with external app.")
        }
    }

    fun openWithSpecificApp(
        context: Context,
        uri: Uri,
        app: CompatibleApp
    ): ExternalOpenResult {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, app.effectiveMimeType)
            component = ComponentName(app.packageName, app.activityName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            ExternalOpenResult.Launched
        } catch (e: Exception) {
            ExternalOpenResult.Error(e.message ?: "Could not launch ${app.label}")
        }
    }

    fun openWithSystemChooser(
        context: Context,
        uri: Uri,
        mimeType: String,
        chooserTitle: String
    ): ExternalOpenResult {
        val targetIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            val chooser = Intent.createChooser(targetIntent, chooserTitle).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(
                    Intent.EXTRA_EXCLUDE_COMPONENTS,
                    arrayOf(ComponentName(context.packageName, "com.example.MainActivity"))
                )
            }
            context.startActivity(chooser)
            ExternalOpenResult.Launched
        } catch (_: ActivityNotFoundException) {
            ExternalOpenResult.NoCompatibleApp("No compatible app is installed on this device.")
        } catch (e: Exception) {
            ExternalOpenResult.Error(e.message ?: "Unable to open chooser")
        }
    }

    fun shareEntries(context: Context, entries: List<FileEntry>, chooserTitle: String): ExternalOpenResult {
        val fileEntries = entries.filter { !it.isDirectory }
        if (fileEntries.isEmpty()) {
            return ExternalOpenResult.Error("Select at least one file to share (folders can be compressed to ZIP first).")
        }
        val uris = ArrayList<Uri>()
        val mimes = LinkedHashSet<String>()
        for (entry in fileEntries) {
            val uri = getShareableUri(context, entry) ?: continue
            uris.add(uri)
            mimes.add(getAccurateMimeType(entry.name, entry.mimeType))
        }
        if (uris.isEmpty()) {
            return ExternalOpenResult.Error("Unable to prepare selected file(s) for sharing.")
        }

        val commonMime = when {
            mimes.size == 1 -> mimes.first()
            mimes.all { it.startsWith("image/") } -> "image/*"
            mimes.all { it.startsWith("audio/") } -> "audio/*"
            mimes.all { it.startsWith("video/") } -> "video/*"
            mimes.all { it.startsWith("text/") } -> "text/*"
            else -> "*/*"
        }

        val shareIntent = if (uris.size == 1) {
            val singleUri = uris.first()
            Intent(Intent.ACTION_SEND).apply {
                type = commonMime
                putExtra(Intent.EXTRA_STREAM, singleUri)
                putExtra(Intent.EXTRA_SUBJECT, fileEntries.first().name)
                clipData = ClipData.newUri(context.contentResolver, fileEntries.first().name, singleUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonMime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                val clip = ClipData.newUri(context.contentResolver, fileEntries.first().name, uris.first())
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        return try {
            val chooser = Intent.createChooser(shareIntent, chooserTitle).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            ExternalOpenResult.Launched
        } catch (e: Exception) {
            ExternalOpenResult.Error(e.message ?: "Unable to share file(s).")
        }
    }

    @Suppress("DEPRECATION")
    private fun queryActivitiesCompat(pm: PackageManager, intent: Intent): List<ResolveInfo> {
        val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            pm.queryIntentActivities(intent, flags)
        }
    }
}
