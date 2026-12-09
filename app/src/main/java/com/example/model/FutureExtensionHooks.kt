package com.example.model

/**
 * Extension points designed for future TextPad capabilities without complicating the core editor:
 * - Multiple open file tabs
 * - Recent & favorite files
 * - JSON / XML formatting and validation
 * - Code folding, bracket matching, minimap, and go-to-line
 * - Auto-save and pre-save backups
 * - File comparison (diff) and read-only Hex viewer
 * - Custom editor color schemes and font families
 */
interface DocumentTabManager {
    fun openTab(document: EditorDocument)
    fun closeTab(documentId: String)
    fun switchTab(documentId: String)
}

interface ContentFormatter {
    fun canFormat(language: EditorLanguage): Boolean
    fun format(source: String, language: EditorLanguage): Result<String>
}

interface BackupPolicy {
    suspend fun createBackupIfNeeded(document: EditorDocument, originalBytes: ByteArray): Result<Unit>
}

interface HexPreviewProvider {
    suspend fun readHexPage(offset: Long, length: Int): Result<ByteArray>
}

interface GoToLineHandler {
    fun scrollToLine(lineOneBased: Int)
}
