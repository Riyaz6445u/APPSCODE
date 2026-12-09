package com.example.data

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Memory-efficient line offset indexer for reading very large text files without
 * loading the entire file string or Spannable into heap memory.
 *
 * Stores byte start offsets of each line in a primitive LongArray (8 bytes per line),
 * enabling O(1) random line access for RecyclerView-based virtualized viewing.
 */
class LargeFileLineIndex private constructor(
    private val backingFile: File,
    private val deleteBackingOnClose: Boolean,
    private val lineStartOffsets: LongArray,
    val lineCount: Int,
    val fileSizeBytes: Long
) : Closeable {

    private val raf = RandomAccessFile(backingFile, "r")
    private val lock = Any()

    fun getLine(lineIndex: Int): String {
        if (lineIndex < 0 || lineIndex >= lineCount) return ""
        val startOffset = lineStartOffsets[lineIndex]
        val endOffset = if (lineIndex + 1 < lineCount) {
            lineStartOffsets[lineIndex + 1]
        } else {
            fileSizeBytes
        }
        val rawLength = (endOffset - startOffset).toInt().coerceAtLeast(0)
        if (rawLength == 0) return ""

        // Cap an absurdly long single line (e.g. minified 5MB JSON line) to prevent OOM per row
        val cappedLength = rawLength.coerceAtMost(MAX_SINGLE_LINE_BYTES)
        val buffer = ByteArray(cappedLength)
        synchronized(lock) {
            raf.seek(startOffset)
            raf.readFully(buffer)
        }
        var text = String(buffer, StandardCharsets.UTF_8)
        if (text.endsWith("\r\n")) {
            text = text.dropLast(2)
        } else if (text.endsWith("\n") || text.endsWith("\r")) {
            text = text.dropLast(1)
        }
        return if (rawLength > MAX_SINGLE_LINE_BYTES) {
            "$text … [line truncated]"
        } else {
            text
        }
    }

    /**
     * Searches line by line using buffered streaming without building the entire document string.
     * Returns up to [maxMatches] 0-based line indices that contain [query].
     */
    fun searchLines(query: String, ignoreCase: Boolean, maxMatches: Int = 500): List<Int> {
        if (query.isEmpty()) return emptyList()
        val matches = ArrayList<Int>()
        for (i in 0 until lineCount) {
            val line = getLine(i)
            if (line.contains(query, ignoreCase = ignoreCase)) {
                matches.add(i)
                if (matches.size >= maxMatches) break
            }
        }
        return matches
    }

    override fun close() {
        runCatching { raf.close() }
        if (deleteBackingOnClose) {
            runCatching { backingFile.delete() }
        }
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_SINGLE_LINE_BYTES = 16 * 1024

        fun build(file: File, deleteBackingOnClose: Boolean): LargeFileLineIndex {
            val length = file.length()
            var capacity = 1024
            var offsets = LongArray(capacity)
            var count = 0

            // Skip UTF-8 BOM if present
            var startOffset = 0L
            file.inputStream().use { stream ->
                val bom = ByteArray(3)
                val readBom = stream.read(bom)
                if (readBom == 3 &&
                    bom[0] == 0xEF.toByte() &&
                    bom[1] == 0xBB.toByte() &&
                    bom[2] == 0xBF.toByte()
                ) {
                    startOffset = 3L
                }
            }

            offsets[count++] = startOffset

            file.inputStream().use { stream ->
                if (startOffset > 0) {
                    var skipped = 0L
                    while (skipped < startOffset) {
                        val s = stream.skip(startOffset - skipped)
                        if (s <= 0) break
                        skipped += s
                    }
                }

                val buffer = ByteArray(BUFFER_SIZE)
                var currentOffset = startOffset
                while (true) {
                    val bytesRead = stream.read(buffer)
                    if (bytesRead <= 0) break
                    for (i in 0 until bytesRead) {
                        if (buffer[i] == '\n'.code.toByte()) {
                            val nextLineOffset = currentOffset + i + 1
                            if (nextLineOffset < length) {
                                if (count == capacity) {
                                    capacity *= 2
                                    offsets = offsets.copyOf(capacity)
                                }
                                offsets[count++] = nextLineOffset
                            }
                        }
                    }
                    currentOffset += bytesRead
                }
            }

            return LargeFileLineIndex(
                backingFile = file,
                deleteBackingOnClose = deleteBackingOnClose,
                lineStartOffsets = offsets.copyOf(count),
                lineCount = count,
                fileSizeBytes = length
            )
        }
    }
}
