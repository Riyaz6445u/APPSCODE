package com.example

import com.example.data.StorageRepository
import com.example.model.BrowserLocation
import com.example.model.ExternalSdCardInfo
import com.example.model.FileEntry
import com.example.model.StorageStats
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SdCardAndSearchUnitTest {

    @Test
    fun `matchesSearchQuery supports filename partial extension and wildcards`() {
        // Empty/blank queries should not crash and return true (handled at caller for search gate)
        assertTrue(StorageRepository.matchesSearchQuery("readme.md", ""))
        assertTrue(StorageRepository.matchesSearchQuery("readme.md", "   "))

        // Partial & case-insensitive filename matching
        assertTrue(StorageRepository.matchesSearchQuery("Quarterly_Report_2026.PDF", "report"))
        assertTrue(StorageRepository.matchesSearchQuery("MainActivity.kt", "mainact"))
        assertFalse(StorageRepository.matchesSearchQuery("MainActivity.kt", "settings"))

        // Leading-dot extension queries
        assertTrue(StorageRepository.matchesSearchQuery("installer_v2.apk", ".apk"))
        assertTrue(StorageRepository.matchesSearchQuery("installer_v2.APK", ".apk"))
        assertFalse(StorageRepository.matchesSearchQuery("apk_notes.txt", ".apk"))

        // Wildcard globs
        assertTrue(StorageRepository.matchesSearchQuery("notes.txt", "*.txt"))
        assertTrue(StorageRepository.matchesSearchQuery("NOTES.TXT", "*.txt"))
        assertFalse(StorageRepository.matchesSearchQuery("notes.txt.bak", "*.txt"))
        assertTrue(StorageRepository.matchesSearchQuery("report_q1.pdf", "report_*.pdf"))
        assertTrue(StorageRepository.matchesSearchQuery("log_1.txt", "log_?.txt"))
        assertFalse(StorageRepository.matchesSearchQuery("log_12.txt", "log_?.txt"))
        assertTrue(StorageRepository.matchesSearchQuery("app_config_prod.json", "*config*"))

        // Consecutive wildcards and regex metacharacters should not backtrack or throw
        assertTrue(StorageRepository.matchesSearchQuery("report_final.txt", "******report*****.txt"))
        assertTrue(StorageRepository.matchesSearchQuery("notes[1](final).txt", "notes[1](final).txt"))
        assertFalse(StorageRepository.matchesSearchQuery("notes[1](final).txt", "notes[1](draft).txt"))
    }

    @Test
    fun `searchLocalTree builds location hints deduplicates across roots and skips missing dirs`() = runBlocking {
        val tempRoot = createTempDirCompat("multi_storage_search")
        try {
            val internalRoot = File(tempRoot, "internal").apply { mkdirs() }
            val docsDir = File(internalRoot, "Documents").apply { mkdirs() }
            val notesDir = File(docsDir, "Notes").apply { mkdirs() }
            val hiddenDir = File(internalRoot, ".cache").apply { mkdirs() }

            val targetSub = File(notesDir, "project_plan.md").apply { writeText("plan") }
            val rootHit = File(internalRoot, "plan_summary.txt").apply { writeText("summary") }
            File(hiddenDir, "hidden_plan.txt").apply { writeText("hidden") }

            val sdSimRoot = File(tempRoot, "sdcard").apply { mkdirs() }
            val sdApks = File(sdSimRoot, "APKs").apply { mkdirs() }
            File(sdApks, "release_plan.apk").apply { writeText("apk") }

            val seenIds = HashSet<String>()
            val results = ArrayList<FileEntry>()

            // 1. Prioritize active subfolder first (mimics searchAllStorages step 1)
            StorageRepository.searchLocalTree(
                rootDir = docsDir,
                query = "plan",
                showHiddenFiles = false,
                locationLabelPrefix = "Internal/Documents",
                seenIds = seenIds,
                existingResults = results
            )
            assertEquals(listOf(targetSub.absolutePath), results.map { it.id })
            assertEquals("Internal/Documents/Notes", results.first().displayLocationHint)

            // 2. Search full internal root with shared seenIds -> no duplicates for project_plan.md
            StorageRepository.searchLocalTree(
                rootDir = internalRoot,
                query = "plan",
                showHiddenFiles = false,
                locationLabelPrefix = "Internal",
                seenIds = seenIds,
                existingResults = results
            )
            assertEquals(2, results.size)
            val rootHitEntry = results.first { it.id == rootHit.absolutePath }
            assertEquals("Internal", rootHitEntry.displayLocationHint)

            // 3. Search second root ("SD Card") with same seenIds
            StorageRepository.searchLocalTree(
                rootDir = sdSimRoot,
                query = "plan",
                showHiddenFiles = false,
                locationLabelPrefix = "SD Card",
                seenIds = seenIds,
                existingResults = results
            )
            assertEquals(3, results.size)
            val sdHitEntry = results.first { it.name == "release_plan.apk" }
            assertEquals("SD Card/APKs", sdHitEntry.displayLocationHint)

            // 4. Non-existent directory and blank query fail gracefully with no crash
            val missingResults = StorageRepository.searchLocalTree(
                rootDir = File(tempRoot, "does_not_exist"),
                query = "plan",
                showHiddenFiles = false
            )
            assertTrue(missingResults.isEmpty())

            val blankResults = StorageRepository.searchLocalTree(
                rootDir = internalRoot,
                query = "   ",
                showHiddenFiles = true
            )
            assertTrue(blankResults.isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `searchLocalTree matches folders and honors hidden toggle`() = runBlocking {
        val tempRoot = createTempDirCompat("hidden_folder_search")
        try {
            File(tempRoot, "Projects").mkdirs()
            val hiddenFolder = File(tempRoot, ".ProjectsBackup").apply { mkdirs() }
            File(hiddenFolder, "notes.txt").writeText("secret")

            val visibleOnly = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "projects",
                showHiddenFiles = false
            )
            assertEquals(listOf("Projects"), visibleOnly.map { it.name })
            assertTrue(visibleOnly.first().isDirectory)

            val withHidden = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "projects",
                showHiddenFiles = true
            )
            assertEquals(setOf("Projects", ".ProjectsBackup"), withHidden.map { it.name }.toSet())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `saf directory location tracks root label path segments and parent stack`() {
        val rootLoc = BrowserLocation.SafDirectory(
            uriString = "content://com.android.externalstorage.documents/tree/1234-5678%3A/document/1234-5678%3A",
            treeUriString = "content://com.android.externalstorage.documents/tree/1234-5678%3A",
            folderName = "SD Card",
            pathSegments = listOf("SD Card"),
            rootLabel = "SD Card",
            parentUriStack = emptyList()
        )
        assertEquals("SD Card", rootLoc.title)
        assertEquals("SD Card", rootLoc.displayPath)
        assertTrue(rootLoc.parentUriStack.isEmpty())

        val nested = rootLoc.copy(
            uriString = "content://com.android.externalstorage.documents/tree/1234-5678%3A/document/1234-5678%3ABackups",
            folderName = "Backups",
            pathSegments = rootLoc.pathSegments + "Backups",
            parentUriStack = rootLoc.parentUriStack + (rootLoc.uriString to rootLoc.folderName)
        )
        assertEquals("Backups", nested.title)
        assertEquals("SD Card/Backups", nested.displayPath)
        assertEquals(1, nested.parentUriStack.size)
        assertEquals(rootLoc.uriString, nested.parentUriStack.last().first)

        val sdInfo = ExternalSdCardInfo(
            volumeId = "1234-5678",
            label = "SanDisk SD",
            uuid = "1234-5678",
            stats = StorageStats(usedBytes = 1024L, totalBytes = 4096L),
            treeUriString = rootLoc.treeUriString,
            hasSafAccess = true
        )
        assertTrue(sdInfo.hasSafAccess)
        assertEquals(4096L, sdInfo.stats.totalBytes)
    }

    @Test
    fun `removable external volume classification and capacity calculation work dynamically`() {
        // Primary emulated internal storage must be excluded
        assertFalse(
            StorageRepository.isRemovableExternalVolumeCandidate(
                isPrimary = true,
                isRemovable = false,
                isEmulated = true,
                hasUuid = false,
                state = "mounted"
            )
        )

        // Mounted removable SD card is accepted
        assertTrue(
            StorageRepository.isRemovableExternalVolumeCandidate(
                isPrimary = false,
                isRemovable = true,
                isEmulated = false,
                hasUuid = true,
                state = "mounted"
            )
        )

        // Non-emulated secondary volume with UUID mounted read-only is accepted even if OEM reports isRemovable=false
        assertTrue(
            StorageRepository.isRemovableExternalVolumeCandidate(
                isPrimary = false,
                isRemovable = false,
                isEmulated = false,
                hasUuid = true,
                state = "mounted_ro"
            )
        )

        // Unmounted/removed SD card is rejected
        assertFalse(
            StorageRepository.isRemovableExternalVolumeCandidate(
                isPrimary = false,
                isRemovable = true,
                isEmulated = false,
                hasUuid = true,
                state = "removed"
            )
        )

        // Capacity calculation computes used, available, and total accurately
        val stats = StorageRepository.computeStorageStats(
            totalBytes = 64_000_000_000L,
            availableBytes = 48_000_000_000L
        )
        assertEquals(16_000_000_000L, stats.usedBytes)
        assertEquals(48_000_000_000L, stats.availableBytes)
        assertEquals(64_000_000_000L, stats.totalBytes)

        // UUID & root extraction across dynamic mount paths (not hardcoded)
        val (rootPath, uuid) = StorageRepository.extractStorageRootAndUuid(
            "/storage/9C33-6B8B/Android/data/com.aistudio.textpad.k7m2vx/files"
        )
        assertEquals("/storage/9C33-6B8B", rootPath)
        assertEquals("9C33-6B8B", uuid)

        val (primaryRoot, primaryUuid) = StorageRepository.extractStorageRootAndUuid(
            "/storage/emulated/0/Android/data/com.aistudio.textpad.k7m2vx/files"
        )
        assertEquals("/storage/emulated/0", primaryRoot)
        assertEquals(null, primaryUuid)
    }

    @Test
    fun `parseExternalStorageDocIdRelativePath extracts volume id and relative path safely`() {
        assertEquals("9C33-6B8B" to "DCIM/Camera", StorageRepository.parseExternalStorageDocIdRelativePath("9C33-6B8B:DCIM/Camera"))
        assertEquals("1234-5678" to "", StorageRepository.parseExternalStorageDocIdRelativePath("1234-5678:"))
        assertEquals(null, StorageRepository.parseExternalStorageDocIdRelativePath("primary:Download"))
        assertEquals(null, StorageRepository.parseExternalStorageDocIdRelativePath("../bad:folder"))
        assertEquals(null, StorageRepository.parseExternalStorageDocIdRelativePath("no_colon_id"))
    }

    @Test
    fun `searchLocalTree prioritizes user folders over Android data directory`() = runBlocking {
        val tempRoot = createTempDirCompat("priority_search")
        try {
            val androidData = File(tempRoot, "Android/data").apply { mkdirs() }
            for (i in 1..25) {
                File(androidData, "com.example.pkg$i/files/cache").mkdirs()
            }
            val docs = File(tempRoot, "Documents/Work").apply { mkdirs() }
            val hit = File(docs, "priority_report.txt").apply { writeText("ok") }

            val results = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "priority_report",
                showHiddenFiles = false,
                maxVisitedDirs = 8
            )
            assertEquals(listOf(hit.absolutePath), results.map { it.id })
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
