package com.example.transfer

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.example.archive.ArchiveManager
import com.example.data.StorageRepository
import com.example.model.BrowserLocation
import com.example.model.FileEntry
import com.example.util.FormatUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class FileTransferManager(
    private val context: Context,
    private val storageRepository: StorageRepository
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opCounter = AtomicLong(0L)

    private val _state = MutableStateFlow(FileTransferState())
    val state: StateFlow<FileTransferState> = _state.asStateFlow()

    private val _completionEvents = MutableSharedFlow<TransferCompletionEvent>(extraBufferCapacity = 8)
    val completionEvents: SharedFlow<TransferCompletionEvent> = _completionEvents.asSharedFlow()

    private var activeJob: Job? = null

    @Volatile
    private var activePartialLocalFile: File? = null

    @Volatile
    private var activePartialSafUri: Uri? = null

    @Volatile
    private var transferStartedAtMillis: Long = 0L

    @Volatile
    private var lastSampleTimeMillis: Long = 0L

    @Volatile
    private var lastSampleBytes: Long = 0L

    @Volatile
    private var lastUiEmitMillis: Long = 0L

    @Volatile
    private var smoothedSpeedBps: Double = 0.0

    fun hideUi() {
        _state.update { current ->
            if (current.isActive) current.copy(isHiddenInBackground = true) else current
        }
    }

    fun showUi() {
        _state.update { current ->
            if (current.isActive) current.copy(isHiddenInBackground = false) else current
        }
    }

    fun cancelTransfer() {
        val current = _state.value
        if (!current.isActive || current.status == FileTransferStatus.CANCELLING) return
        _state.update {
            it.copy(
                status = FileTransferStatus.CANCELLING,
                currentFileName = "Cancelling…"
            )
        }
        activeJob?.cancel()
    }

    fun dismissFinishedState() {
        _state.update { current ->
            if (!current.isActive) FileTransferState() else current
        }
    }

    fun startTransfer(
        entries: List<FileEntry>,
        destination: BrowserLocation,
        isMove: Boolean
    ): Result<Long> {
        if (entries.isEmpty()) {
            return Result.failure(IllegalArgumentException("No files selected"))
        }
        if (destination is BrowserLocation.ArchiveDirectory) {
            return Result.failure(IllegalStateException("Navigate to a storage folder to paste files."))
        }
        if (_state.value.isActive) {
            return Result.failure(IllegalStateException("Another file transfer is already running."))
        }
        if (isMove && entries.any { it.isInsideArchive }) {
            return Result.failure(IllegalStateException("Moving out of an archive is not supported; use Copy instead."))
        }

        val opId = opCounter.incrementAndGet()
        val type = if (isMove) TransferOperationType.MOVE else TransferOperationType.COPY

        transferStartedAtMillis = System.currentTimeMillis()
        lastSampleTimeMillis = transferStartedAtMillis
        lastSampleBytes = 0L
        lastUiEmitMillis = 0L
        smoothedSpeedBps = 0.0
        activePartialLocalFile = null
        activePartialSafUri = null

        _state.value = FileTransferState(
            operationId = opId,
            type = type,
            destinationDisplayPath = destination.displayPath,
            destinationLocation = destination,
            totalFiles = entries.size,
            completedFiles = 0,
            currentFileName = "Preparing…",
            bytesTransferred = 0L,
            totalBytes = 0L,
            speedBytesPerSec = 0L,
            etaSeconds = -1L,
            isHiddenInBackground = false,
            status = FileTransferStatus.PREPARING
        )

        activeJob = scope.launch {
            executeTransfer(opId, entries, destination, isMove)
        }
        return Result.success(opId)
    }

    private suspend fun executeTransfer(
        opId: Long,
        entries: List<FileEntry>,
        destination: BrowserLocation,
        isMove: Boolean
    ) {
        val type = if (isMove) TransferOperationType.MOVE else TransferOperationType.COPY
        try {
            val scan = scanEntriesPlan(entries, destination, isMove)
            currentCoroutineContext().ensureActive()

            val availBytes = queryAvailableBytes(destination)
            if (availBytes != null && scan.bytesRequiringFreeSpace > 0L && availBytes < scan.bytesRequiringFreeSpace) {
                throw IllegalStateException(
                    "Not enough free space (need ${FormatUtils.formatFileSize(scan.bytesRequiringFreeSpace)}, available ${FormatUtils.formatFileSize(availBytes)})"
                )
            }

            _state.update {
                it.copy(
                    status = FileTransferStatus.RUNNING,
                    totalFiles = scan.totalFileUnits.coerceAtLeast(1),
                    completedFiles = 0,
                    totalBytes = scan.totalBytes,
                    bytesTransferred = 0L,
                    currentFileName = entries.first().name
                )
            }

            var bytesDone = 0L
            var filesDone = 0
            var succeededTopItems = 0
            var lastResultName = ""

            for (entry in entries) {
                currentCoroutineContext().ensureActive()
                val res = when (destination) {
                    is BrowserLocation.LocalDirectory -> {
                        transferEntryToLocal(
                            entry = entry,
                            localDest = destination,
                            move = isMove,
                            onFileProgress = { delta, fileName ->
                                bytesDone += delta
                                reportLiveProgress(filesDone, bytesDone, fileName, force = false)
                            },
                            onFileUnitDone = { fileName ->
                                filesDone++
                                reportLiveProgress(filesDone, bytesDone, fileName, force = true)
                            }
                        )
                    }

                    is BrowserLocation.SafDirectory -> {
                        transferEntryToSaf(
                            entry = entry,
                            destSaf = destination,
                            move = isMove,
                            onFileProgress = { delta, fileName ->
                                bytesDone += delta
                                reportLiveProgress(filesDone, bytesDone, fileName, force = false)
                            },
                            onFileUnitDone = { fileName ->
                                filesDone++
                                reportLiveProgress(filesDone, bytesDone, fileName, force = true)
                            }
                        )
                    }

                    is BrowserLocation.ArchiveDirectory -> {
                        throw IllegalStateException("Navigate to a storage folder to paste files.")
                    }
                }
                lastResultName = res.name
                succeededTopItems++
            }

            val finalTotalFiles = _state.value.totalFiles.coerceAtLeast(filesDone)
            val finalTotalBytes = _state.value.totalBytes.coerceAtLeast(bytesDone)
            val verb = if (isMove) "Moved" else "Copied"
            val doneMsg = if (succeededTopItems == 1 && entries.size == 1) {
                "$verb \"$lastResultName\""
            } else {
                "$verb $succeededTopItems item(s)"
            }

            _state.update {
                it.copy(
                    status = FileTransferStatus.COMPLETED,
                    completedFiles = finalTotalFiles,
                    bytesTransferred = finalTotalBytes,
                    speedBytesPerSec = it.speedBytesPerSec,
                    etaSeconds = 0L,
                    resultMessage = doneMsg
                )
            }
            _completionEvents.emit(
                TransferCompletionEvent(
                    operationId = opId,
                    type = type,
                    status = FileTransferStatus.COMPLETED,
                    message = doneMsg,
                    destinationLocation = destination
                )
            )
        } catch (_: CancellationException) {
            cleanupActivePartialTargets()
            val cancelMsg = if (isMove) {
                "Move cancelled — partial destination files deleted and source files kept."
            } else {
                "Copy cancelled — incomplete destination files deleted."
            }
            _state.update {
                it.copy(
                    status = FileTransferStatus.CANCELLED,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    resultMessage = cancelMsg
                )
            }
            _completionEvents.tryEmit(
                TransferCompletionEvent(
                    operationId = opId,
                    type = type,
                    status = FileTransferStatus.CANCELLED,
                    message = cancelMsg,
                    destinationLocation = destination
                )
            )
        } catch (t: Throwable) {
            cleanupActivePartialTargets()
            val failMsg = t.message?.takeIf { it.isNotBlank() } ?: "Transfer failed"
            _state.update {
                it.copy(
                    status = FileTransferStatus.FAILED,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    errorMessage = failMsg
                )
            }
            _completionEvents.tryEmit(
                TransferCompletionEvent(
                    operationId = opId,
                    type = type,
                    status = FileTransferStatus.FAILED,
                    message = failMsg,
                    destinationLocation = destination
                )
            )
        }
    }

    private fun cleanupActivePartialTargets() {
        val local = activePartialLocalFile
        activePartialLocalFile = null
        if (local != null) {
            runCatching {
                if (local.exists()) {
                    if (local.isDirectory) local.deleteRecursively() else local.delete()
                }
            }
        }
        val saf = activePartialSafUri
        activePartialSafUri = null
        if (saf != null) {
            runCatching {
                DocumentsContract.deleteDocument(context.contentResolver, saf)
            }
        }
    }

    private fun reportLiveProgress(
        completedFiles: Int,
        bytesTransferred: Long,
        currentFileName: String,
        force: Boolean
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastUiEmitMillis) < 120L) return
        lastUiEmitMillis = now

        val elapsedDeltaMs = (now - lastSampleTimeMillis).coerceAtLeast(1L)
        if (elapsedDeltaMs >= 300L || force) {
            val deltaBytes = (bytesTransferred - lastSampleBytes).coerceAtLeast(0L)
            val instantBps = (deltaBytes.toDouble() * 1000.0) / elapsedDeltaMs.toDouble()
            smoothedSpeedBps = if (smoothedSpeedBps <= 0.0) {
                instantBps
            } else {
                smoothedSpeedBps * 0.65 + instantBps * 0.35
            }
            lastSampleTimeMillis = now
            lastSampleBytes = bytesTransferred
        }

        val totalElapsedMs = (now - transferStartedAtMillis).coerceAtLeast(1L)
        val fallbackAvgBps = ((bytesTransferred.toDouble() * 1000.0) / totalElapsedMs.toDouble()).toLong()
        val effectiveSpeed = smoothedSpeedBps.toLong().takeIf { it > 0L } ?: fallbackAvgBps

        val currentState = _state.value
        val remainingBytes = (currentState.totalBytes - bytesTransferred).coerceAtLeast(0L)
        val eta = computeEtaSeconds(remainingBytes, effectiveSpeed)

        _state.update {
            if (!it.isActive) {
                it
            } else {
                it.copy(
                    completedFiles = completedFiles.coerceAtMost(it.totalFiles.coerceAtLeast(completedFiles)),
                    bytesTransferred = bytesTransferred,
                    currentFileName = currentFileName,
                    speedBytesPerSec = effectiveSpeed,
                    etaSeconds = eta
                )
            }
        }
    }

    private data class TransferScanPlan(
        val totalFileUnits: Int,
        val totalBytes: Long,
        val bytesRequiringFreeSpace: Long
    )

    private suspend fun scanEntriesPlan(
        entries: List<FileEntry>,
        destination: BrowserLocation,
        move: Boolean
    ): TransferScanPlan {
        var totalUnits = 0
        var totalBytes = 0L
        var bytesNeedingSpace = 0L

        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val stats = measureEntry(entry)
            totalUnits += stats.fileUnits
            totalBytes += stats.bytes

            val sameLocalParentMove = move &&
                destination is BrowserLocation.LocalDirectory &&
                entry.localPath != null &&
                isSameLocalMount(File(entry.localPath), File(destination.path))

            if (!sameLocalParentMove) {
                bytesNeedingSpace += stats.bytes
            }
        }

        return TransferScanPlan(
            totalFileUnits = totalUnits.coerceAtLeast(1),
            totalBytes = totalBytes,
            bytesRequiringFreeSpace = bytesNeedingSpace
        )
    }

    private data class EntryStats(val fileUnits: Int, val bytes: Long)

    private suspend fun measureEntry(entry: FileEntry): EntryStats {
        if (entry.localPath != null) {
            val file = File(entry.localPath)
            if (!file.exists()) return EntryStats(1, 0L)
            if (!file.isDirectory) return EntryStats(1, file.length().coerceAtLeast(0L))
            var count = 0
            var sum = 0L
            for (item in file.walkTopDown()) {
                currentCoroutineContext().ensureActive()
                if (item.isFile) {
                    count++
                    sum += item.length().coerceAtLeast(0L)
                }
            }
            return EntryStats(count.coerceAtLeast(1), sum)
        }

        if (entry.contentUri != null) {
            if (!entry.isDirectory) return EntryStats(1, entry.sizeBytes.coerceAtLeast(0L))
            val tree = entry.parentTreeUri ?: return EntryStats(1, 0L)
            return measureSafDir(entry.contentUri, tree)
        }

        if (entry.isInsideArchive) {
            return EntryStats(1, entry.sizeBytes.coerceAtLeast(0L))
        }

        return EntryStats(1, 0L)
    }

    private suspend fun measureSafDir(dirUri: Uri, treeUri: Uri): EntryStats {
        var count = 0
        var sum = 0L
        val children = storageRepository.listSafDirectory(dirUri, treeUri, includeDirChildCounts = false)
        for (child in children) {
            currentCoroutineContext().ensureActive()
            if (child.isDirectory) {
                val cUri = child.contentUri ?: continue
                val sub = measureSafDir(cUri, treeUri)
                count += sub.fileUnits
                sum += sub.bytes
            } else {
                count++
                sum += child.sizeBytes.coerceAtLeast(0L)
            }
        }
        return EntryStats(count.coerceAtLeast(1), sum)
    }

    private fun isSameLocalMount(src: File, destDir: File): Boolean {
        val srcRoot = runCatching { Os.stat(src.absolutePath).st_dev }.getOrNull()
        val destRoot = runCatching { Os.stat(destDir.absolutePath).st_dev }.getOrNull()
        return srcRoot != null && destRoot != null && srcRoot == destRoot
    }

    private fun queryAvailableBytes(destination: BrowserLocation): Long? {
        return when (destination) {
            is BrowserLocation.LocalDirectory -> {
                runCatching { StatFs(destination.path).availableBytes }.getOrNull()
            }

            is BrowserLocation.SafDirectory -> {
                runCatching {
                    val uri = Uri.parse(destination.uriString)
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        val vfs = Os.fstatvfs(pfd.fileDescriptor)
                        vfs.f_bavail * vfs.f_frsize
                    }
                }.getOrNull()
            }

            is BrowserLocation.ArchiveDirectory -> null
        }
    }

    private suspend fun transferEntryToLocal(
        entry: FileEntry,
        localDest: BrowserLocation.LocalDirectory,
        move: Boolean,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ): FileEntry {
        val destDir = File(localDest.path)
        if (!destDir.exists() || !destDir.isDirectory) {
            throw IllegalStateException("Destination folder does not exist")
        }

        val destFile: File = when {
            entry.localPath != null -> {
                val src = File(entry.localPath)
                if (!src.exists()) throw IllegalStateException("Source \"${entry.name}\" no longer exists")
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
                        throw IllegalStateException("\"${src.name}\" is already in this folder")
                    }
                    val target = File(destDir, src.name)
                    if (target.exists()) {
                        throw IllegalStateException("\"${src.name}\" already exists in destination")
                    }
                    if (src.renameTo(target)) {
                        val movedStats = measureLocalTargetAfterMove(target)
                        onFileProgress(movedStats.bytes, src.name)
                        repeat(movedStats.fileUnits.coerceAtLeast(1)) {
                            onFileUnitDone(src.name)
                        }
                        target
                    } else {
                        copyLocalTreeStreamed(src, target, onFileProgress, onFileUnitDone)
                        val deleted = if (src.isDirectory) src.deleteRecursively() else src.delete()
                        if (!deleted) {
                            throw IllegalStateException("Copied \"${src.name}\", but failed to remove original")
                        }
                        target
                    }
                } else {
                    val target = resolveUniqueLocalTarget(destDir, src.name, src.isDirectory)
                    copyLocalTreeStreamed(src, target, onFileProgress, onFileUnitDone)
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
                    resolveUniqueLocalTarget(destDir, entry.name, entry.isDirectory)
                }

                if (entry.isDirectory) {
                    val srcTree = entry.parentTreeUri
                        ?: throw IllegalStateException("Missing SD Card tree reference for folder")
                    copySafDirectoryToLocalStreamed(entry.contentUri, srcTree, target, onFileProgress, onFileUnitDone)
                } else {
                    activePartialLocalFile = target
                    try {
                        storageRepository.openInputStream(null, entry.contentUri).use { input ->
                            BufferedOutputStream(FileOutputStream(target)).use { output ->
                                copyStreamWithProgress(input, output) { delta ->
                                    onFileProgress(delta, entry.name)
                                }
                            }
                        }
                        activePartialLocalFile = null
                        onFileUnitDone(entry.name)
                    } catch (t: Throwable) {
                        activePartialLocalFile = target
                        throw t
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
                val res = storageRepository.copyOrMoveEntry(entry, localDest, move = false).getOrThrow()
                onFileProgress(entry.sizeBytes.coerceAtLeast(0L), entry.name)
                onFileUnitDone(entry.name)
                return res
            }

            else -> throw IllegalStateException("Unsupported source item")
        }

        return StorageRepository.toLocalFileEntry(destFile)
    }

    private fun measureLocalTargetAfterMove(file: File): EntryStats {
        if (!file.isDirectory) return EntryStats(1, file.length().coerceAtLeast(0L))
        var count = 0
        var bytes = 0L
        for (item in file.walkTopDown()) {
            if (item.isFile) {
                count++
                bytes += item.length().coerceAtLeast(0L)
            }
        }
        return EntryStats(count.coerceAtLeast(1), bytes)
    }

    private suspend fun copyLocalTreeStreamed(
        src: File,
        target: File,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        if (src.isDirectory) {
            if (!target.exists() && !target.mkdirs()) {
                throw IllegalStateException("Could not create folder ${target.name}")
            }
            val children = src.listFiles()?.sortedBy { it.name.lowercase(Locale.US) }.orEmpty()
            if (children.isEmpty()) {
                onFileUnitDone(src.name)
                return
            }
            for (child in children) {
                copyLocalTreeStreamed(child, File(target, child.name), onFileProgress, onFileUnitDone)
            }
        } else {
            target.parentFile?.mkdirs()
            activePartialLocalFile = target
            try {
                BufferedInputStream(FileInputStream(src)).use { input ->
                    BufferedOutputStream(FileOutputStream(target)).use { output ->
                        copyStreamWithProgress(input, output) { delta ->
                            onFileProgress(delta, src.name)
                        }
                    }
                }
                activePartialLocalFile = null
                onFileUnitDone(src.name)
            } catch (t: Throwable) {
                activePartialLocalFile = target
                throw t
            }
        }
    }

    private suspend fun copySafDirectoryToLocalStreamed(
        sourceDirUri: Uri,
        sourceTreeUri: Uri,
        destLocalDir: File,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        if (!destLocalDir.exists() && !destLocalDir.mkdirs()) {
            throw IllegalStateException("Could not create folder ${destLocalDir.name}")
        }
        val children = storageRepository.listSafDirectory(sourceDirUri, sourceTreeUri, includeDirChildCounts = false)
        if (children.isEmpty()) {
            onFileUnitDone(destLocalDir.name)
            return
        }
        for (child in children) {
            currentCoroutineContext().ensureActive()
            val childTarget = File(destLocalDir, child.name)
            val childUri = child.contentUri ?: continue
            if (child.isDirectory) {
                copySafDirectoryToLocalStreamed(childUri, sourceTreeUri, childTarget, onFileProgress, onFileUnitDone)
            } else {
                activePartialLocalFile = childTarget
                try {
                    storageRepository.openInputStream(null, childUri).use { input ->
                        BufferedOutputStream(FileOutputStream(childTarget)).use { output ->
                            copyStreamWithProgress(input, output) { delta ->
                                onFileProgress(delta, child.name)
                            }
                        }
                    }
                    activePartialLocalFile = null
                    onFileUnitDone(child.name)
                } catch (t: Throwable) {
                    activePartialLocalFile = childTarget
                    throw t
                }
            }
        }
    }

    private suspend fun transferEntryToSaf(
        entry: FileEntry,
        destSaf: BrowserLocation.SafDirectory,
        move: Boolean,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ): FileEntry {
        val destDirUri = Uri.parse(destSaf.uriString)
        val destTreeUri = Uri.parse(destSaf.treeUriString)

        if (entry.contentUri != null && entry.isDirectory) {
            val srcTree = entry.parentTreeUri ?: destTreeUri
            val srcDocId = runCatching { DocumentsContract.getDocumentId(entry.contentUri) }.getOrNull()
            val destDocId = runCatching { DocumentsContract.getDocumentId(destDirUri) }.getOrNull()
            if (srcDocId != null && destDocId != null &&
                (srcDocId == destDocId || destDocId.startsWith("$srcDocId/") ||
                    destSaf.parentUriStack.any { it.first == entry.contentUri.toString() })
            ) {
                throw IllegalStateException("Cannot place a folder inside itself")
            }
        }

        val targetName = if (move) {
            val existing = storageRepository.listSafDirectory(destDirUri, destTreeUri, includeDirChildCounts = false)
                .any { it.name.equals(entry.name, ignoreCase = false) }
            if (existing) {
                throw IllegalStateException("\"${entry.name}\" already exists in destination")
            }
            entry.name
        } else {
            val existingNames = storageRepository.listSafDirectory(destDirUri, destTreeUri, includeDirChildCounts = false)
                .map { it.name }
                .toSet()
            resolveUniqueNameInSet(existingNames, entry.name, entry.isDirectory)
        }

        return when {
            entry.localPath != null -> {
                val srcFile = File(entry.localPath)
                if (!srcFile.exists()) throw IllegalStateException("Source \"${entry.name}\" no longer exists")
                val res = copyLocalItemToSafStreamed(srcFile, destDirUri, destTreeUri, targetName, onFileProgress, onFileUnitDone)
                if (move) {
                    val deleted = if (srcFile.isDirectory) srcFile.deleteRecursively() else srcFile.delete()
                    if (!deleted) {
                        throw IllegalStateException("Copied to SD Card, but failed to remove original")
                    }
                }
                res
            }

            entry.contentUri != null -> {
                val res = if (entry.isDirectory) {
                    val srcTree = entry.parentTreeUri ?: destTreeUri
                    copySafDirToSafStreamed(entry.contentUri, srcTree, destDirUri, destTreeUri, targetName, onFileProgress, onFileUnitDone)
                } else {
                    copySafFileToSafStreamed(
                        entry.contentUri,
                        entry.mimeType ?: StorageRepository.guessMimeTypeSafe(targetName),
                        destDirUri,
                        destTreeUri,
                        targetName,
                        onFileProgress,
                        onFileUnitDone
                    )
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
                val res = storageRepository.copyOrMoveEntry(entry, destSaf, move = false).getOrThrow()
                onFileProgress(entry.sizeBytes.coerceAtLeast(0L), entry.name)
                onFileUnitDone(entry.name)
                res
            }

            else -> throw IllegalStateException("Unsupported source item")
        }
    }

    private suspend fun copyLocalItemToSafStreamed(
        src: File,
        destParentUri: Uri,
        destTreeUri: Uri,
        targetName: String,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ): FileEntry {
        currentCoroutineContext().ensureActive()
        if (src.isDirectory) {
            val newDirUri = DocumentsContract.createDocument(
                context.contentResolver,
                destParentUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                targetName
            ) ?: throw IllegalStateException("Could not create folder \"$targetName\" on SD Card")
            val children = src.listFiles()?.sortedBy { it.name.lowercase(Locale.US) }.orEmpty()
            if (children.isEmpty()) {
                onFileUnitDone(src.name)
            } else {
                for (child in children) {
                    copyLocalItemToSafStreamed(child, newDirUri, destTreeUri, child.name, onFileProgress, onFileUnitDone)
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
        } else {
            val mime = StorageRepository.guessMimeTypeSafe(targetName)
            val newFileUri = DocumentsContract.createDocument(
                context.contentResolver,
                destParentUri,
                mime,
                targetName
            ) ?: throw IllegalStateException("Could not create \"$targetName\" on SD Card")
            activePartialSafUri = newFileUri
            try {
                BufferedInputStream(FileInputStream(src)).use { input ->
                    val out = context.contentResolver.openOutputStream(newFileUri, "w")
                        ?: throw IllegalStateException("Cannot write \"$targetName\" to SD Card")
                    BufferedOutputStream(out).use { bufferedOut ->
                        copyStreamWithProgress(input, bufferedOut) { delta ->
                            onFileProgress(delta, targetName)
                        }
                    }
                }
                activePartialSafUri = null
                onFileUnitDone(targetName)
            } catch (t: Throwable) {
                activePartialSafUri = newFileUri
                throw t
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

    private suspend fun copySafDirToSafStreamed(
        srcDirUri: Uri,
        srcTreeUri: Uri,
        destParentUri: Uri,
        destTreeUri: Uri,
        targetName: String,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ): FileEntry {
        currentCoroutineContext().ensureActive()
        val newDirUri = DocumentsContract.createDocument(
            context.contentResolver,
            destParentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            targetName
        ) ?: throw IllegalStateException("Could not create folder \"$targetName\" on SD Card")

        val children = storageRepository.listSafDirectory(srcDirUri, srcTreeUri, includeDirChildCounts = false)
        if (children.isEmpty()) {
            onFileUnitDone(targetName)
        } else {
            for (child in children) {
                val childUri = child.contentUri ?: continue
                if (child.isDirectory) {
                    copySafDirToSafStreamed(childUri, srcTreeUri, newDirUri, destTreeUri, child.name, onFileProgress, onFileUnitDone)
                } else {
                    copySafFileToSafStreamed(
                        childUri,
                        child.mimeType ?: StorageRepository.guessMimeTypeSafe(child.name),
                        newDirUri,
                        destTreeUri,
                        child.name,
                        onFileProgress,
                        onFileUnitDone
                    )
                }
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

    private suspend fun copySafFileToSafStreamed(
        srcFileUri: Uri,
        mime: String,
        destParentUri: Uri,
        destTreeUri: Uri,
        targetName: String,
        onFileProgress: (deltaBytes: Long, fileName: String) -> Unit,
        onFileUnitDone: (fileName: String) -> Unit
    ): FileEntry {
        val newFileUri = DocumentsContract.createDocument(
            context.contentResolver,
            destParentUri,
            mime,
            targetName
        ) ?: throw IllegalStateException("Could not create \"$targetName\" on SD Card")
        activePartialSafUri = newFileUri
        var copiedTotal = 0L
        try {
            storageRepository.openInputStream(null, srcFileUri).use { input ->
                val out = context.contentResolver.openOutputStream(newFileUri, "w")
                    ?: throw IllegalStateException("Cannot write \"$targetName\" to SD Card")
                BufferedOutputStream(out).use { bufferedOut ->
                    copyStreamWithProgress(input, bufferedOut) { delta ->
                        copiedTotal += delta
                        onFileProgress(delta, targetName)
                    }
                }
            }
            activePartialSafUri = null
            onFileUnitDone(targetName)
        } catch (t: Throwable) {
            activePartialSafUri = newFileUri
            throw t
        }
        val ext = targetName.substringAfterLast('.', "").lowercase(Locale.US)
        return FileEntry(
            id = newFileUri.toString(),
            name = targetName,
            isDirectory = false,
            sizeBytes = copiedTotal,
            lastModifiedMillis = System.currentTimeMillis(),
            mimeType = mime,
            extension = ext,
            isWritable = true,
            contentUri = newFileUri,
            parentTreeUri = destTreeUri
        )
    }

    private fun resolveUniqueLocalTarget(destDir: File, desiredName: String, isDirectory: Boolean): File {
        var candidate = File(destDir, desiredName)
        if (!candidate.exists()) return candidate
        val base = if (!isDirectory && desiredName.contains('.')) desiredName.substringBeforeLast('.') else desiredName
        val ext = if (!isDirectory && desiredName.contains('.')) "." + desiredName.substringAfterLast('.') else ""
        var index = 1
        while (candidate.exists()) {
            val suffix = if (index == 1) " (copy)" else " (copy $index)"
            candidate = File(destDir, "$base$suffix$ext")
            index++
        }
        return candidate
    }

    private fun resolveUniqueNameInSet(existingNames: Set<String>, desiredName: String, isDirectory: Boolean): String {
        if (!existingNames.contains(desiredName)) return desiredName
        val base = if (!isDirectory && desiredName.contains('.')) desiredName.substringBeforeLast('.') else desiredName
        val ext = if (!isDirectory && desiredName.contains('.')) "." + desiredName.substringAfterLast('.') else ""
        var index = 1
        var candidate = desiredName
        while (existingNames.contains(candidate)) {
            val suffix = if (index == 1) " (copy)" else " (copy $index)"
            candidate = "$base$suffix$ext"
            index++
        }
        return candidate
    }

    companion object {
        suspend fun copyStreamWithProgress(
            input: InputStream,
            output: OutputStream,
            bufferSize: Int = 64 * 1024,
            onChunk: (bytes: Long) -> Unit
        ): Long {
            val buffer = ByteArray(bufferSize)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                total += read
                onChunk(read.toLong())
            }
            output.flush()
            return total
        }

        fun computeEtaSeconds(bytesRemaining: Long, speedBytesPerSec: Long): Long {
            if (bytesRemaining <= 0L) return 0L
            if (speedBytesPerSec <= 0L) return -1L
            return (bytesRemaining / speedBytesPerSec).coerceAtLeast(1L)
        }

        fun formatDurationShort(seconds: Long): String {
            if (seconds < 0L) return "Calculating…"
            if (seconds < 60L) return "${seconds}s"
            val mins = seconds / 60L
            val secs = seconds % 60L
            if (mins < 60L) return String.format(Locale.US, "%dm %02ds", mins, secs)
            val hours = mins / 60L
            val remMins = mins % 60L
            return String.format(Locale.US, "%dh %02dm", hours, remMins)
        }
    }
}
