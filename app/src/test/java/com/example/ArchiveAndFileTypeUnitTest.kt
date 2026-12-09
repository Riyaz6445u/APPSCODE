package com.example

import com.example.archive.ArchiveCompressionLevel
import com.example.archive.ArchiveCreateFormat
import com.example.archive.ArchiveIncorrectPasswordException
import com.example.archive.ArchiveManager
import com.example.archive.ArchivePasswordRequiredException
import com.example.archive.ConflictAction
import com.example.archive.ConflictDecision
import com.example.data.StorageRepository
import com.example.installer.ApkPackageInspector
import com.example.model.FileEntry
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveAndFileTypeUnitTest {

    @Test
    fun `compress and extract multi-format archives preserve folder structure`() = runBlocking {
        val tempRoot = createTempDirCompat("multi_fmt_test")
        try {
            val srcDir = File(tempRoot, "project").apply { mkdirs() }
            val subDir = File(srcDir, "nested/deep").apply { mkdirs() }
            File(srcDir, "readme.txt").writeText("hello textpad")
            File(subDir, "config.json").writeText("{\"ok\":true}")

            for (format in ArchiveCreateFormat.values()) {
                val archiveFile = File(tempRoot, "backup.${format.extension}")
                val compressRes = ArchiveManager.compressArchive(
                    sources = listOf(srcDir),
                    outputFile = archiveFile,
                    format = format,
                    password = null,
                    onProgress = {}
                )
                assertTrue("Failed compress for $format: ${compressRes.exceptionOrNull()}", compressRes.isSuccess)
                assertTrue(archiveFile.exists() && archiveFile.length() > 0L)

                val summary = ArchiveManager.inspectArchive(archiveFile, archiveFile.name).getOrThrow()
                assertTrue("Expected entries for $format", summary.entryCount >= 2)

                val outDir = File(tempRoot, "extracted_${format.name}").apply { mkdirs() }
                val extractCount = ArchiveManager.extractArchive(
                    archiveFile = archiveFile,
                    displayName = archiveFile.name,
                    destDir = outDir,
                    password = null,
                    onConflict = null,
                    onProgress = {}
                ).getOrThrow()
                assertEquals("Extracted file count mismatch for $format", 2, extractCount)
                assertEquals("hello textpad", File(outDir, "project/readme.txt").readText())
                assertEquals("{\"ok\":true}", File(outDir, "project/nested/deep/config.json").readText())
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `password protected zip enforces password validation and extraction`() = runBlocking {
        val tempRoot = createTempDirCompat("zip_crypto_test")
        try {
            val srcFile = File(tempRoot, "secret.txt").apply {
                writeText("classified payload")
            }
            val encryptedZip = File(tempRoot, "vault.zip")
            val createRes = ArchiveManager.compressArchive(
                sources = listOf(srcFile),
                outputFile = encryptedZip,
                format = ArchiveCreateFormat.ZIP,
                password = "MyStrongPassword!",
                onProgress = {}
            )
            assertTrue(createRes.isSuccess)

            val summary = ArchiveManager.inspectArchive(encryptedZip, encryptedZip.name).getOrThrow()
            assertTrue(summary.isEncrypted)

            val outDir = File(tempRoot, "out").apply { mkdirs() }

            // 1. Missing password throws ArchivePasswordRequiredException
            val missingPwRes = ArchiveManager.extractArchive(
                archiveFile = encryptedZip,
                displayName = encryptedZip.name,
                destDir = outDir,
                password = null,
                onConflict = null,
                onProgress = {}
            )
            assertTrue(missingPwRes.exceptionOrNull() is ArchivePasswordRequiredException)

            // 2. Wrong password throws ArchiveIncorrectPasswordException
            val wrongPwRes = ArchiveManager.extractArchive(
                archiveFile = encryptedZip,
                displayName = encryptedZip.name,
                destDir = outDir,
                password = "WrongPassword",
                onConflict = null,
                onProgress = {}
            )
            assertTrue(wrongPwRes.exceptionOrNull() is ArchiveIncorrectPasswordException)
            assertFalse(File(outDir, "secret.txt").exists())

            // 3. Correct password succeeds
            val okRes = ArchiveManager.extractArchive(
                archiveFile = encryptedZip,
                displayName = encryptedZip.name,
                destDir = outDir,
                password = "MyStrongPassword!",
                onConflict = null,
                onProgress = {}
            )
            assertTrue(okRes.isSuccess)
            assertEquals("classified payload", File(outDir, "secret.txt").readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `extract conflict resolution handles skip rename replace and apply to all`() = runBlocking {
        val tempRoot = createTempDirCompat("conflict_test")
        try {
            val srcDir = File(tempRoot, "bundle").apply { mkdirs() }
            File(srcDir, "a.txt").writeText("new_a")
            File(srcDir, "b.txt").writeText("new_b")
            val archive = File(tempRoot, "bundle.zip")
            ArchiveManager.compressArchive(
                sources = listOf(srcDir),
                outputFile = archive,
                format = ArchiveCreateFormat.ZIP,
                onProgress = {}
            ).getOrThrow()

            // Skip with applyToAll preserves existing files
            val skipOut = File(tempRoot, "skip_out").apply { mkdirs() }
            File(skipOut, "bundle").mkdirs()
            File(skipOut, "bundle/a.txt").writeText("old_a")
            File(skipOut, "bundle/b.txt").writeText("old_b")
            var prompts = 0
            val skippedCount = ArchiveManager.extractArchive(
                archiveFile = archive,
                displayName = archive.name,
                destDir = skipOut,
                onConflict = { _, _ ->
                    prompts++
                    ConflictDecision(ConflictAction.SKIP, applyToAll = true)
                },
                onProgress = {}
            ).getOrThrow()
            assertEquals(1, prompts)
            assertEquals(0, skippedCount)
            assertEquals("old_a", File(skipOut, "bundle/a.txt").readText())
            assertEquals("old_b", File(skipOut, "bundle/b.txt").readText())

            // Rename keeps original and writes numbered copy
            val renameOut = File(tempRoot, "rename_out").apply { mkdirs() }
            File(renameOut, "bundle").mkdirs()
            File(renameOut, "bundle/a.txt").writeText("old_a")
            File(renameOut, "bundle/b.txt").writeText("old_b")
            val renamedCount = ArchiveManager.extractArchive(
                archiveFile = archive,
                displayName = archive.name,
                destDir = renameOut,
                onConflict = { _, _ ->
                    ConflictDecision(ConflictAction.RENAME, applyToAll = true)
                },
                onProgress = {}
            ).getOrThrow()
            assertEquals(2, renamedCount)
            assertEquals("old_a", File(renameOut, "bundle/a.txt").readText())
            assertEquals("new_a", File(renameOut, "bundle/a (1).txt").readText())
            assertEquals("new_b", File(renameOut, "bundle/b (1).txt").readText())

            // Replace overwrites existing files
            val replaceOut = File(tempRoot, "replace_out").apply { mkdirs() }
            File(replaceOut, "bundle").mkdirs()
            File(replaceOut, "bundle/a.txt").writeText("old_a")
            val replacedCount = ArchiveManager.extractArchive(
                archiveFile = archive,
                displayName = archive.name,
                destDir = replaceOut,
                onConflict = { _, _ ->
                    ConflictDecision(ConflictAction.REPLACE, applyToAll = false)
                },
                onProgress = {}
            ).getOrThrow()
            assertEquals(2, replacedCount)
            assertEquals("new_a", File(replaceOut, "bundle/a.txt").readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `extract zip blocks path traversal entry`() = runBlocking {
        val tempRoot = createTempDirCompat("zip_slip_test")
        try {
            val maliciousZip = File(tempRoot, "evil.zip")
            ZipOutputStream(FileOutputStream(maliciousZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../../escaped.txt"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            val destDir = File(tempRoot, "safe_out").apply { mkdirs() }
            val res = ArchiveManager.extractArchive(maliciousZip, "evil.zip", destDir) {}
            assertTrue(res.isFailure)
            assertFalse(File(tempRoot, "escaped.txt").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `select compatible split apks filters conflicting abis and puts base first`() {
        val entries = listOf(
            "config.armeabi_v7a.apk",
            "config.arm64_v8a.apk",
            "config.en.apk",
            "com.example.game.apk",
            "config.xxhdpi.apk"
        )
        val selected = ApkPackageInspector.selectCompatibleSplitApks(
            allApkEntries = entries,
            baseApkHint = "com.example.game.apk",
            supportedAbis = arrayOf("arm64-v8a", "armeabi-v7a")
        )
        assertEquals("com.example.game.apk", selected.first())
        assertTrue("config.arm64_v8a.apk" in selected)
        assertFalse("config.armeabi_v7a.apk" in selected)
        assertTrue("config.en.apk" in selected)
        assertTrue("config.xxhdpi.apk" in selected)
    }

    @Test
    fun `recursive storage search finds nested files folders extensions and respects hidden toggle`() = runBlocking {
        val tempRoot = createTempDirCompat("search_test")
        try {
            val docs = File(tempRoot, "Documents/Notes").apply { mkdirs() }
            val hidden = File(tempRoot, ".secret_folder").apply { mkdirs() }
            File(docs, "todo_list.txt").writeText("a")
            File(docs, "build.apk").writeText("b")
            File(hidden, ".hidden_todo.txt").writeText("c")

            val extMatches = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "*.txt",
                showHiddenFiles = false
            )
            assertEquals(listOf("todo_list.txt"), extMatches.map { it.name })

            val hiddenMatches = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "todo",
                showHiddenFiles = true
            )
            assertEquals(setOf("todo_list.txt", ".hidden_todo.txt"), hiddenMatches.map { it.name }.toSet())

            val folderMatch = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "Notes",
                showHiddenFiles = false
            )
            assertTrue(folderMatch.any { it.name == "Notes" && it.isDirectory })
            assertTrue(StorageRepository.matchesSearchQuery("installer_v2.apk", ".apk"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `file category and mime detection cover media pdf apk xapk archives`() {
        fun entry(name: String): FileEntry = FileEntry(
            id = name,
            name = name,
            isDirectory = false,
            sizeBytes = 100L,
            lastModifiedMillis = 0L,
            mimeType = null,
            extension = name.substringAfterLast('.', ""),
            isWritable = true
        )

        assertEquals(FileCategory.PDF, ExternalAppHelper.getFileCategory(entry("doc.pdf")))
        assertEquals("application/pdf", ExternalAppHelper.getAccurateMimeType("doc.pdf"))
        assertEquals(FileCategory.AUDIO, ExternalAppHelper.getFileCategory(entry("song.mp3")))
        assertEquals(FileCategory.IMAGE, ExternalAppHelper.getFileCategory(entry("photo.jpg")))
        assertEquals(FileCategory.VIDEO, ExternalAppHelper.getFileCategory(entry("clip.mp4")))
        assertEquals(FileCategory.APK, ExternalAppHelper.getFileCategory(entry("app.apk")))
        assertEquals(FileCategory.XAPK_BUNDLE, ExternalAppHelper.getFileCategory(entry("game.xapk")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("data.7z")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.gz")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.xz")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.bz2")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.lz4")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.zst")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.zstd")))
        assertEquals("application/zstd", ExternalAppHelper.getAccurateMimeType("bundle.tar.zst"))
        assertEquals("application/x-lz4", ExternalAppHelper.getAccurateMimeType("bundle.tar.lz4"))
        assertEquals(FileCategory.TEXT_OR_CODE, ExternalAppHelper.getFileCategory(entry("Main.kt")))
    }

    @Test
    fun `listArchiveDirectory synthesizes missing folders and extracts selected subset`() = runBlocking {
        val tempRoot = createTempDirCompat("archive_browse_test")
        try {
            val zipFile = File(tempRoot, "project.zip")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("app/src/Main.kt"))
                zos.write("fun main() {}".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("app/src/util/Helper.kt"))
                zos.write("object Helper".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("README.md"))
                zos.write("# Project".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry(".hidden/secret.txt"))
                zos.write("hidden".toByteArray())
                zos.closeEntry()
            }

            val rootListing = ArchiveManager.listArchiveDirectory(zipFile, zipFile.name, "").getOrThrow()
            val rootNames = rootListing.entries.map { it.name }.toSet()
            assertEquals(setOf("app", "README.md", ".hidden"), rootNames)
            val appFolder = rootListing.entries.first { it.name == "app" }
            assertTrue(appFolder.isDirectory)
            assertEquals(1L, appFolder.sizeBytes)

            val srcListing = ArchiveManager.listArchiveDirectory(zipFile, zipFile.name, "app/src").getOrThrow()
            assertEquals(setOf("Main.kt", "util"), srcListing.entries.map { it.name }.toSet())
            val utilFolder = srcListing.entries.first { it.name == "util" }
            assertTrue(utilFolder.isDirectory)
            assertEquals(1L, utilFolder.sizeBytes)

            // Search inside archive
            val visibleHits = ArchiveManager.searchArchiveEntries(
                archiveFile = zipFile,
                displayName = zipFile.name,
                query = ".kt",
                showHiddenFiles = false,
                matcher = StorageRepository::matchesSearchQuery
            ).getOrThrow()
            assertEquals(setOf("Main.kt", "Helper.kt"), visibleHits.map { it.name }.toSet())

            val hiddenOff = ArchiveManager.searchArchiveEntries(
                archiveFile = zipFile,
                displayName = zipFile.name,
                query = "secret",
                showHiddenFiles = false,
                matcher = StorageRepository::matchesSearchQuery
            ).getOrThrow()
            assertTrue(hiddenOff.isEmpty())

            val hiddenOn = ArchiveManager.searchArchiveEntries(
                archiveFile = zipFile,
                displayName = zipFile.name,
                query = "secret",
                showHiddenFiles = true,
                matcher = StorageRepository::matchesSearchQuery
            ).getOrThrow()
            assertEquals(listOf("secret.txt"), hiddenOn.map { it.name })

            // Extract selected folder relative to baseInnerPath = "app/src"
            val subOut = File(tempRoot, "sub_out").apply { mkdirs() }
            val count = ArchiveManager.extractSelectedArchiveEntries(
                archiveFile = zipFile,
                displayName = zipFile.name,
                selectedPaths = listOf("app/src/util" to true),
                baseInnerPath = "app/src",
                destDir = subOut,
                onProgress = {}
            ).getOrThrow()
            assertEquals(1, count)
            assertEquals("object Helper", File(subOut, "util/Helper.kt").readText())
            assertFalse(File(subOut, "Main.kt").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `updateZipEntry updates plain and encrypted zip entries while preserving encryption`() = runBlocking {
        val tempRoot = createTempDirCompat("zip_update_test")
        try {
            // 1. Plain ZIP edit
            val plainSrc = File(tempRoot, "plain_note.txt").apply { writeText("initial plain") }
            val plainZip = File(tempRoot, "plain.zip")
            ArchiveManager.compressArchive(
                sources = listOf(plainSrc),
                outputFile = plainZip,
                format = ArchiveCreateFormat.ZIP,
                onProgress = {}
            ).getOrThrow()

            ArchiveManager.updateZipEntry(
                archiveFile = plainZip,
                entryPath = "plain_note.txt",
                contentBytes = "edited plain text".toByteArray(),
                password = null
            ).getOrThrow()

            val extractedPlain = File(tempRoot, "check_plain.txt")
            ArchiveManager.extractArchiveEntryToFile(
                archiveFile = plainZip,
                displayName = plainZip.name,
                entryPath = "plain_note.txt",
                destFile = extractedPlain
            ).getOrThrow()
            assertEquals("edited plain text", extractedPlain.readText())

            // 2. Encrypted ZIP edit preserves encryption and validates password
            val secSrc = File(tempRoot, "vault_note.txt").apply { writeText("top secret v1") }
            val encZip = File(tempRoot, "encrypted.zip")
            ArchiveManager.compressArchive(
                sources = listOf(secSrc),
                outputFile = encZip,
                format = ArchiveCreateFormat.ZIP,
                password = "VaultPass99",
                onProgress = {}
            ).getOrThrow()

            val wrongRes = ArchiveManager.updateZipEntry(
                archiveFile = encZip,
                entryPath = "vault_note.txt",
                contentBytes = "hacked".toByteArray(),
                password = "BadPassword"
            )
            assertTrue(wrongRes.exceptionOrNull() is ArchiveIncorrectPasswordException)

            ArchiveManager.updateZipEntry(
                archiveFile = encZip,
                entryPath = "vault_note.txt",
                contentBytes = "top secret v2".toByteArray(),
                password = "VaultPass99"
            ).getOrThrow()

            assertTrue(ArchiveManager.isArchiveEntryEncrypted(encZip, encZip.name, "vault_note.txt"))
            val extractedEnc = File(tempRoot, "check_enc.txt")
            ArchiveManager.extractArchiveEntryToFile(
                archiveFile = encZip,
                displayName = encZip.name,
                entryPath = "vault_note.txt",
                destFile = extractedEnc,
                password = "VaultPass99"
            ).getOrThrow()
            assertEquals("top secret v2", extractedEnc.readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `password protected 7z enforces password validation extraction inspect and verify`() = runBlocking {
        val tempRoot = createTempDirCompat("sevenz_crypto_test")
        try {
            val srcDir = File(tempRoot, "vault_docs").apply { mkdirs() }
            File(srcDir, "secret.txt").writeText("classified 7z payload")
            val encrypted7z = File(tempRoot, "vault.7z")
            val createRes = ArchiveManager.compressArchive(
                sources = listOf(srcDir),
                outputFile = encrypted7z,
                format = ArchiveCreateFormat.SEVEN_Z,
                password = "My7zSecret#2026",
                onProgress = {}
            )
            assertTrue("7z encrypted create failed: ${createRes.exceptionOrNull()}", createRes.isSuccess)
            assertTrue(encrypted7z.exists() && encrypted7z.length() > 0L)

            val summary = ArchiveManager.inspectArchive(encrypted7z, encrypted7z.name).getOrThrow()
            assertTrue("Expected 7z summary.isEncrypted == true", summary.isEncrypted)

            val outDir = File(tempRoot, "out").apply { mkdirs() }

            // 1. Missing password throws ArchivePasswordRequiredException
            val missingPwRes = ArchiveManager.extractArchive(
                archiveFile = encrypted7z,
                displayName = encrypted7z.name,
                destDir = outDir,
                password = null,
                onConflict = null,
                onProgress = {}
            )
            assertTrue(
                "Expected ArchivePasswordRequiredException, got ${missingPwRes.exceptionOrNull()}",
                missingPwRes.exceptionOrNull() is ArchivePasswordRequiredException
            )

            // 2. Wrong password throws ArchiveIncorrectPasswordException and leaves no broken file
            val wrongPwRes = ArchiveManager.extractArchive(
                archiveFile = encrypted7z,
                displayName = encrypted7z.name,
                destDir = outDir,
                password = "Wrong7zPassword",
                onConflict = null,
                onProgress = {}
            )
            assertTrue(
                "Expected ArchiveIncorrectPasswordException, got ${wrongPwRes.exceptionOrNull()}",
                wrongPwRes.exceptionOrNull() is ArchiveIncorrectPasswordException
            )
            assertFalse(File(outDir, "vault_docs/secret.txt").exists())

            // 3. Integrity verification respects missing, wrong, and correct passwords
            val verifyNoPw = ArchiveManager.verifyArchiveIntegrity(encrypted7z, encrypted7z.name, password = null)
            assertTrue(verifyNoPw.exceptionOrNull() is ArchivePasswordRequiredException)

            val verifyWrongPw = ArchiveManager.verifyArchiveIntegrity(encrypted7z, encrypted7z.name, password = "Wrong7zPassword")
            assertTrue(verifyWrongPw.exceptionOrNull() is ArchiveIncorrectPasswordException)

            val verifiedCount = ArchiveManager.verifyArchiveIntegrity(encrypted7z, encrypted7z.name, password = "My7zSecret#2026").getOrThrow()
            assertTrue(verifiedCount >= 1)

            // 4. Correct password succeeds
            val okRes = ArchiveManager.extractArchive(
                archiveFile = encrypted7z,
                displayName = encrypted7z.name,
                destDir = outDir,
                password = "My7zSecret#2026",
                onConflict = null,
                onProgress = {}
            )
            assertTrue("Expected success with correct 7z password: ${okRes.exceptionOrNull()}", okRes.isSuccess)
            assertEquals("classified 7z payload", File(outDir, "vault_docs/secret.txt").readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `password encryption is honestly restricted to ZIP and 7Z and rejected for unsupported formats`() = runBlocking {
        val tempRoot = createTempDirCompat("honest_crypto_test")
        try {
            val srcDir = File(tempRoot, "docs").apply { mkdirs() }
            File(srcDir, "secret.txt").writeText("multi-format payload")

            assertTrue(ArchiveCreateFormat.ZIP.supportsPasswordEncryption)
            assertTrue(ArchiveCreateFormat.SEVEN_Z.supportsPasswordEncryption)
            val unsupportedFormats = ArchiveCreateFormat.values().filter {
                it != ArchiveCreateFormat.ZIP && it != ArchiveCreateFormat.SEVEN_Z
            }
            assertEquals(6, unsupportedFormats.size)

            for (format in unsupportedFormats) {
                assertFalse("$format should not claim password encryption", format.supportsPasswordEncryption)
                val outFile = File(tempRoot, "reject_${format.name}.${format.extension}")
                val res = ArchiveManager.compressArchive(
                    sources = listOf(srcDir),
                    outputFile = outFile,
                    format = format,
                    password = "AttemptedPassword123",
                    onProgress = {}
                )
                assertTrue("Expected failure when passing password to $format", res.isFailure)
                assertTrue(res.exceptionOrNull() is IllegalArgumentException)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `compression levels compress verify integrity intact and reject corrupted archives`() = runBlocking {
        val tempRoot = createTempDirCompat("levels_integrity_test")
        try {
            val srcDir = File(tempRoot, "payload").apply { mkdirs() }
            val repeatedText = "TextPad compression verification line.\n".repeat(400)
            File(srcDir, "sample.txt").writeText(repeatedText)

            for (level in ArchiveCompressionLevel.values()) {
                val zipFile = File(tempRoot, "test_${level.name}.zip")
                val res = ArchiveManager.compressArchive(
                    sources = listOf(srcDir),
                    outputFile = zipFile,
                    format = ArchiveCreateFormat.ZIP,
                    level = level,
                    onProgress = {}
                )
                assertTrue("Compression failed for $level", res.isSuccess)
                val verifiedCount = ArchiveManager.verifyArchiveIntegrity(zipFile, zipFile.name).getOrThrow()
                assertTrue("Expected >= 1 verified entry for $level", verifiedCount >= 1)
            }

            // Corrupted archive fails integrity check cleanly
            val corruptZip = File(tempRoot, "corrupt.zip")
            val validZip = File(tempRoot, "test_${ArchiveCompressionLevel.NORMAL.name}.zip")
            val bytes = validZip.readBytes()
            corruptZip.writeBytes(bytes.copyOf(bytes.size / 2))
            val corruptCheck = ArchiveManager.verifyArchiveIntegrity(corruptZip, corruptZip.name)
            assertTrue("Expected integrity failure for truncated zip", corruptCheck.isFailure)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun createTempDirCompat(prefix: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "${prefix}_${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }
}
