package com.example.ui.browser

import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.archive.ArchiveIncorrectPasswordException
import com.example.archive.ArchiveManager
import com.example.archive.ArchivePasswordRequiredException
import com.example.data.PreferencesRepository
import com.example.data.StorageRepository
import com.example.model.BrowserLocation
import com.example.model.EditorSettings
import com.example.model.ExternalSdCardInfo
import com.example.model.FileEntry
import com.example.model.FileProperties
import com.example.model.SavedFileRef
import com.example.model.SortField
import com.example.model.SortOrder
import com.example.model.StorageStats
import com.example.model.ThemeMode
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class BrowserTab {
    FILES,
    RECENT,
    FAVORITES,
    SETTINGS
}

data class PendingFileOperation(
    val entries: List<FileEntry>,
    val isMove: Boolean
)

data class BrowserUiState(
    val activeTab: BrowserTab = BrowserTab.FILES,
    val hasStoragePermission: Boolean = false,
    val hasInternalStoragePermission: Boolean = false,
    val storageStats: StorageStats = StorageStats(),
    val sdCardInfo: ExternalSdCardInfo? = null,
    val isBrowsingSdCard: Boolean = false,
    val currentLocation: BrowserLocation? = null,
    val canNavigateUp: Boolean = false,
    val isInsideArchive: Boolean = false,
    val entries: List<FileEntry> = emptyList(),
    val recentFiles: List<SavedFileRef> = emptyList(),
    val favoriteFiles: List<SavedFileRef> = emptyList(),
    val favoriteIds: Set<String> = emptySet(),
    val pendingOperation: PendingFileOperation? = null,
    val isSelectionMode: Boolean = false,
    val selectedIds: Set<String> = emptySet(),
    val searchQuery: String = "",
    val sortField: SortField = SortField.NAME,
    val sortOrder: SortOrder = SortOrder.ASCENDING,
    val settings: EditorSettings = EditorSettings(),
    val isLoading: Boolean = false
)

sealed class BrowserEvent {
    data class OpenEditor(val entry: FileEntry) : BrowserEvent()
    data class OpenArchiveEditor(val entry: FileEntry) : BrowserEvent()
    data class RequestArchivePasswordForOpen(
        val entry: FileEntry,
        val showError: Boolean = false
    ) : BrowserEvent()
    data class RequestArchivePasswordForBrowse(
        val entry: FileEntry,
        val showError: Boolean = false
    ) : BrowserEvent()
    data class OpenFileViewer(val entry: FileEntry) : BrowserEvent()
    data class OpenExternalApp(val entry: FileEntry) : BrowserEvent()
    data class OpenApkInstaller(val entry: FileEntry, val isBundle: Boolean) : BrowserEvent()
    data class OpenArchiveManager(val entry: FileEntry) : BrowserEvent()
    data class ShowMessage(val message: String) : BrowserEvent()
    data object RequestFirstTimePermission : BrowserEvent()
    data class RequestSdCardAccess(val sdCard: ExternalSdCardInfo) : BrowserEvent()
    data object ClearSearchUi : BrowserEvent()
    data class StartBackgroundTransfer(
        val entries: List<FileEntry>,
        val destination: BrowserLocation,
        val isMove: Boolean
    ) : BrowserEvent()
}

class BrowserViewModel(
    val storageRepository: StorageRepository,
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<BrowserEvent>()
    val events: SharedFlow<BrowserEvent> = _events.asSharedFlow()

    private var rawEntries: List<FileEntry> = emptyList()
    private var searchResults: List<FileEntry>? = null
    private var searchJob: Job? = null
    private var loadJob: Job? = null
    private var pendingSwitchToSdOnGrant: Boolean = false
    private var suppressFirstPermissionPrompt: Boolean = false
    private var isHandlingIncomingIntent: Boolean = false

    init {
        val root = storageRepository.getInternalStorageRoot()
        val internalPermitted = storageRepository.hasInternalStoragePermission()
        _uiState.update {
            it.copy(
                currentLocation = root,
                hasStoragePermission = internalPermitted,
                hasInternalStoragePermission = internalPermitted,
                isBrowsingSdCard = false,
                storageStats = storageRepository.getInternalStorageStats()
            )
        }

        viewModelScope.launch {
            val sdCard = detectSdCardAsync()
            _uiState.update { it.copy(sdCardInfo = sdCard) }

            val promptedBefore = preferencesRepository.wasFirstPermissionPrompted()
            if (!internalPermitted && !promptedBefore && !suppressFirstPermissionPrompt) {
                preferencesRepository.markFirstPermissionPrompted()
                _events.emit(BrowserEvent.RequestFirstTimePermission)
            } else if (internalPermitted &&
                !isHandlingIncomingIntent &&
                _uiState.value.currentLocation !is BrowserLocation.ArchiveDirectory
            ) {
                loadLocation(root)
            }
        }

        viewModelScope.launch {
            combine(
                preferencesRepository.sortPreferences,
                preferencesRepository.editorSettings,
                preferencesRepository.recentFiles,
                preferencesRepository.favoriteFiles
            ) { sortPair, editorSettings, recents, favorites ->
                CombinedPrefs(sortPair.first, sortPair.second, editorSettings, recents, favorites)
            }.collect { prefs ->
                val previousHidden = _uiState.value.settings.showHiddenFiles
                _uiState.update { state ->
                    val baseList = if (state.searchQuery.isNotBlank() && searchResults != null) {
                        searchResults.orEmpty()
                    } else {
                        rawEntries
                    }
                    state.copy(
                        sortField = prefs.sortField,
                        sortOrder = prefs.sortOrder,
                        settings = prefs.settings,
                        recentFiles = prefs.recents,
                        favoriteFiles = prefs.favorites,
                        favoriteIds = prefs.favorites.map { it.id }.toSet(),
                        entries = applyFilterAndSort(
                            baseList,
                            state.searchQuery,
                            prefs.sortField,
                            prefs.sortOrder,
                            prefs.settings.showHiddenFiles
                        )
                    )
                }
                val activeQuery = _uiState.value.searchQuery
                if (activeQuery.isNotBlank() && previousHidden != prefs.settings.showHiddenFiles) {
                    setSearchQuery(activeQuery, forceRefresh = true)
                }
            }
        }
    }

    private data class CombinedPrefs(
        val sortField: SortField,
        val sortOrder: SortOrder,
        val settings: EditorSettings,
        val recents: List<SavedFileRef>,
        val favorites: List<SavedFileRef>
    )

    private suspend fun detectSdCardAsync(): ExternalSdCardInfo? = withContext(Dispatchers.IO) {
        val treeMap = preferencesRepository.getSdCardTreeMapSync()
        storageRepository.detectExternalSdCard(treeMap)
    }

    private fun isLocationAccessible(location: BrowserLocation?): Boolean {
        return when (location) {
            is BrowserLocation.LocalDirectory -> storageRepository.hasInternalStoragePermission()
            is BrowserLocation.SafDirectory -> storageRepository.isPersistedTreeUriAccessible(location.treeUriString)
            is BrowserLocation.ArchiveDirectory -> File(location.cachedArchivePath).exists()
            null -> false
        }
    }

    fun setActiveTab(tab: BrowserTab) {
        _uiState.update {
            if (tab != BrowserTab.FILES && it.isSelectionMode) {
                it.copy(activeTab = tab, isSelectionMode = false, selectedIds = emptySet())
            } else {
                it.copy(activeTab = tab)
            }
        }
    }

    private fun isBrowsingSdFor(location: BrowserLocation?): Boolean =
        location is BrowserLocation.SafDirectory ||
            (location is BrowserLocation.ArchiveDirectory && location.parentLocation is BrowserLocation.SafDirectory)

    fun suppressInitialPermissionPrompt() {
        suppressFirstPermissionPrompt = true
    }

    fun beginIncomingIntentProcessing() {
        isHandlingIncomingIntent = true
        suppressFirstPermissionPrompt = true
    }

    fun finishIncomingIntentProcessing() {
        isHandlingIncomingIntent = false
    }

    fun onPermissionStatusChanged() {
        viewModelScope.launch {
            val internalPermitted = storageRepository.hasInternalStoragePermission()
            val stats = withContext(Dispatchers.IO) { storageRepository.getInternalStorageStats() }
            val sdCard = detectSdCardAsync()
            var target = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()

            if (target is BrowserLocation.ArchiveDirectory && !File(target.cachedArchivePath).exists()) {
                target = target.parentLocation
            }
            if (target is BrowserLocation.SafDirectory && sdCard == null) {
                target = storageRepository.getInternalStorageRoot()
                _events.emit(BrowserEvent.ShowMessage("SD Card was removed"))
            }

            val targetPermitted = isLocationAccessible(target)
            _uiState.update {
                it.copy(
                    hasInternalStoragePermission = internalPermitted,
                    hasStoragePermission = targetPermitted,
                    storageStats = stats,
                    sdCardInfo = sdCard,
                    isBrowsingSdCard = isBrowsingSdFor(target),
                    isInsideArchive = target is BrowserLocation.ArchiveDirectory,
                    currentLocation = target
                )
            }
            if (isHandlingIncomingIntent) {
                return@launch
            }
            if (targetPermitted) {
                loadLocation(target)
            } else {
                rawEntries = emptyList()
                _uiState.update { it.copy(entries = emptyList(), isLoading = false) }
            }
        }
    }

    fun refreshCurrentDirectory() {
        viewModelScope.launch {
            val sdCard = detectSdCardAsync()
            val stats = withContext(Dispatchers.IO) { storageRepository.getInternalStorageStats() }
            var current = _uiState.value.currentLocation ?: return@launch
            if (current is BrowserLocation.ArchiveDirectory && !File(current.cachedArchivePath).exists()) {
                current = current.parentLocation
            }
            if (current is BrowserLocation.SafDirectory && sdCard == null) {
                current = storageRepository.getInternalStorageRoot()
                _events.emit(BrowserEvent.ShowMessage("SD Card was removed"))
            }
            val internalPermitted = storageRepository.hasInternalStoragePermission()
            val accessible = isLocationAccessible(current)
            _uiState.update {
                it.copy(
                    storageStats = stats,
                    sdCardInfo = sdCard,
                    hasInternalStoragePermission = internalPermitted,
                    hasStoragePermission = accessible,
                    isBrowsingSdCard = isBrowsingSdFor(current),
                    isInsideArchive = current is BrowserLocation.ArchiveDirectory,
                    currentLocation = current
                )
            }
            if (accessible) {
                loadLocation(current)
            }
        }
    }

    fun onStorageVolumesChanged() {
        viewModelScope.launch {
            val previousSd = _uiState.value.sdCardInfo
            val sdCard = detectSdCardAsync()
            val stats = withContext(Dispatchers.IO) { storageRepository.getInternalStorageStats() }
            val internalPermitted = storageRepository.hasInternalStoragePermission()
            var target = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()

            if (target is BrowserLocation.SafDirectory) {
                if (sdCard == null) {
                    target = storageRepository.getInternalStorageRoot()
                    _events.emit(BrowserEvent.ShowMessage("SD Card was removed"))
                } else if (sdCard.hasSafAccess &&
                    sdCard.treeUriString != null &&
                    target.treeUriString != sdCard.treeUriString
                ) {
                    target = storageRepository.createSdCardRootLocation(sdCard) ?: target
                }
            } else if (previousSd == null && sdCard != null) {
                _events.emit(BrowserEvent.ShowMessage("${sdCard.label} detected"))
            }

            val previousLocation = _uiState.value.currentLocation
            val accessible = isLocationAccessible(target)
            _uiState.update {
                it.copy(
                    storageStats = stats,
                    sdCardInfo = sdCard,
                    hasInternalStoragePermission = internalPermitted,
                    hasStoragePermission = accessible,
                    isBrowsingSdCard = isBrowsingSdFor(target),
                    isInsideArchive = target is BrowserLocation.ArchiveDirectory,
                    currentLocation = target
                )
            }
            if (accessible && (target != previousLocation || target is BrowserLocation.SafDirectory)) {
                loadLocation(target)
            } else if (!accessible && target is BrowserLocation.SafDirectory) {
                rawEntries = emptyList()
                _uiState.update { it.copy(entries = emptyList(), isLoading = false) }
            }
        }
    }

    fun navigateToInternalRoot() {
        pendingSwitchToSdOnGrant = false
        clearSearchInternal()
        val root = storageRepository.getInternalStorageRoot()
        val internalPermitted = storageRepository.hasInternalStoragePermission()
        _uiState.update {
            it.copy(
                activeTab = BrowserTab.FILES,
                hasInternalStoragePermission = internalPermitted,
                hasStoragePermission = internalPermitted,
                isBrowsingSdCard = false,
                isInsideArchive = false,
                currentLocation = root,
                canNavigateUp = false,
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
        if (internalPermitted) {
            loadLocation(root)
        } else {
            rawEntries = emptyList()
            _uiState.update { it.copy(entries = emptyList(), isLoading = false) }
        }
    }

    fun navigateToCurrentStorageHome() {
        val current = _uiState.value.currentLocation
        if (current is BrowserLocation.SafDirectory ||
            (current is BrowserLocation.ArchiveDirectory && current.parentLocation is BrowserLocation.SafDirectory)
        ) {
            navigateToSdCardRoot()
        } else {
            navigateToInternalRoot()
        }
    }

    fun navigateToSdCardRoot() {
        viewModelScope.launch {
            val sdCard = detectSdCardAsync()
            _uiState.update { it.copy(sdCardInfo = sdCard) }
            if (sdCard == null) {
                _events.emit(BrowserEvent.ShowMessage("SD Card not available"))
                return@launch
            }
            val sdRoot = storageRepository.createSdCardRootLocation(sdCard)
            if (sdCard.hasSafAccess && sdRoot != null) {
                pendingSwitchToSdOnGrant = false
                clearSearchInternal()
                _uiState.update {
                    it.copy(
                        activeTab = BrowserTab.FILES,
                        hasStoragePermission = true,
                        isBrowsingSdCard = true,
                        currentLocation = sdRoot,
                        canNavigateUp = false,
                        isSelectionMode = false,
                        selectedIds = emptySet()
                    )
                }
                loadLocation(sdRoot)
            } else {
                pendingSwitchToSdOnGrant = true
                _events.emit(BrowserEvent.RequestSdCardAccess(sdCard))
            }
        }
    }

    fun requestCurrentLocationPermission(onNeedInternalPermission: () -> Unit) {
        val current = _uiState.value.currentLocation
        if (current is BrowserLocation.SafDirectory) {
            navigateToSdCardRoot()
        } else {
            onNeedInternalPermission()
        }
    }

    fun onLongPressInternalStorage() {
        viewModelScope.launch {
            val sdCard = detectSdCardAsync()
            _uiState.update { it.copy(sdCardInfo = sdCard) }
            if (sdCard == null) {
                _events.emit(BrowserEvent.ShowMessage("SD Card not available"))
                return@launch
            }

            if (_uiState.value.currentLocation is BrowserLocation.SafDirectory) {
                navigateToInternalRoot()
                _events.emit(BrowserEvent.ShowMessage("Switched to Internal Storage"))
                return@launch
            }

            val sdRoot = storageRepository.createSdCardRootLocation(sdCard)
            if (sdCard.hasSafAccess && sdRoot != null) {
                pendingSwitchToSdOnGrant = false
                clearSearchInternal()
                _uiState.update {
                    it.copy(
                        activeTab = BrowserTab.FILES,
                        hasStoragePermission = true,
                        isBrowsingSdCard = true,
                        currentLocation = sdRoot,
                        canNavigateUp = false,
                        isSelectionMode = false,
                        selectedIds = emptySet()
                    )
                }
                loadLocation(sdRoot)
                _events.emit(BrowserEvent.ShowMessage("Switched to ${sdCard.label}"))
            } else {
                pendingSwitchToSdOnGrant = true
                _events.emit(BrowserEvent.RequestSdCardAccess(sdCard))
            }
        }
    }

    fun onSdCardTreeGranted(treeUri: Uri) {
        viewModelScope.launch {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            if (docId != null && docId.startsWith("primary:", ignoreCase = true)) {
                pendingSwitchToSdOnGrant = false
                _events.emit(
                    BrowserEvent.ShowMessage("Internal Storage was selected. Please pick the external SD Card.")
                )
                return@launch
            }

            val currentSd = detectSdCardAsync()
            val volumeKey = currentSd?.volumeId
                ?: docId?.substringBefore(':', "")?.takeIf { it.isNotBlank() }
                ?: "sd_card_default"
            preferencesRepository.saveSdCardTreeUri(volumeKey, treeUri.toString())

            val refreshedSd = detectSdCardAsync()
            _uiState.update { it.copy(sdCardInfo = refreshedSd) }

            val shouldSwitch = pendingSwitchToSdOnGrant || _uiState.value.currentLocation is BrowserLocation.SafDirectory
            pendingSwitchToSdOnGrant = false

            if (refreshedSd != null && refreshedSd.hasSafAccess) {
                val rootLoc = storageRepository.createSdCardRootLocation(refreshedSd)
                if (shouldSwitch && rootLoc != null) {
                    clearSearchInternal()
                    _uiState.update {
                        it.copy(
                            activeTab = BrowserTab.FILES,
                            hasStoragePermission = true,
                            isBrowsingSdCard = true,
                            currentLocation = rootLoc,
                            canNavigateUp = false,
                            isSelectionMode = false,
                            selectedIds = emptySet()
                        )
                    }
                    loadLocation(rootLoc)
                    _events.emit(BrowserEvent.ShowMessage("Switched to ${refreshedSd.label}"))
                }
            } else {
                _events.emit(BrowserEvent.ShowMessage("Unable to access the selected SD Card folder"))
            }
        }
    }

    fun onSdCardAccessCancelled() {
        val wasSwitching = pendingSwitchToSdOnGrant
        pendingSwitchToSdOnGrant = false
        if (wasSwitching || _uiState.value.currentLocation is BrowserLocation.SafDirectory) {
            emitMessage("SD Card access denied. Grant folder access to open SD Card.")
        }
    }

    private fun clearSearchInternal() {
        val hadSearch = _uiState.value.searchQuery.isNotBlank()
        searchJob?.cancel()
        searchResults = null
        _uiState.update {
            it.copy(
                searchQuery = "",
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
        if (hadSearch) {
            viewModelScope.launch { _events.emit(BrowserEvent.ClearSearchUi) }
        }
    }

    fun openEntry(entry: FileEntry) {
        if (entry.isDirectory) {
            val current = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()
            val internalRoot = storageRepository.getInternalStorageRoot()
            clearSearchInternal()

            if (entry.isInsideArchive) {
                val archiveLoc = current as? BrowserLocation.ArchiveDirectory ?: return
                val nextInner = entry.archiveEntryPath ?: return
                _uiState.update {
                    it.copy(
                        activeTab = BrowserTab.FILES,
                        isSelectionMode = false,
                        selectedIds = emptySet()
                    )
                }
                loadLocation(archiveLoc.copy(innerPath = nextInner))
                return
            }

            if (entry.localPath != null) {
                val targetLoc = if (current is BrowserLocation.LocalDirectory) {
                    current.copy(path = entry.localPath)
                } else {
                    internalRoot.copy(path = entry.localPath)
                }
                _uiState.update {
                    it.copy(
                        activeTab = BrowserTab.FILES,
                        isBrowsingSdCard = false,
                        hasStoragePermission = storageRepository.hasInternalStoragePermission(),
                        isSelectionMode = false,
                        selectedIds = emptySet()
                    )
                }
                loadLocation(targetLoc)
                return
            }

            if (entry.contentUri != null) {
                val sdCard = _uiState.value.sdCardInfo
                val treeUriStr = entry.parentTreeUri?.toString()
                    ?: (current as? BrowserLocation.SafDirectory)?.treeUriString
                    ?: sdCard?.treeUriString
                    ?: return
                val rootLabel = (current as? BrowserLocation.SafDirectory)?.rootLabel
                    ?: sdCard?.label
                    ?: "SD Card"

                val nextLocation = when {
                    entry.safPathSegments != null && entry.safParentStack != null -> {
                        BrowserLocation.SafDirectory(
                            uriString = entry.contentUri.toString(),
                            treeUriString = treeUriStr,
                            folderName = entry.name,
                            pathSegments = entry.safPathSegments,
                            rootLabel = rootLabel,
                            parentUriStack = entry.safParentStack
                        )
                    }

                    current is BrowserLocation.SafDirectory && current.treeUriString == treeUriStr -> {
                        BrowserLocation.SafDirectory(
                            uriString = entry.contentUri.toString(),
                            treeUriString = treeUriStr,
                            folderName = entry.name,
                            pathSegments = current.pathSegments + entry.name,
                            rootLabel = current.rootLabel,
                            parentUriStack = current.parentUriStack + (current.uriString to current.folderName)
                        )
                    }

                    else -> {
                        val rootLoc = sdCard?.let { storageRepository.createSdCardRootLocation(it) }
                        val parentStack = if (rootLoc != null && rootLoc.uriString != entry.contentUri.toString()) {
                            listOf(rootLoc.uriString to rootLoc.rootLabel)
                        } else {
                            emptyList()
                        }
                        val segments = if (parentStack.isEmpty()) {
                            listOf(rootLabel)
                        } else {
                            listOf(rootLabel, entry.name)
                        }
                        BrowserLocation.SafDirectory(
                            uriString = entry.contentUri.toString(),
                            treeUriString = treeUriStr,
                            folderName = entry.name,
                            pathSegments = segments,
                            rootLabel = rootLabel,
                            parentUriStack = parentStack
                        )
                    }
                }

                _uiState.update {
                    it.copy(
                        activeTab = BrowserTab.FILES,
                        isBrowsingSdCard = true,
                        hasStoragePermission = storageRepository.isPersistedTreeUriAccessible(treeUriStr),
                        isSelectionMode = false,
                        selectedIds = emptySet()
                    )
                }
                loadLocation(nextLocation)
            }
            return
        }

        viewModelScope.launch {
            if (!entry.isInsideArchive &&
                entry.localPath != null &&
                entry.contentUri == null &&
                !File(entry.localPath).exists()
            ) {
                _events.emit(BrowserEvent.ShowMessage("File is no longer available on device"))
                return@launch
            }

            val category = ExternalAppHelper.getFileCategory(entry)
            when (category) {
                FileCategory.PDF,
                FileCategory.AUDIO,
                FileCategory.IMAGE,
                FileCategory.VIDEO -> {
                    preferencesRepository.recordFileOpened(entry)
                    _events.emit(BrowserEvent.OpenExternalApp(entry))
                }

                FileCategory.OTHER_BINARY -> {
                    preferencesRepository.recordFileOpened(entry)
                    _events.emit(BrowserEvent.OpenFileViewer(entry))
                }

                FileCategory.APK -> {
                    preferencesRepository.recordFileOpened(entry)
                    _events.emit(BrowserEvent.OpenApkInstaller(entry, isBundle = false))
                }

                FileCategory.XAPK_BUNDLE -> {
                    preferencesRepository.recordFileOpened(entry)
                    _events.emit(BrowserEvent.OpenApkInstaller(entry, isBundle = true))
                }

                FileCategory.ARCHIVE -> {
                    openArchiveContainer(entry)
                }

                FileCategory.TEXT_OR_CODE,
                FileCategory.FOLDER -> {
                    if (entry.isInsideArchive) {
                        openArchiveTextEntry(entry)
                    } else {
                        preferencesRepository.recordFileOpened(entry)
                        _events.emit(BrowserEvent.OpenEditor(entry))
                    }
                }
            }
        }
    }

    private suspend fun openArchiveContainer(entry: FileEntry, password: String? = entry.archivePassword) {
        if (!entry.isInsideArchive) {
            preferencesRepository.recordFileOpened(entry)
        }
        val parentLoc = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()
        _uiState.update { it.copy(isLoading = true) }

        val materialized = storageRepository.materializeToCacheFile(entry, "arch_")
        val archiveFile = materialized.getOrElse {
            _uiState.update { it.copy(isLoading = false) }
            _events.emit(BrowserEvent.OpenArchiveManager(entry))
            return
        }

        val listingRes = ArchiveManager.listArchiveDirectory(archiveFile, entry.name, "", password)
        listingRes.onSuccess { listing ->
            val isEditableSource = listing.isZipWritable &&
                !entry.isInsideArchive &&
                (entry.contentUri != null || archiveFile.canWrite())
            val archiveLoc = BrowserLocation.ArchiveDirectory(
                archiveEntry = entry.copy(archivePassword = password),
                cachedArchivePath = archiveFile.absolutePath,
                innerPath = "",
                parentLocation = parentLoc,
                password = password,
                isZipWritable = isEditableSource
            )
            clearSearchInternal()
            _uiState.update {
                it.copy(
                    activeTab = BrowserTab.FILES,
                    isSelectionMode = false,
                    selectedIds = emptySet()
                )
            }
            loadLocation(archiveLoc)
        }.onFailure { err ->
            _uiState.update { it.copy(isLoading = false) }
            when (err) {
                is ArchivePasswordRequiredException -> {
                    _events.emit(BrowserEvent.RequestArchivePasswordForBrowse(entry, showError = false))
                }
                is ArchiveIncorrectPasswordException -> {
                    _events.emit(BrowserEvent.RequestArchivePasswordForBrowse(entry, showError = true))
                }
                else -> {
                    _events.emit(BrowserEvent.OpenArchiveManager(entry))
                }
            }
        }
    }

    fun submitArchivePasswordForBrowse(entry: FileEntry, password: String) {
        viewModelScope.launch {
            openArchiveContainer(entry, password)
        }
    }

    private suspend fun openArchiveTextEntry(entry: FileEntry) {
        val archivePath = entry.archivePath ?: return
        val entryPath = entry.archiveEntryPath ?: return
        val archiveDisplay = entry.archiveDisplayName ?: File(archivePath).name
        if (entry.archivePassword.isNullOrEmpty() &&
            ArchiveManager.isArchiveEntryEncrypted(File(archivePath), archiveDisplay, entryPath)
        ) {
            _events.emit(BrowserEvent.RequestArchivePasswordForOpen(entry, showError = false))
            return
        }
        _events.emit(BrowserEvent.OpenArchiveEditor(entry))
    }

    fun submitArchivePasswordForOpen(entry: FileEntry, password: String) {
        viewModelScope.launch {
            val archivePath = entry.archivePath ?: return@launch
            val entryPath = entry.archiveEntryPath ?: return@launch
            val archiveDisplay = entry.archiveDisplayName ?: File(archivePath).name
            val testFile = withContext(Dispatchers.IO) {
                File.createTempFile("pwd_check_", ".tmp", File(archivePath).parentFile)
            }
            val result = try {
                ArchiveManager.extractArchiveEntryToFile(
                    archiveFile = File(archivePath),
                    displayName = archiveDisplay,
                    entryPath = entryPath,
                    destFile = testFile,
                    password = password
                )
            } finally {
                withContext(Dispatchers.IO) { runCatching { testFile.delete() } }
            }

            result.onSuccess {
                val updatedEntry = entry.copy(archivePassword = password)
                val current = _uiState.value.currentLocation
                if (current is BrowserLocation.ArchiveDirectory &&
                    current.cachedArchivePath == archivePath
                ) {
                    val updatedLoc = current.copy(password = password)
                    rawEntries = rawEntries.map { item ->
                        if (item.archivePath == archivePath) item.copy(archivePassword = password) else item
                    }
                    _uiState.update { state ->
                        state.copy(
                            currentLocation = updatedLoc,
                            entries = applyFilterAndSort(
                                if (state.searchQuery.isNotBlank() && searchResults != null) {
                                    searchResults.orEmpty().map { item ->
                                        if (item.archivePath == archivePath) item.copy(archivePassword = password) else item
                                    }
                                } else {
                                    rawEntries
                                },
                                state.searchQuery,
                                state.sortField,
                                state.sortOrder,
                                state.settings.showHiddenFiles
                            )
                        )
                    }
                }
                openEntry(updatedEntry)
            }.onFailure { err ->
                when (err) {
                    is ArchivePasswordRequiredException,
                    is ArchiveIncorrectPasswordException -> {
                        _events.emit(BrowserEvent.RequestArchivePasswordForOpen(entry, showError = true))
                    }
                    else -> {
                        _events.emit(BrowserEvent.ShowMessage(err.message ?: "Unable to unlock entry"))
                    }
                }
            }
        }
    }

    fun navigateUp(): Boolean {
        val current = _uiState.value.currentLocation ?: return false
        return when (current) {
            is BrowserLocation.LocalDirectory -> {
                if (current.path == current.rootPath) {
                    false
                } else {
                    val parent = File(current.path).parentFile?.absolutePath ?: return false
                    _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
                    loadLocation(current.copy(path = parent))
                    true
                }
            }

            is BrowserLocation.SafDirectory -> {
                if (current.parentUriStack.isEmpty()) {
                    false
                } else {
                    val (parentUriStr, parentName) = current.parentUriStack.last()
                    val nextStack = current.parentUriStack.dropLast(1)
                    val nextSegments = if (current.pathSegments.size > 1) {
                        current.pathSegments.dropLast(1)
                    } else {
                        listOf(current.rootLabel)
                    }
                    _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
                    loadLocation(
                        current.copy(
                            uriString = parentUriStr,
                            folderName = parentName,
                            pathSegments = nextSegments,
                            parentUriStack = nextStack
                        )
                    )
                    true
                }
            }

            is BrowserLocation.ArchiveDirectory -> {
                _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
                val clean = current.innerPath.trim('/')
                if (clean.isEmpty()) {
                    loadLocation(current.parentLocation)
                } else {
                    val parentInner = clean.substringBeforeLast('/', "")
                    loadLocation(current.copy(innerPath = parentInner))
                }
                true
            }
        }
    }

    fun setSearchQuery(query: String, forceRefresh: Boolean = false) {
        val safeQuery = query
        val prevQuery = _uiState.value.searchQuery
        if (!forceRefresh && safeQuery == prevQuery && (safeQuery.isBlank() || searchJob?.isActive == true)) {
            return
        }

        searchJob?.cancel()

        if (safeQuery.isBlank()) {
            searchResults = null
            _uiState.update { state ->
                state.copy(
                    searchQuery = safeQuery,
                    isLoading = false,
                    entries = applyFilterAndSort(
                        rawEntries,
                        "",
                        state.sortField,
                        state.sortOrder,
                        state.settings.showHiddenFiles
                    )
                )
            }
            return
        }

        val isInArchive = _uiState.value.currentLocation is BrowserLocation.ArchiveDirectory
        val hasInternal = storageRepository.hasInternalStoragePermission()
        val sdCard = _uiState.value.sdCardInfo
        val sdRoot = if (sdCard?.hasSafAccess == true) {
            storageRepository.createSdCardRootLocation(sdCard)
        } else {
            null
        }

        if (!isInArchive && !hasInternal && sdRoot == null) {
            searchResults = emptyList()
            _uiState.update { state ->
                state.copy(
                    searchQuery = safeQuery,
                    isLoading = false,
                    entries = emptyList()
                )
            }
            return
        }

        // Immediately show shallow matches from current folder while deep search runs in background
        val immediateLocal = applyFilterAndSort(
            rawEntries,
            safeQuery,
            _uiState.value.sortField,
            _uiState.value.sortOrder,
            _uiState.value.settings.showHiddenFiles
        )
        searchResults = immediateLocal
        _uiState.update { state ->
            state.copy(
                searchQuery = safeQuery,
                isLoading = true,
                entries = immediateLocal
            )
        }

        val internalRoot = storageRepository.getInternalStorageRoot()
        val targetLocation = _uiState.value.currentLocation ?: internalRoot
        val showHidden = _uiState.value.settings.showHiddenFiles

        searchJob = viewModelScope.launch {
            try {
                delay(120L)

                val result = storageRepository.searchAllStorages(
                    internalRoot = internalRoot,
                    sdCardRoot = sdRoot,
                    currentLocation = targetLocation,
                    query = safeQuery,
                    showHiddenFiles = showHidden,
                    onPartialResults = { partial ->
                        val st = _uiState.value
                        if (st.searchQuery == safeQuery) {
                            val sorted = withContext(Dispatchers.Default) {
                                applyFilterAndSort(
                                    partial,
                                    safeQuery,
                                    st.sortField,
                                    st.sortOrder,
                                    st.settings.showHiddenFiles
                                )
                            }
                            withContext(Dispatchers.Main.immediate) {
                                if (_uiState.value.searchQuery == safeQuery) {
                                    searchResults = partial
                                    _uiState.update { state ->
                                        if (state.searchQuery == safeQuery) {
                                            state.copy(entries = sorted)
                                        } else {
                                            state
                                        }
                                    }
                                }
                            }
                        }
                    }
                )
                result.onSuccess { full ->
                    val st = _uiState.value
                    val sorted = withContext(Dispatchers.Default) {
                        applyFilterAndSort(
                            full,
                            safeQuery,
                            st.sortField,
                            st.sortOrder,
                            st.settings.showHiddenFiles
                        )
                    }
                    searchResults = full
                    _uiState.update { state ->
                        if (state.searchQuery == safeQuery) {
                            state.copy(
                                isLoading = false,
                                entries = sorted
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    _uiState.update { it.copy(isLoading = false) }
                    _events.emit(
                        BrowserEvent.ShowMessage(err.message ?: "Search failed")
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(isLoading = false) }
                _events.emit(
                    BrowserEvent.ShowMessage(t.message ?: "Search failed")
                )
            }
        }
    }

    fun setSort(field: SortField, order: SortOrder) {
        viewModelScope.launch {
            preferencesRepository.setSortPreferences(field, order)
        }
    }

    fun toggleFavorite(entry: FileEntry) {
        viewModelScope.launch {
            val added = preferencesRepository.toggleFavorite(entry)
            _events.emit(
                BrowserEvent.ShowMessage(
                    if (added) "Added to Favorites" else "Removed from Favorites"
                )
            )
        }
    }

    suspend fun recordRecentEntry(entry: FileEntry) {
        preferencesRepository.recordFileOpened(entry)
    }

    fun recordSafUriOpened(uri: Uri) {
        viewModelScope.launch {
            val entry = storageRepository.buildFileEntryForSafUri(uri) ?: return@launch
            preferencesRepository.recordFileOpened(entry)
        }
    }

    fun removeRecentFile(entry: FileEntry) {
        viewModelScope.launch {
            preferencesRepository.removeRecentFile(entry.id)
        }
    }

    fun clearRecentFiles() {
        viewModelScope.launch {
            preferencesRepository.clearRecentFiles()
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { preferencesRepository.setThemeMode(mode) }
    }

    fun setFontSizeSp(sizeSp: Float) {
        viewModelScope.launch { preferencesRepository.setFontSize(sizeSp) }
    }

    fun setShowLineNumbers(show: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowLineNumbers(show) }
    }

    fun setWordWrap(wrap: Boolean) {
        viewModelScope.launch { preferencesRepository.setWordWrap(wrap) }
    }

    fun setAutoIndent(autoIndent: Boolean) {
        viewModelScope.launch { preferencesRepository.setAutoIndent(autoIndent) }
    }

    fun setAutoSave(autoSave: Boolean) {
        viewModelScope.launch { preferencesRepository.setAutoSave(autoSave) }
    }

    fun setBackupBeforeSave(backup: Boolean) {
        viewModelScope.launch { preferencesRepository.setBackupBeforeSave(backup) }
    }

    fun setShowHiddenFiles(show: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowHiddenFiles(show) }
    }

    // Multi-Select Actions
    fun enterSelectionMode(initialEntry: FileEntry) {
        _uiState.update {
            it.copy(
                activeTab = BrowserTab.FILES,
                isSelectionMode = true,
                selectedIds = setOf(initialEntry.id)
            )
        }
    }

    fun toggleSelection(entry: FileEntry) {
        _uiState.update { state ->
            val next = state.selectedIds.toMutableSet()
            if (!next.add(entry.id)) {
                next.remove(entry.id)
            }
            if (next.isEmpty()) {
                state.copy(isSelectionMode = false, selectedIds = emptySet())
            } else {
                state.copy(selectedIds = next)
            }
        }
    }

    fun selectAllOrClear() {
        _uiState.update { state ->
            val allIds = state.entries.map { it.id }.toSet()
            if (allIds.isEmpty()) {
                state
            } else if (state.selectedIds.size == allIds.size) {
                state.copy(selectedIds = emptySet(), isSelectionMode = false)
            } else {
                state.copy(selectedIds = allIds, isSelectionMode = true)
            }
        }
    }

    fun exitSelectionMode() {
        _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
    }

    fun getSelectedEntries(): List<FileEntry> {
        val state = _uiState.value
        return state.entries.filter { it.id in state.selectedIds }
    }

    fun createNewTextFile(fileName: String) {
        val location = _uiState.value.currentLocation ?: return
        if (!isLocationAccessible(location)) {
            viewModelScope.launch {
                val msg = if (location is BrowserLocation.SafDirectory) {
                    "Please grant SD Card access first"
                } else {
                    "Please grant Internal Storage permission first"
                }
                _events.emit(BrowserEvent.ShowMessage(msg))
            }
            return
        }
        viewModelScope.launch {
            storageRepository.createTextFile(location, fileName)
                .onSuccess { created ->
                    loadLocation(location)
                    preferencesRepository.recordFileOpened(created)
                    _events.emit(BrowserEvent.OpenEditor(created))
                }
                .onFailure { err ->
                    _events.emit(BrowserEvent.ShowMessage(err.message ?: "Failed to create file"))
                }
        }
    }

    fun createNewFolder(folderName: String) {
        val location = _uiState.value.currentLocation ?: return
        if (!isLocationAccessible(location)) {
            viewModelScope.launch {
                val msg = if (location is BrowserLocation.SafDirectory) {
                    "Please grant SD Card access first"
                } else {
                    "Please grant Internal Storage permission first"
                }
                _events.emit(BrowserEvent.ShowMessage(msg))
            }
            return
        }
        viewModelScope.launch {
            storageRepository.createFolder(location, folderName)
                .onSuccess { loadLocation(location) }
                .onFailure { err ->
                    _events.emit(BrowserEvent.ShowMessage(err.message ?: "Failed to create folder"))
                }
        }
    }

    fun renameEntry(entry: FileEntry, newName: String) {
        val location = _uiState.value.currentLocation ?: return
        viewModelScope.launch {
            storageRepository.renameEntry(entry, newName)
                .onSuccess { loadLocation(location) }
                .onFailure { err ->
                    _events.emit(BrowserEvent.ShowMessage(err.message ?: "Rename failed"))
                }
        }
    }

    fun deleteEntries(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val location = _uiState.value.currentLocation ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            var successCount = 0
            var lastError: String? = null
            for (entry in entries) {
                storageRepository.deleteEntry(entry)
                    .onSuccess {
                        successCount++
                        preferencesRepository.removeFavorite(entry.id)
                        preferencesRepository.removeRecentFile(entry.id)
                    }
                    .onFailure { err ->
                        lastError = err.message
                    }
            }
            _uiState.update { state ->
                val deletedIds = entries.map { it.id }.toSet()
                val remainingPending = state.pendingOperation?.let { pending ->
                    val filtered = pending.entries.filterNot { it.id in deletedIds }
                    if (filtered.isEmpty()) null else pending.copy(entries = filtered)
                }
                state.copy(
                    isSelectionMode = false,
                    selectedIds = emptySet(),
                    pendingOperation = remainingPending
                )
            }
            loadLocation(location)
            if (lastError != null && successCount == 0) {
                _events.emit(BrowserEvent.ShowMessage(lastError ?: "Delete failed"))
            } else if (successCount > 0) {
                _events.emit(BrowserEvent.ShowMessage("Deleted $successCount item(s)"))
            }
        }
    }

    fun startCopy(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingOperation = PendingFileOperation(entries = entries, isMove = false),
                activeTab = BrowserTab.FILES,
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
    }

    fun startMove(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingOperation = PendingFileOperation(entries = entries, isMove = true),
                activeTab = BrowserTab.FILES,
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
    }

    fun cancelPendingOperation() {
        _uiState.update { it.copy(pendingOperation = null) }
    }

    fun pastePendingOperation() {
        val pending = _uiState.value.pendingOperation ?: return
        val destination = _uiState.value.currentLocation ?: return
        if (destination is BrowserLocation.ArchiveDirectory) {
            emitMessage("Navigate to a storage folder to paste files.")
            return
        }
        if (!isLocationAccessible(destination)) {
            val msg = if (destination is BrowserLocation.SafDirectory) {
                "Please grant SD Card access first"
            } else {
                "Please grant Internal Storage permission first"
            }
            emitMessage(msg)
            return
        }
        if (pending.isMove && pending.entries.any { it.isInsideArchive }) {
            emitMessage("Moving out of an archive is not supported; use Copy instead.")
            return
        }
        viewModelScope.launch {
            _events.emit(
                BrowserEvent.StartBackgroundTransfer(
                    entries = pending.entries,
                    destination = destination,
                    isMove = pending.isMove
                )
            )
        }
    }

    fun clearPendingOperationAfterTransferStarted() {
        _uiState.update { it.copy(pendingOperation = null) }
    }

    suspend fun loadDetailedProperties(entry: FileEntry): FileProperties {
        return storageRepository.getDetailedProperties(entry)
    }

    fun emitMessage(message: String) {
        viewModelScope.launch {
            _events.emit(BrowserEvent.ShowMessage(message))
        }
    }

    private fun loadLocation(location: BrowserLocation) {
        loadJob?.cancel()
        val canUp = when (location) {
            is BrowserLocation.LocalDirectory -> location.path != location.rootPath
            is BrowserLocation.SafDirectory -> location.parentUriStack.isNotEmpty()
            is BrowserLocation.ArchiveDirectory -> true
        }
        val browsingSd = location is BrowserLocation.SafDirectory ||
            (location is BrowserLocation.ArchiveDirectory && location.parentLocation is BrowserLocation.SafDirectory)
        val accessible = isLocationAccessible(location)
        _uiState.update {
            it.copy(
                currentLocation = location,
                canNavigateUp = canUp,
                isBrowsingSdCard = browsingSd,
                isInsideArchive = location is BrowserLocation.ArchiveDirectory,
                hasStoragePermission = accessible,
                isLoading = true
            )
        }
        loadJob = viewModelScope.launch {
            val result = storageRepository.listDirectory(location)
            result.onSuccess { list ->
                rawEntries = list
                val activeQuery = _uiState.value.searchQuery
                val stats = withContext(Dispatchers.IO) { storageRepository.getInternalStorageStats() }
                val sdCard = detectSdCardAsync()
                if (activeQuery.isNotBlank()) {
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            storageStats = stats,
                            sdCardInfo = sdCard
                        )
                    }
                    setSearchQuery(activeQuery, forceRefresh = true)
                } else {
                    searchResults = null
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            storageStats = stats,
                            sdCardInfo = sdCard,
                            entries = applyFilterAndSort(
                                list,
                                "",
                                state.sortField,
                                state.sortOrder,
                                state.settings.showHiddenFiles
                            )
                        )
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                rawEntries = emptyList()
                searchResults = null
                if (location is BrowserLocation.SafDirectory) {
                    val stillAccessible = storageRepository.isPersistedTreeUriAccessible(location.treeUriString)
                    if (!stillAccessible || err is SecurityException) {
                        preferencesRepository.removeSdCardTreeUriByValue(location.treeUriString)
                        val refreshedSd = detectSdCardAsync()
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                entries = emptyList(),
                                sdCardInfo = refreshedSd,
                                hasStoragePermission = false
                            )
                        }
                        _events.emit(
                            BrowserEvent.ShowMessage("SD Card permission was revoked or expired. Please grant access again.")
                        )
                        return@launch
                    }
                }
                _uiState.update { it.copy(isLoading = false, entries = emptyList()) }
                _events.emit(BrowserEvent.ShowMessage(err.message ?: "Unable to read folder"))
            }
        }
    }

    private fun applyFilterAndSort(
        list: List<FileEntry>,
        query: String,
        field: SortField,
        order: SortOrder,
        showHiddenFiles: Boolean
    ): List<FileEntry> {
        val visibilityFiltered = if (showHiddenFiles) {
            list
        } else {
            list.filterNot { it.name.startsWith(".") }
        }
        val filtered = if (query.isBlank()) {
            visibilityFiltered
        } else {
            visibilityFiltered.filter { storageRepository.matchesSearchQuery(it.name, query) }
        }

        val baseComparator = when (field) {
            SortField.NAME -> compareBy<FileEntry> { it.name.lowercase() }
            SortField.DATE -> compareBy<FileEntry> { it.lastModifiedMillis }.thenBy { it.name.lowercase() }
            SortField.SIZE -> compareBy<FileEntry> { it.sizeBytes }.thenBy { it.name.lowercase() }
        }

        val orderedComparator = if (order == SortOrder.ASCENDING) {
            baseComparator
        } else {
            baseComparator.reversed()
        }

        return filtered.sortedWith(
            compareByDescending<FileEntry> { it.isDirectory }.then(orderedComparator)
        )
    }

    class Factory(
        private val storageRepository: StorageRepository,
        private val preferencesRepository: PreferencesRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return BrowserViewModel(storageRepository, preferencesRepository) as T
        }
    }
}
