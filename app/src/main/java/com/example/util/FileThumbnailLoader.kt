package com.example.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.LruCache
import com.example.archive.ArchiveManager
import com.example.installer.ApkPackageInspector
import com.example.model.FileEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.roundToInt

enum class ThumbnailKind {
    IMAGE,
    APP_ICON
}

data class LoadedThumbnail(
    val bitmap: Bitmap,
    val kind: ThumbnailKind
)

object FileThumbnailLoader {

    private const val IMAGE_THUMB_MAX_PX = 144
    private const val APP_ICON_TARGET_PX = 108
    private const val MAX_SAF_OR_ARCHIVE_PKG_BYTES = 80L * 1024L * 1024L
    private const val MAX_ARCHIVE_IMAGE_BYTES = 30L * 1024L * 1024L

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    private val SUPPORTED_IMAGE_EXTS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "ico"
    )

    private val maxMemoryBytes = (Runtime.getRuntime().maxMemory() / 8L)
        .coerceIn(8L * 1024L * 1024L, 28L * 1024L * 1024L)
        .toInt()

    private val memoryCache = object : LruCache<String, LoadedThumbnail>(maxMemoryBytes) {
        override fun sizeOf(key: String, value: LoadedThumbnail): Int {
            return value.bitmap.allocationByteCount.coerceAtLeast(1024)
        }
    }

    private val negativeCache = LruCache<String, Boolean>(512)
    private val keyLocks = ConcurrentHashMap<String, Any>()

    @OptIn(ExperimentalCoroutinesApi::class)
    val decodeDispatcher = Dispatchers.IO.limitedParallelism(3)

    val loaderScope = CoroutineScope(SupervisorJob() + decodeDispatcher)

    fun cacheKeyFor(
        entry: FileEntry,
        currentFolderPath: String?,
        searchBasePath: String?
    ): String? {
        if (entry.isDirectory) {
            val pkg = extractPackageNameIfAppDataFolder(entry, currentFolderPath, searchBasePath)
                ?: return null
            return "appdata:$pkg"
        }
        val cat = ExternalAppHelper.getFileCategory(entry)
        return when {
            cat == FileCategory.APK || cat == FileCategory.XAPK_BUNDLE ->
                "pkg:${entry.id}:${entry.lastModifiedMillis}:${entry.sizeBytes}"
            entry.extension.lowercase(Locale.US) in SUPPORTED_IMAGE_EXTS ->
                "img:${entry.id}:${entry.lastModifiedMillis}:${entry.sizeBytes}"
            else -> null
        }
    }

    fun getFromMemoryCache(key: String): LoadedThumbnail? = memoryCache.get(key)

    fun isNegativeCached(key: String): Boolean = negativeCache.get(key) == true

    fun extractPackageNameIfAppDataFolder(
        entry: FileEntry,
        currentFolderPath: String?,
        searchBasePath: String?
    ): String? {
        if (!entry.isDirectory) return null
        val folderName = entry.name.trim()
        if (!PACKAGE_NAME_REGEX.matches(folderName)) return null

        val parentCandidates = buildList {
            entry.localPath?.let { path ->
                File(path).parent?.let(::add)
            }
            entry.contentUri?.let { uri ->
                val lastSeg = uri.lastPathSegment
                if (!lastSeg.isNullOrBlank()) {
                    val colonPart = lastSeg.substringAfter(':', lastSeg)
                    val parentPart = colonPart.substringBeforeLast('/', "")
                    if (parentPart.isNotEmpty()) add("/$parentPart")
                }
            }
            entry.displayLocationHint?.let(::add)
            currentFolderPath?.let(::add)
            searchBasePath?.let(::add)
        }

        val isInsideAndroidAppDir = parentCandidates.any { raw ->
            val norm = raw.replace('\\', '/').trimEnd('/').lowercase(Locale.US)
            norm.endsWith("/android/data") ||
                norm.endsWith("/android/obb") ||
                norm.endsWith("/android/media") ||
                norm == "android/data" ||
                norm == "android/obb" ||
                norm == "android/media"
        }

        return if (isInsideAndroidAppDir) folderName else null
    }

    suspend fun loadThumbnail(
        context: Context,
        entry: FileEntry,
        currentFolderPath: String?,
        searchBasePath: String?
    ): LoadedThumbnail? {
        val key = cacheKeyFor(entry, currentFolderPath, searchBasePath) ?: return null
        memoryCache.get(key)?.let { return it }
        if (negativeCache.get(key) == true) return null

        return withContext(decodeDispatcher) {
            val lock = keyLocks.getOrPut(key) { Any() }
            synchronized(lock) {
                memoryCache.get(key)?.let { return@withContext it }
                if (negativeCache.get(key) == true) return@withContext null

                val decoded: LoadedThumbnail? = try {
                    when {
                        key.startsWith("appdata:") -> {
                            val pkg = key.removePrefix("appdata:")
                            decodeInstalledAppIcon(context, pkg)?.let {
                                LoadedThumbnail(it, ThumbnailKind.APP_ICON)
                            }
                        }

                        key.startsWith("pkg:") -> {
                            val cat = ExternalAppHelper.getFileCategory(entry)
                            val bmp = if (cat == FileCategory.XAPK_BUNDLE) {
                                decodeXapkIcon(context, entry)
                            } else {
                                decodeApkIcon(context, entry)
                            }
                            bmp?.let { LoadedThumbnail(it, ThumbnailKind.APP_ICON) }
                        }

                        key.startsWith("img:") -> {
                            decodeImageThumbnail(context, entry)?.let {
                                LoadedThumbnail(it, ThumbnailKind.IMAGE)
                            }
                        }

                        else -> null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }

                if (decoded != null) {
                    memoryCache.put(key, decoded)
                } else {
                    negativeCache.put(key, true)
                }
                decoded
            }
        }
    }

    private fun decodeInstalledAppIcon(context: Context, packageName: String): Bitmap? {
        val pm = context.packageManager
        val appInfo = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull() ?: return null
        val drawable = runCatching { appInfo.loadIcon(pm) }.getOrNull() ?: return null
        return drawableToBitmap(drawable, APP_ICON_TARGET_PX)
    }

    private fun decodeApkIcon(context: Context, entry: FileEntry): Bitmap? {
        val localPath = entry.localPath
        if (localPath != null) {
            val f = File(localPath)
            if (!f.exists() || !f.canRead()) return null
            return extractApkFileIcon(context, f.absolutePath)
        }

        if (entry.sizeBytes > MAX_SAF_OR_ARCHIVE_PKG_BYTES) return null

        val tempFile = materializeTempCopy(context, entry, ".apk") ?: return null
        return try {
            extractApkFileIcon(context, tempFile.absolutePath)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun decodeXapkIcon(context: Context, entry: FileEntry): Bitmap? {
        val localPath = entry.localPath
        if (localPath != null) {
            val f = File(localPath)
            if (!f.exists() || !f.canRead()) return null
            return extractBundleFileIcon(context, f)
        }

        if (entry.sizeBytes > MAX_SAF_OR_ARCHIVE_PKG_BYTES) return null

        val ext = entry.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ".xapk"
        val tempFile = materializeTempCopy(context, entry, ext) ?: return null
        return try {
            extractBundleFileIcon(context, tempFile)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun extractApkFileIcon(context: Context, apkPath: String): Bitmap? {
        val pm = context.packageManager
        val pkgInfo = getArchiveInfoCompat(pm, apkPath) ?: return null
        val appInfo = pkgInfo.applicationInfo ?: return null
        appInfo.sourceDir = apkPath
        appInfo.publicSourceDir = apkPath
        val drawable = runCatching { appInfo.loadIcon(pm) }.getOrNull() ?: return null
        return drawableToBitmap(drawable, APP_ICON_TARGET_PX)
    }

    private fun extractBundleFileIcon(context: Context, bundleFile: File): Bitmap? {
        return runCatching {
            ZipFile(bundleFile).use { zip ->
                val entriesList = zip.entries().toList().filter { !it.isDirectory }
                val manifestEntry = entriesList.firstOrNull {
                    it.name.equals("manifest.json", ignoreCase = true) ||
                        it.name.equals("info.json", ignoreCase = true)
                }
                val manifestInfo = manifestEntry?.let { entry ->
                    runCatching {
                        zip.getInputStream(entry).bufferedReader().use { r ->
                            ApkPackageInspector.parseXapkManifest(r.readText())
                        }
                    }.getOrNull()
                }

                // 1. Check declared icon in manifest or standard icon.png/icon.webp inside the bundle
                val iconEntry = manifestInfo?.iconPath?.let { declared ->
                    entriesList.firstOrNull { it.name.equals(declared, ignoreCase = true) }
                } ?: entriesList.firstOrNull {
                    it.name.equals("icon.png", ignoreCase = true) ||
                        it.name.equals("icon.webp", ignoreCase = true) ||
                        it.name.equals("icon.jpg", ignoreCase = true)
                }

                if (iconEntry != null) {
                    val bmp = zip.getInputStream(iconEntry).use { stream ->
                        decodeSampledStream(stream.readBytes(), APP_ICON_TARGET_PX)
                    }
                    if (bmp != null) return@use bmp
                }

                // 2. Fallback: extract only the base APK entry inside the bundle to read its icon
                val apkEntries = entriesList.filter { it.name.lowercase(Locale.US).endsWith(".apk") }
                val baseHint = manifestInfo?.splits?.firstOrNull {
                    it.id.equals("base", ignoreCase = true)
                }?.file ?: apkEntries.firstOrNull {
                    it.name.substringAfterLast('/').equals("base.apk", ignoreCase = true)
                }?.name ?: apkEntries.firstOrNull()?.name

                val targetEntry = baseHint?.let { name ->
                    apkEntries.firstOrNull { it.name == name }
                } ?: return@use null

                val tempApk = File.createTempFile("xapk_thumb_", ".apk", ensureThumbCacheDir(context))
                try {
                    zip.getInputStream(targetEntry).use { input ->
                        FileOutputStream(tempApk).use { out ->
                            input.copyTo(out, bufferSize = 32 * 1024)
                        }
                    }
                    extractApkFileIcon(context, tempApk.absolutePath)
                } finally {
                    runCatching { tempApk.delete() }
                }
            }
        }.getOrNull()
    }

    private fun decodeImageThumbnail(context: Context, entry: FileEntry): Bitmap? {
        if (entry.localPath != null) {
            val file = File(entry.localPath)
            if (!file.exists() || !file.canRead()) return null
            return decodeImageFile(file)
        }

        if (entry.isInsideArchive) {
            val archivePath = entry.archivePath ?: return null
            val entryPath = entry.archiveEntryPath ?: return null
            if (entry.sizeBytes > MAX_ARCHIVE_IMAGE_BYTES) return null
            val archiveFile = File(archivePath)
            if (!archiveFile.exists()) return null

            val tempFile = File.createTempFile(
                "arch_img_",
                ".${entry.extension.ifEmpty { "tmp" }}",
                ensureThumbCacheDir(context)
            )
            return try {
                val ok = kotlinx.coroutines.runBlocking {
                    ArchiveManager.extractArchiveEntryToFile(
                        archiveFile = archiveFile,
                        displayName = entry.archiveDisplayName ?: archiveFile.name,
                        entryPath = entryPath,
                        destFile = tempFile,
                        password = entry.archivePassword
                    ).isSuccess
                }
                if (ok && tempFile.exists() && tempFile.length() > 0L) {
                    decodeImageFile(tempFile)
                } else {
                    null
                }
            } finally {
                runCatching { tempFile.delete() }
            }
        }

        val uri = entry.contentUri ?: return null
        return decodeImageUri(context, uri)
    }

    private fun decodeImageFile(file: File): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > 0 && h > 0) {
                        val maxDim = max(w, h)
                        if (maxDim > IMAGE_THUMB_MAX_PX) {
                            val scale = IMAGE_THUMB_MAX_PX.toFloat() / maxDim.toFloat()
                            decoder.setTargetSize(
                                (w * scale).roundToInt().coerceAtLeast(1),
                                (h * scale).roundToInt().coerceAtLeast(1)
                            )
                        }
                    }
                }
            }.getOrNull()
            if (decoded != null) {
                return centerCropSquare(decoded, IMAGE_THUMB_MAX_PX)
            }
        }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, IMAGE_THUMB_MAX_PX)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val rotated = applyExifOrientationIfNeeded(raw, file.absolutePath)
        return centerCropSquare(rotated, IMAGE_THUMB_MAX_PX)
    }

    private fun decodeImageUri(context: Context, uri: Uri): Bitmap? {
        // Fast system-cached document thumbnail when provided by external storage provider
        val docThumb = runCatching {
            DocumentsContract.getDocumentThumbnail(
                context.contentResolver,
                uri,
                Point(IMAGE_THUMB_MAX_PX, IMAGE_THUMB_MAX_PX),
                null
            )
        }.getOrNull()
        if (docThumb != null) {
            return centerCropSquare(docThumb, IMAGE_THUMB_MAX_PX)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > 0 && h > 0) {
                        val maxDim = max(w, h)
                        if (maxDim > IMAGE_THUMB_MAX_PX) {
                            val scale = IMAGE_THUMB_MAX_PX.toFloat() / maxDim.toFloat()
                            decoder.setTargetSize(
                                (w * scale).roundToInt().coerceAtLeast(1),
                                (h * scale).roundToInt().coerceAtLeast(1)
                            )
                        }
                    }
                }
            }.getOrNull()
            if (decoded != null) {
                return centerCropSquare(decoded, IMAGE_THUMB_MAX_PX)
            }
        }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOpts)
            }
        }
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, IMAGE_THUMB_MAX_PX)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        }.getOrNull() ?: return null

        return centerCropSquare(raw, IMAGE_THUMB_MAX_PX)
    }

    private fun decodeSampledStream(bytes: ByteArray, targetSize: Int): Bitmap? {
        if (bytes.isEmpty()) return null
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, targetSize)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun centerCropSquare(source: Bitmap, targetSize: Int): Bitmap {
        val side = minOf(source.width, source.height).coerceAtMost(targetSize)
        return runCatching {
            ThumbnailUtils.extractThumbnail(
                source,
                side,
                side,
                ThumbnailUtils.OPTIONS_RECYCLE_INPUT
            )
        }.getOrElse { source }
    }

    private fun applyExifOrientationIfNeeded(bitmap: Bitmap, path: String): Bitmap {
        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        }.getOrDefault(bitmap)
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqSize: Int): Int {
        var inSampleSize = 1
        if (height > reqSize || width > reqSize) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while ((halfHeight / inSampleSize) >= reqSize && (halfWidth / inSampleSize) >= reqSize) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun drawableToBitmap(drawable: Drawable, targetPx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            if (src.width <= targetPx && src.height <= targetPx && src.config != Bitmap.Config.HARDWARE) {
                return src
            }
            return Bitmap.createScaledBitmap(src, targetPx, targetPx, true)
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(targetPx) ?: targetPx
        val height = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(targetPx) ?: targetPx
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun materializeTempCopy(context: Context, entry: FileEntry, suffix: String): File? {
        val dir = ensureThumbCacheDir(context)
        val tempFile = File.createTempFile("thumb_", suffix, dir)
        return try {
            if (entry.isInsideArchive) {
                val archiveFile = entry.archivePath?.let(::File) ?: return null
                val entryPath = entry.archiveEntryPath ?: return null
                val ok = kotlinx.coroutines.runBlocking {
                    ArchiveManager.extractArchiveEntryToFile(
                        archiveFile = archiveFile,
                        displayName = entry.archiveDisplayName ?: archiveFile.name,
                        entryPath = entryPath,
                        destFile = tempFile,
                        password = entry.archivePassword
                    ).isSuccess
                }
                if (ok && tempFile.exists()) tempFile else {
                    runCatching { tempFile.delete() }
                    null
                }
            } else if (entry.contentUri != null) {
                context.contentResolver.openInputStream(entry.contentUri)?.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                } ?: run {
                    runCatching { tempFile.delete() }
                    return null
                }
                tempFile
            } else {
                runCatching { tempFile.delete() }
                null
            }
        } catch (_: Throwable) {
            runCatching { tempFile.delete() }
            null
        }
    }

    private fun ensureThumbCacheDir(context: Context): File {
        return File(context.cacheDir, "thumbs").apply { if (!exists()) mkdirs() }
    }

    @Suppress("DEPRECATION")
    private fun getArchiveInfoCompat(pm: PackageManager, apkPath: String): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkPath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                )
            } else {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_META_DATA)
            }
        }.getOrNull()
    }
}
