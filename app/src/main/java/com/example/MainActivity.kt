package com.example

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.PopupMenu
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.archive.ArchiveIncorrectPasswordException
import com.example.archive.ArchivePasswordRequiredException
import com.example.databinding.ActivityBrowserBinding
import com.example.databinding.DialogTextInputBinding
import com.example.model.BrowserLocation
import com.example.model.FileEntry
import com.example.model.SortField
import com.example.model.SortOrder
import com.example.model.ThemeMode
import com.example.transfer.FileTransferManager
import com.example.transfer.FileTransferService
import com.example.transfer.FileTransferState
import com.example.transfer.FileTransferStatus
import com.example.transfer.TransferOperationType
import com.example.ui.browser.BrowserEvent
import com.example.ui.browser.BrowserSheetsController
import com.example.ui.browser.BrowserTab
import com.example.ui.browser.BrowserUiState
import com.example.ui.browser.BrowserViewModel
import com.example.ui.browser.FileListAdapter
import com.example.ui.common.SmoothFlingHelper
import com.example.ui.editor.EditorActivity
import com.example.ui.viewer.FileViewerActivity
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import com.example.util.FormatUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBrowserBinding
    private val app by lazy { application as TextPadApp }

    private val viewModel: BrowserViewModel by viewModels {
        BrowserViewModel.Factory(app.storageRepository, app.preferencesRepository)
    }

    private lateinit var filesAdapter: FileListAdapter
    private lateinit var recentAdapter: FileListAdapter
    private lateinit var favoritesAdapter: FileListAdapter
    private lateinit var sheetsController: BrowserSheetsController
    private var filesFlingHelper: SmoothFlingHelper? = null
    private var recentFlingHelper: SmoothFlingHelper? = null
    private var favoritesFlingHelper: SmoothFlingHelper? = null
    private var isUpdatingSettingsUi = false
    private var isUpdatingSearchText = false
    private var isUpdatingBottomNav = false
    private var lastSubmittedFilesEntries: List<FileEntry>? = null

    private val openSafFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            viewModel.recordSafUriOpened(uri)
            startActivity(EditorActivity.createIntent(this, contentUri = uri))
        }
    }

    private val requestSdCardTreeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val treeUri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && treeUri != null) {
            val readWriteFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val grantedFlags = (result.data?.flags ?: 0) and readWriteFlags
            val takeFlags = if (grantedFlags != 0) grantedFlags else readWriteFlags
            runCatching {
                contentResolver.takePersistableUriPermission(treeUri, takeFlags)
            }.onFailure {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            viewModel.onSdCardTreeGranted(treeUri)
        } else {
            viewModel.onSdCardAccessCancelled()
        }
    }

    private val requestLegacyStorageLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionStatusChanged()
    }

    private val requestManageAllFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.onPermissionStatusChanged()
    }

    private val requestUnknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        sheetsController.onActivityResumed()
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground service runs smoothly regardless of user notification choice */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sheetsController = BrowserSheetsController(
            activity = this,
            viewModel = viewModel,
            onShowMessage = { msg -> showMessage(msg) },
            onRenameRequest = { entry -> showRenameDialog(entry) },
            onDeleteRequest = { entries -> showDeleteConfirmDialog(entries) },
            unknownSourcesLauncher = requestUnknownSourcesLauncher
        )

        applyEdgeToEdgeInsets()
        setupHeaderAndSearch()
        setupSummaryCards()
        setupLists()
        setupSettingsPage()
        setupBottomNavigationAndFab()
        setupBackNavigation()
        if (intent?.getBooleanExtra(EXTRA_OPEN_TRANSFER_PROGRESS, false) == true) {
            app.fileTransferManager.showUi()
            intent.removeExtra(EXTRA_OPEN_TRANSFER_PROGRESS)
        }
        val hasIncomingIntent = savedInstanceState == null && isActionableIncomingIntent(intent)
        if (hasIncomingIntent) {
            viewModel.suppressInitialPermissionPrompt()
        }
        observeState()

        if (hasIncomingIntent) {
            handleIncomingIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_TRANSFER_PROGRESS, false)) {
            app.fileTransferManager.showUi()
            intent.removeExtra(EXTRA_OPEN_TRANSFER_PROGRESS)
        }
        handleIncomingIntent(intent)
    }

    private var isMediaReceiverRegistered = false
    private val mediaStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            viewModel.onStorageVolumesChanged()
        }
    }

    private var storageVolumeCallback: Any? = null

    override fun onStart() {
        super.onStart()
        registerStorageWatchers()
    }

    override fun onStop() {
        unregisterStorageWatchers()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onPermissionStatusChanged()
        sheetsController.onActivityResumed()
    }

    override fun onDestroy() {
        sheetsController.dismissFileTransferDialog()
        super.onDestroy()
    }

    private fun registerStorageWatchers() {
        if (!isMediaReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_CHECKING)
                addAction(Intent.ACTION_MEDIA_SHARED)
                addDataScheme("file")
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    mediaStateReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                isMediaReceiverRegistered = true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && storageVolumeCallback == null) {
            storageVolumeCallback = Api30StorageWatcher.register(this) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        viewModel.onStorageVolumesChanged()
                    }
                }
            }
        }
    }

    private fun unregisterStorageWatchers() {
        if (isMediaReceiverRegistered) {
            runCatching { unregisterReceiver(mediaStateReceiver) }
            isMediaReceiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (storageVolumeCallback as? StorageManager.StorageVolumeCallback)?.let { cb ->
                Api30StorageWatcher.unregister(this, cb)
            }
            storageVolumeCallback = null
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private object Api30StorageWatcher {
        fun register(context: Context, onChanged: () -> Unit): StorageManager.StorageVolumeCallback? {
            val sm = runCatching { context.getSystemService(StorageManager::class.java) }.getOrNull() ?: return null
            val cb = object : StorageManager.StorageVolumeCallback() {
                override fun onStateChanged(volume: StorageVolume) {
                    onChanged()
                }
            }
            return runCatching {
                sm.registerStorageVolumeCallback(ContextCompat.getMainExecutor(context), cb)
                cb
            }.getOrNull()
        }

        fun unregister(context: Context, cb: StorageManager.StorageVolumeCallback) {
            runCatching {
                context.getSystemService(StorageManager::class.java)?.unregisterStorageVolumeCallback(cb)
            }
        }
    }

    private var systemBarBottomInset = 0
    private var systemBarRightInset = 0

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.browserRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            systemBarBottomInset = bars.bottom
            systemBarRightInset = bars.right
            binding.appBarLayout.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right
            )
            binding.bottomNavigation.updatePadding(
                left = bars.left,
                right = bars.right,
                bottom = bars.bottom
            )
            updateFabPosition()
            insets
        }

        binding.bottomNavContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                binding.fabCreate.post { updateFabPosition() }
            }
        }
    }

    private fun updateFabPosition() {
        val density = resources.displayMetrics.density
        val baseMarginPx = (16f * density).toInt()
        val fallbackBottomNavHeight = (81f * density).toInt() + systemBarBottomInset
        val navHeight = binding.bottomNavContainer.height.takeIf { it > 0 } ?: fallbackBottomNavHeight
        val desiredBottomMargin = maxOf(navHeight, fallbackBottomNavHeight) + baseMarginPx
        val desiredEndMargin = baseMarginPx + systemBarRightInset

        val lp = binding.fabCreate.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.bottomMargin != desiredBottomMargin || lp.marginEnd != desiredEndMargin) {
            lp.bottomMargin = desiredBottomMargin
            lp.marginEnd = desiredEndMargin
            binding.fabCreate.layoutParams = lp
        }
    }

    private fun setupHeaderAndSearch() {
        binding.btnHeaderSearch.setOnClickListener { toggleSearchBar() }
        binding.btnHeaderMore.setOnClickListener { anchor -> showHeaderMenu(anchor) }

        binding.btnClearSearch.setOnClickListener {
            closeSearchBar()
        }

        binding.editSearchFiles.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isUpdatingSearchText) return
                viewModel.setSearchQuery(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.editSearchFiles.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event?.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                val query = binding.editSearchFiles.text?.toString().orEmpty()
                viewModel.setSearchQuery(query, forceRefresh = true)
                hideKeyboard(binding.editSearchFiles)
                true
            } else {
                false
            }
        }

        binding.btnHomeRoot.setOnClickListener { viewModel.navigateToCurrentStorageHome() }
        binding.btnUpFolder.setOnClickListener { viewModel.navigateUp() }
        binding.btnGrantStoragePermission.setOnClickListener {
            viewModel.requestCurrentLocationPermission { requestInternalStoragePermission() }
        }
        binding.btnClearRecent.setOnClickListener { viewModel.clearRecentFiles() }
        binding.btnPasteHere.setOnClickListener { viewModel.pastePendingOperation() }
        binding.btnCancelClipboard.setOnClickListener { viewModel.cancelPendingOperation() }
        binding.activeTransferBanner.setOnClickListener {
            app.fileTransferManager.showUi()
        }

        binding.btnMultiClose.setOnClickListener { viewModel.exitSelectionMode() }
        binding.btnMultiSelectAll.setOnClickListener { viewModel.selectAllOrClear() }
        binding.btnMultiCopy.setOnClickListener {
            viewModel.startCopy(viewModel.getSelectedEntries())
        }
        binding.btnMultiMove.setOnClickListener {
            viewModel.startMove(viewModel.getSelectedEntries())
        }
        binding.btnMultiZip.setOnClickListener {
            val selected = viewModel.getSelectedEntries()
            if (viewModel.uiState.value.isInsideArchive) {
                sheetsController.showExtractArchiveSelectionDialog(selected)
            } else {
                sheetsController.showCompressZipDialog(selected)
            }
        }
        binding.btnMultiShare.setOnClickListener {
            sheetsController.shareEntries(viewModel.getSelectedEntries())
        }
        binding.btnMultiDelete.setOnClickListener {
            val selected = viewModel.getSelectedEntries()
            if (selected.isNotEmpty()) {
                showDeleteConfirmDialog(selected)
            }
        }
    }

    private fun setupSummaryCards() {
        binding.cardInternalStorage.setOnClickListener {
            viewModel.navigateToCurrentStorageHome()
        }
        binding.cardInternalStorage.setOnLongClickListener {
            viewModel.onLongPressInternalStorage()
            true
        }
        binding.cardRecentFiles.setOnClickListener {
            binding.bottomNavigation.selectedItemId = R.id.tab_recent
        }
        binding.cardFavorites.setOnClickListener {
            binding.bottomNavigation.selectedItemId = R.id.tab_favorites
        }
    }

    private fun setupLists() {
        filesAdapter = FileListAdapter(
            onEntryClick = { entry -> viewModel.openEntry(entry) },
            onEntryMoreClick = { entry, _ -> sheetsController.showFileActionsSheet(entry) },
            onToggleSelect = { entry -> viewModel.toggleSelection(entry) }
        )
        recentAdapter = FileListAdapter(
            onEntryClick = { entry -> viewModel.openEntry(entry) },
            onEntryMoreClick = { entry, _ -> sheetsController.showFileActionsSheet(entry) },
            isRecentMode = true
        )
        favoritesAdapter = FileListAdapter(
            onEntryClick = { entry -> viewModel.openEntry(entry) },
            onEntryMoreClick = { entry, _ -> sheetsController.showFileActionsSheet(entry) }
        )

        configureRecycler(binding.recyclerFiles, filesAdapter)
        configureRecycler(binding.recyclerRecent, recentAdapter)
        configureRecycler(binding.recyclerFavorites, favoritesAdapter)

        binding.scrollbarFiles.attachToRecyclerView(binding.recyclerFiles)
        binding.scrollbarRecent.attachToRecyclerView(binding.recyclerRecent)
        binding.scrollbarFavorites.attachToRecyclerView(binding.recyclerFavorites)

        filesFlingHelper = SmoothFlingHelper(binding.recyclerFiles).attach()
        recentFlingHelper = SmoothFlingHelper(binding.recyclerRecent).attach()
        favoritesFlingHelper = SmoothFlingHelper(binding.recyclerFavorites).attach()
    }

    private fun configureRecycler(
        recycler: androidx.recyclerview.widget.RecyclerView,
        adapter: FileListAdapter
    ) {
        val lm = LinearLayoutManager(this)
        recycler.layoutManager = lm
        recycler.adapter = adapter
        recycler.itemAnimator = null
        recycler.addItemDecoration(DividerItemDecoration(this, lm.orientation))
    }

    private fun setupSettingsPage() {
        binding.btnThemeLight.setOnClickListener {
            viewModel.setThemeMode(ThemeMode.LIGHT)
            TextPadApp.applyThemeMode(ThemeMode.LIGHT)
        }
        binding.btnThemeDark.setOnClickListener {
            viewModel.setThemeMode(ThemeMode.DARK)
            TextPadApp.applyThemeMode(ThemeMode.DARK)
        }
        binding.btnThemeAuto.setOnClickListener {
            viewModel.setThemeMode(ThemeMode.SYSTEM)
            TextPadApp.applyThemeMode(ThemeMode.SYSTEM)
        }

        binding.switchLineNumbers.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setShowLineNumbers(checked)
        }
        binding.switchWordWrap.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setWordWrap(checked)
        }
        binding.switchAutoIndent.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setAutoIndent(checked)
        }
        binding.switchAutoSave.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setAutoSave(checked)
        }
        binding.switchBackupSave.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setBackupBeforeSave(checked)
        }
        binding.switchHiddenFiles.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setShowHiddenFiles(checked)
        }
    }

    private fun setupBottomNavigationAndFab() {
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            if (isUpdatingBottomNav) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.tab_files -> {
                    viewModel.setActiveTab(BrowserTab.FILES)
                    true
                }

                R.id.tab_recent -> {
                    viewModel.setActiveTab(BrowserTab.RECENT)
                    true
                }

                R.id.tab_favorites -> {
                    viewModel.setActiveTab(BrowserTab.FAVORITES)
                    true
                }

                R.id.tab_settings -> {
                    viewModel.setActiveTab(BrowserTab.SETTINGS)
                    true
                }

                else -> false
            }
        }

        binding.fabCreate.setOnClickListener {
            showCreateActionsSheet()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (viewModel.uiState.value.isSelectionMode) {
                    viewModel.exitSelectionMode()
                    return
                }
                if (binding.searchBarContainer.visibility == View.VISIBLE) {
                    closeSearchBar()
                    return
                }
                if (viewModel.uiState.value.activeTab != BrowserTab.FILES) {
                    binding.bottomNavigation.selectedItemId = R.id.tab_files
                    return
                }
                if (!viewModel.navigateUp()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { renderState(it) }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is BrowserEvent.OpenEditor -> {
                                startActivity(
                                    EditorActivity.createIntent(
                                        context = this@MainActivity,
                                        localPath = event.entry.localPath,
                                        contentUri = event.entry.contentUri
                                    )
                                )
                            }

                            is BrowserEvent.OpenArchiveEditor -> {
                                val entry = event.entry
                                val archivePath = entry.archivePath
                                val entryPath = entry.archiveEntryPath
                                if (archivePath != null && entryPath != null) {
                                    startActivity(
                                        EditorActivity.createArchiveIntent(
                                            context = this@MainActivity,
                                            archivePath = archivePath,
                                            entryPath = entryPath,
                                            archiveDisplayName = entry.archiveDisplayName
                                                ?: java.io.File(archivePath).name,
                                            archiveSourceUri = entry.archiveSourceUri,
                                            password = entry.archivePassword
                                        )
                                    )
                                }
                            }

                            is BrowserEvent.RequestArchivePasswordForOpen -> {
                                sheetsController.showArchivePasswordForOpenDialog(
                                    entry = event.entry,
                                    showError = event.showError
                                )
                            }

                            is BrowserEvent.RequestArchivePasswordForBrowse -> {
                                sheetsController.showArchivePasswordForBrowseDialog(
                                    entry = event.entry,
                                    showError = event.showError
                                )
                            }

                            is BrowserEvent.OpenFileViewer -> {
                                openEntryInViewer(event.entry)
                            }

                            is BrowserEvent.OpenExternalApp -> {
                                sheetsController.openExternalWithDefaultFlow(event.entry)
                            }

                            is BrowserEvent.OpenApkInstaller -> {
                                sheetsController.showApkInstallerSheet(event.entry, event.isBundle)
                            }

                            is BrowserEvent.OpenArchiveManager -> {
                                sheetsController.showArchiveManagerSheet(event.entry)
                            }

                            is BrowserEvent.ShowMessage -> showMessage(event.message)

                            is BrowserEvent.RequestFirstTimePermission -> {
                                showFirstTimeStoragePermissionDialog()
                            }

                            is BrowserEvent.RequestSdCardAccess -> {
                                showSdCardAccessDialog(event.sdCard)
                            }

                            is BrowserEvent.ClearSearchUi -> {
                                closeSearchBar(clearViewModel = false)
                            }

                            is BrowserEvent.StartBackgroundTransfer -> {
                                startBackgroundFileTransfer(
                                    entries = event.entries,
                                    destination = event.destination,
                                    isMove = event.isMove
                                )
                            }
                        }
                    }
                }
                launch {
                    app.fileTransferManager.state.collect { transferState ->
                        renderTransferState(transferState)
                    }
                }
                launch {
                    app.fileTransferManager.completionEvents.collect { completion ->
                        viewModel.refreshCurrentDirectory()
                        showMessage(completion.message)
                        app.fileTransferManager.dismissFinishedState()
                    }
                }
            }
        }
    }

    private fun startBackgroundFileTransfer(
        entries: List<FileEntry>,
        destination: BrowserLocation,
        isMove: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val startResult = app.fileTransferManager.startTransfer(entries, destination, isMove)
        startResult.onSuccess {
            viewModel.clearPendingOperationAfterTransferStarted()
            runCatching { FileTransferService.start(this) }
        }.onFailure { err ->
            showMessage(err.message ?: "Unable to start transfer")
        }
    }

    private fun renderTransferState(state: FileTransferState) {
        sheetsController.updateFileTransferDialog(
            state = state,
            onHide = { app.fileTransferManager.hideUi() },
            onCancel = { app.fileTransferManager.cancelTransfer() }
        )

        val showBanner = state.shouldShowBanner
        binding.activeTransferBanner.visibility = if (showBanner) View.VISIBLE else View.GONE
        if (showBanner) {
            binding.imageBannerTransferIcon.setImageResource(
                if (state.type == TransferOperationType.MOVE) R.drawable.ic_swap_horiz else R.drawable.ic_content_copy
            )
            val actionVerb = if (state.type == TransferOperationType.MOVE) "Moving" else "Copying"
            binding.textBannerTransferTitle.text = if (state.status == FileTransferStatus.CANCELLING) {
                getString(R.string.transfer_status_cancelling)
            } else {
                "$actionVerb (${state.progressPercent}%): ${state.currentFileName}"
            }
            binding.textBannerTransferSpeed.text = if (state.status == FileTransferStatus.RUNNING) {
                "${FormatUtils.formatFileSize(state.speedBytesPerSec)}/s  •  ${
                    FileTransferManager.formatDurationShort(state.etaSeconds)
                }"
            } else {
                ""
            }
            val indeterminate = state.status == FileTransferStatus.PREPARING ||
                state.status == FileTransferStatus.CANCELLING ||
                (state.totalBytes <= 0L && state.totalFiles <= 0)
            binding.progressBannerTransfer.isIndeterminate = indeterminate
            if (!indeterminate) {
                binding.progressBannerTransfer.setProgressCompat(state.progressPercent, true)
            }
        }
    }

    private fun renderState(state: BrowserUiState) {
        // Tab pages
        val expectedMenuId = when (state.activeTab) {
            BrowserTab.FILES -> R.id.tab_files
            BrowserTab.RECENT -> R.id.tab_recent
            BrowserTab.FAVORITES -> R.id.tab_favorites
            BrowserTab.SETTINGS -> R.id.tab_settings
        }
        if (binding.bottomNavigation.selectedItemId != expectedMenuId) {
            isUpdatingBottomNav = true
            binding.bottomNavigation.selectedItemId = expectedMenuId
            isUpdatingBottomNav = false
        }
        binding.pageFiles.visibility = if (state.activeTab == BrowserTab.FILES) View.VISIBLE else View.GONE
        binding.pageRecent.visibility = if (state.activeTab == BrowserTab.RECENT) View.VISIBLE else View.GONE
        binding.pageFavorites.visibility = if (state.activeTab == BrowserTab.FAVORITES) View.VISIBLE else View.GONE
        binding.pageSettings.visibility = if (state.activeTab == BrowserTab.SETTINGS) View.VISIBLE else View.GONE
        binding.fabCreate.visibility =
            if (state.activeTab == BrowserTab.FILES && !state.isSelectionMode) View.VISIBLE else View.GONE
        binding.fabCreate.setImageResource(
            if (state.isInsideArchive) R.drawable.ic_unarchive else R.drawable.ic_add
        )
        binding.fabCreate.contentDescription = getString(
            if (state.isInsideArchive) R.string.archive_extract_all else R.string.action_new_file
        )
        binding.btnHeaderSearch.visibility = if (state.activeTab == BrowserTab.FILES) View.VISIBLE else View.INVISIBLE

        // Path & Up button
        binding.textCurrentPath.text = state.currentLocation?.displayPath ?: "/storage/emulated/0"
        binding.btnUpFolder.isEnabled = state.canNavigateUp
        binding.btnUpFolder.alpha = if (state.canNavigateUp) 1f else 0.35f

        // 3 Summary Cards (Internal Storage card also integrates SD Card status & long-press switch)
        val stats = state.storageStats
        val sdCard = state.sdCardInfo
        binding.textRecentCount.text = getString(R.string.count_files_format, state.recentFiles.size)
        binding.textFavoritesCount.text = getString(R.string.count_files_format, state.favoriteFiles.size)

        val primaryColor = ContextCompat.getColor(this, R.color.md_primary)

        if (state.isBrowsingSdCard && sdCard != null) {
            binding.iconInternalStorage.setImageResource(R.drawable.ic_sd_card)
            binding.iconInternalStorage.setColorFilter(ContextCompat.getColor(this, R.color.badge_data))
            binding.textInternalStorageTitle.text = sdCard.label
            binding.textInternalStorageTitle.setTextColor(primaryColor)
            binding.textStorageStats.text = if (sdCard.stats.totalBytes > 0L) {
                "${FormatUtils.formatFileSize(sdCard.stats.usedBytes)} / ${FormatUtils.formatFileSize(sdCard.stats.totalBytes)}"
            } else {
                getString(R.string.sd_card_badge_ready)
            }
        } else {
            binding.iconInternalStorage.setImageResource(R.drawable.ic_storage)
            binding.iconInternalStorage.setColorFilter(ContextCompat.getColor(this, R.color.accent_storage))
            binding.textInternalStorageTitle.setText(R.string.card_internal_storage)
            binding.textInternalStorageTitle.setTextColor(primaryColor)
            binding.textStorageStats.text = if (stats.totalBytes > 0L) {
                "${FormatUtils.formatFileSize(stats.usedBytes)} / ${FormatUtils.formatFileSize(stats.totalBytes)}"
            } else {
                "—"
            }
        }

        // Permission & Search visibility
        val hasPerm = state.hasStoragePermission
        val hasAnySearchPerm = state.hasInternalStoragePermission || (sdCard?.hasSafAccess == true)
        val showSearchResultsList = state.searchQuery.isNotBlank() && (hasAnySearchPerm || state.isInsideArchive)
        val canShowFileList = hasPerm || showSearchResultsList

        // Multi-Select bar
        binding.multiSelectBar.visibility =
            if (state.isSelectionMode && canShowFileList) View.VISIBLE else View.GONE
        if (state.isSelectionMode) {
            binding.textMultiCount.text = getString(R.string.selected_count_format, state.selectedIds.size)
            binding.btnMultiMove.visibility = if (state.isInsideArchive) View.GONE else View.VISIBLE
            binding.btnMultiDelete.visibility = if (state.isInsideArchive) View.GONE else View.VISIBLE
            binding.btnMultiZip.setImageResource(
                if (state.isInsideArchive) R.drawable.ic_unarchive else R.drawable.ic_archive
            )
            binding.btnMultiZip.contentDescription = getString(
                if (state.isInsideArchive) R.string.btn_extract else R.string.action_compress_zip
            )
        }

        // Copy / Move clipboard bar
        val pending = state.pendingOperation
        binding.clipboardActionBar.visibility =
            if (pending != null && !state.isSelectionMode && hasPerm && !state.isInsideArchive) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (pending != null) {
            binding.imageClipboardMode.setImageResource(
                if (pending.isMove) R.drawable.ic_swap_horiz else R.drawable.ic_content_copy
            )
            val label = if (pending.entries.size == 1) {
                pending.entries.first().name
            } else {
                "${pending.entries.size} items"
            }
            binding.textClipboardTitle.text = getString(
                if (pending.isMove) R.string.clipboard_move_label else R.string.clipboard_copy_label,
                label
            )
        }

        // Storage permission gate (adapts for Internal Storage vs SD Card)
        binding.cardStoragePermission.visibility = if (!canShowFileList) View.VISIBLE else View.GONE
        if (!canShowFileList) {
            if (state.isBrowsingSdCard) {
                binding.imagePermissionIcon.setImageResource(R.drawable.ic_sd_card)
                binding.textPermissionTitle.setText(R.string.sd_card_permission_title)
                binding.textPermissionSubtitle.setText(R.string.sd_card_permission_subtitle)
                binding.btnGrantStoragePermission.setText(R.string.sd_card_permission_button)
            } else {
                binding.imagePermissionIcon.setImageResource(R.drawable.ic_storage)
                binding.textPermissionTitle.setText(R.string.permission_title)
                binding.textPermissionSubtitle.setText(R.string.permission_subtitle)
                binding.btnGrantStoragePermission.setText(R.string.permission_button)
            }
        }
        binding.recyclerFiles.visibility = if (canShowFileList) View.VISIBLE else View.GONE
        binding.scrollbarFiles.visibility = if (canShowFileList) View.VISIBLE else View.GONE

        binding.progressBrowser.visibility = if (canShowFileList && state.isLoading) View.VISIBLE else View.GONE
        val locationChanged = filesAdapter.setLocationPaths(
            currentFolder = state.currentLocation?.displayPath,
            searchBase = if (state.searchQuery.isNotBlank()) state.currentLocation?.displayPath else null
        )
        filesAdapter.updateSelectionState(state.isSelectionMode, state.selectedIds)
        val isSameListRef = state.entries === lastSubmittedFilesEntries
        lastSubmittedFilesEntries = state.entries
        filesAdapter.submitList(state.entries) {
            binding.scrollbarFiles.notifyContentChanged()
            if (locationChanged) {
                binding.recyclerFiles.post {
                    if (!isFinishing && !isDestroyed && !binding.recyclerFiles.isComputingLayout && filesAdapter.itemCount > 0) {
                        filesAdapter.notifyItemRangeChanged(
                            0,
                            filesAdapter.itemCount,
                            FileListAdapter.PAYLOAD_LOCATION
                        )
                    }
                }
            }
        }
        if (locationChanged && isSameListRef) {
            binding.recyclerFiles.post {
                if (!isFinishing && !isDestroyed && !binding.recyclerFiles.isComputingLayout && filesAdapter.itemCount > 0) {
                    filesAdapter.notifyItemRangeChanged(
                        0,
                        filesAdapter.itemCount,
                        FileListAdapter.PAYLOAD_LOCATION
                    )
                }
            }
        }

        val isFilesEmpty = canShowFileList && !state.isLoading && state.entries.isEmpty()
        binding.emptyStateContainer.visibility = if (isFilesEmpty) View.VISIBLE else View.GONE
        if (isFilesEmpty) {
            val isSearching = state.searchQuery.isNotBlank()
            binding.textEmptyTitle.text = getString(
                if (isSearching) R.string.empty_search_title else R.string.empty_folder_title
            )
            binding.textEmptySubtitle.text = getString(
                if (isSearching) R.string.empty_search_subtitle else R.string.empty_folder_subtitle
            )
        }

        // Recent & Favorites lists
        val recentEntries = state.recentFiles.map { it.toFileEntry() }
        recentAdapter.submitList(recentEntries) {
            binding.scrollbarRecent.notifyContentChanged()
        }
        binding.emptyRecentContainer.visibility = if (recentEntries.isEmpty()) View.VISIBLE else View.GONE

        val favoriteEntries = state.favoriteFiles.map { it.toFileEntry() }
        favoritesAdapter.submitList(favoriteEntries) {
            binding.scrollbarFavorites.notifyContentChanged()
        }
        binding.emptyFavoritesContainer.visibility = if (favoriteEntries.isEmpty()) View.VISIBLE else View.GONE

        // Settings state sync
        isUpdatingSettingsUi = true
        val s = state.settings
        binding.switchLineNumbers.isChecked = s.showLineNumbers
        binding.switchWordWrap.isChecked = s.wordWrap
        binding.switchAutoIndent.isChecked = s.autoIndent
        binding.switchAutoSave.isChecked = s.autoSave
        binding.switchBackupSave.isChecked = s.backupBeforeSave
        binding.switchHiddenFiles.isChecked = s.showHiddenFiles
        updateThemeChipHighlight(s.themeMode)
        isUpdatingSettingsUi = false
    }

    private fun updateThemeChipHighlight(mode: ThemeMode) {
        val activeStroke = 4
        val inactiveStroke = 1
        binding.btnThemeLight.strokeWidth = if (mode == ThemeMode.LIGHT) activeStroke else inactiveStroke
        binding.btnThemeDark.strokeWidth = if (mode == ThemeMode.DARK) activeStroke else inactiveStroke
        binding.btnThemeAuto.strokeWidth = if (mode == ThemeMode.SYSTEM) activeStroke else inactiveStroke
    }

    private fun showFirstTimeStoragePermissionDialog() {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.permission_title)
            .setMessage(R.string.permission_subtitle)
            .setCancelable(false)
            .setPositiveButton(R.string.permission_button) { _, _ ->
                requestInternalStoragePermission()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showSdCardAccessDialog(sdCard: com.example.model.ExternalSdCardInfo) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sd_card_permission_title)
            .setMessage(getString(R.string.sd_card_permission_subtitle))
            .setPositiveButton(R.string.sd_card_permission_button) { _, _ ->
                val intent = app.storageRepository.createOpenSdCardTreeIntent(sdCard)
                runCatching {
                    requestSdCardTreeLauncher.launch(intent)
                }.onFailure {
                    viewModel.onSdCardAccessCancelled()
                    showMessage("Unable to open folder access picker for ${sdCard.label}")
                }
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                viewModel.onSdCardAccessCancelled()
            }
            .show()
    }

    private fun requestInternalStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
            runCatching {
                requestManageAllFilesLauncher.launch(intent)
            }.onFailure {
                runCatching {
                    requestManageAllFilesLauncher.launch(
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    )
                }.onFailure {
                    showMessage("Open Android Settings to grant All Files Access.")
                }
            }
        } else {
            requestLegacyStorageLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun showHeaderMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_browser, popup.menu)
        popup.menu.findItem(R.id.menu_search)?.isVisible =
            viewModel.uiState.value.activeTab == BrowserTab.FILES
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_search -> {
                    toggleSearchBar()
                    true
                }

                R.id.menu_sort -> {
                    showSortDialog()
                    true
                }

                R.id.menu_open_file -> {
                    openSafFileLauncher.launch(arrayOf("*/*"))
                    true
                }

                R.id.menu_theme -> {
                    showThemeDialog()
                    true
                }

                else -> false
            }
        }
        popup.show()
    }

    private fun showCreateActionsSheet() {
        val currentLoc = viewModel.uiState.value.currentLocation
        if (currentLoc is BrowserLocation.ArchiveDirectory) {
            val options = arrayOf(
                getString(R.string.archive_extract_all),
                getString(R.string.action_extract_to),
                getString(R.string.action_open_file_saf)
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(currentLoc.archiveEntry.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0, 1 -> sheetsController.showExtractDestinationDialog(currentLoc.archiveEntry)
                        2 -> openSafFileLauncher.launch(arrayOf("*/*"))
                    }
                }
                .show()
            return
        }

        val options = arrayOf(
            getString(R.string.action_new_file),
            getString(R.string.action_new_folder),
            getString(R.string.action_open_file_saf)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showNewFileDialog()
                    1 -> showNewFolderDialog()
                    2 -> openSafFileLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun toggleSearchBar() {
        if (isFinishing || isDestroyed) return
        filesFlingHelper?.stopFling()
        val show = binding.searchBarContainer.visibility != View.VISIBLE
        if (show) {
            val state = viewModel.uiState.value
            if (state.activeTab != BrowserTab.FILES) {
                viewModel.setActiveTab(BrowserTab.FILES)
            }
            val hasAnyStoragePerm = state.hasInternalStoragePermission ||
                (state.sdCardInfo?.hasSafAccess == true) ||
                state.isInsideArchive
            if (!hasAnyStoragePerm) {
                showMessage(getString(R.string.permission_title))
            }
            binding.searchBarContainer.visibility = View.VISIBLE
            binding.editSearchFiles.post {
                if (isFinishing || isDestroyed) return@post
                if (binding.searchBarContainer.visibility != View.VISIBLE) return@post
                runCatching {
                    binding.editSearchFiles.requestFocus()
                    val existingLen = binding.editSearchFiles.text?.length ?: 0
                    binding.editSearchFiles.setSelection(existingLen)
                    if (binding.editSearchFiles.isAttachedToWindow) {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                            as? android.view.inputmethod.InputMethodManager
                        imm?.showSoftInput(
                            binding.editSearchFiles,
                            android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT
                        )
                    }
                }
            }
        } else {
            closeSearchBar()
        }
    }

    private fun closeSearchBar(clearViewModel: Boolean = true) {
        if (isFinishing || isDestroyed) return
        filesFlingHelper?.stopFling()
        isUpdatingSearchText = true
        binding.editSearchFiles.setText("")
        isUpdatingSearchText = false
        binding.editSearchFiles.clearFocus()
        hideKeyboard(binding.editSearchFiles)
        binding.searchBarContainer.visibility = View.GONE
        if (clearViewModel) {
            viewModel.setSearchQuery("")
        }
    }

    private fun hideKeyboard(view: View) {
        runCatching {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun showNewFileDialog() {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.textInputLayout.hint = getString(R.string.dialog_new_file_hint)
        dialogBinding.editDialogInput.setText("untitled.txt")
        dialogBinding.editDialogInput.selectAll()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_new_file_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_create) { _, _ ->
                val name = dialogBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showMessage(getString(R.string.msg_invalid_name))
                } else {
                    viewModel.createNewTextFile(name)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showNewFolderDialog() {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.textInputLayout.hint = getString(R.string.dialog_new_folder_hint)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_new_folder_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_create) { _, _ ->
                val name = dialogBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showMessage(getString(R.string.msg_invalid_name))
                } else {
                    viewModel.createNewFolder(name)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showRenameDialog(entry: FileEntry) {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.textInputLayout.hint = getString(R.string.dialog_rename_hint)
        dialogBinding.editDialogInput.setText(entry.name)
        dialogBinding.editDialogInput.selectAll()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_rename_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_rename) { _, _ ->
                val name = dialogBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showMessage(getString(R.string.msg_invalid_name))
                } else {
                    viewModel.renameEntry(entry, name)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showDeleteConfirmDialog(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val message = if (entries.size == 1) {
            val single = entries.first()
            val msgRes = if (single.isDirectory) {
                R.string.dialog_delete_folder_message
            } else {
                R.string.dialog_delete_message
            }
            getString(msgRes, single.name)
        } else {
            "Permanently delete ${entries.size} selected items?"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_delete_title)
            .setMessage(message)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                viewModel.deleteEntries(entries)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showSortDialog() {
        val state = viewModel.uiState.value
        val options = arrayOf(
            getString(R.string.sort_name_asc),
            getString(R.string.sort_name_desc),
            getString(R.string.sort_date_desc),
            getString(R.string.sort_date_asc),
            getString(R.string.sort_size_desc),
            getString(R.string.sort_size_asc)
        )
        val pairs = arrayOf(
            SortField.NAME to SortOrder.ASCENDING,
            SortField.NAME to SortOrder.DESCENDING,
            SortField.DATE to SortOrder.DESCENDING,
            SortField.DATE to SortOrder.ASCENDING,
            SortField.SIZE to SortOrder.DESCENDING,
            SortField.SIZE to SortOrder.ASCENDING
        )
        val checkedIndex = pairs.indexOfFirst {
            it.first == state.sortField && it.second == state.sortOrder
        }.coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort_title)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val chosen = pairs[which]
                viewModel.setSort(chosen.first, chosen.second)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showThemeDialog() {
        val current = viewModel.uiState.value.settings.themeMode
        val options = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val modes = arrayOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK)
        val checkedIndex = modes.indexOf(current).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme_title)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val selected = modes[which]
                viewModel.setThemeMode(selected)
                TextPadApp.applyThemeMode(selected)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun openEntryInViewer(entry: FileEntry) {
        val category = ExternalAppHelper.getFileCategory(entry)
        if (entry.localPath != null && !entry.isInsideArchive) {
            launchFileViewer(entry, entry.localPath, category)
            return
        }
        lifecycleScope.launch {
            val res = app.storageRepository.materializeToCacheFile(entry, "view_")
            res.onSuccess { cachedFile ->
                launchFileViewer(entry, cachedFile.absolutePath, category)
            }.onFailure { err ->
                when (err) {
                    is ArchivePasswordRequiredException -> {
                        sheetsController.showArchivePasswordForOpenDialog(entry, showError = false)
                    }
                    is ArchiveIncorrectPasswordException -> {
                        sheetsController.showArchivePasswordForOpenDialog(entry, showError = true)
                    }
                    else -> {
                        showMessage(err.message ?: getString(R.string.viewer_load_error))
                    }
                }
            }
        }
    }

    private fun launchFileViewer(entry: FileEntry, localFilePath: String, category: FileCategory) {
        startActivity(
            FileViewerActivity.createIntent(
                context = this,
                filePath = localFilePath,
                displayName = entry.name,
                mimeType = entry.mimeType,
                category = category,
                sourceUri = entry.contentUri
            )
        )
    }

    private fun isActionableIncomingIntent(incomingIntent: Intent?): Boolean {
        val intent = incomingIntent ?: return false
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return false
        if (intent.getBooleanExtra(EXTRA_HANDLED_EXTERNAL, false)) return false
        val action = intent.action ?: return false
        return action == Intent.ACTION_SEND ||
            action == Intent.ACTION_SEND_MULTIPLE ||
            action == Intent.ACTION_VIEW ||
            action == Intent.ACTION_EDIT
    }

    private fun handleIncomingIntent(incomingIntent: Intent?) {
        val intent = incomingIntent ?: return
        if (!isActionableIncomingIntent(intent)) return

        val action = intent.action ?: return
        intent.putExtra(EXTRA_HANDLED_EXTERNAL, true)
        val mimeHint = intent.type
        val referrerPackage = resolveReferrerPackageName(intent)

        when (action) {
            Intent.ACTION_SEND -> {
                val streamUri = extractStreamUri(intent)
                    ?: extractClipDataUris(intent).firstOrNull()
                    ?: intent.data
                if (streamUri != null) {
                    viewModel.beginIncomingIntentProcessing()
                    lifecycleScope.launch {
                        try {
                            app.storageRepository.copyIncomingUriToCache(streamUri, mimeHint, referrerPackage)
                                .onSuccess { cached ->
                                    handleResolvedIncomingFiles(listOf(cached))
                                }
                                .onFailure { err ->
                                    showMessage(err.message ?: "Unable to read shared file")
                                }
                        } finally {
                            viewModel.finishIncomingIntentProcessing()
                        }
                    }
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!sharedText.isNullOrEmpty()) {
                        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.replace('/', '_')
                        val title = if (subject != null) {
                            if (subject.contains('.')) subject else "$subject.txt"
                        } else {
                            "SharedNote.txt"
                        }
                        startActivity(
                            EditorActivity.createSharedTextIntent(
                                context = this,
                                text = sharedText,
                                title = title
                            )
                        )
                    }
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = (extractStreamUriList(intent) + extractClipDataUris(intent)).distinct()
                if (uris.isEmpty()) return
                viewModel.beginIncomingIntentProcessing()
                lifecycleScope.launch {
                    try {
                        val resolved = ArrayList<FileEntry>(uris.size)
                        var lastError: String? = null
                        for (uri in uris) {
                            app.storageRepository.copyIncomingUriToCache(uri, mimeHint, referrerPackage)
                                .onSuccess { resolved.add(it) }
                                .onFailure { lastError = it.message }
                        }
                        if (resolved.isNotEmpty()) {
                            handleResolvedIncomingFiles(resolved)
                        } else {
                            showMessage(lastError ?: "Unable to read shared files")
                        }
                    } finally {
                        viewModel.finishIncomingIntentProcessing()
                    }
                }
            }

            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> {
                val dataUri = intent.data
                    ?: extractStreamUri(intent)
                    ?: extractClipDataUris(intent).firstOrNull()
                    ?: return
                viewModel.beginIncomingIntentProcessing()
                lifecycleScope.launch {
                    try {
                        app.storageRepository.copyIncomingUriToCache(dataUri, mimeHint, referrerPackage)
                            .onSuccess { cached ->
                                handleResolvedIncomingFiles(listOf(cached))
                            }
                            .onFailure { err ->
                                showMessage(err.message ?: "Unable to open file")
                            }
                    } finally {
                        viewModel.finishIncomingIntentProcessing()
                    }
                }
            }
        }
    }

    private fun handleResolvedIncomingFiles(entries: List<FileEntry>) {
        if (entries.isEmpty() || isFinishing || isDestroyed) return
        lifecycleScope.launch {
            for (entry in entries) {
                viewModel.recordRecentEntry(entry)
            }
            if (!isFinishing && !isDestroyed) {
                dispatchResolvedIncomingFilesUi(entries)
            }
        }
    }

    private fun dispatchResolvedIncomingFilesUi(entries: List<FileEntry>) {
        if (entries.isEmpty() || isFinishing || isDestroyed) return
        viewModel.setActiveTab(BrowserTab.FILES)

        if (entries.size == 1) {
            val single = entries.first()
            val category = ExternalAppHelper.getFileCategory(single)
            when (category) {
                FileCategory.TEXT_OR_CODE -> {
                    startActivity(
                        EditorActivity.createIntent(
                            context = this,
                            localPath = single.localPath,
                            contentUri = if (single.localPath == null) single.contentUri else null,
                            isSharedCopy = true
                        )
                    )
                }

                FileCategory.ARCHIVE -> {
                    viewModel.openEntry(single)
                }

                FileCategory.APK,
                FileCategory.XAPK_BUNDLE -> {
                    sheetsController.showApkInstallerSheet(
                        entry = single,
                        isBundle = (category == FileCategory.XAPK_BUNDLE)
                    )
                }

                FileCategory.PDF,
                FileCategory.IMAGE,
                FileCategory.VIDEO,
                FileCategory.AUDIO -> {
                    sheetsController.openExternalWithDefaultFlow(single)
                }

                FileCategory.OTHER_BINARY -> {
                    val path = single.localPath
                    if (path != null) {
                        launchFileViewer(single, path, category)
                    } else {
                        openEntryInViewer(single)
                    }
                }

                FileCategory.FOLDER -> {
                    viewModel.openEntry(single)
                }
            }
            return
        }

        val itemNames = entries.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.shared_incoming_multiple_title, entries.size))
            .setItems(itemNames) { _, which ->
                handleResolvedIncomingFiles(listOf(entries[which]))
            }
            .setPositiveButton(R.string.shared_action_save_to_folder) { _, _ ->
                sheetsController.pickDestinationFolderAndSaveIncoming(entries)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun resolveReferrerPackageName(intent: Intent): String? {
        val fromName = intent.getStringExtra(Intent.EXTRA_REFERRER_NAME)
            ?.substringAfter("://")
            ?.takeIf { it.isNotBlank() && it != packageName }
        if (fromName != null) return fromName

        val refUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            referrer ?: intent.getParcelableExtra(Intent.EXTRA_REFERRER, Uri::class.java)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            referrer ?: intent.getParcelableExtra(Intent.EXTRA_REFERRER)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_REFERRER)
        }
        val host = refUri?.host?.takeIf { it.isNotBlank() && it != packageName }
        if (host != null) return host
        return callingPackage?.takeIf { it.isNotBlank() && it != packageName }
    }

    @Suppress("DEPRECATION")
    private fun extractStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractStreamUriList(intent: Intent): List<Uri> {
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
        return list?.filterNotNull().orEmpty()
    }

    private fun extractClipDataUris(intent: Intent): List<Uri> {
        val clip = intent.clipData ?: return emptyList()
        val uris = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.uri?.let { uris.add(it) }
        }
        return uris
    }

    private fun showMessage(msg: String) {
        if (isFinishing || isDestroyed) return
        runCatching {
            val snackbar = Snackbar.make(binding.browserRoot, msg, Snackbar.LENGTH_SHORT)
            if (binding.bottomNavigation.isAttachedToWindow &&
                binding.bottomNavigation.visibility == View.VISIBLE
            ) {
                snackbar.setAnchorView(binding.bottomNavigation)
            }
            snackbar.show()
        }
    }

    companion object {
        private const val EXTRA_HANDLED_EXTERNAL = "extra_textpad_handled_external"
        const val EXTRA_OPEN_TRANSFER_PROGRESS = "extra_open_transfer_progress"
    }
}
