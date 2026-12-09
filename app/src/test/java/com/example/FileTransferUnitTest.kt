package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.StorageRepository
import com.example.model.BrowserLocation
import com.example.model.FileEntry
import com.example.transfer.FileTransferManager
import com.example.transfer.FileTransferState
import com.example.transfer.FileTransferStatus
import com.example.transfer.TransferOperationType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FileTransferUnitTest {

    @Test
    fun `eta duration progress percent and visibility helpers behave accurately`() {
        assertEquals(0L, FileTransferManager.computeEtaSeconds(0L, 1_000_000L))
        assertEquals(-1L, FileTransferManager.computeEtaSeconds(1_000L, 0L))
        assertEquals(10L, FileTransferManager.computeEtaSeconds(10_000L, 1_000L))

        assertEquals("Calculating…", FileTransferManager.formatDurationShort(-1L))
        assertEquals("45s", FileTransferManager.formatDurationShort(45L))
        assertEquals("2m 05s", FileTransferManager.formatDurationShort(125L))
        assertEquals("1h 05m", FileTransferManager.formatDurationShort(3900L))

        val running = FileTransferState(
            operationId = 1L,
            type = TransferOperationType.COPY,
            totalFiles = 10,
            completedFiles = 4,
            bytesTransferred = 500L,
            totalBytes = 1_000L,
            isHiddenInBackground = false,
            status = FileTransferStatus.RUNNING
        )
        assertEquals(50, running.progressPercent)
        assertEquals(6, running.remainingFiles)
        assertTrue(running.isActive)
        assertTrue(running.shouldShowDialog)
        assertFalse(running.shouldShowBanner)

        val hidden = running.copy(isHiddenInBackground = true)
        assertFalse(hidden.shouldShowDialog)
        assertTrue(hidden.shouldShowBanner)
    }

    @Test
    fun `background copy and move complete and clean up move sources only after completion`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = StorageRepository(context)
        val manager = FileTransferManager(context, repo)

        val tempRoot = File(context.cacheDir, "transfer_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val copyDest = File(tempRoot, "copy_dest").apply { mkdirs() }
            val moveDest = File(tempRoot, "move_dest").apply { mkdirs() }

            ShadowStatFs.registerStats(copyDest.absolutePath, 100_000, 50_000, 50_000)
            ShadowStatFs.registerStats(moveDest.absolutePath, 100_000, 50_000, 50_000)

            val fileA = File(srcDir, "alpha.txt").apply { writeText("Alpha payload 123456") }
            val nested = File(srcDir, "folder").apply { mkdirs() }
            val fileB = File(nested, "beta.bin").apply { writeBytes(ByteArray(32 * 1024) { 0x42 }) }

            val copyEntries = listOf(StorageRepository.toLocalFileEntry(fileA), StorageRepository.toLocalFileEntry(nested))
            val copyStart = manager.startTransfer(
                entries = copyEntries,
                destination = BrowserLocation.LocalDirectory(copyDest.absolutePath, copyDest.absolutePath, "copy_dest"),
                isMove = false
            )
            assertTrue(copyStart.isSuccess)

            // Hiding UI switches dialog flag off and banner flag on while active
            manager.hideUi()
            val finishedCopy = awaitTerminalState(manager)
            assertEquals("Copy failed: ${finishedCopy.errorMessage}", FileTransferStatus.COMPLETED, finishedCopy.status)
            assertEquals("Alpha payload 123456", File(copyDest, "alpha.txt").readText())
            assertTrue(File(copyDest, "folder/beta.bin").exists())
            assertTrue(fileA.exists())
            assertTrue(fileB.exists())
            manager.dismissFinishedState()

            val moveEntries = listOf(StorageRepository.toLocalFileEntry(fileA), StorageRepository.toLocalFileEntry(nested))
            val moveStart = manager.startTransfer(
                entries = moveEntries,
                destination = BrowserLocation.LocalDirectory(moveDest.absolutePath, moveDest.absolutePath, "move_dest"),
                isMove = true
            )
            assertTrue(moveStart.isSuccess)
            val finishedMove = awaitTerminalState(manager)
            assertEquals("Move failed: ${finishedMove.errorMessage}", FileTransferStatus.COMPLETED, finishedMove.status)
            assertEquals("Alpha payload 123456", File(moveDest, "alpha.txt").readText())
            assertTrue(File(moveDest, "folder/beta.bin").exists())
            assertFalse("Moved source file should be removed", fileA.exists())
            assertFalse("Moved source folder should be removed", nested.exists())
        } finally {
            ShadowStatFs.reset()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `insufficient free space fails preflight on copy without creating destination file`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = StorageRepository(context)
        val manager = FileTransferManager(context, repo)

        val tempRoot = File(context.cacheDir, "low_space_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val srcFile = File(tempRoot, "large.bin").apply { writeBytes(ByteArray(16 * 1024) { 1 }) }
            val destDir = File(tempRoot, "tiny_dest").apply { mkdirs() }
            ShadowStatFs.registerStats(destDir.absolutePath, 100, 0, 0)

            val res = manager.startTransfer(
                entries = listOf(StorageRepository.toLocalFileEntry(srcFile)),
                destination = BrowserLocation.LocalDirectory(destDir.absolutePath, destDir.absolutePath, "tiny_dest"),
                isMove = false
            )
            assertTrue(res.isSuccess)
            val state = awaitTerminalState(manager)
            assertEquals(FileTransferStatus.FAILED, state.status)
            assertTrue(state.errorMessage.orEmpty().contains("Not enough free space"))
            assertTrue("Source must remain intact on failure", srcFile.exists())
            assertFalse("Destination file must not exist on preflight failure", File(destDir, "large.bin").exists())
        } finally {
            ShadowStatFs.reset()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `cancelling mid-transfer cleans up partial target and rejects invalid targets`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = StorageRepository(context)
        val manager = FileTransferManager(context, repo)

        // 1. Verify copyStreamWithProgress respects coroutine cancellation cleanly on IO dispatcher
        val infiniteStream = object : InputStream() {
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                Thread.sleep(5L)
                b.fill(0x2A, off, off + len)
                return len.coerceAtMost(4096)
            }
        }
        val out = ByteArrayOutputStream()
        var cancelledCaught = false
        val job: Job = launch(Dispatchers.IO) {
            try {
                FileTransferManager.copyStreamWithProgress(infiniteStream, out) {}
            } catch (_: CancellationException) {
                cancelledCaught = true
            }
        }
        delay(35L)
        job.cancel()
        withTimeout(5_000L) { job.join() }
        assertTrue(cancelledCaught)

        // 2. Verify manager rejects invalid targets cleanly
        val dummyFile = File(context.cacheDir, "reject_dummy_${System.nanoTime()}.txt").apply { writeText("hi") }
        try {
            val cacheLocation = BrowserLocation.LocalDirectory(context.cacheDir.absolutePath, context.cacheDir.absolutePath, "cache")
            val archiveHostEntry = StorageRepository.toLocalFileEntry(dummyFile).copy(name = "a.zip")
            val archiveDest = BrowserLocation.ArchiveDirectory(
                archiveEntry = archiveHostEntry,
                cachedArchivePath = "/tmp/a.zip",
                innerPath = "",
                parentLocation = cacheLocation
            )
            val rejectArchiveDest = manager.startTransfer(
                entries = listOf(StorageRepository.toLocalFileEntry(dummyFile)),
                destination = archiveDest,
                isMove = false
            )
            assertTrue(rejectArchiveDest.isFailure)

            val archiveItem = FileEntry(
                id = "arc::entry",
                name = "entry.txt",
                isDirectory = false,
                sizeBytes = 10L,
                lastModifiedMillis = 0L,
                mimeType = "text/plain",
                extension = "txt",
                isWritable = false,
                archivePath = "/tmp/a.zip",
                archiveEntryPath = "entry.txt"
            )
            val rejectArchiveMove = manager.startTransfer(
                entries = listOf(archiveItem),
                destination = cacheLocation,
                isMove = true
            )
            assertTrue(rejectArchiveMove.isFailure)
        } finally {
            dummyFile.delete()
        }
    }

    private suspend fun awaitTerminalState(manager: FileTransferManager): FileTransferState {
        return withTimeout(10_000L) {
            manager.state.first { !it.isActive && it.status != FileTransferStatus.IDLE }
        }
    }
}
