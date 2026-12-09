package com.example.archive

import com.github.junrar.Archive
import com.github.junrar.exception.UnsupportedRarV5Exception
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.lingala.zip4j.ZipFile as Zip4jFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream as Zip4jOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.CorruptedInputException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.tukaani.xz.LZMA2Options
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class ArchiveCreateFormat(val extension: String, val label: String) {
    ZIP("zip", "ZIP"),
    SEVEN_Z("7z", "7Z"),
    TAR("tar", "TAR"),
    TAR_GZ("tar.gz", "TAR.GZ"),
    TAR_XZ("tar.xz", "TAR.XZ"),
    TAR_LZ4("tar.lz4", "TAR.LZ4"),
    TAR_BZ2("tar.bz2", "TAR.BZ2"),
    TAR_ZSTD("tar.zst", "TAR.ZSTD");

    val supportsPasswordEncryption: Boolean
        get() = this == ZIP || this == SEVEN_Z
}

enum class ArchiveCompressionLevel(val label: String) {
    NORMAL("Normal"),
    FASTEST("Fastest"),
    FAST("Fast"),
    MAXIMUM("Maximum"),
    ULTRA("Ultra")
}

enum class ConflictAction {
    REPLACE,
    SKIP,
    RENAME
}

data class ConflictDecision(
    val action: ConflictAction,
    val applyToAll: Boolean = false
)

class ArchivePasswordRequiredException(message: String) : IllegalStateException(message)
class ArchiveIncorrectPasswordException(message: String) : IllegalStateException(message)

data class ArchiveProgress(
    val currentItem: String,
    val completedItems: Int,
    val totalItems: Int,
    val bytesProcessed: Long,
    val totalBytes: Long
) {
    val percent: Int
        get() = when {
            totalBytes > 0L -> ((bytesProcessed * 100L) / totalBytes).toInt().coerceIn(0, 100)
            totalItems > 0 -> ((completedItems * 100) / totalItems).coerceIn(0, 100)
            else -> 0
        }
}

data class ArchiveSummary(
    val archiveName: String,
    val formatLabel: String,
    val entryCount: Int,
    val uncompressedBytes: Long,
    val sampleEntries: List<String>,
    val isEncrypted: Boolean = false,
    val note: String? = null
)

data class ArchiveBrowseEntry(
    val entryPath: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val isEncrypted: Boolean = false
)

data class ArchiveListing(
    val entries: List<ArchiveBrowseEntry>,
    val isEncrypted: Boolean,
    val isZipWritable: Boolean,
    val formatLabel: String
)

object ArchiveManager {

    private enum class ArchiveFormat {
        ZIP,
        SEVEN_Z,
        RAR,
        TAR,
        TAR_GZ,
        TAR_BZ2,
        TAR_XZ,
        TAR_LZ4,
        TAR_ZSTD,
        GZ,
        BZ2,
        XZ,
        LZ4,
        ZSTD,
        UNSUPPORTED
    }

    private data class RawArchiveItem(
        val path: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModifiedMillis: Long,
        val isEncrypted: Boolean
    )

    private fun detectFormat(fileName: String): ArchiveFormat {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".zip") || lower.endsWith(".xapk") ||
                lower.endsWith(".apks") || lower.endsWith(".apkm") || lower.endsWith(".jar") -> ArchiveFormat.ZIP
            lower.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            lower.endsWith(".rar") -> ArchiveFormat.RAR
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") -> ArchiveFormat.TAR_BZ2
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> ArchiveFormat.TAR_XZ
            lower.endsWith(".tar.lz4") || lower.endsWith(".tlz4") -> ArchiveFormat.TAR_LZ4
            lower.endsWith(".tar.zst") || lower.endsWith(".tar.zstd") || lower.endsWith(".tzst") -> ArchiveFormat.TAR_ZSTD
            lower.endsWith(".tar") -> ArchiveFormat.TAR
            lower.endsWith(".gz") -> ArchiveFormat.GZ
            lower.endsWith(".bz2") -> ArchiveFormat.BZ2
            lower.endsWith(".xz") -> ArchiveFormat.XZ
            lower.endsWith(".lz4") -> ArchiveFormat.LZ4
            lower.endsWith(".zst") || lower.endsWith(".zstd") -> ArchiveFormat.ZSTD
            else -> ArchiveFormat.UNSUPPORTED
        }
    }

    fun isEditableZipFormat(fileName: String): Boolean {
        return fileName.lowercase(Locale.US).endsWith(".zip")
    }

    fun normalizeArchivePath(raw: String): String {
        val cleaned = raw.replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
        return cleaned
    }

    private val TPAD_ENC_MAGIC = "TPADENC1".toByteArray(Charsets.US_ASCII)
    private const val TPAD_SALT_BYTES = 16
    private const val TPAD_IV_BYTES = 12
    private const val TPAD_PBKDF2_ITERATIONS = 65_536

    private fun isTpadEncryptedFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < (TPAD_ENC_MAGIC.size + TPAD_SALT_BYTES + TPAD_IV_BYTES + 16)) {
            return false
        }
        return runCatching {
            FileInputStream(file).use { fis ->
                val header = ByteArray(TPAD_ENC_MAGIC.size)
                val read = fis.read(header)
                read == TPAD_ENC_MAGIC.size && header.contentEquals(TPAD_ENC_MAGIC)
            }
        }.getOrDefault(false)
    }

    private fun deriveAesKey(password: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, TPAD_PBKDF2_ITERATIONS, 256)
        val encoded = factory.generateSecret(spec).encoded
        return SecretKeySpec(encoded, "AES")
    }

    private fun isCryptoAuthFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is AEADBadTagException || cur is BadPaddingException) return true
            val msg = cur.message?.lowercase(Locale.US).orEmpty()
            if (msg.contains("mac") || msg.contains("bad tag") || msg.contains("tag mismatch")) return true
            cur = cur.cause
        }
        return false
    }

    private inline fun <T> withWorkingArchiveFile(
        archiveFile: File,
        password: String?,
        block: (workingFile: File, wasEnvelopeEncrypted: Boolean) -> T
    ): T {
        if (!isTpadEncryptedFile(archiveFile)) {
            return block(archiveFile, false)
        }
        if (password.isNullOrEmpty()) {
            throw ArchivePasswordRequiredException("Password required to access this encrypted archive.")
        }
        val tempDir = archiveFile.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        val decryptedTmp = File(tempDir, ".tmp_dec_${System.nanoTime()}_${archiveFile.name}")
        try {
            FileInputStream(archiveFile).use { fis ->
                val magic = ByteArray(TPAD_ENC_MAGIC.size)
                val salt = ByteArray(TPAD_SALT_BYTES)
                val iv = ByteArray(TPAD_IV_BYTES)
                if (fis.read(magic) != magic.size || !magic.contentEquals(TPAD_ENC_MAGIC) ||
                    fis.read(salt) != salt.size || fis.read(iv) != iv.size
                ) {
                    throw IllegalStateException("Corrupted encrypted archive header.")
                }
                val key = deriveAesKey(password, salt)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                }
                val buffer = ByteArray(64 * 1024)
                try {
                    BufferedOutputStream(FileOutputStream(decryptedTmp)).use { out ->
                        CipherInputStream(BufferedInputStream(fis), cipher).use { cis ->
                            while (true) {
                                val read = cis.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (isCryptoAuthFailure(t)) {
                        throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
                    }
                    throw t
                }
            }
            return block(decryptedTmp, true)
        } finally {
            runCatching { decryptedTmp.delete() }
        }
    }

    private fun isSevenZEntryEncrypted(entry: SevenZArchiveEntry): Boolean {
        return entry.contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true
    }

    private inline fun <T> runSevenZOperation(password: String?, block: () -> T): T {
        return try {
            block()
        } catch (_: PasswordRequiredException) {
            if (password.isNullOrEmpty()) {
                throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
            } else {
                throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
            }
        } catch (t: Throwable) {
            if (t is ArchivePasswordRequiredException || t is ArchiveIncorrectPasswordException) throw t
            val msg = t.message?.lowercase(Locale.US).orEmpty()
            if (msg.contains("password")) {
                if (password.isNullOrEmpty()) {
                    throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
                } else {
                    throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
                }
            }
            if (!password.isNullOrEmpty() && (
                    t is CorruptedInputException ||
                    t is java.io.EOFException ||
                    msg.contains("corrupt") ||
                    msg.contains("crc") ||
                    msg.contains("invalid") ||
                    msg.contains("bad") ||
                    msg.contains("lzma")
                )
            ) {
                throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
            }
            throw t
        }
    }

    private fun openSevenZFile(file: File, password: String?): SevenZFile {
        return runSevenZOperation(password) {
            val channel = RandomAccessFile(file, "r").channel
            try {
                if (!password.isNullOrEmpty()) {
                    SevenZFile(channel, file.name, password.toCharArray())
                } else {
                    SevenZFile(channel, file.name)
                }
            } catch (t: Throwable) {
                runCatching { channel.close() }
                throw t
            }
        }
    }

    private fun collectRawArchiveItems(
        archiveFile: File,
        displayName: String,
        password: String? = null
    ): Triple<List<RawArchiveItem>, Boolean, String> {
        val fmt = detectFormat(displayName)
        return when (fmt) {
            ArchiveFormat.ZIP -> {
                val zip = Zip4jFile(archiveFile)
                val headers = zip.fileHeaders
                val anyEncrypted = zip.isEncrypted || headers.any { it.isEncrypted }
                val items = headers.mapNotNull { h ->
                    val norm = normalizeArchivePath(h.fileName)
                    if (norm.isEmpty()) null else RawArchiveItem(
                        path = norm,
                        isDirectory = h.isDirectory,
                        sizeBytes = if (h.isDirectory) 0L else h.uncompressedSize.coerceAtLeast(0L),
                        lastModifiedMillis = h.lastModifiedTimeEpoch.coerceAtLeast(0L),
                        isEncrypted = h.isEncrypted
                    )
                }
                Triple(items, anyEncrypted, "ZIP")
            }

            ArchiveFormat.SEVEN_Z -> {
                withWorkingArchiveFile(archiveFile, password) { workingFile, wasEnc ->
                    val items = ArrayList<RawArchiveItem>()
                    var anyEncrypted = wasEnc
                    runSevenZOperation(password) {
                        openSevenZFile(workingFile, password).use { sz ->
                            for (e in sz.entries) {
                                val norm = normalizeArchivePath(e.name)
                                if (norm.isEmpty()) continue
                                val entryEncrypted = wasEnc || isSevenZEntryEncrypted(e)
                                if (entryEncrypted) anyEncrypted = true
                                val mod = runCatching { e.lastModifiedDate?.time ?: 0L }.getOrDefault(0L)
                                items.add(
                                    RawArchiveItem(
                                        path = norm,
                                        isDirectory = e.isDirectory,
                                        sizeBytes = if (e.isDirectory) 0L else e.size.coerceAtLeast(0L),
                                        lastModifiedMillis = mod,
                                        isEncrypted = entryEncrypted
                                    )
                                )
                            }
                        }
                    }
                    Triple(items, anyEncrypted, "7Z")
                }
            }

            ArchiveFormat.RAR -> {
                try {
                    Archive(archiveFile).use { rar ->
                        if (rar.isEncrypted) {
                            throw IllegalStateException("Encrypted RAR archives cannot be browsed directly.")
                        }
                        val items = rar.fileHeaders.mapNotNull { fh ->
                            val norm = normalizeArchivePath(fh.fileName)
                            if (norm.isEmpty()) null else RawArchiveItem(
                                path = norm,
                                isDirectory = fh.isDirectory,
                                sizeBytes = if (fh.isDirectory) 0L else fh.fullUnpackSize.coerceAtLeast(0L),
                                lastModifiedMillis = fh.mTime?.time ?: 0L,
                                isEncrypted = fh.isEncrypted
                            )
                        }
                        Triple(items, false, "RAR")
                    }
                } catch (_: UnsupportedRarV5Exception) {
                    throw IllegalStateException("RAR5 compression is not supported for built-in browsing. Use \"Open With\" instead.")
                }
            }

            ArchiveFormat.TAR,
            ArchiveFormat.TAR_GZ,
            ArchiveFormat.TAR_BZ2,
            ArchiveFormat.TAR_XZ,
            ArchiveFormat.TAR_LZ4,
            ArchiveFormat.TAR_ZSTD -> {
                withWorkingArchiveFile(archiveFile, password) { workingFile, wasEnc ->
                    val items = ArrayList<RawArchiveItem>()
                    openTarStream(workingFile, fmt).use { tar ->
                        var entry = tar.nextTarEntry
                        while (entry != null) {
                            val norm = normalizeArchivePath(entry.name)
                            if (norm.isNotEmpty()) {
                                items.add(
                                    RawArchiveItem(
                                        path = norm,
                                        isDirectory = entry.isDirectory,
                                        sizeBytes = if (entry.isDirectory) 0L else entry.size.coerceAtLeast(0L),
                                        lastModifiedMillis = entry.modTime?.time ?: 0L,
                                        isEncrypted = wasEnc
                                    )
                                )
                            }
                            entry = tar.nextTarEntry
                        }
                    }
                    Triple(items, wasEnc, fmt.name.replace('_', '.'))
                }
            }

            ArchiveFormat.GZ,
            ArchiveFormat.BZ2,
            ArchiveFormat.XZ,
            ArchiveFormat.LZ4,
            ArchiveFormat.ZSTD -> {
                withWorkingArchiveFile(archiveFile, password) { _, wasEnc ->
                    val outName = displayName.substringBeforeLast('.', displayName)
                    val items = listOf(
                        RawArchiveItem(
                            path = outName,
                            isDirectory = false,
                            sizeBytes = archiveFile.length().coerceAtLeast(0L),
                            lastModifiedMillis = archiveFile.lastModified(),
                            isEncrypted = wasEnc
                        )
                    )
                    Triple(items, wasEnc, fmt.name)
                }
            }

            ArchiveFormat.UNSUPPORTED -> {
                throw IllegalStateException("Unsupported archive format: $displayName")
            }
        }
    }

    suspend fun listArchiveDirectory(
        archiveFile: File,
        displayName: String = archiveFile.name,
        innerPath: String = "",
        password: String? = null
    ): Result<ArchiveListing> = withContext(Dispatchers.IO) {
        runCatching {
            val (rawItems, isEncrypted, formatLabel) = collectRawArchiveItems(archiveFile, displayName, password)
            val prefix = normalizeArchivePath(innerPath)

            // Build all directory nodes and direct children map to compute accurate folder item counts
            val childSetsByDir = HashMap<String, LinkedHashSet<String>>()
            val dirMeta = HashMap<String, Long>()
            val directEntries = LinkedHashMap<String, ArchiveBrowseEntry>()

            fun ensureDirChain(fullDirPath: String, modMillis: Long) {
                if (fullDirPath.isEmpty()) return
                val parts = fullDirPath.split('/')
                var parent = ""
                for (part in parts) {
                    val current = if (parent.isEmpty()) part else "$parent/$part"
                    childSetsByDir.getOrPut(parent) { LinkedHashSet() }.add(current)
                    val prevMod = dirMeta[current] ?: 0L
                    if (modMillis >= prevMod) dirMeta[current] = modMillis
                    parent = current
                }
            }

            for (item in rawItems) {
                val itemPath = item.path
                val parentPath = itemPath.substringBeforeLast('/', "")
                ensureDirChain(parentPath, item.lastModifiedMillis)
                if (item.isDirectory) {
                    ensureDirChain(itemPath, item.lastModifiedMillis)
                } else {
                    childSetsByDir.getOrPut(parentPath) { LinkedHashSet() }.add(itemPath)
                    if (parentPath == prefix) {
                        val name = itemPath.substringAfterLast('/')
                        directEntries[itemPath] = ArchiveBrowseEntry(
                            entryPath = itemPath,
                            name = name,
                            isDirectory = false,
                            sizeBytes = item.sizeBytes,
                            lastModifiedMillis = item.lastModifiedMillis,
                            isEncrypted = item.isEncrypted
                        )
                    }
                }
            }

            val childrenAtPrefix = childSetsByDir[prefix].orEmpty()
            for (childPath in childrenAtPrefix) {
                if (!directEntries.containsKey(childPath)) {
                    // Directory (either explicit or synthesized)
                    val count = childSetsByDir[childPath]?.size?.toLong() ?: 0L
                    val name = childPath.substringAfterLast('/')
                    directEntries[childPath] = ArchiveBrowseEntry(
                        entryPath = childPath,
                        name = name,
                        isDirectory = true,
                        sizeBytes = count,
                        lastModifiedMillis = dirMeta[childPath] ?: archiveFile.lastModified(),
                        isEncrypted = false
                    )
                }
            }

            ArchiveListing(
                entries = directEntries.values.toList(),
                isEncrypted = isEncrypted,
                isZipWritable = isEditableZipFormat(displayName),
                formatLabel = formatLabel
            )
        }
    }

    suspend fun searchArchiveEntries(
        archiveFile: File,
        displayName: String = archiveFile.name,
        query: String,
        showHiddenFiles: Boolean,
        password: String? = null,
        matcher: (fileName: String, query: String) -> Boolean
    ): Result<List<ArchiveBrowseEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@runCatching emptyList()
            val (rawItems, _, _) = collectRawArchiveItems(archiveFile, displayName, password)

            val childSetsByDir = HashMap<String, LinkedHashSet<String>>()
            val dirMeta = HashMap<String, Long>()
            val allNodes = LinkedHashMap<String, ArchiveBrowseEntry>()

            fun ensureDirChain(fullDirPath: String, modMillis: Long) {
                if (fullDirPath.isEmpty()) return
                val parts = fullDirPath.split('/')
                var parent = ""
                for (part in parts) {
                    val current = if (parent.isEmpty()) part else "$parent/$part"
                    childSetsByDir.getOrPut(parent) { LinkedHashSet() }.add(current)
                    val prevMod = dirMeta[current] ?: 0L
                    if (modMillis >= prevMod) dirMeta[current] = modMillis
                    parent = current
                }
            }

            for (item in rawItems) {
                val p = item.path
                val parent = p.substringBeforeLast('/', "")
                ensureDirChain(parent, item.lastModifiedMillis)
                if (item.isDirectory) {
                    ensureDirChain(p, item.lastModifiedMillis)
                } else {
                    childSetsByDir.getOrPut(parent) { LinkedHashSet() }.add(p)
                    allNodes[p] = ArchiveBrowseEntry(
                        entryPath = p,
                        name = p.substringAfterLast('/'),
                        isDirectory = false,
                        sizeBytes = item.sizeBytes,
                        lastModifiedMillis = item.lastModifiedMillis,
                        isEncrypted = item.isEncrypted
                    )
                }
            }

            for ((dirPath, mod) in dirMeta) {
                if (!allNodes.containsKey(dirPath)) {
                    allNodes[dirPath] = ArchiveBrowseEntry(
                        entryPath = dirPath,
                        name = dirPath.substringAfterLast('/'),
                        isDirectory = true,
                        sizeBytes = childSetsByDir[dirPath]?.size?.toLong() ?: 0L,
                        lastModifiedMillis = mod,
                        isEncrypted = false
                    )
                }
            }

            allNodes.values.filter { node ->
                val isHiddenPath = node.entryPath.split('/').any { it.startsWith(".") }
                (showHiddenFiles || !isHiddenPath) && matcher(node.name, trimmed)
            }
        }
    }

    suspend fun isArchiveEntryEncrypted(
        archiveFile: File,
        displayName: String,
        entryPath: String
    ): Boolean = withContext(Dispatchers.IO) {
        if (isTpadEncryptedFile(archiveFile)) return@withContext true
        if (detectFormat(displayName) != ArchiveFormat.ZIP) return@withContext false
        val targetNorm = normalizeArchivePath(entryPath)
        runCatching {
            val zip = Zip4jFile(archiveFile)
            val header = zip.fileHeaders.firstOrNull {
                !it.isDirectory && normalizeArchivePath(it.fileName) == targetNorm
            }
            header?.isEncrypted == true
        }.getOrDefault(false)
    }

    suspend fun extractArchiveEntryToFile(
        archiveFile: File,
        displayName: String,
        entryPath: String,
        destFile: File,
        password: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val targetNorm = normalizeArchivePath(entryPath)
            destFile.parentFile?.mkdirs()
            val buffer = ByteArray(64 * 1024)

            when (val fmt = detectFormat(displayName)) {
                ArchiveFormat.ZIP -> {
                    val zip = Zip4jFile(archiveFile)
                    val header = zip.fileHeaders.firstOrNull {
                        !it.isDirectory && normalizeArchivePath(it.fileName) == targetNorm
                    } ?: throw IllegalStateException("Entry not found in archive: $targetNorm")

                    val requiresPwd = header.isEncrypted || zip.isEncrypted
                    if (header.isEncrypted) {
                        if (password.isNullOrEmpty()) {
                            throw ArchivePasswordRequiredException("Password required to open \"$targetNorm\".")
                        }
                        zip.setPassword(password.toCharArray())
                    } else if (requiresPwd && !password.isNullOrEmpty()) {
                        zip.setPassword(password.toCharArray())
                    }

                    val tmp = File(destFile.parentFile, ".tmp_entry_${System.nanoTime()}")
                    try {
                        zip.getInputStream(header).use { input ->
                            BufferedOutputStream(FileOutputStream(tmp)).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                        if (destFile.exists()) destFile.delete()
                        if (!tmp.renameTo(destFile)) {
                            tmp.copyTo(destFile, overwrite = true)
                            tmp.delete()
                        }
                    } catch (ze: ZipException) {
                        runCatching { tmp.delete() }
                        if (isWrongPasswordError(ze)) {
                            throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
                        }
                        throw ze
                    } catch (t: Throwable) {
                        runCatching { tmp.delete() }
                        throw t
                    }
                    destFile
                }

                ArchiveFormat.SEVEN_Z -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        var found = false
                        val tmp = File(destFile.parentFile, ".tmp_sz_${System.nanoTime()}")
                        try {
                            runSevenZOperation(password) {
                                openSevenZFile(workingFile, password).use { sz ->
                                    var e = sz.nextEntry
                                    while (e != null) {
                                        currentCoroutineContext().ensureActive()
                                        if (!e.isDirectory && normalizeArchivePath(e.name) == targetNorm) {
                                            if (isSevenZEntryEncrypted(e) && password.isNullOrEmpty()) {
                                                throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
                                            }
                                            BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                                                while (true) {
                                                    currentCoroutineContext().ensureActive()
                                                    val read = sz.read(buffer)
                                                    if (read <= 0) break
                                                    out.write(buffer, 0, read)
                                                }
                                            }
                                            if (destFile.exists()) destFile.delete()
                                            if (!tmp.renameTo(destFile)) {
                                                tmp.copyTo(destFile, overwrite = true)
                                                tmp.delete()
                                            }
                                            found = true
                                            break
                                        } else if (!e.isDirectory) {
                                            if (isSevenZEntryEncrypted(e) && password.isNullOrEmpty()) {
                                                throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
                                            }
                                            while (sz.read(buffer) > 0) {
                                                currentCoroutineContext().ensureActive()
                                            }
                                        }
                                        e = sz.nextEntry
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            runCatching { tmp.delete() }
                            throw t
                        }
                        if (!found) throw IllegalStateException("Entry not found in 7Z archive: $targetNorm")
                        destFile
                    }
                }

                ArchiveFormat.RAR -> {
                    Archive(archiveFile).use { rar ->
                        if (rar.isEncrypted) throw IllegalStateException("Encrypted RAR archives are not supported")
                        val fh = rar.fileHeaders.firstOrNull {
                            !it.isDirectory && normalizeArchivePath(it.fileName) == targetNorm
                        } ?: throw IllegalStateException("Entry not found in RAR archive: $targetNorm")
                        BufferedOutputStream(FileOutputStream(destFile)).use { out ->
                            rar.extractFile(fh, out)
                        }
                    }
                    destFile
                }

                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZSTD -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        var found = false
                        openTarStream(workingFile, fmt).use { tar ->
                            var e = tar.nextTarEntry
                            while (e != null) {
                                currentCoroutineContext().ensureActive()
                                if (!e.isDirectory && normalizeArchivePath(e.name) == targetNorm) {
                                    BufferedOutputStream(FileOutputStream(destFile)).use { out ->
                                        while (true) {
                                            currentCoroutineContext().ensureActive()
                                            val read = tar.read(buffer)
                                            if (read <= 0) break
                                            out.write(buffer, 0, read)
                                        }
                                    }
                                    found = true
                                    break
                                }
                                e = tar.nextTarEntry
                            }
                        }
                        if (!found) throw IllegalStateException("Entry not found in TAR archive: $targetNorm")
                        destFile
                    }
                }

                ArchiveFormat.GZ,
                ArchiveFormat.BZ2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        openCompressedInput(workingFile, fmt).use { input ->
                            BufferedOutputStream(FileOutputStream(destFile)).use { out ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                }
                            }
                        }
                        destFile
                    }
                }

                ArchiveFormat.UNSUPPORTED -> throw IllegalStateException("Unsupported archive format: $displayName")
            }
        }
    }

    suspend fun extractSelectedArchiveEntries(
        archiveFile: File,
        displayName: String,
        selectedPaths: List<Pair<String, Boolean>>,
        baseInnerPath: String,
        destDir: File,
        password: String? = null,
        onConflict: (suspend (existingFile: File, entryPath: String) -> ConflictDecision)? = null,
        onProgress: (ArchiveProgress) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (!destDir.exists() && !destDir.mkdirs()) {
                throw IllegalStateException("Cannot create destination folder: ${destDir.absolutePath}")
            }
            val destCanonical = destDir.canonicalPath
            val basePrefix = normalizeArchivePath(baseInnerPath)
            val normalizedTargets = selectedPaths.map { normalizeArchivePath(it.first) to it.second }
                .filter { it.first.isNotEmpty() }
            require(normalizedTargets.isNotEmpty()) { "No archive items selected" }

            fun matchesSelection(candidatePath: String): Boolean {
                return normalizedTargets.any { (selPath, isDir) ->
                    if (isDir) {
                        candidatePath == selPath || candidatePath.startsWith("$selPath/")
                    } else {
                        candidatePath == selPath
                    }
                }
            }

            fun toRelativeDestPath(candidatePath: String): String {
                val rel = if (basePrefix.isNotEmpty() && candidatePath.startsWith("$basePrefix/")) {
                    candidatePath.removePrefix("$basePrefix/")
                } else {
                    candidatePath
                }
                return rel.ifEmpty { candidatePath.substringAfterLast('/') }
            }

            val conflictState = ConflictState(onConflict)
            val buffer = ByteArray(64 * 1024)

            when (val fmt = detectFormat(displayName)) {
                ArchiveFormat.ZIP -> {
                    val zip = Zip4jFile(archiveFile)
                    val matchingHeaders = zip.fileHeaders.filter {
                        val norm = normalizeArchivePath(it.fileName)
                        norm.isNotEmpty() && matchesSelection(norm)
                    }
                    val needsPwd = zip.isEncrypted || matchingHeaders.any { it.isEncrypted }
                    if (needsPwd) {
                        if (password.isNullOrEmpty()) {
                            throw ArchivePasswordRequiredException("Password required to extract encrypted ZIP entries.")
                        }
                        zip.setPassword(password.toCharArray())
                    }

                    val totalItems = matchingHeaders.size.coerceAtLeast(1)
                    val totalBytes = matchingHeaders.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                    var completed = 0
                    var bytesProcessed = 0L
                    var extractedFiles = 0

                    for (header in matchingHeaders) {
                        currentCoroutineContext().ensureActive()
                        val norm = normalizeArchivePath(header.fileName)
                        val relPath = toRelativeDestPath(norm)
                        if (header.isDirectory) {
                            resolveSafeTarget(destDir, destCanonical, relPath).mkdirs()
                            completed++
                            onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                            continue
                        }
                        val resolvedTarget = conflictState.resolveTarget(destDir, destCanonical, relPath)
                        if (resolvedTarget == null) {
                            completed++
                            onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                            continue
                        }
                        resolvedTarget.parentFile?.mkdirs()
                        val tempPart = File(resolvedTarget.parentFile, ".tmp_sel_${System.nanoTime()}")
                        try {
                            zip.getInputStream(header).use { input ->
                                BufferedOutputStream(FileOutputStream(tempPart)).use { output ->
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        output.write(buffer, 0, read)
                                        bytesProcessed += read
                                        onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                                    }
                                }
                            }
                            if (resolvedTarget.exists()) resolvedTarget.delete()
                            if (!tempPart.renameTo(resolvedTarget)) {
                                tempPart.copyTo(resolvedTarget, overwrite = true)
                                tempPart.delete()
                            }
                            extractedFiles++
                        } catch (ze: ZipException) {
                            runCatching { tempPart.delete() }
                            if (isWrongPasswordError(ze)) {
                                throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
                            }
                            throw ze
                        } catch (t: Throwable) {
                            runCatching { tempPart.delete() }
                            throw t
                        }
                        completed++
                        onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                    }
                    // Ensure selected empty directories are created even if no explicit directory entry exists
                    for ((selPath, isDir) in normalizedTargets) {
                        if (isDir) {
                            resolveSafeTarget(destDir, destCanonical, toRelativeDestPath(selPath)).mkdirs()
                        }
                    }
                    extractedFiles
                }

                ArchiveFormat.SEVEN_Z -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        var extractedFiles = 0
                        var completed = 0
                        var bytesProcessed = 0L
                        runSevenZOperation(password) {
                            openSevenZFile(workingFile, password).use { sz ->
                                val matchingEntries = sz.entries.filter {
                                    val norm = normalizeArchivePath(it.name)
                                    norm.isNotEmpty() && matchesSelection(norm)
                                }
                                val totalItems = matchingEntries.size.coerceAtLeast(1)
                                val totalBytes = matchingEntries.sumOf { it.size.coerceAtLeast(0L) }
                                var entry = sz.nextEntry
                                while (entry != null) {
                                    currentCoroutineContext().ensureActive()
                                    val norm = normalizeArchivePath(entry.name)
                                    if (norm.isNotEmpty() && matchesSelection(norm)) {
                                        val relPath = toRelativeDestPath(norm)
                                        if (entry.isDirectory) {
                                            resolveSafeTarget(destDir, destCanonical, relPath).mkdirs()
                                        } else {
                                            if (isSevenZEntryEncrypted(entry) && password.isNullOrEmpty()) {
                                                throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
                                            }
                                            val target = conflictState.resolveTarget(destDir, destCanonical, relPath)
                                            if (target == null) {
                                                while (sz.read(buffer) > 0) currentCoroutineContext().ensureActive()
                                            } else {
                                                target.parentFile?.mkdirs()
                                                val tempPart = File(target.parentFile, ".tmp_sz_${System.nanoTime()}")
                                                try {
                                                    BufferedOutputStream(FileOutputStream(tempPart)).use { out ->
                                                        while (true) {
                                                            currentCoroutineContext().ensureActive()
                                                            val read = sz.read(buffer)
                                                            if (read <= 0) break
                                                            out.write(buffer, 0, read)
                                                            bytesProcessed += read
                                                            onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                                                        }
                                                    }
                                                    if (target.exists()) target.delete()
                                                    if (!tempPart.renameTo(target)) {
                                                        tempPart.copyTo(target, overwrite = true)
                                                        tempPart.delete()
                                                    }
                                                    extractedFiles++
                                                } catch (t: Throwable) {
                                                    runCatching { tempPart.delete() }
                                                    throw t
                                                }
                                            }
                                        }
                                        completed++
                                        onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                                    } else if (!entry.isDirectory) {
                                        if (isSevenZEntryEncrypted(entry) && password.isNullOrEmpty()) {
                                            throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
                                        }
                                        while (sz.read(buffer) > 0) currentCoroutineContext().ensureActive()
                                    }
                                    entry = sz.nextEntry
                                }
                            }
                        }
                        extractedFiles
                    }
                }

                ArchiveFormat.RAR -> {
                    var extractedFiles = 0
                    Archive(archiveFile).use { rar ->
                        if (rar.isEncrypted) throw IllegalStateException("Encrypted RAR archives are not supported")
                        val matching = rar.fileHeaders.filter {
                            val norm = normalizeArchivePath(it.fileName)
                            norm.isNotEmpty() && matchesSelection(norm)
                        }
                        val totalItems = matching.size.coerceAtLeast(1)
                        val totalBytes = matching.sumOf { it.fullUnpackSize.coerceAtLeast(0L) }
                        var completed = 0
                        var bytesProcessed = 0L
                        for (fh in matching) {
                            currentCoroutineContext().ensureActive()
                            val relPath = toRelativeDestPath(normalizeArchivePath(fh.fileName))
                            if (fh.isDirectory) {
                                resolveSafeTarget(destDir, destCanonical, relPath).mkdirs()
                            } else {
                                val target = conflictState.resolveTarget(destDir, destCanonical, relPath)
                                if (target != null) {
                                    target.parentFile?.mkdirs()
                                    BufferedOutputStream(FileOutputStream(target)).use { out ->
                                        rar.extractFile(fh, out)
                                    }
                                    bytesProcessed += fh.fullUnpackSize.coerceAtLeast(0L)
                                    extractedFiles++
                                }
                            }
                            completed++
                            onProgress(ArchiveProgress(relPath, completed, totalItems, bytesProcessed, totalBytes))
                        }
                    }
                    extractedFiles
                }

                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZSTD -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        var count = 0
                        var bytesProcessed = 0L
                        val approxTotal = workingFile.length().coerceAtLeast(1L)
                        openTarStream(workingFile, fmt).use { tar ->
                            var entry = tar.nextTarEntry
                            while (entry != null) {
                                currentCoroutineContext().ensureActive()
                                val norm = normalizeArchivePath(entry.name)
                                if (norm.isNotEmpty() && matchesSelection(norm)) {
                                    val relPath = toRelativeDestPath(norm)
                                    if (entry.isDirectory) {
                                        resolveSafeTarget(destDir, destCanonical, relPath).mkdirs()
                                    } else {
                                        val target = conflictState.resolveTarget(destDir, destCanonical, relPath)
                                        if (target != null) {
                                            target.parentFile?.mkdirs()
                                            BufferedOutputStream(FileOutputStream(target)).use { out ->
                                                while (true) {
                                                    currentCoroutineContext().ensureActive()
                                                    val read = tar.read(buffer)
                                                    if (read <= 0) break
                                                    out.write(buffer, 0, read)
                                                    bytesProcessed += read
                                                }
                                            }
                                            count++
                                        }
                                    }
                                    onProgress(
                                        ArchiveProgress(
                                            currentItem = relPath,
                                            completedItems = count,
                                            totalItems = count + 1,
                                            bytesProcessed = bytesProcessed.coerceAtMost(approxTotal),
                                            totalBytes = approxTotal
                                        )
                                    )
                                }
                                entry = tar.nextTarEntry
                            }
                        }
                        count
                    }
                }

                ArchiveFormat.GZ,
                ArchiveFormat.BZ2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        extractSingleCompressed(workingFile, displayName, fmt, destDir, conflictState, onProgress)
                    }
                }

                ArchiveFormat.UNSUPPORTED -> throw IllegalStateException("Unsupported archive format: $displayName")
            }
        }
    }

    suspend fun updateZipEntry(
        archiveFile: File,
        entryPath: String,
        contentBytes: ByteArray,
        password: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedPath = normalizeArchivePath(entryPath)
            require(normalizedPath.isNotEmpty()) { "Invalid ZIP entry path" }
            val zip = Zip4jFile(archiveFile)
            val existingHeader = zip.fileHeaders.firstOrNull {
                !it.isDirectory && normalizeArchivePath(it.fileName) == normalizedPath
            }
            val wasEncrypted = existingHeader?.isEncrypted == true
            val targetZipPath = existingHeader?.fileName ?: normalizedPath

            if (wasEncrypted) {
                if (password.isNullOrEmpty()) {
                    throw ArchivePasswordRequiredException("Password required to update encrypted ZIP entry.")
                }
                zip.setPassword(password.toCharArray())
                // Verify password on existing encrypted entry before modifying the archive
                try {
                    zip.getInputStream(existingHeader).use { input ->
                        val probe = ByteArray(1024)
                        while (input.read(probe) > 0) { /* verify MAC/CRC */ }
                    }
                } catch (ze: ZipException) {
                    if (isWrongPasswordError(ze)) {
                        throw ArchiveIncorrectPasswordException("Incorrect password for ZIP archive.")
                    }
                    throw ze
                }
            } else if (!password.isNullOrEmpty() && zip.isEncrypted) {
                zip.setPassword(password.toCharArray())
            }

            val params = ZipParameters().apply {
                fileNameInZip = targetZipPath
                compressionMethod = CompressionMethod.DEFLATE
                compressionLevel = CompressionLevel.NORMAL
                lastModifiedFileTime = System.currentTimeMillis()
                isOverrideExistingFilesInZip = true
                if (wasEncrypted && !password.isNullOrEmpty()) {
                    isEncryptFiles = true
                    encryptionMethod = EncryptionMethod.AES
                    aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                } else {
                    isEncryptFiles = false
                }
            }
            contentBytes.inputStream().use { stream ->
                zip.addStream(stream, params)
            }
        }
    }

    suspend fun inspectArchive(
        archiveFile: File,
        displayName: String = archiveFile.name,
        password: String? = null
    ): Result<ArchiveSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val fmt = detectFormat(displayName)
            if (isTpadEncryptedFile(archiveFile) && password.isNullOrEmpty()) {
                return@runCatching ArchiveSummary(
                    archiveName = displayName,
                    formatLabel = "${fmt.name.replace('_', '.')} Archive (Password Protected)",
                    entryCount = 0,
                    uncompressedBytes = archiveFile.length(),
                    sampleEntries = emptyList(),
                    isEncrypted = true,
                    note = "Password required to extract this archive."
                )
            }
            when (fmt) {
                ArchiveFormat.ZIP -> {
                    val zip = Zip4jFile(archiveFile)
                    val headers = zip.fileHeaders
                    val isEncrypted = zip.isEncrypted || headers.any { it.isEncrypted }
                    var size = 0L
                    val samples = ArrayList<String>(12)
                    for (header in headers) {
                        if (header.uncompressedSize > 0L) size += header.uncompressedSize
                        if (samples.size < 10) samples.add(header.fileName)
                    }
                    ArchiveSummary(
                        archiveName = displayName,
                        formatLabel = if (isEncrypted) "ZIP Archive (Password Protected)" else "ZIP Archive",
                        entryCount = headers.size,
                        uncompressedBytes = size,
                        sampleEntries = samples,
                        isEncrypted = isEncrypted,
                        note = if (isEncrypted) "Password required to extract this ZIP archive." else null
                    )
                }

                ArchiveFormat.SEVEN_Z -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, wasEnc ->
                        openSevenZFile(workingFile, password).use { sz ->
                            var count = 0
                            var size = 0L
                            var anyEncrypted = wasEnc
                            val samples = ArrayList<String>(12)
                            var entry = sz.nextEntry
                            while (entry != null) {
                                count++
                                size += entry.size.coerceAtLeast(0L)
                                if (isSevenZEntryEncrypted(entry)) anyEncrypted = true
                                if (samples.size < 10) samples.add(entry.name)
                                entry = sz.nextEntry
                            }
                            ArchiveSummary(
                                archiveName = displayName,
                                formatLabel = if (anyEncrypted) "7Z Archive (Password Protected)" else "7Z Archive",
                                entryCount = count,
                                uncompressedBytes = size,
                                sampleEntries = samples,
                                isEncrypted = anyEncrypted,
                                note = if (anyEncrypted) "Password required to extract this 7Z archive." else null
                            )
                        }
                    }
                }

                ArchiveFormat.RAR -> {
                    try {
                        Archive(archiveFile).use { rar ->
                            if (rar.isEncrypted) {
                                ArchiveSummary(
                                    displayName,
                                    "RAR Archive (Encrypted)",
                                    0,
                                    archiveFile.length(),
                                    emptyList(),
                                    isEncrypted = true,
                                    note = "Encrypted RAR archives cannot be extracted directly."
                                )
                            } else {
                                var count = 0
                                var size = 0L
                                val samples = ArrayList<String>(12)
                                for (fh in rar.fileHeaders) {
                                    count++
                                    size += fh.fullUnpackSize.coerceAtLeast(0L)
                                    if (samples.size < 10) samples.add(fh.fileName)
                                }
                                ArchiveSummary(displayName, "RAR Archive", count, size, samples)
                            }
                        }
                    } catch (_: UnsupportedRarV5Exception) {
                        ArchiveSummary(
                            displayName,
                            "RAR5 Archive",
                            0,
                            archiveFile.length(),
                            emptyList(),
                            note = "RAR5 compression is not supported for built-in extraction. Tap \"Open With\" to use an external archive app."
                        )
                    }
                }

                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZSTD -> {
                    withWorkingArchiveFile(archiveFile, password) { workingFile, wasEnc ->
                        openTarStream(workingFile, fmt).use { tar ->
                            var count = 0
                            var size = 0L
                            val samples = ArrayList<String>(12)
                            var entry = tar.nextTarEntry
                            while (entry != null) {
                                count++
                                size += entry.size.coerceAtLeast(0L)
                                if (samples.size < 10) samples.add(entry.name)
                                entry = tar.nextTarEntry
                            }
                            val baseLabel = "${fmt.name.replace('_', '.')} Archive"
                            ArchiveSummary(
                                archiveName = displayName,
                                formatLabel = if (wasEnc) "$baseLabel (Password Protected)" else baseLabel,
                                entryCount = count,
                                uncompressedBytes = size,
                                sampleEntries = samples,
                                isEncrypted = wasEnc
                            )
                        }
                    }
                }

                ArchiveFormat.GZ,
                ArchiveFormat.BZ2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD -> {
                    val outName = displayName.substringBeforeLast('.', displayName)
                    ArchiveSummary(displayName, "${fmt.name} Compressed File", 1, archiveFile.length(), listOf(outName))
                }

                ArchiveFormat.UNSUPPORTED -> {
                    throw IllegalStateException("Unsupported archive format: $displayName")
                }
            }
        }
    }

    suspend fun compressArchive(
        sources: List<File>,
        outputFile: File,
        format: ArchiveCreateFormat,
        password: String? = null,
        level: ArchiveCompressionLevel = ArchiveCompressionLevel.NORMAL,
        onProgress: (ArchiveProgress) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(sources.isNotEmpty()) { "No files selected to compress" }
            val cleanPassword = password?.takeIf { it.isNotEmpty() }
            if (cleanPassword != null && !format.supportsPasswordEncryption) {
                throw IllegalArgumentException(
                    "${format.label} format does not support standard password encryption. Only ZIP and 7Z support AES-256 password encryption."
                )
            }

            outputFile.parentFile?.mkdirs()

            val items = ArrayList<Pair<File, String>>()
            val outputCanonical = outputFile.canonicalPath
            var totalBytes = 0L

            for (source in sources) {
                if (!source.exists()) continue
                collectArchiveItems(source, source.name, outputCanonical, items) { fileSize ->
                    totalBytes += fileSize
                }
            }

            require(items.isNotEmpty()) { "Nothing to compress" }

            val tempOut = File(
                outputFile.parentFile,
                ".tmp_create_${System.nanoTime()}.${format.extension}"
            )
            try {
                when (format) {
                    ArchiveCreateFormat.ZIP -> {
                        compressZipItems(items, tempOut, cleanPassword, level, totalBytes, onProgress)
                    }

                    ArchiveCreateFormat.SEVEN_Z -> {
                        compressSevenZItems(items, tempOut, cleanPassword, level, totalBytes, onProgress)
                    }

                    ArchiveCreateFormat.TAR,
                    ArchiveCreateFormat.TAR_GZ,
                    ArchiveCreateFormat.TAR_XZ,
                    ArchiveCreateFormat.TAR_LZ4,
                    ArchiveCreateFormat.TAR_BZ2,
                    ArchiveCreateFormat.TAR_ZSTD -> {
                        compressTarItems(
                            items = items,
                            outputFile = tempOut,
                            format = format,
                            level = level,
                            totalBytes = totalBytes,
                            onProgress = onProgress
                        )
                    }
                }
                if (outputFile.exists()) outputFile.delete()
                if (!tempOut.renameTo(outputFile)) {
                    tempOut.copyTo(outputFile, overwrite = true)
                    tempOut.delete()
                }
            } catch (t: Throwable) {
                runCatching { tempOut.delete() }
                runCatching { outputFile.delete() }
                throw t
            }
            outputFile
        }
    }

    suspend fun verifyArchiveIntegrity(
        archiveFile: File,
        displayName: String = archiveFile.name,
        password: String? = null
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (!archiveFile.exists() || !archiveFile.isFile || archiveFile.length() <= 0L) {
                throw IllegalStateException("Archive file is missing or empty.")
            }
            val buffer = ByteArray(64 * 1024)
            when (val fmt = detectFormat(displayName)) {
                ArchiveFormat.ZIP -> {
                    val zip = Zip4jFile(archiveFile)
                    if (!zip.isValidZipFile) {
                        throw IllegalStateException("ZIP central directory verification failed.")
                    }
                    val headers = zip.fileHeaders
                    val needsPwd = zip.isEncrypted || headers.any { it.isEncrypted }
                    if (needsPwd) {
                        if (password.isNullOrEmpty()) {
                            throw ArchivePasswordRequiredException("Password required to verify encrypted ZIP.")
                        }
                        zip.setPassword(password.toCharArray())
                    }
                    var count = 0
                    for (header in headers) {
                        currentCoroutineContext().ensureActive()
                        if (!header.isDirectory) {
                            zip.getInputStream(header).use { input ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                }
                            }
                        }
                        count++
                    }
                    count
                }

                ArchiveFormat.SEVEN_Z -> {
                    var count = 0
                    runSevenZOperation(password) {
                        openSevenZFile(archiveFile, password).use { sz ->
                            var entry = sz.nextEntry
                            while (entry != null) {
                                currentCoroutineContext().ensureActive()
                                if (!entry.isDirectory) {
                                    if (isSevenZEntryEncrypted(entry) && password.isNullOrEmpty()) {
                                        throw ArchivePasswordRequiredException("Password required to verify encrypted 7Z.")
                                    }
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = sz.read(buffer)
                                        if (read <= 0) break
                                    }
                                }
                                count++
                                entry = sz.nextEntry
                            }
                        }
                    }
                    count
                }

                ArchiveFormat.RAR -> {
                    Archive(archiveFile).use { rar ->
                        if (rar.mainHeader == null) {
                            throw IllegalStateException("RAR archive header is invalid.")
                        }
                        rar.fileHeaders.size
                    }
                }

                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZSTD -> {
                    var count = 0
                    openTarStream(archiveFile, fmt).use { tar ->
                        var entry = tar.nextTarEntry
                        while (entry != null) {
                            currentCoroutineContext().ensureActive()
                            if (!entry.isDirectory) {
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = tar.read(buffer)
                                    if (read <= 0) break
                                }
                            }
                            count++
                            entry = tar.nextTarEntry
                        }
                    }
                    if (count == 0) {
                        throw IllegalStateException("Archive contains no entries.")
                    }
                    count
                }

                ArchiveFormat.GZ,
                ArchiveFormat.BZ2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD -> {
                    openCompressedInput(archiveFile, fmt).use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                        }
                    }
                    1
                }

                ArchiveFormat.UNSUPPORTED -> {
                    throw IllegalStateException("Unsupported archive format: $displayName")
                }
            }
        }
    }

    private fun mapZipLevel(level: ArchiveCompressionLevel): CompressionLevel {
        return when (level) {
            ArchiveCompressionLevel.FASTEST -> CompressionLevel.FASTEST
            ArchiveCompressionLevel.FAST -> CompressionLevel.FAST
            ArchiveCompressionLevel.NORMAL -> CompressionLevel.NORMAL
            ArchiveCompressionLevel.MAXIMUM -> CompressionLevel.MAXIMUM
            ArchiveCompressionLevel.ULTRA -> CompressionLevel.ULTRA
        }
    }

    private suspend fun compressZipItems(
        items: List<Pair<File, String>>,
        outputZipFile: File,
        password: String?,
        level: ArchiveCompressionLevel,
        totalBytes: Long,
        onProgress: (ArchiveProgress) -> Unit
    ) {
        var bytesWritten = 0L
        val buffer = ByteArray(64 * 1024)
        var completed = 0
        val useEncryption = !password.isNullOrEmpty()
        val zipLevel = mapZipLevel(level)

        val baseOut = BufferedOutputStream(FileOutputStream(outputZipFile))
        val zos = if (useEncryption) {
            Zip4jOutputStream(baseOut, password!!.toCharArray())
        } else {
            Zip4jOutputStream(baseOut)
        }

        zos.use { out ->
            for ((file, entryPath) in items) {
                currentCoroutineContext().ensureActive()
                if (file.isDirectory) {
                    val dirEntry = if (entryPath.endsWith("/")) entryPath else "$entryPath/"
                    val params = ZipParameters().apply {
                        fileNameInZip = dirEntry
                        compressionMethod = CompressionMethod.STORE
                        lastModifiedFileTime = file.lastModified()
                        isEncryptFiles = false
                    }
                    out.putNextEntry(params)
                    out.closeEntry()
                    completed++
                    onProgress(ArchiveProgress(dirEntry, completed, items.size, bytesWritten, totalBytes))
                } else {
                    val params = ZipParameters().apply {
                        fileNameInZip = entryPath
                        compressionMethod = CompressionMethod.DEFLATE
                        compressionLevel = zipLevel
                        lastModifiedFileTime = file.lastModified()
                        if (useEncryption) {
                            isEncryptFiles = true
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        } else {
                            isEncryptFiles = false
                        }
                    }
                    out.putNextEntry(params)
                    BufferedInputStream(FileInputStream(file)).use { bis ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = bis.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            bytesWritten += read
                            onProgress(
                                ArchiveProgress(
                                    currentItem = entryPath,
                                    completedItems = completed,
                                    totalItems = items.size,
                                    bytesProcessed = bytesWritten,
                                    totalBytes = totalBytes
                                )
                            )
                        }
                    }
                    out.closeEntry()
                    completed++
                    onProgress(ArchiveProgress(entryPath, completed, items.size, bytesWritten, totalBytes))
                }
            }
        }
    }

    private suspend fun compressSevenZItems(
        items: List<Pair<File, String>>,
        outputFile: File,
        password: String?,
        level: ArchiveCompressionLevel,
        totalBytes: Long,
        onProgress: (ArchiveProgress) -> Unit
    ) {
        var bytesWritten = 0L
        val buffer = ByteArray(64 * 1024)
        var completed = 0
        val lzmaPreset = when (level) {
            ArchiveCompressionLevel.FASTEST -> 1
            ArchiveCompressionLevel.FAST -> 3
            ArchiveCompressionLevel.NORMAL -> 5
            ArchiveCompressionLevel.MAXIMUM -> 7
            ArchiveCompressionLevel.ULTRA -> 9
        }
        val cleanPwd = password?.takeIf { it.isNotEmpty() }

        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.setLength(0L)
            val sz = if (cleanPwd != null) {
                try {
                    SevenZOutputFile(raf.channel, cleanPwd.toCharArray())
                } catch (_: LinkageError) {
                    throw IllegalStateException(
                        "7Z AES-256 password encryption requires Android 8.0 or higher. Use ZIP encryption on Android 7.x."
                    )
                }
            } else {
                SevenZOutputFile(raf.channel)
            }
            sz.use { sevenZOut ->
                sevenZOut.setContentMethods(
                    listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(lzmaPreset)))
                )
                for ((file, rawPath) in items) {
                    currentCoroutineContext().ensureActive()
                    val cleanPath = rawPath.trimEnd('/')
                    val entry = SevenZArchiveEntry().apply {
                        name = cleanPath
                        isDirectory = file.isDirectory
                        size = if (file.isDirectory) 0L else file.length()
                        lastModifiedDate = java.util.Date(file.lastModified())
                    }
                    sevenZOut.putArchiveEntry(entry)
                    if (!file.isDirectory) {
                        BufferedInputStream(FileInputStream(file)).use { bis ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = bis.read(buffer)
                                if (read <= 0) break
                                sevenZOut.write(buffer, 0, read)
                                bytesWritten += read
                                onProgress(
                                    ArchiveProgress(cleanPath, completed, items.size, bytesWritten, totalBytes)
                                )
                            }
                        }
                    }
                    sevenZOut.closeArchiveEntry()
                    completed++
                    onProgress(ArchiveProgress(cleanPath, completed, items.size, bytesWritten, totalBytes))
                }
                sevenZOut.finish()
            }
        }
    }

    private fun wrapTarCompressionStream(
        baseOut: OutputStream,
        format: ArchiveCreateFormat,
        level: ArchiveCompressionLevel
    ): OutputStream {
        return when (format) {
            ArchiveCreateFormat.TAR -> baseOut
            ArchiveCreateFormat.TAR_GZ -> {
                val gzipParams = GzipParameters().apply {
                    compressionLevel = when (level) {
                        ArchiveCompressionLevel.FASTEST -> 1
                        ArchiveCompressionLevel.FAST -> 3
                        ArchiveCompressionLevel.NORMAL -> 6
                        ArchiveCompressionLevel.MAXIMUM -> 8
                        ArchiveCompressionLevel.ULTRA -> 9
                    }
                }
                GzipCompressorOutputStream(baseOut, gzipParams)
            }
            ArchiveCreateFormat.TAR_XZ -> {
                val preset = when (level) {
                    ArchiveCompressionLevel.FASTEST -> 1
                    ArchiveCompressionLevel.FAST -> 3
                    ArchiveCompressionLevel.NORMAL -> 6
                    ArchiveCompressionLevel.MAXIMUM -> 7
                    ArchiveCompressionLevel.ULTRA -> 9
                }
                XZCompressorOutputStream(baseOut, preset)
            }
            ArchiveCreateFormat.TAR_LZ4 -> {
                val params = when (level) {
                    ArchiveCompressionLevel.FASTEST -> FramedLZ4CompressorOutputStream.Parameters(
                        FramedLZ4CompressorOutputStream.BlockSize.K64,
                        false,
                        false,
                        false
                    )
                    ArchiveCompressionLevel.FAST -> FramedLZ4CompressorOutputStream.Parameters(
                        FramedLZ4CompressorOutputStream.BlockSize.K256,
                        true,
                        false,
                        false
                    )
                    ArchiveCompressionLevel.NORMAL -> FramedLZ4CompressorOutputStream.Parameters.DEFAULT
                    ArchiveCompressionLevel.MAXIMUM -> FramedLZ4CompressorOutputStream.Parameters(
                        FramedLZ4CompressorOutputStream.BlockSize.M4,
                        true,
                        true,
                        false
                    )
                    ArchiveCompressionLevel.ULTRA -> FramedLZ4CompressorOutputStream.Parameters(
                        FramedLZ4CompressorOutputStream.BlockSize.M4,
                        true,
                        true,
                        true
                    )
                }
                FramedLZ4CompressorOutputStream(baseOut, params)
            }
            ArchiveCreateFormat.TAR_BZ2 -> {
                val blockSize = when (level) {
                    ArchiveCompressionLevel.FASTEST -> 1
                    ArchiveCompressionLevel.FAST -> 3
                    ArchiveCompressionLevel.NORMAL -> 6
                    ArchiveCompressionLevel.MAXIMUM -> 8
                    ArchiveCompressionLevel.ULTRA -> 9
                }
                BZip2CompressorOutputStream(baseOut, blockSize)
            }
            ArchiveCreateFormat.TAR_ZSTD -> {
                val zstdLevel = when (level) {
                    ArchiveCompressionLevel.FASTEST -> 1
                    ArchiveCompressionLevel.FAST -> 3
                    ArchiveCompressionLevel.NORMAL -> 6
                    ArchiveCompressionLevel.MAXIMUM -> 12
                    ArchiveCompressionLevel.ULTRA -> 19
                }
                ZstdCompressorOutputStream(baseOut, zstdLevel)
            }
            else -> baseOut
        }
    }

    private suspend fun compressTarItems(
        items: List<Pair<File, String>>,
        outputFile: File,
        format: ArchiveCreateFormat,
        level: ArchiveCompressionLevel,
        totalBytes: Long,
        onProgress: (ArchiveProgress) -> Unit
    ) {
        var bytesWritten = 0L
        val buffer = ByteArray(64 * 1024)
        var completed = 0

        val fileStream = BufferedOutputStream(FileOutputStream(outputFile))
        val targetStream = wrapTarCompressionStream(fileStream, format, level)
        TarArchiveOutputStream(targetStream).use { tos ->
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

            for ((file, rawPath) in items) {
                currentCoroutineContext().ensureActive()
                val entryName = if (file.isDirectory) {
                    if (rawPath.endsWith("/")) rawPath else "$rawPath/"
                } else {
                    rawPath.trimEnd('/')
                }
                val entry = TarArchiveEntry(file, entryName)
                if (!file.isDirectory) {
                    entry.size = file.length()
                }
                tos.putArchiveEntry(entry)
                if (!file.isDirectory) {
                    BufferedInputStream(FileInputStream(file)).use { bis ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = bis.read(buffer)
                            if (read <= 0) break
                            tos.write(buffer, 0, read)
                            bytesWritten += read
                            onProgress(
                                ArchiveProgress(entryName, completed, items.size, bytesWritten, totalBytes)
                            )
                        }
                    }
                }
                tos.closeArchiveEntry()
                completed++
                onProgress(ArchiveProgress(entryName, completed, items.size, bytesWritten, totalBytes))
            }
            tos.finish()
        }
    }

    private fun collectArchiveItems(
        file: File,
        entryName: String,
        outputCanonicalPath: String,
        outItems: MutableList<Pair<File, String>>,
        onFileSize: (Long) -> Unit
    ) {
        if (file.canonicalPath == outputCanonicalPath) return
        if (file.isDirectory) {
            outItems.add(file to "$entryName/")
            val children = file.listFiles()?.sortedBy { it.name.lowercase(Locale.US) } ?: return
            for (child in children) {
                collectArchiveItems(child, "$entryName/${child.name}", outputCanonicalPath, outItems, onFileSize)
            }
        } else {
            outItems.add(file to entryName)
            onFileSize(file.length().coerceAtLeast(0L))
        }
    }

    suspend fun extractArchive(
        archiveFile: File,
        displayName: String,
        destDir: File,
        password: String? = null,
        onConflict: (suspend (existingFile: File, entryPath: String) -> ConflictDecision)? = null,
        onProgress: (ArchiveProgress) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (!destDir.exists() && !destDir.mkdirs()) {
                throw IllegalStateException("Cannot create destination folder: ${destDir.absolutePath}")
            }
            val conflictResolver = ConflictState(onConflict)
            when (val fmt = detectFormat(displayName)) {
                ArchiveFormat.ZIP -> extractZip(archiveFile, destDir, password, conflictResolver, onProgress)
                ArchiveFormat.SEVEN_Z -> extractSevenZ(archiveFile, destDir, password, conflictResolver, onProgress)
                ArchiveFormat.RAR -> extractRar(archiveFile, destDir, conflictResolver, onProgress)
                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZSTD ->
                    extractTar(archiveFile, fmt, destDir, password, conflictResolver, onProgress)
                ArchiveFormat.GZ,
                ArchiveFormat.BZ2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD ->
                    withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
                        extractSingleCompressed(workingFile, displayName, fmt, destDir, conflictResolver, onProgress)
                    }
                ArchiveFormat.UNSUPPORTED ->
                    throw IllegalStateException("Unsupported archive format: $displayName")
            }
        }
    }

    private class ConflictState(
        private val callback: (suspend (existingFile: File, entryPath: String) -> ConflictDecision)?
    ) {
        private var applyToAllAction: ConflictAction? = null

        suspend fun resolveTarget(
            destDir: File,
            destCanonical: String,
            entryPath: String
        ): File? {
            val candidate = resolveSafeTarget(destDir, destCanonical, entryPath)
            if (!candidate.exists() || candidate.isDirectory) {
                return candidate
            }

            val chosenAction = applyToAllAction ?: run {
                val cb = callback ?: return candidate // Default overwrite if no interactive handler supplied
                val decision = cb(candidate, entryPath)
                if (decision.applyToAll) {
                    applyToAllAction = decision.action
                }
                decision.action
            }

            return when (chosenAction) {
                ConflictAction.REPLACE -> candidate
                ConflictAction.SKIP -> null
                ConflictAction.RENAME -> resolveUniqueFile(candidate)
            }
        }

        private fun resolveUniqueFile(existing: File): File {
            val parent = existing.parentFile ?: return existing
            val name = existing.name
            val dotIndex = name.lastIndexOf('.')
            val base = if (dotIndex > 0) name.substring(0, dotIndex) else name
            val ext = if (dotIndex > 0) name.substring(dotIndex) else ""

            var counter = 1
            var candidate = File(parent, "$base ($counter)$ext")
            while (candidate.exists()) {
                counter++
                candidate = File(parent, "$base ($counter)$ext")
            }
            return candidate
        }
    }

    private suspend fun extractZip(
        archiveFile: File,
        destDir: File,
        password: String?,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val buffer = ByteArray(64 * 1024)
        val zip = Zip4jFile(archiveFile)
        val allEntries = zip.fileHeaders
        val requiresPassword = zip.isEncrypted || allEntries.any { it.isEncrypted }

        if (requiresPassword) {
            if (password.isNullOrEmpty()) {
                throw ArchivePasswordRequiredException("Password required to extract this encrypted ZIP archive.")
            }
            zip.setPassword(password.toCharArray())
        }

        val totalItems = allEntries.size.coerceAtLeast(1)
        val totalBytes = allEntries.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
        var completed = 0
        var bytesProcessed = 0L
        var extractedFiles = 0

        for (header in allEntries) {
            currentCoroutineContext().ensureActive()
            val entryName = header.fileName
            if (header.isDirectory) {
                val dirTarget = resolveSafeTarget(destDir, destCanonical, entryName)
                dirTarget.mkdirs()
                completed++
                onProgress(ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes))
                continue
            }

            val resolvedTarget = conflictState.resolveTarget(destDir, destCanonical, entryName)
            if (resolvedTarget == null) {
                completed++
                onProgress(ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes))
                continue
            }

            resolvedTarget.parentFile?.mkdirs()
            val tempPart = File(resolvedTarget.parentFile, ".tmp_extract_${System.nanoTime()}")
            try {
                zip.getInputStream(header).use { input ->
                    BufferedOutputStream(FileOutputStream(tempPart)).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            bytesProcessed += read
                            onProgress(
                                ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes)
                            )
                        }
                    }
                }
                if (resolvedTarget.exists()) {
                    resolvedTarget.delete()
                }
                if (!tempPart.renameTo(resolvedTarget)) {
                    tempPart.copyTo(resolvedTarget, overwrite = true)
                    tempPart.delete()
                }
                extractedFiles++
            } catch (ze: ZipException) {
                runCatching { tempPart.delete() }
                if (isWrongPasswordError(ze)) {
                    throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
                }
                throw ze
            } catch (t: Throwable) {
                runCatching { tempPart.delete() }
                throw t
            }
            completed++
            onProgress(ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes))
        }
        return extractedFiles
    }

    private fun isWrongPasswordError(ze: ZipException): Boolean {
        if (ze.type == ZipException.Type.WRONG_PASSWORD) return true
        val msg = ze.message?.lowercase(Locale.US).orEmpty()
        return msg.contains("wrong password") ||
            msg.contains("incorrect password") ||
            msg.contains("empty or null password") ||
            msg.contains("mac") ||
            msg.contains("crc")
    }

    private suspend fun extractSevenZ(
        archiveFile: File,
        destDir: File,
        password: String?,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val buffer = ByteArray(64 * 1024)
        return withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
            var extractedFiles = 0
            var completed = 0
            var bytesProcessed = 0L

            runSevenZOperation(password) {
                openSevenZFile(workingFile, password).use { sz ->
                    var totalItems = 0
                    var totalBytes = 0L
                    for (e in sz.entries) {
                        totalItems++
                        totalBytes += e.size.coerceAtLeast(0L)
                    }
                    totalItems = totalItems.coerceAtLeast(1)

                    var entry = sz.nextEntry
                    while (entry != null) {
                        currentCoroutineContext().ensureActive()
                        if (entry.isDirectory) {
                            resolveSafeTarget(destDir, destCanonical, entry.name).mkdirs()
                        } else {
                            if (isSevenZEntryEncrypted(entry) && password.isNullOrEmpty()) {
                                throw ArchivePasswordRequiredException("Password required to access this 7Z archive.")
                            }
                            val target = conflictState.resolveTarget(destDir, destCanonical, entry.name)
                            if (target == null) {
                                while (sz.read(buffer) > 0) {
                                    currentCoroutineContext().ensureActive()
                                }
                            } else {
                                target.parentFile?.mkdirs()
                                val tempPart = File(target.parentFile, ".tmp_sz_${System.nanoTime()}")
                                try {
                                    BufferedOutputStream(FileOutputStream(tempPart)).use { output ->
                                        while (true) {
                                            currentCoroutineContext().ensureActive()
                                            val read = sz.read(buffer)
                                            if (read <= 0) break
                                            output.write(buffer, 0, read)
                                            bytesProcessed += read
                                            onProgress(
                                                ArchiveProgress(entry.name, completed, totalItems, bytesProcessed, totalBytes)
                                            )
                                        }
                                    }
                                    if (target.exists()) target.delete()
                                    if (!tempPart.renameTo(target)) {
                                        tempPart.copyTo(target, overwrite = true)
                                        tempPart.delete()
                                    }
                                    extractedFiles++
                                } catch (t: Throwable) {
                                    runCatching { tempPart.delete() }
                                    throw t
                                }
                            }
                        }
                        completed++
                        onProgress(ArchiveProgress(entry.name, completed, totalItems, bytesProcessed, totalBytes))
                        entry = sz.nextEntry
                    }
                }
            }
            extractedFiles
        }
    }

    private suspend fun extractRar(
        archiveFile: File,
        destDir: File,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        try {
            Archive(archiveFile).use { rar ->
                if (rar.isEncrypted) {
                    throw IllegalStateException("Encrypted RAR archives are not supported")
                }
                val headers = rar.fileHeaders
                val totalItems = headers.size.coerceAtLeast(1)
                val totalBytes = headers.sumOf { it.fullUnpackSize.coerceAtLeast(0L) }
                var completed = 0
                var bytesProcessed = 0L
                var extractedFiles = 0

                for (fh in headers) {
                    currentCoroutineContext().ensureActive()
                    val name = fh.fileName.replace('\\', '/')
                    if (fh.isDirectory) {
                        resolveSafeTarget(destDir, destCanonical, name).mkdirs()
                    } else {
                        val target = conflictState.resolveTarget(destDir, destCanonical, name)
                        if (target != null) {
                            target.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(target)).use { output ->
                                rar.extractFile(fh, output)
                            }
                            bytesProcessed += fh.fullUnpackSize.coerceAtLeast(0L)
                            extractedFiles++
                        }
                    }
                    completed++
                    onProgress(ArchiveProgress(name, completed, totalItems, bytesProcessed, totalBytes))
                }
                return extractedFiles
            }
        } catch (_: UnsupportedRarV5Exception) {
            throw IllegalStateException(
                "RAR5 format is not supported by the built-in extractor. Tap \"Open With\" to open with an external archive app."
            )
        }
    }

    private suspend fun extractTar(
        archiveFile: File,
        fmt: ArchiveFormat,
        destDir: File,
        password: String?,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val buffer = ByteArray(64 * 1024)
        return withWorkingArchiveFile(archiveFile, password) { workingFile, _ ->
            var count = 0
            var bytesProcessed = 0L
            val approxTotalBytes = workingFile.length().coerceAtLeast(1L)

            openTarStream(workingFile, fmt).use { tar ->
                var entry = tar.nextTarEntry
                while (entry != null) {
                    currentCoroutineContext().ensureActive()
                    if (entry.isDirectory) {
                        resolveSafeTarget(destDir, destCanonical, entry.name).mkdirs()
                    } else {
                        val target = conflictState.resolveTarget(destDir, destCanonical, entry.name)
                        if (target != null) {
                            target.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(target)).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = tar.read(buffer)
                                    if (read <= 0) break
                                    output.write(buffer, 0, read)
                                    bytesProcessed += read
                                }
                            }
                            count++
                        }
                    }
                    onProgress(
                        ArchiveProgress(
                            currentItem = entry.name,
                            completedItems = count,
                            totalItems = count + 1,
                            bytesProcessed = bytesProcessed.coerceAtMost(approxTotalBytes),
                            totalBytes = approxTotalBytes
                        )
                    )
                    entry = tar.nextTarEntry
                }
            }
            count
        }
    }

    private suspend fun extractSingleCompressed(
        archiveFile: File,
        displayName: String,
        fmt: ArchiveFormat,
        destDir: File,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val outName = displayName.substringBeforeLast('.', "${displayName}.out")
        val target = conflictState.resolveTarget(destDir, destCanonical, outName) ?: return 0
        target.parentFile?.mkdirs()
        val buffer = ByteArray(64 * 1024)
        var bytesProcessed = 0L
        val total = archiveFile.length().coerceAtLeast(1L)

        openCompressedInput(archiveFile, fmt).use { input ->
            BufferedOutputStream(FileOutputStream(target)).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    bytesProcessed += read
                    onProgress(ArchiveProgress(outName, 0, 1, bytesProcessed.coerceAtMost(total), total))
                }
            }
        }
        onProgress(ArchiveProgress(outName, 1, 1, total, total))
        return 1
    }

    private fun openTarStream(file: File, fmt: ArchiveFormat): TarArchiveInputStream {
        val base = BufferedInputStream(FileInputStream(file))
        val inner: InputStream = when (fmt) {
            ArchiveFormat.TAR_GZ -> GzipCompressorInputStream(base)
            ArchiveFormat.TAR_BZ2 -> BZip2CompressorInputStream(base)
            ArchiveFormat.TAR_XZ -> XZCompressorInputStream(base)
            ArchiveFormat.TAR_LZ4 -> FramedLZ4CompressorInputStream(base)
            ArchiveFormat.TAR_ZSTD -> ZstdCompressorInputStream(base)
            else -> base
        }
        return TarArchiveInputStream(inner)
    }

    private fun openCompressedInput(file: File, fmt: ArchiveFormat): InputStream {
        val base = BufferedInputStream(FileInputStream(file))
        return when (fmt) {
            ArchiveFormat.GZ -> GzipCompressorInputStream(base)
            ArchiveFormat.BZ2 -> BZip2CompressorInputStream(base)
            ArchiveFormat.XZ -> XZCompressorInputStream(base)
            ArchiveFormat.LZ4 -> FramedLZ4CompressorInputStream(base)
            ArchiveFormat.ZSTD -> ZstdCompressorInputStream(base)
            else -> base
        }
    }

    private fun resolveSafeTarget(destDir: File, destCanonical: String, entryName: String): File {
        val sanitized = entryName.replace('\\', '/').trimStart('/')
        val candidate = File(destDir, sanitized)
        val canonical = candidate.canonicalPath
        if (canonical != destCanonical && !canonical.startsWith("$destCanonical${File.separator}")) {
            throw SecurityException("Blocked unsafe archive entry path: $entryName")
        }
        return candidate
    }
}
