package com.example

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.data.PreferencesRepository
import com.example.data.StorageRepository
import com.example.model.EditorSettings
import com.example.model.FileEntry
import com.example.util.ExternalAppHelper
import com.example.util.ExternalOpenResult
import com.example.util.FileCategory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context and default settings`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("TextPad", appName)

        val defaults = EditorSettings()
        assertTrue("Word wrap should default ON", defaults.wordWrap)
        assertEquals(4, defaults.indentSize)
    }

    @Test
    fun `manifest resolves MainActivity singleTask for all supported view and share intents`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage(context.packageName)
        }
        val launcherMatches = @Suppress("DEPRECATION") pm.queryIntentActivities(launcherIntent, 0)
        val mainResolve = launcherMatches.firstOrNull {
            it.activityInfo?.name == MainActivity::class.java.name
        }
        assertNotNull("Expected MainActivity launcher resolve info", mainResolve)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, mainResolve!!.activityInfo.launchMode)

        val viewCases = listOf(
            "content://org.telegram.messenger.provider/media/archive.zip" to "application/zip",
            "content://org.telegram.messenger.provider/media/archive.rar" to "application/x-rar-compressed",
            "content://org.telegram.messenger.provider/media/archive.7z" to "application/x-7z-compressed",
            "content://org.telegram.messenger.provider/media/archive.tar" to "application/x-tar",
            "content://org.telegram.messenger.provider/media/archive.tar.gz" to "application/gzip",
            "content://org.telegram.messenger.provider/media/archive.tar.lz4" to "application/x-lz4",
            "content://org.telegram.messenger.provider/media/archive.tar.zst" to "application/zstd",
            "content://com.whatsapp.provider.media/item/app.apk" to "application/vnd.android.package-archive",
            "content://org.telegram.messenger.provider/media/bundle.xapk" to "application/xapk-package-archive",
            "content://org.telegram.messenger.provider/media/readme.txt" to "text/plain",
            "content://org.telegram.messenger.provider/media/doc.pdf" to "application/pdf",
            "content://org.telegram.messenger.provider/media/legacy.doc" to "application/msword",
            "content://org.telegram.messenger.provider/media/report.docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "content://org.telegram.messenger.provider/media/photo.jpg" to "image/jpeg",
            "content://org.telegram.messenger.provider/media/graphic.png" to "image/png",
            "content://org.telegram.messenger.provider/media/sticker.webp" to "image/webp",
            "content://org.telegram.messenger.provider/media/clip.mp4" to "video/mp4",
            "content://org.telegram.messenger.provider/media/song.mp3" to "audio/mpeg",
            "content://org.telegram.messenger.provider/media/unknown.bin" to "application/octet-stream",
            "file:///storage/emulated/0/Download/sample.zip" to "application/zip",
            "content://org.telegram.messenger.provider/media/no_mime.zip" to null,
            "file:///storage/emulated/0/Download/no_mime.7z" to null
        )

        for ((uriString, mime) in viewCases) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                val parsed = Uri.parse(uriString)
                if (mime != null) {
                    setDataAndType(parsed, mime)
                } else {
                    data = parsed
                }
            }
            val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            assertTrue(
                "Expected MainActivity to resolve ACTION_VIEW for uri=$uriString mime=$mime",
                matches.any { it.activityInfo?.name == MainActivity::class.java.name }
            )
        }

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("content://org.telegram.messenger.provider/media/a.zip"))
        }
        val sendMatches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(sendIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(sendIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        assertTrue(sendMatches.any { it.activityInfo?.name == MainActivity::class.java.name })

        val sendMultipleIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(
                Intent.EXTRA_STREAM,
                arrayListOf(Uri.parse("content://org.telegram.messenger.provider/media/a.zip"))
            )
        }
        val multiMatches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(sendMultipleIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(sendMultipleIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        assertTrue(multiMatches.any { it.activityInfo?.name == MainActivity::class.java.name })
    }

    @Test
    fun `file category uses mimeType fallback when extension is missing`() {
        val base = FileEntry(
            id = "id_1",
            name = "attachment",
            isDirectory = false,
            sizeBytes = 100L,
            lastModifiedMillis = 1L,
            mimeType = "application/zip",
            extension = "",
            isWritable = false
        )
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(base))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(base.copy(mimeType = "application/x-rar-compressed")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(base.copy(mimeType = "application/x-7z-compressed")))
        assertEquals(FileCategory.APK, ExternalAppHelper.getFileCategory(base.copy(mimeType = "application/vnd.android.package-archive")))
        assertEquals(FileCategory.XAPK_BUNDLE, ExternalAppHelper.getFileCategory(base.copy(mimeType = "application/xapk-package-archive")))
        assertEquals(FileCategory.PDF, ExternalAppHelper.getFileCategory(base.copy(mimeType = "application/pdf")))
        assertEquals(
            FileCategory.OTHER_BINARY,
            ExternalAppHelper.getFileCategory(base.copy(mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        )
        assertEquals(FileCategory.IMAGE, ExternalAppHelper.getFileCategory(base.copy(mimeType = "image/webp")))
        assertEquals(FileCategory.VIDEO, ExternalAppHelper.getFileCategory(base.copy(mimeType = "video/mp4")))
        assertEquals(FileCategory.AUDIO, ExternalAppHelper.getFileCategory(base.copy(mimeType = "audio/mpeg")))
        assertEquals(FileCategory.TEXT_OR_CODE, ExternalAppHelper.getFileCategory(base.copy(mimeType = "text/plain; charset=utf-8")))
    }

    @Test
    fun `incoming file cache infers pdf extension when missing from uri`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = StorageRepository(context)
        val rawFile = File(context.cacheDir, "telegram_attachment_noext")
        try {
            rawFile.writeBytes("%PDF-1.4\n%fake".toByteArray())
            val entry = repo.copyIncomingUriToCache(
                Uri.fromFile(rawFile),
                "application/octet-stream",
                "org.telegram.messenger"
            ).getOrThrow()
            assertTrue(entry.name.endsWith(".pdf"))
            assertEquals(FileCategory.PDF, ExternalAppHelper.getFileCategory(entry))
            val persistedFile = File(entry.localPath!!)
            assertTrue(persistedFile.exists())
            assertTrue(persistedFile.absolutePath.contains(StorageRepository.RECEIVED_FILES_DIR_NAME))

            // Even after source file is removed, TextPad's persistent copy remains intact
            rawFile.delete()
            assertTrue(persistedFile.exists())
        } finally {
            rawFile.delete()
        }
    }

    @Test
    fun `incoming file cache infers zip apk xapk and docx extensions from container contents`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = StorageRepository(context)
        val zipSrc = File(context.cacheDir, "noext_zip")
        val docxSrc = File(context.cacheDir, "noext_docx")
        val apkSrc = File(context.cacheDir, "noext_apk")
        val xapkSrc = File(context.cacheDir, "noext_xapk")
        try {
            ZipOutputStream(zipSrc.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("hello.txt"))
                zos.write("hello".toByteArray())
                zos.closeEntry()
            }
            ZipOutputStream(docxSrc.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write("<w:document/>".toByteArray())
                zos.closeEntry()
            }
            ZipOutputStream(apkSrc.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(byteArrayOf(0x03, 0x00))
                zos.closeEntry()
            }
            ZipOutputStream(xapkSrc.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write("{}".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("base.apk"))
                zos.write(byteArrayOf(0x50, 0x4B))
                zos.closeEntry()
            }

            val zipEntry = repo.copyIncomingUriToCache(Uri.fromFile(zipSrc), "application/octet-stream").getOrThrow()
            assertEquals("zip", zipEntry.extension)
            assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(zipEntry))

            val docxEntry = repo.copyIncomingUriToCache(Uri.fromFile(docxSrc), "application/octet-stream").getOrThrow()
            assertEquals("docx", docxEntry.extension)
            assertEquals(FileCategory.OTHER_BINARY, ExternalAppHelper.getFileCategory(docxEntry))

            val apkEntry = repo.copyIncomingUriToCache(Uri.fromFile(apkSrc), "application/octet-stream").getOrThrow()
            assertEquals("apk", apkEntry.extension)
            assertEquals(FileCategory.APK, ExternalAppHelper.getFileCategory(apkEntry))

            val xapkEntry = repo.copyIncomingUriToCache(Uri.fromFile(xapkSrc), "application/octet-stream").getOrThrow()
            assertEquals("xapk", xapkEntry.extension)
            assertEquals(FileCategory.XAPK_BUNDLE, ExternalAppHelper.getFileCategory(xapkEntry))
        } finally {
            zipSrc.delete()
            docxSrc.delete()
            apkSrc.delete()
            xapkSrc.delete()
        }
    }

    @Test
    fun `recent files database deduplicates and persists telegram shared files across restarts`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storageRepo = StorageRepository(context)
        val prefs1 = PreferencesRepository(context)
        prefs1.clearRecentFiles()

        val fakeSource = File(context.cacheDir, "notes_from_telegram.pdf")
        try {
            fakeSource.writeBytes("%PDF-1.5\n%hello".toByteArray())
            val telegramUri = Uri.parse("content://org.telegram.messenger.provider/cache/notes_from_telegram.pdf")

            // Copy from real file URI first, then simulate Telegram content URI origin & dedupe
            val copied1 = storageRepo.copyIncomingUriToCache(
                Uri.fromFile(fakeSource),
                "application/pdf",
                "org.telegram.messenger"
            ).getOrThrow().copy(
                contentUri = telegramUri,
                sourceUriString = telegramUri.toString(),
                displayLocationHint = "Telegram • TextPad Storage"
            )
            prefs1.recordFileOpened(copied1)

            // Re-open/re-share the exact same file: should update timestamp without duplicating
            Thread.sleep(5L)
            val firstOpenedAt = prefs1.recentFiles.first().single().openedAtMillis
            Thread.sleep(5L)
            prefs1.recordFileOpened(copied1)

            val afterDedupe = prefs1.recentFiles.first()
            assertEquals(1, afterDedupe.size)
            val saved = afterDedupe.single()
            assertEquals("notes_from_telegram.pdf", saved.name)
            assertEquals("Telegram • TextPad Storage", saved.locationHint)
            assertEquals("application/pdf", saved.mimeType)
            assertNull("Persistent received file must not depend on expired content URI", saved.contentUriString)
            assertNotNull(saved.localPath)
            assertTrue(File(saved.localPath!!).exists())
            assertTrue(saved.openedAtMillis >= firstOpenedAt)

            // Delete original source file and construct a fresh PreferencesRepository (simulating app restart)
            fakeSource.delete()
            val prefs2 = PreferencesRepository(context)
            // Poll briefly for async init load from SQLite
            var reloaded = prefs2.recentFiles.first()
            var attempts = 0
            while (reloaded.isEmpty() && attempts < 20) {
                Thread.sleep(25L)
                reloaded = prefs2.recentFiles.first()
                attempts++
            }
            assertEquals(1, reloaded.size)
            val restoredEntry = reloaded.single().toFileEntry()
            assertEquals("notes_from_telegram.pdf", restoredEntry.name)
            assertTrue(File(restoredEntry.localPath!!).exists())
            assertEquals("Telegram • TextPad Storage", restoredEntry.displayLocationHint)
        } finally {
            fakeSource.delete()
            prefs1.clearRecentFiles()
        }
    }

    @Test
    fun `manifest declares FileTransferService as dataSync foreground service`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val component = android.content.ComponentName(context, com.example.transfer.FileTransferService::class.java)
        val serviceInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(component, 0)
        }
        assertEquals(false, serviceInfo.exported)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, serviceInfo.foregroundServiceType)
        }
    }

    @Test
    fun `external open returns helpful messages when no compatible external app is installed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testFiles = listOf(
            "manual.pdf" to "PDF reader",
            "track.mp3" to "music player",
            "snapshot.jpg" to "gallery or photo viewer",
            "movie.mp4" to "video player"
        )
        val created = mutableListOf<File>()
        try {
            for ((name, expectedPhrase) in testFiles) {
                val file = File(context.filesDir, name).apply { writeText("test") }
                created.add(file)
                val res = ExternalAppHelper.openFileWithDefaultSystemFlow(context, file)
                assertTrue(
                    "Expected NoCompatibleApp for $name, got $res",
                    res is ExternalOpenResult.NoCompatibleApp
                )
                val msg = (res as ExternalOpenResult.NoCompatibleApp).message
                assertTrue(
                    "Expected '$expectedPhrase' in message: $msg",
                    msg.contains(expectedPhrase, ignoreCase = true)
                )
            }
        } finally {
            created.forEach { it.delete() }
        }
    }

    @Test
    fun `external open launches detected external pdf reader instead of TextPad`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context as android.app.Application
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val extComponent = android.content.ComponentName("com.example.pdfviewer", "com.example.pdfviewer.ReaderActivity")
        val resolveInfo = android.content.pm.ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = extComponent.packageName
                name = extComponent.className
                exported = true
            }
        }
        val filter = android.content.IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("content")
            addDataType("application/pdf")
        }
        shadowPm.addActivityIfNotPresent(extComponent)
        shadowPm.addIntentFilterForActivity(extComponent, filter)

        val pdfFile = File(context.filesDir, "sample.pdf").apply { writeBytes("%PDF-1.4".toByteArray()) }
        try {
            val result = ExternalAppHelper.openFileWithDefaultSystemFlow(context, pdfFile)
            assertEquals("Expected Launched but got $result", ExternalOpenResult.Launched, result)
            val started = Shadows.shadowOf(app).nextStartedActivity
            assertNotNull("Expected external PDF viewer activity to launch", started)
            assertEquals(extComponent, started.component)
        } finally {
            pdfFile.delete()
        }
    }
}
