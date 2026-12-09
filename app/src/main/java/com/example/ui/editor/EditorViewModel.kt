package com.example.ui.editor

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.LargeFileLineIndex
import com.example.data.LoadedDocument
import com.example.data.PreferencesRepository
import com.example.data.StorageRepository
import com.example.model.EditorDocument
import com.example.model.EditorLanguage
import com.example.model.EditorSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class EditorTabSession(
    val id: String = UUID.randomUUID().toString(),
    val localPath: String? = null,
    val contentUri: Uri? = null,
    val archiveKey: String? = null,
    val document: EditorDocument = EditorDocument(
        displayName = "Untitled.txt",
        locationLabel = "New File",
        isNewUntitled = true
    ),
    val textContent: String = "",
    val cursorOffset: Int = 0,
    val isDirty: Boolean = false,
    val isReadOnly: Boolean = false,
    val isLargeViewerActive: Boolean = false,
    val isBinaryFile: Boolean = false,
    val largeLineIndex: LargeFileLineIndex? = null
)

data class EditorUiState(
    val tabs: List<EditorTabSession> = emptyList(),
    val activeTabId: String = "",
    val document: EditorDocument = EditorDocument(
        displayName = "Untitled.txt",
        locationLabel = "Unsaved",
        isNewUntitled = true
    ),
    val settings: EditorSettings = EditorSettings(),
    val isLoading: Boolean = false,
    val isLargeViewerActive: Boolean = false,
    val isBinaryFile: Boolean = false,
    val cursorLine: Int = 1,
    val cursorColumn: Int = 1,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val isDirty: Boolean = false,
    val isReadOnly: Boolean = false,
    val findMatchCount: Int = 0,
    val findCurrentIndex: Int = -1
)

sealed class EditorEvent {
    data class ApplyEditableContent(
        val content: String,
        val language: EditorLanguage,
        val readOnly: Boolean,
        val cursorOffset: Int = 0,
        val isDirty: Boolean = false
    ) : EditorEvent()

    data class ApplyLargeIndex(
        val index: LargeFileLineIndex,
        val language: EditorLanguage
    ) : EditorEvent()

    data class ApplyLargeSearchResults(
        val query: String,
        val caseSensitive: Boolean,
        val matchedLines: List<Int>
    ) : EditorEvent()

    data object MarkEditorSaved : EditorEvent()
    data class ShowMessage(val message: String) : EditorEvent()
    data object CloseAfterSave : EditorEvent()
}

class EditorViewModel(
    private val storageRepository: StorageRepository,
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<EditorEvent>()
    val events: SharedFlow<EditorEvent> = _events.asSharedFlow()

    init {
        viewModelScope.launch {
            preferencesRepository.editorSettings.collect { settings ->
                _uiState.update { it.copy(settings = settings) }
            }
        }
    }

    fun openFile(
        localPath: String?,
        contentUri: Uri?,
        forceEditable: Boolean = false,
        isSharedCopy: Boolean = false
    ) {
        if (localPath == null && contentUri == null) {
            createNewUntitledTab()
            return
        }

        // Switch to existing tab if already open and not forcing editable reload
        val existing = _uiState.value.tabs.firstOrNull {
            !forceEditable &&
                ((localPath != null && it.localPath == localPath) ||
                    (contentUri != null && it.contentUri == contentUri))
        }
        if (existing != null) {
            activateTab(existing.id)
            return
        }

        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            val result = storageRepository.loadDocument(localPath, contentUri, forceEditable, isSharedCopy)
            result.onSuccess { loaded ->
                val session = when (loaded) {
                    is LoadedDocument.EditableText -> EditorTabSession(
                        id = existingIdOrNew(localPath, contentUri),
                        localPath = localPath,
                        contentUri = contentUri,
                        document = loaded.document,
                        textContent = loaded.content,
                        isDirty = false,
                        isReadOnly = loaded.document.isReadOnly
                    )

                    is LoadedDocument.LargeReadOnly -> EditorTabSession(
                        id = existingIdOrNew(localPath, contentUri),
                        localPath = localPath,
                        contentUri = contentUri,
                        document = loaded.document,
                        isDirty = false,
                        isReadOnly = true,
                        isLargeViewerActive = true,
                        largeLineIndex = loaded.lineIndex
                    )

                    is LoadedDocument.BinaryFile -> EditorTabSession(
                        id = existingIdOrNew(localPath, contentUri),
                        localPath = localPath,
                        contentUri = contentUri,
                        document = loaded.document,
                        isDirty = false,
                        isReadOnly = true,
                        isBinaryFile = true
                    )
                }

                upsertAndActivateTab(session)
            }.onFailure { err ->
                _uiState.update { it.copy(isLoading = false) }
                _events.emit(EditorEvent.ShowMessage(err.message ?: "Failed to open file"))
            }
        }
    }

    fun openArchiveEntry(
        archivePath: String,
        entryPath: String,
        archiveDisplayName: String,
        archiveSourceUri: Uri? = null,
        password: String? = null,
        forceEditable: Boolean = false
    ) {
        val archKey = "$archivePath#$entryPath"
        val existing = _uiState.value.tabs.firstOrNull {
            !forceEditable && it.archiveKey == archKey
        }
        if (existing != null) {
            activateTab(existing.id)
            return
        }

        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            val result = storageRepository.loadArchiveDocument(
                archivePath = archivePath,
                entryPath = entryPath,
                archiveDisplayName = archiveDisplayName,
                archiveSourceUri = archiveSourceUri,
                password = password,
                forceEditable = forceEditable
            )
            result.onSuccess { loaded ->
                val id = _uiState.value.tabs.firstOrNull { it.archiveKey == archKey }?.also {
                    it.largeLineIndex?.close()
                }?.id ?: UUID.randomUUID().toString()

                val session = when (loaded) {
                    is LoadedDocument.EditableText -> EditorTabSession(
                        id = id,
                        archiveKey = archKey,
                        document = loaded.document,
                        textContent = loaded.content,
                        isDirty = false,
                        isReadOnly = loaded.document.isReadOnly
                    )

                    is LoadedDocument.LargeReadOnly -> EditorTabSession(
                        id = id,
                        archiveKey = archKey,
                        document = loaded.document,
                        isDirty = false,
                        isReadOnly = true,
                        isLargeViewerActive = true,
                        largeLineIndex = loaded.lineIndex
                    )

                    is LoadedDocument.BinaryFile -> EditorTabSession(
                        id = id,
                        archiveKey = archKey,
                        document = loaded.document,
                        isDirty = false,
                        isReadOnly = true,
                        isBinaryFile = true
                    )
                }

                upsertAndActivateTab(session)
            }.onFailure { err ->
                _uiState.update { it.copy(isLoading = false) }
                _events.emit(EditorEvent.ShowMessage(err.message ?: "Failed to open archive entry"))
            }
        }
    }

    fun openSharedText(title: String?, sharedText: String) {
        val cleanName = title?.trim()?.takeIf {
            it.isNotEmpty() && !it.contains('/') && !it.contains('\\')
        }?.let { if (it.contains('.')) it else "$it.txt" } ?: "Shared.txt"
        val lines = if (sharedText.isEmpty()) 1 else sharedText.count { it == '\n' } + 1
        val session = EditorTabSession(
            document = EditorDocument(
                displayName = cleanName,
                locationLabel = "Shared Text",
                language = EditorLanguage.fromFileName(cleanName),
                sizeBytes = sharedText.toByteArray().size.toLong(),
                lineCount = lines,
                charCount = sharedText.length,
                isWritable = true,
                isNewUntitled = true,
                isSharedUnsavedCopy = true
            ),
            textContent = sharedText,
            isDirty = sharedText.isNotEmpty()
        )
        viewModelScope.launch {
            upsertAndActivateTab(session)
        }
    }

    fun createNewUntitledTab(customFileName: String? = null) {
        val cleanName = customFileName?.trim()?.takeIf {
            it.isNotEmpty() && !it.contains('/') && !it.contains('\\')
        }
        val count = _uiState.value.tabs.count { it.document.isNewUntitled }
        val name = cleanName ?: if (count == 0) "Untitled.txt" else "Untitled-${count + 1}.txt"
        val language = EditorLanguage.fromFileName(name)
        val session = EditorTabSession(
            document = EditorDocument(
                displayName = name,
                locationLabel = "New File",
                language = language,
                isNewUntitled = true
            )
        )
        viewModelScope.launch {
            upsertAndActivateTab(session)
        }
    }

    fun snapshotActiveTab(text: String, cursorOffset: Int, isDirty: Boolean) {
        val activeId = _uiState.value.activeTabId
        if (activeId.isEmpty()) return
        _uiState.update { state ->
            val updatedTabs = state.tabs.map { tab ->
                if (tab.id == activeId && !tab.isLargeViewerActive && !tab.isBinaryFile) {
                    tab.copy(
                        textContent = text,
                        cursorOffset = cursorOffset,
                        isDirty = isDirty,
                        document = tab.document.copy(isDirty = isDirty)
                    )
                } else {
                    tab
                }
            }
            state.copy(tabs = updatedTabs)
        }
    }

    fun switchToTab(tabId: String, currentText: String, currentCursor: Int, currentDirty: Boolean) {
        if (tabId == _uiState.value.activeTabId) return
        snapshotActiveTab(currentText, currentCursor, currentDirty)
        activateTab(tabId)
    }

    fun closeTab(tabId: String) {
        val tabs = _uiState.value.tabs
        val closing = tabs.firstOrNull { it.id == tabId } ?: return
        closing.largeLineIndex?.close()

        val remaining = tabs.filterNot { it.id == tabId }
        if (remaining.isEmpty()) {
            createNewUntitledTab()
            return
        }

        val nextActive = if (_uiState.value.activeTabId == tabId) {
            remaining.last()
        } else {
            remaining.first { it.id == _uiState.value.activeTabId }
        }
        _uiState.update { it.copy(tabs = remaining) }
        activateTab(nextActive.id)
    }

    fun setActiveLanguage(language: EditorLanguage) {
        val activeId = _uiState.value.activeTabId
        _uiState.update { state ->
            val updatedDoc = state.document.copy(language = language)
            val updatedTabs = state.tabs.map {
                if (it.id == activeId) it.copy(document = updatedDoc) else it
            }
            state.copy(document = updatedDoc, tabs = updatedTabs)
        }
    }

    private fun existingIdOrNew(localPath: String?, contentUri: Uri?): String {
        val match = _uiState.value.tabs.firstOrNull {
            (localPath != null && it.localPath == localPath) ||
                (contentUri != null && it.contentUri == contentUri)
        }
        match?.largeLineIndex?.close()
        return match?.id ?: UUID.randomUUID().toString()
    }

    private suspend fun upsertAndActivateTab(session: EditorTabSession) {
        _uiState.update { state ->
            val exists = state.tabs.any { it.id == session.id }
            val updatedTabs = if (exists) {
                state.tabs.map { if (it.id == session.id) session else it }
            } else {
                state.tabs + session
            }
            state.copy(
                tabs = updatedTabs,
                activeTabId = session.id,
                document = session.document,
                isLoading = false,
                isLargeViewerActive = session.isLargeViewerActive,
                isBinaryFile = session.isBinaryFile,
                isReadOnly = session.isReadOnly,
                isDirty = session.isDirty,
                canUndo = false,
                canRedo = false
            )
        }
        emitTabRenderEvent(session)
    }

    private fun activateTab(tabId: String) {
        val session = _uiState.value.tabs.firstOrNull { it.id == tabId } ?: return
        _uiState.update {
            it.copy(
                activeTabId = session.id,
                document = session.document,
                isLoading = false,
                isLargeViewerActive = session.isLargeViewerActive,
                isBinaryFile = session.isBinaryFile,
                isReadOnly = session.isReadOnly,
                isDirty = session.isDirty,
                canUndo = false,
                canRedo = false
            )
        }
        viewModelScope.launch { emitTabRenderEvent(session) }
    }

    private suspend fun emitTabRenderEvent(session: EditorTabSession) {
        when {
            session.isLargeViewerActive && session.largeLineIndex != null -> {
                _events.emit(EditorEvent.ApplyLargeIndex(session.largeLineIndex, session.document.language))
            }

            !session.isBinaryFile -> {
                _events.emit(
                    EditorEvent.ApplyEditableContent(
                        content = session.textContent,
                        language = session.document.language,
                        readOnly = session.isReadOnly,
                        cursorOffset = session.cursorOffset,
                        isDirty = session.isDirty
                    )
                )
            }
        }
    }

    fun saveCurrent(text: String, closeOnSuccess: Boolean = false) {
        val state = _uiState.value
        val doc = state.document
        viewModelScope.launch {
            storageRepository.saveDocument(
                document = doc,
                text = text,
                createBackup = state.settings.backupBeforeSave
            ).onSuccess { updatedDoc ->
                val activeId = _uiState.value.activeTabId
                _uiState.update { s ->
                    val updatedTabs = s.tabs.map {
                        if (it.id == activeId) {
                            it.copy(document = updatedDoc, textContent = text, isDirty = false)
                        } else {
                            it
                        }
                    }
                    s.copy(tabs = updatedTabs, document = updatedDoc, isDirty = false)
                }
                _events.emit(EditorEvent.MarkEditorSaved)
                _events.emit(EditorEvent.ShowMessage("Saved ${updatedDoc.displayName}"))
                if (closeOnSuccess) {
                    _events.emit(EditorEvent.CloseAfterSave)
                }
            }.onFailure { err ->
                _events.emit(EditorEvent.ShowMessage(err.message ?: "Save failed"))
            }
        }
    }

    fun saveAs(targetUri: Uri, text: String, closeOnSuccess: Boolean = false) {
        val doc = _uiState.value.document
        viewModelScope.launch {
            storageRepository.saveAsUri(targetUri, doc, text)
                .onSuccess { updatedDoc ->
                    val activeId = _uiState.value.activeTabId
                    _uiState.update { s ->
                        val updatedTabs = s.tabs.map {
                            if (it.id == activeId) {
                                it.copy(
                                    localPath = null,
                                    contentUri = targetUri,
                                    document = updatedDoc,
                                    textContent = text,
                                    isDirty = false,
                                    isReadOnly = false
                                )
                            } else {
                                it
                            }
                        }
                        s.copy(
                            tabs = updatedTabs,
                            document = updatedDoc,
                            isDirty = false,
                            isReadOnly = false
                        )
                    }
                    _events.emit(EditorEvent.MarkEditorSaved)
                    _events.emit(EditorEvent.ShowMessage("Saved as ${updatedDoc.displayName}"))
                    if (closeOnSuccess) {
                        _events.emit(EditorEvent.CloseAfterSave)
                    }
                }
                .onFailure { err ->
                    _events.emit(EditorEvent.ShowMessage(err.message ?: "Save As failed"))
                }
        }
    }

    fun autoSaveIfNeeded(currentText: String) {
        val state = _uiState.value
        if (!state.settings.autoSave) return
        if (!state.isDirty || state.isReadOnly || state.isBinaryFile || state.isLargeViewerActive) return
        if (state.document.isNewUntitled || state.document.isSharedUnsavedCopy) return
        saveCurrent(currentText, closeOnSuccess = false)
    }

    fun searchInLargeFile(query: String, caseSensitive: Boolean) {
        val activeTab = _uiState.value.tabs.firstOrNull { it.id == _uiState.value.activeTabId } ?: return
        val index = activeTab.largeLineIndex ?: return
        viewModelScope.launch {
            val matches = withContext(Dispatchers.Default) {
                index.searchLines(query, ignoreCase = !caseSensitive)
            }
            _uiState.update {
                it.copy(
                    findMatchCount = matches.size,
                    findCurrentIndex = if (matches.isNotEmpty()) 0 else -1
                )
            }
            _events.emit(EditorEvent.ApplyLargeSearchResults(query, caseSensitive, matches))
        }
    }

    fun updateCursor(line: Int, column: Int) {
        _uiState.update { it.copy(cursorLine = line, cursorColumn = column) }
    }

    fun updateEditorModifications(isDirty: Boolean, canUndo: Boolean, canRedo: Boolean) {
        val activeId = _uiState.value.activeTabId
        _uiState.update { state ->
            val updatedTabs = state.tabs.map {
                if (it.id == activeId) it.copy(isDirty = isDirty) else it
            }
            state.copy(
                tabs = updatedTabs,
                isDirty = isDirty,
                canUndo = canUndo,
                canRedo = canRedo
            )
        }
    }

    fun updateFindState(matchCount: Int, currentIndex: Int) {
        _uiState.update {
            it.copy(findMatchCount = matchCount, findCurrentIndex = currentIndex)
        }
    }

    fun setReadOnly(readOnly: Boolean) {
        val activeId = _uiState.value.activeTabId
        _uiState.update { state ->
            val updatedTabs = state.tabs.map {
                if (it.id == activeId) it.copy(isReadOnly = readOnly) else it
            }
            state.copy(tabs = updatedTabs, isReadOnly = readOnly)
        }
    }

    fun setFontSizeSp(sizeSp: Float) {
        viewModelScope.launch { preferencesRepository.setFontSize(sizeSp) }
    }

    fun setWordWrap(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setWordWrap(enabled) }
    }

    fun setAutoIndent(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setAutoIndent(enabled) }
    }

    fun setIndentSize(size: Int) {
        viewModelScope.launch { preferencesRepository.setIndentSize(size) }
    }

    fun setShowLineNumbers(show: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowLineNumbers(show) }
    }

    override fun onCleared() {
        super.onCleared()
        _uiState.value.tabs.forEach { it.largeLineIndex?.close() }
    }

    class Factory(
        private val storageRepository: StorageRepository,
        private val preferencesRepository: PreferencesRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EditorViewModel(storageRepository, preferencesRepository) as T
        }
    }
}
