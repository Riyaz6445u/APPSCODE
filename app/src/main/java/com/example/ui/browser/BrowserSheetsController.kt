package com.example.ui.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.archive.ArchiveCompressionLevel
import com.example.archive.ArchiveCreateFormat
import com.example.archive.ArchiveIncorrectPasswordException
import com.example.archive.ArchiveManager
import com.example.archive.ArchivePasswordRequiredException
import com.example.archive.ConflictAction
import com.example.archive.ConflictDecision
import com.example.databinding.BottomSheetApkInstallerBinding
import com.example.databinding.BottomSheetFileActionsBinding
import com.example.databinding.BottomSheetFileInfoBinding
import com.example.databinding.BottomSheetOpenWithBinding
import com.example.databinding.DialogArchivePasswordBinding
import com.example.databinding.DialogArchiveProgressBinding
import com.example.databinding.DialogCompressZipBinding
import com.example.databinding.DialogExtractConflictBinding
import com.example.databinding.DialogExtractDestinationBinding
import com.example.databinding.DialogFileTransferProgressBinding
import com.example.databinding.DialogFolderPickerBinding
import com.example.databinding.DialogTextInputBinding
import com.example.databinding.ItemCompatibleAppBinding
import com.example.installer.ApkDetails
import com.example.installer.ApkPackageInspector
import com.example.installer.InstallSessionEvent
import com.example.installer.InstallStatusBus
import com.example.model.BrowserLocation
import com.example.model.FileEntry
import com.example.transfer.FileTransferManager
import com.example.transfer.FileTransferState
import com.example.transfer.FileTransferStatus
import com.example.transfer.TransferOperationType
import com.example.util.CompatibleApp
import com.example.util.ExternalAppHelper
import com.example.util.ExternalOpenResult
import com.example.util.FileCategory
import com.example.util.FileThumbnailLoader
import com.example.util.FormatUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

class BrowserSheetsController(
    private val activity: AppCompatActivity,
    private val viewModel: BrowserViewModel,
    private val onShowMessage: (String) -> Unit,
    private val onRenameRequest: (FileEntry) -> Unit,
    private val onDeleteRequest: (List<FileEntry>) -> Unit,
    private val unknownSourcesLauncher: ActivityResultLauncher<Intent>
) {
    private sealed class ExtractTarget {
        abstract val displayPath: String
        abstract val folderLabel: String

        data class Local(val dir: File) : ExtractTarget() {
            override val displayPath: String get() = dir.absolutePath
            override val folderLabel: String get() = dir.name
        }

        data class Saf(val location: BrowserLocation.SafDirectory) : ExtractTarget() {
            override val displayPath: String get() = location.displayPath
            override val folderLabel: String get() = location.folderName
        }
    }

    private data class PickerFolderItem(
        val name: String,
        val localFile: File? = null,
        val safLocation: BrowserLocation.SafDirectory? = null
    )

    private var activeApkSheetRefresh: (() -> Unit)? = null
    private var transferDialog: AlertDialog? = null
    private var transferDialogBinding: DialogFileTransferProgressBinding? = null
    private var transferDialogOpId: Long = -1L

    fun onActivityResumed() {
        activeApkSheetRefresh?.invoke()
    }

    fun updateFileTransferDialog(
        state: FileTransferState,
        onHide: () -> Unit,
        onCancel: () -> Unit
    ) {
        if (!state.shouldShowDialog) {
            dismissFileTransferDialog()
            return
        }

        if (transferDialog == null ||
            transferDialog?.isShowing != true ||
            transferDialogOpId != state.operationId
        ) {
            dismissFileTransferDialog()
            val b = DialogFileTransferProgressBinding.inflate(LayoutInflater.from(activity))
            b.btnTransferHide.setOnClickListener {
                onHide()
                dismissFileTransferDialog()
            }
            b.btnTransferCancel.setOnClickListener {
                onCancel()
            }
            val dlg = MaterialAlertDialogBuilder(activity)
                .setView(b.root)
                .setCancelable(true)
                .setOnCancelListener {
                    onHide()
                    transferDialog = null
                    transferDialogBinding = null
                }
                .create()
            dlg.setCanceledOnTouchOutside(true)
            dlg.show()
            transferDialog = dlg
            transferDialogBinding = b
            transferDialogOpId = state.operationId
        }

        val b = transferDialogBinding ?: return
        b.imageTransferIcon.setImageResource(
            if (state.type == TransferOperationType.MOVE) R.drawable.ic_swap_horiz else R.drawable.ic_content_copy
        )
        b.textTransferTitle.setText(
            if (state.type == TransferOperationType.MOVE) R.string.transfer_title_move else R.string.transfer_title_copy
        )
        b.textTransferDestination.text = "To: ${state.destinationDisplayPath}"
        b.textTransferPercent.text = "${state.progressPercent}%"
        b.textTransferCurrentFile.text = when (state.status) {
            FileTransferStatus.PREPARING -> activity.getString(R.string.transfer_status_preparing)
            FileTransferStatus.CANCELLING -> activity.getString(R.string.transfer_status_cancelling)
            else -> state.currentFileName
        }

        val indeterminate = state.status == FileTransferStatus.PREPARING ||
            state.status == FileTransferStatus.CANCELLING ||
            (state.totalBytes <= 0L && state.totalFiles <= 0)
        b.progressTransferBar.isIndeterminate = indeterminate
        if (!indeterminate) {
            b.progressTransferBar.setProgressCompat(state.progressPercent, true)
        }

        b.textTransferBytes.text = activity.getString(
            R.string.transfer_bytes_format,
            FormatUtils.formatFileSize(state.bytesTransferred),
            FormatUtils.formatFileSize(state.totalBytes)
        )
        b.textTransferCounts.text = activity.getString(
            R.string.transfer_counts_format,
            state.completedFiles,
            state.totalFiles,
            state.remainingFiles
        )
        b.textTransferSpeedEta.text = if (state.status == FileTransferStatus.RUNNING) {
            activity.getString(
                R.string.transfer_speed_eta_format,
                FormatUtils.formatFileSize(state.speedBytesPerSec),
                FileTransferManager.formatDurationShort(state.etaSeconds)
            )
        } else {
            ""
        }

        val isCancelling = state.status == FileTransferStatus.CANCELLING
        b.btnTransferCancel.isEnabled = !isCancelling
    }

    fun dismissFileTransferDialog() {
        runCatching { transferDialog?.dismiss() }
        transferDialog = null
        transferDialogBinding = null
    }

    fun openExternalWithDefaultFlow(entry: FileEntry) {
        if (entry.isInsideArchive) {
            activity.lifecycleScope.launch {
                val res = viewModel.storageRepository.materializeToCacheFile(entry, "arch_view_")
                res.onSuccess { cachedFile ->
                    val mime = ExternalAppHelper.getAccurateMimeType(entry.name, entry.mimeType)
                    when (val openRes = ExternalAppHelper.openFileWithDefaultSystemFlow(
                        activity,
                        cachedFile,
                        entry.name,
                        mime
                    )) {
                        is ExternalOpenResult.Launched -> Unit
                        is ExternalOpenResult.NoCompatibleApp -> {
                            MaterialAlertDialogBuilder(activity)
                                .setTitle(R.string.open_with_title)
                                .setMessage(openRes.message)
                                .setPositiveButton(R.string.btn_ok, null)
                                .setNeutralButton(R.string.open_with_try_any) { _, _ ->
                                    val uri = runCatching {
                                        ExternalAppHelper.getShareableUriForFile(activity, cachedFile)
                                    }.getOrNull()
                                    if (uri != null) {
                                        ExternalAppHelper.openWithSystemChooser(
                                            activity,
                                            uri,
                                            "*/*",
                                            activity.getString(R.string.open_with_title)
                                        )
                                    }
                                }
                                .show()
                        }
                        is ExternalOpenResult.Error -> onShowMessage(openRes.message)
                    }
                }.onFailure { err ->
                    when (err) {
                        is ArchivePasswordRequiredException ->
                            showArchivePasswordForOpenDialog(entry, showError = false)
                        is ArchiveIncorrectPasswordException ->
                            showArchivePasswordForOpenDialog(entry, showError = true)
                        else -> onShowMessage(err.message ?: "Unable to read file from archive")
                    }
                }
            }
            return
        }

        when (val result = ExternalAppHelper.openWithDefaultSystemFlow(activity, entry)) {
            is ExternalOpenResult.Launched -> Unit
            is ExternalOpenResult.NoCompatibleApp -> {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.open_with_title)
                    .setMessage(result.message)
                    .setPositiveButton(R.string.btn_ok, null)
                    .setNeutralButton(R.string.open_with_try_any) { _, _ ->
                        val uri = ExternalAppHelper.getShareableUri(activity, entry)
                        if (uri != null) {
                            ExternalAppHelper.openWithSystemChooser(
                                activity,
                                uri,
                                "*/*",
                                activity.getString(R.string.open_with_title)
                            )
                        }
                    }
                    .show()
            }
            is ExternalOpenResult.Error -> {
                if (entry.localPath == null && entry.contentUri != null) {
                    activity.lifecycleScope.launch {
                        viewModel.storageRepository.materializeToCacheFile(entry, "ext_open_")
                            .onSuccess { cachedFile ->
                                val mime = ExternalAppHelper.getAccurateMimeType(entry.name, entry.mimeType)
                                when (val retryRes = ExternalAppHelper.openFileWithDefaultSystemFlow(
                                    activity,
                                    cachedFile,
                                    entry.name,
                                    mime
                                )) {
                                    is ExternalOpenResult.Launched -> Unit
                                    is ExternalOpenResult.NoCompatibleApp -> {
                                        MaterialAlertDialogBuilder(activity)
                                            .setTitle(R.string.open_with_title)
                                            .setMessage(retryRes.message)
                                            .setPositiveButton(R.string.btn_ok, null)
                                            .setNeutralButton(R.string.open_with_try_any) { _, _ ->
                                                val shareUri = runCatching {
                                                    ExternalAppHelper.getShareableUriForFile(activity, cachedFile)
                                                }.getOrNull()
                                                if (shareUri != null) {
                                                    ExternalAppHelper.openWithSystemChooser(
                                                        activity,
                                                        shareUri,
                                                        "*/*",
                                                        activity.getString(R.string.open_with_title)
                                                    )
                                                }
                                            }
                                            .show()
                                    }
                                    is ExternalOpenResult.Error -> onShowMessage(retryRes.message)
                                }
                            }
                            .onFailure { err ->
                                onShowMessage(err.message ?: result.message)
                            }
                    }
                } else {
                    onShowMessage(result.message)
                }
            }
        }
    }

    fun shareEntries(entries: List<FileEntry>) {
        val fileEntries = entries.filter { !it.isDirectory }
        if (fileEntries.isEmpty()) {
            onShowMessage("Select at least one file to share (folders can be compressed to ZIP first).")
            return
        }
        val hasArchiveEntries = fileEntries.any { it.isInsideArchive }
        if (!hasArchiveEntries) {
            when (val res = ExternalAppHelper.shareEntries(activity, fileEntries, activity.getString(R.string.action_share))) {
                is ExternalOpenResult.Launched -> Unit
                is ExternalOpenResult.NoCompatibleApp -> onShowMessage(res.message)
                is ExternalOpenResult.Error -> onShowMessage(res.message)
            }
            return
        }

        activity.lifecycleScope.launch {
            val prepared = ArrayList<FileEntry>(fileEntries.size)
            for (item in fileEntries) {
                if (!item.isInsideArchive) {
                    prepared.add(item)
                    continue
                }
                val mat = viewModel.storageRepository.materializeToCacheFile(item, "share_")
                if (mat.isFailure) {
                    val err = mat.exceptionOrNull()
                    when (err) {
                        is ArchivePasswordRequiredException,
                        is ArchiveIncorrectPasswordException -> {
                            showArchivePasswordForOpenDialog(
                                item,
                                showError = err is ArchiveIncorrectPasswordException
                            )
                        }
                        else -> onShowMessage(err?.message ?: "Unable to prepare file for sharing.")
                    }
                    return@launch
                }
                val f = mat.getOrThrow()
                prepared.add(
                    item.copy(
                        localPath = f.absolutePath,
                        archivePath = null,
                        archiveEntryPath = null
                    )
                )
            }
            when (val res = ExternalAppHelper.shareEntries(activity, prepared, activity.getString(R.string.action_share))) {
                is ExternalOpenResult.Launched -> Unit
                is ExternalOpenResult.NoCompatibleApp -> onShowMessage(res.message)
                is ExternalOpenResult.Error -> onShowMessage(res.message)
            }
        }
    }

    fun showArchivePasswordForOpenDialog(
        entry: FileEntry,
        showError: Boolean = false
    ) {
        val pwdBinding = DialogArchivePasswordBinding.inflate(LayoutInflater.from(activity))
        pwdBinding.textPasswordPromptSubtitle.setText(R.string.archive_open_file_password_desc)
        if (showError) {
            pwdBinding.textPasswordError.visibility = View.VISIBLE
            pwdBinding.textPasswordError.setText(R.string.error_incorrect_password)
        } else {
            pwdBinding.textPasswordError.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_password_title)
            .setView(pwdBinding.root)
            .setPositiveButton(R.string.btn_ok, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            pwdBinding.tilExtractPassword.error = null
            val entered = pwdBinding.editExtractPassword.text?.toString().orEmpty()
            if (entered.isEmpty()) {
                pwdBinding.tilExtractPassword.error = activity.getString(R.string.error_password_empty)
                return@setOnClickListener
            }
            dialog.dismiss()
            viewModel.submitArchivePasswordForOpen(entry, entered)
        }
    }

    fun showArchivePasswordForBrowseDialog(
        entry: FileEntry,
        showError: Boolean = false
    ) {
        val pwdBinding = DialogArchivePasswordBinding.inflate(LayoutInflater.from(activity))
        pwdBinding.textPasswordPromptSubtitle.setText(R.string.extract_password_desc)
        if (showError) {
            pwdBinding.textPasswordError.visibility = View.VISIBLE
            pwdBinding.textPasswordError.setText(R.string.error_incorrect_password)
        } else {
            pwdBinding.textPasswordError.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_password_title)
            .setView(pwdBinding.root)
            .setPositiveButton(R.string.btn_ok, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            pwdBinding.tilExtractPassword.error = null
            val entered = pwdBinding.editExtractPassword.text?.toString().orEmpty()
            if (entered.isEmpty()) {
                pwdBinding.tilExtractPassword.error = activity.getString(R.string.error_password_empty)
                return@setOnClickListener
            }
            dialog.dismiss()
            viewModel.submitArchivePasswordForBrowse(entry, entered)
        }
    }

    fun showFileActionsSheet(entry: FileEntry) {
        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetFileActionsBinding.inflate(LayoutInflater.from(activity))

        b.sheetEntryName.text = entry.name
        val dateStr = FormatUtils.formatDate(entry.lastModifiedMillis)
        b.sheetEntryMeta.text = if (entry.isDirectory) {
            if (entry.localPath == null && !entry.isInsideArchive && entry.sizeBytes == 0L) {
                dateStr
            } else {
                "${activity.getString(R.string.count_items_format, entry.sizeBytes.toInt())}  •  $dateStr"
            }
        } else {
            "${FormatUtils.formatFileSize(entry.sizeBytes)}  •  $dateStr"
        }

        if (entry.isDirectory) {
            b.sheetEntryIcon.setImageResource(R.drawable.ic_folder)
            b.sheetEntryIcon.setColorFilter(ContextCompat.getColor(activity, R.color.badge_folder))
        } else {
            val (iconRes, tintRes) = iconAndColorForCategory(ExternalAppHelper.getFileCategory(entry))
            b.sheetEntryIcon.setImageResource(iconRes)
            b.sheetEntryIcon.setColorFilter(ContextCompat.getColor(activity, tintRes))
        }

        val currentFolderPath = viewModel.uiState.value.currentLocation?.displayPath
        val thumbKey = FileThumbnailLoader.cacheKeyFor(entry, currentFolderPath, null)
        if (thumbKey != null) {
            val cached = FileThumbnailLoader.getFromMemoryCache(thumbKey)
            if (cached != null) {
                b.sheetEntryIcon.clearColorFilter()
                b.sheetEntryIcon.setImageBitmap(cached.bitmap)
            } else {
                activity.lifecycleScope.launch {
                    val loaded = FileThumbnailLoader.loadThumbnail(activity.applicationContext, entry, currentFolderPath, null)
                    if (loaded != null && sheet.isShowing) {
                        b.sheetEntryIcon.clearColorFilter()
                        b.sheetEntryIcon.setImageBitmap(loaded.bitmap)
                    }
                }
            }
        }

        val isInsideArchive = entry.isInsideArchive
        val isFav = entry.id in viewModel.uiState.value.favoriteIds
        b.btnSheetQuickFavorite.visibility = if (isInsideArchive) View.GONE else View.VISIBLE
        b.btnSheetQuickFavorite.setImageResource(
            if (isFav) R.drawable.ic_star else R.drawable.ic_star_outline
        )
        b.iconActionFavorite.setImageResource(
            if (isFav) R.drawable.ic_star else R.drawable.ic_star_outline
        )
        b.textActionFavorite.setText(
            if (isFav) R.string.action_remove_favorite else R.string.action_add_favorite
        )

        b.btnSheetQuickFavorite.setOnClickListener {
            viewModel.toggleFavorite(entry)
            sheet.dismiss()
        }

        val hasSource = entry.localPath != null || entry.contentUri != null
        val isArchive = ExternalAppHelper.isArchiveFile(entry)
        val canMove = !isInsideArchive && (entry.localPath != null || entry.isWritable)

        b.rowActionOpenWith.visibility = if (!entry.isDirectory) View.VISIBLE else View.GONE
        b.rowActionShare.visibility = if (!entry.isDirectory) View.VISIBLE else View.GONE
        b.rowActionExtractHere.visibility = if (isArchive || isInsideArchive) View.VISIBLE else View.GONE
        b.rowActionExtractTo.visibility = if (isArchive || isInsideArchive) View.VISIBLE else View.GONE
        b.rowActionCompressZip.visibility = if (!isInsideArchive && hasSource) View.VISIBLE else View.GONE
        b.rowActionCopy.visibility = if (hasSource || isInsideArchive) View.VISIBLE else View.GONE
        b.rowActionMove.visibility = if (canMove) View.VISIBLE else View.GONE
        b.rowActionRename.visibility = if (isInsideArchive) View.GONE else View.VISIBLE
        b.rowActionFavorite.visibility = if (isInsideArchive) View.GONE else View.VISIBLE
        b.rowActionRemoveRecent.visibility =
            if (!isInsideArchive && viewModel.uiState.value.activeTab == BrowserTab.RECENT) View.VISIBLE else View.GONE
        b.rowActionDelete.visibility = if (isInsideArchive) View.GONE else View.VISIBLE
        b.rowActionSelectMultiple.visibility =
            if (viewModel.uiState.value.activeTab == BrowserTab.FILES) View.VISIBLE else View.GONE

        b.rowActionOpen.setOnClickListener {
            sheet.dismiss()
            viewModel.openEntry(entry)
        }
        b.rowActionOpenWith.setOnClickListener {
            sheet.dismiss()
            showOpenWithSheet(entry)
        }
        b.rowActionShare.setOnClickListener {
            sheet.dismiss()
            shareEntries(listOf(entry))
        }
        b.rowActionExtractHere.setOnClickListener {
            sheet.dismiss()
            if (isInsideArchive) {
                extractArchiveSubEntriesHere(listOf(entry))
            } else {
                extractHere(entry)
            }
        }
        b.rowActionExtractTo.setOnClickListener {
            sheet.dismiss()
            if (isInsideArchive) {
                showExtractArchiveSelectionDialog(listOf(entry))
            } else {
                showExtractDestinationDialog(entry)
            }
        }
        b.rowActionCompressZip.setOnClickListener {
            sheet.dismiss()
            showCompressZipDialog(listOf(entry))
        }
        b.rowActionCopy.setOnClickListener {
            sheet.dismiss()
            viewModel.startCopy(listOf(entry))
        }
        b.rowActionMove.setOnClickListener {
            sheet.dismiss()
            viewModel.startMove(listOf(entry))
        }
        b.rowActionRename.setOnClickListener {
            sheet.dismiss()
            onRenameRequest(entry)
        }
        b.rowActionFavorite.setOnClickListener {
            sheet.dismiss()
            viewModel.toggleFavorite(entry)
        }
        b.rowActionRemoveRecent.setOnClickListener {
            sheet.dismiss()
            viewModel.removeRecentFile(entry)
            onShowMessage(activity.getString(R.string.msg_removed_recent))
        }
        b.rowActionSelectMultiple.setOnClickListener {
            sheet.dismiss()
            viewModel.enterSelectionMode(entry)
        }
        b.rowActionProperties.setOnClickListener {
            sheet.dismiss()
            showFilePropertiesSheet(entry)
        }
        b.rowActionDelete.setOnClickListener {
            sheet.dismiss()
            onDeleteRequest(listOf(entry))
        }

        sheet.setContentView(b.root)
        sheet.show()
    }

    fun showOpenWithSheet(entry: FileEntry) {
        if (entry.isInsideArchive) {
            activity.lifecycleScope.launch {
                val mat = viewModel.storageRepository.materializeToCacheFile(entry, "openwith_")
                mat.onSuccess { cachedFile ->
                    val uri = runCatching {
                        ExternalAppHelper.getShareableUriForFile(activity, cachedFile)
                    }.getOrNull()
                    if (uri == null) {
                        onShowMessage("File cannot be accessed.")
                    } else {
                        presentOpenWithDialog(entry, uri)
                    }
                }.onFailure { err ->
                    when (err) {
                        is ArchivePasswordRequiredException ->
                            showArchivePasswordForOpenDialog(entry, showError = false)
                        is ArchiveIncorrectPasswordException ->
                            showArchivePasswordForOpenDialog(entry, showError = true)
                        else -> onShowMessage(err.message ?: "File cannot be accessed.")
                    }
                }
            }
            return
        }

        val uri = ExternalAppHelper.getShareableUri(activity, entry)
        if (uri == null) {
            onShowMessage("File cannot be accessed.")
            return
        }
        presentOpenWithDialog(entry, uri)
    }

    private fun presentOpenWithDialog(entry: FileEntry, uri: Uri) {
        val mime = ExternalAppHelper.getAccurateMimeType(entry.name, entry.mimeType)
        val includeSelf = ExternalAppHelper.getFileCategory(entry) == FileCategory.TEXT_OR_CODE
        val apps = ExternalAppHelper.queryCompatibleApps(activity, uri, mime, includeSelf = includeSelf)

        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetOpenWithBinding.inflate(LayoutInflater.from(activity))
        b.textOpenWithSubtitle.text = "${entry.name}  •  $mime"

        if (apps.isEmpty()) {
            b.recyclerCompatibleApps.visibility = View.GONE
            b.textNoCompatibleApps.visibility = View.VISIBLE
            b.btnSystemChooser.setText(R.string.open_with_try_any)
        } else {
            b.recyclerCompatibleApps.visibility = View.VISIBLE
            b.textNoCompatibleApps.visibility = View.GONE
            b.recyclerCompatibleApps.layoutManager = LinearLayoutManager(activity)
            b.recyclerCompatibleApps.addItemDecoration(
                DividerItemDecoration(activity, LinearLayoutManager.VERTICAL)
            )
            b.recyclerCompatibleApps.adapter = CompatibleAppsAdapter(apps) { chosenApp ->
                sheet.dismiss()
                if (chosenApp.packageName == activity.packageName) {
                    viewModel.openEntry(entry)
                } else {
                    val res = ExternalAppHelper.openWithSpecificApp(activity, uri, chosenApp)
                    if (res is ExternalOpenResult.Error) onShowMessage(res.message)
                }
            }
        }

        b.btnSystemChooser.setOnClickListener {
            sheet.dismiss()
            val launchMime = if (apps.isEmpty()) "*/*" else mime
            when (val res = ExternalAppHelper.openWithSystemChooser(
                activity,
                uri,
                launchMime,
                activity.getString(R.string.open_with_title)
            )) {
                is ExternalOpenResult.Launched -> Unit
                is ExternalOpenResult.NoCompatibleApp -> onShowMessage(res.message)
                is ExternalOpenResult.Error -> onShowMessage(res.message)
            }
        }

        sheet.setContentView(b.root)
        sheet.show()
    }

    fun showFilePropertiesSheet(entry: FileEntry) {
        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetFileInfoBinding.inflate(LayoutInflater.from(activity))
        b.textFileInfoBody.text = "Loading properties…"
        sheet.setContentView(b.root)
        sheet.show()

        activity.lifecycleScope.launch {
            val props = viewModel.loadDetailedProperties(entry)
            val sizeText = if (props.isDirectory) {
                "${FormatUtils.formatFileSizeDetailed(props.sizeBytes)} (${props.folderItemCount} items)"
            } else {
                FormatUtils.formatFileSizeDetailed(props.sizeBytes)
            }
            val createdText = if (props.createdMillis > 0L) {
                FormatUtils.formatDateWithSeconds(props.createdMillis)
            } else {
                "Not tracked by filesystem"
            }
            val modifiedText = FormatUtils.formatDateWithSeconds(props.modifiedMillis)
            val accessText = activity.getString(
                if (props.isWritable) R.string.access_read_write else R.string.access_read_only
            )

            b.textFileInfoBody.text = buildString {
                appendLine("${activity.getString(R.string.info_name)}: ${props.name}")
                appendLine("${activity.getString(R.string.info_type)}: ${props.fileType}")
                appendLine("${activity.getString(R.string.info_size)}: $sizeText")
                appendLine("${activity.getString(R.string.info_created)}: $createdText")
                appendLine("${activity.getString(R.string.info_modified)}: $modifiedText")
                appendLine("${activity.getString(R.string.info_mime)}: ${props.mimeType}")
                appendLine("${activity.getString(R.string.info_access)}: $accessText")
                append("${activity.getString(R.string.info_location)}:\n${props.location}")
            }
        }
    }

    fun showArchiveManagerSheet(entry: FileEntry) {
        activity.lifecycleScope.launch {
            val fileResult = viewModel.storageRepository.materializeToCacheFile(entry, "arch_")
            fileResult.onFailure {
                onShowMessage(it.message ?: "Unable to read archive")
            }.onSuccess { archiveFile ->
                val summaryResult = ArchiveManager.inspectArchive(archiveFile, entry.name)
                summaryResult.onFailure { err ->
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.archive_inspect_title)
                        .setMessage(err.message ?: "Unable to open archive.")
                        .setPositiveButton(R.string.action_open_with) { _, _ -> showOpenWithSheet(entry) }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
                }.onSuccess { summary ->
                    val message = buildString {
                        appendLine("${summary.formatLabel}  •  ${FormatUtils.formatFileSize(entry.sizeBytes)}")
                        if (summary.entryCount > 0) {
                            appendLine(
                                activity.getString(
                                    R.string.archive_entries_summary,
                                    summary.entryCount,
                                    FormatUtils.formatFileSize(summary.uncompressedBytes)
                                )
                            )
                        }
                        if (summary.note != null) {
                            appendLine()
                            appendLine(summary.note)
                        }
                        if (summary.sampleEntries.isNotEmpty()) {
                            appendLine()
                            appendLine("Contents:")
                            summary.sampleEntries.forEach { appendLine("• $it") }
                            if (summary.entryCount > summary.sampleEntries.size) {
                                append("… and ${summary.entryCount - summary.sampleEntries.size} more")
                            }
                        }
                    }
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(entry.name)
                        .setMessage(message.trim())
                        .setPositiveButton(R.string.btn_extract) { _, _ ->
                            showExtractDestinationDialog(entry)
                        }
                        .setNegativeButton(R.string.action_open_with) { _, _ ->
                            showOpenWithSheet(entry)
                        }
                        .show()
                }
            }
        }
    }

    fun showCompressZipDialog(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val usable = entries.filter { it.localPath != null || it.contentUri != null }
        if (usable.isEmpty()) {
            onShowMessage("No valid files or folders selected for compression.")
            return
        }

        val currentLoc = viewModel.uiState.value.currentLocation
        val initialLocation: BrowserLocation = when {
            currentLoc is BrowserLocation.SafDirectory -> currentLoc
            currentLoc is BrowserLocation.LocalDirectory -> currentLoc
            usable.first().localPath != null -> {
                val parentPath = File(usable.first().localPath!!).parent
                    ?: viewModel.storageRepository.getInternalStorageRoot().rootPath
                viewModel.storageRepository.getInternalStorageRoot().copy(path = parentPath)
            }
            else -> {
                val sdCard = viewModel.uiState.value.sdCardInfo
                sdCard?.takeIf { it.hasSafAccess }?.let {
                    viewModel.storageRepository.createSdCardRootLocation(it)
                } ?: viewModel.storageRepository.getInternalStorageRoot()
            }
        }

        var chosenTarget: ExtractTarget = when (initialLocation) {
            is BrowserLocation.SafDirectory -> ExtractTarget.Saf(initialLocation)
            is BrowserLocation.LocalDirectory -> ExtractTarget.Local(File(initialLocation.path))
            is BrowserLocation.ArchiveDirectory -> ExtractTarget.Local(
                File(viewModel.storageRepository.getInternalStorageRoot().rootPath)
            )
        }

        val firstItemName = usable.first().name
        val defaultBase = if (usable.size == 1) {
            firstItemName.substringBeforeLast('.', firstItemName).ifBlank { firstItemName }
        } else {
            "Archive"
        }

        val dialogBinding = DialogCompressZipBinding.inflate(LayoutInflater.from(activity))
        dialogBinding.editZipName.setText("$defaultBase.zip")
        dialogBinding.editZipName.selectAll()
        dialogBinding.textCompressDestination.text = chosenTarget.displayPath
        dialogBinding.checkboxDeleteSources.isChecked = false

        dialogBinding.btnChangeCompressDest.setOnClickListener {
            showFolderPickerDialog(chosenTarget, R.string.btn_ok) { picked ->
                chosenTarget = picked
                dialogBinding.textCompressDestination.text = picked.displayPath
            }
        }

        val formats = ArchiveCreateFormat.values()
        var currentFormat = ArchiveCreateFormat.ZIP
        val formatLabels = formats.map { "${it.label} (.${it.extension})" }
        val formatAdapter = ArrayAdapter(
            activity,
            android.R.layout.simple_dropdown_item_1line,
            formatLabels
        )
        dialogBinding.dropdownArchiveFormat.setAdapter(formatAdapter)
        dialogBinding.dropdownArchiveFormat.setText(formatLabels.first(), false)

        fun selectedFormat(): ArchiveCreateFormat = currentFormat

        fun selectedLevel(): ArchiveCompressionLevel {
            return when (dialogBinding.chipGroupCompressionLevel.checkedChipId) {
                R.id.chip_level_fastest -> ArchiveCompressionLevel.FASTEST
                R.id.chip_level_fast -> ArchiveCompressionLevel.FAST
                R.id.chip_level_maximum -> ArchiveCompressionLevel.MAXIMUM
                R.id.chip_level_ultra -> ArchiveCompressionLevel.ULTRA
                else -> ArchiveCompressionLevel.NORMAL
            }
        }

        fun syncPasswordUi(format: ArchiveCreateFormat) {
            val supported = format.supportsPasswordEncryption
            dialogBinding.switchZipPassword.isEnabled = supported
            dialogBinding.switchZipPassword.alpha = if (supported) 1f else 0.5f
            if (!supported) {
                dialogBinding.switchZipPassword.isChecked = false
                dialogBinding.editZipPassword.text = null
                dialogBinding.editZipConfirmPassword.text = null
                dialogBinding.tilZipPassword.error = null
                dialogBinding.tilZipConfirmPassword.error = null
                dialogBinding.layoutZipPasswords.visibility = View.GONE
                dialogBinding.textPasswordFormatNote.setText(R.string.compress_password_unsupported_note)
                dialogBinding.textPasswordFormatNote.visibility = View.VISIBLE
            } else {
                dialogBinding.textPasswordFormatNote.setText(R.string.compress_password_zip_only_note)
                dialogBinding.textPasswordFormatNote.visibility = View.VISIBLE
                dialogBinding.layoutZipPasswords.visibility =
                    if (dialogBinding.switchZipPassword.isChecked) View.VISIBLE else View.GONE
            }
        }

        dialogBinding.dropdownArchiveFormat.setOnItemClickListener { _, _, position, _ ->
            val fmt = formats.getOrElse(position) { ArchiveCreateFormat.ZIP }
            currentFormat = fmt
            val currentName = dialogBinding.editZipName.text?.toString()?.trim().orEmpty()
            val stripped = stripArchiveExtension(currentName.ifBlank { defaultBase })
            dialogBinding.editZipName.setText("$stripped.${fmt.extension}")
            dialogBinding.editZipName.setSelection(stripped.length)
            syncPasswordUi(fmt)
        }

        dialogBinding.switchZipPassword.setOnCheckedChangeListener { _, checked ->
            val fmt = selectedFormat()
            if (checked && !fmt.supportsPasswordEncryption) {
                dialogBinding.switchZipPassword.isChecked = false
                return@setOnCheckedChangeListener
            }
            dialogBinding.layoutZipPasswords.visibility = if (checked) View.VISIBLE else View.GONE
            dialogBinding.tilZipPassword.error = null
            dialogBinding.tilZipConfirmPassword.error = null
        }

        syncPasswordUi(ArchiveCreateFormat.ZIP)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dialog_compress_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_compress, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialogBinding.tilZipName.error = null
            dialogBinding.tilZipPassword.error = null
            dialogBinding.tilZipConfirmPassword.error = null

            val fmt = selectedFormat()
            val level = selectedLevel()
            var archiveName = dialogBinding.editZipName.text?.toString()?.trim().orEmpty()
            if (archiveName.isEmpty() || archiveName.contains('/') || archiveName.contains('\\')) {
                dialogBinding.tilZipName.error = activity.getString(R.string.msg_invalid_name)
                return@setOnClickListener
            }
            val expectedSuffix = ".${fmt.extension}"
            if (!archiveName.lowercase(Locale.US).endsWith(expectedSuffix)) {
                archiveName = "$archiveName$expectedSuffix"
            }

            var passwordToUse: String? = null
            if (fmt.supportsPasswordEncryption && dialogBinding.switchZipPassword.isChecked) {
                val pwd = dialogBinding.editZipPassword.text?.toString().orEmpty()
                val confirm = dialogBinding.editZipConfirmPassword.text?.toString().orEmpty()
                if (pwd.isEmpty()) {
                    dialogBinding.tilZipPassword.error = activity.getString(R.string.error_password_empty)
                    return@setOnClickListener
                }
                if (pwd != confirm) {
                    dialogBinding.tilZipConfirmPassword.error = activity.getString(R.string.error_password_mismatch)
                    return@setOnClickListener
                }
                passwordToUse = pwd
            }

            val destLocation: BrowserLocation = when (val t = chosenTarget) {
                is ExtractTarget.Local -> viewModel.storageRepository.getInternalStorageRoot().copy(path = t.dir.absolutePath)
                is ExtractTarget.Saf -> t.location
            }
            val deleteSources = dialogBinding.checkboxDeleteSources.isChecked

            if (deleteSources) {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.compress_delete_confirm_title)
                    .setMessage(R.string.compress_delete_confirm_message)
                    .setPositiveButton(R.string.btn_compress) { _, _ ->
                        dialog.dismiss()
                        runCompressionWithProgress(
                            entries = usable,
                            destLocation = destLocation,
                            archiveName = archiveName,
                            format = fmt,
                            level = level,
                            password = passwordToUse,
                            deleteSourcesAfterSuccess = true
                        )
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            } else {
                dialog.dismiss()
                runCompressionWithProgress(
                    entries = usable,
                    destLocation = destLocation,
                    archiveName = archiveName,
                    format = fmt,
                    level = level,
                    password = passwordToUse,
                    deleteSourcesAfterSuccess = false
                )
            }
        }
    }

    private fun runCompressionWithProgress(
        entries: List<FileEntry>,
        destLocation: BrowserLocation,
        archiveName: String,
        format: ArchiveCreateFormat,
        level: ArchiveCompressionLevel,
        password: String?,
        deleteSourcesAfterSuccess: Boolean
    ) {
        val progressBinding = DialogArchiveProgressBinding.inflate(LayoutInflater.from(activity))
        progressBinding.textArchiveProgressTitle.setText(R.string.archive_progress_compressing)
        progressBinding.progressArchiveBar.progress = 0
        progressBinding.textArchivePercent.text = "0%"
        progressBinding.textArchiveCurrentItem.text = archiveName

        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(progressBinding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                job?.cancel()
            }
            .create()
        dialog.show()

        job = activity.lifecycleScope.launch {
            val hasSafSource = entries.any { it.localPath == null }
            val stagingDir = File(activity.cacheDir, "compress_stage_${System.currentTimeMillis()}")
            var tempOutArchive: File? = null

            try {
                val sourceFiles: List<File> = if (hasSafSource) {
                    progressBinding.textArchiveCurrentItem.text = "Reading SD Card files…"
                    val stagedRes = viewModel.storageRepository.stageEntriesForCompression(entries, stagingDir)
                    stagedRes.getOrElse { err ->
                        dialog.dismiss()
                        viewModel.exitSelectionMode()
                        if (err is CancellationException) {
                            onShowMessage("Compression cancelled")
                        } else {
                            onShowMessage(err.message ?: "Unable to read files for compression")
                        }
                        return@launch
                    }
                } else {
                    entries.mapNotNull { it.localPath?.let(::File) }.filter { it.exists() }
                }

                if (sourceFiles.isEmpty()) {
                    dialog.dismiss()
                    viewModel.exitSelectionMode()
                    onShowMessage("Source files are unavailable")
                    return@launch
                }

                val targetOutputFile: File = when (destLocation) {
                    is BrowserLocation.LocalDirectory -> {
                        resolveUniqueArchiveOutput(File(destLocation.path), archiveName, format)
                    }
                    is BrowserLocation.SafDirectory -> {
                        File(activity.cacheDir, "temp_out_${System.currentTimeMillis()}.${format.extension}").also {
                            tempOutArchive = it
                        }
                    }
                    is BrowserLocation.ArchiveDirectory -> {
                        throw IllegalStateException("Navigate to a storage folder to create an archive.")
                    }
                }

                val isSafDest = destLocation is BrowserLocation.SafDirectory
                val compressResult = ArchiveManager.compressArchive(
                    sources = sourceFiles,
                    outputFile = targetOutputFile,
                    format = format,
                    password = password,
                    level = level
                ) { progress ->
                    val scaledPct = if (isSafDest) (progress.percent * 80) / 100 else (progress.percent * 90) / 100
                    activity.runOnUiThread {
                        progressBinding.progressArchiveBar.progress = scaledPct
                        progressBinding.textArchivePercent.text = "$scaledPct%"
                        progressBinding.textArchiveCurrentItem.text = progress.currentItem
                    }
                }

                if (compressResult.isFailure) {
                    val err = compressResult.exceptionOrNull()
                    dialog.dismiss()
                    viewModel.exitSelectionMode()
                    if (err is CancellationException) {
                        onShowMessage("Compression cancelled — original files kept")
                    } else {
                        onShowMessage(err?.message ?: "Compression failed")
                    }
                    return@launch
                }

                val createdLocalFile = compressResult.getOrThrow()

                activity.runOnUiThread {
                    val verifyPct = if (isSafDest) 85 else 93
                    progressBinding.progressArchiveBar.progress = verifyPct
                    progressBinding.textArchivePercent.text = "$verifyPct%"
                    progressBinding.textArchiveCurrentItem.setText(R.string.archive_verifying_integrity)
                }

                val verifyResult = ArchiveManager.verifyArchiveIntegrity(
                    archiveFile = createdLocalFile,
                    displayName = createdLocalFile.name,
                    password = password
                )
                if (verifyResult.isFailure) {
                    val err = verifyResult.exceptionOrNull()
                    if (destLocation is BrowserLocation.LocalDirectory) {
                        runCatching { createdLocalFile.delete() }
                    }
                    dialog.dismiss()
                    viewModel.exitSelectionMode()
                    onShowMessage(
                        if (err is CancellationException) {
                            "Compression cancelled — original files kept"
                        } else {
                            "Archive verification failed: ${err?.message ?: "unknown error"}. Original files were NOT deleted."
                        }
                    )
                    return@launch
                }

                var finalCreatedName = createdLocalFile.name
                var finalCreatedBytes = createdLocalFile.length()

                if (destLocation is BrowserLocation.SafDirectory) {
                    activity.runOnUiThread {
                        progressBinding.progressArchiveBar.progress = 92
                        progressBinding.textArchivePercent.text = "92%"
                        progressBinding.textArchiveCurrentItem.text = "Saving to ${destLocation.rootLabel}…"
                    }
                    val writeRes = viewModel.storageRepository.writeArchiveFileToSaf(
                        archiveFile = createdLocalFile,
                        destSaf = destLocation,
                        requestedName = archiveName
                    )
                    if (writeRes.isFailure) {
                        dialog.dismiss()
                        viewModel.exitSelectionMode()
                        val err = writeRes.exceptionOrNull()
                        onShowMessage(err?.message ?: "Failed to save archive to SD Card. Original files were kept.")
                        return@launch
                    }
                    val createdSaf = writeRes.getOrThrow()
                    finalCreatedName = createdSaf.name
                    finalCreatedBytes = createdSaf.sizeBytes
                }

                var deletedSourceCount = 0
                if (deleteSourcesAfterSuccess) {
                    activity.runOnUiThread {
                        progressBinding.progressArchiveBar.progress = 97
                        progressBinding.textArchivePercent.text = "97%"
                        progressBinding.textArchiveCurrentItem.setText(R.string.archive_deleting_sources)
                    }
                    val createdCanonical = runCatching { createdLocalFile.canonicalPath }.getOrNull()
                    for (sourceEntry in entries) {
                        val srcCanonical = sourceEntry.localPath?.let { runCatching { File(it).canonicalPath }.getOrNull() }
                        if (createdCanonical != null && srcCanonical == createdCanonical) continue
                        if (viewModel.storageRepository.deleteEntry(sourceEntry).isSuccess) {
                            deletedSourceCount++
                        }
                    }
                }

                dialog.dismiss()
                viewModel.exitSelectionMode()
                viewModel.refreshCurrentDirectory()
                val lockLabel = if (!password.isNullOrEmpty() && format.supportsPasswordEncryption) {
                    " (Password Protected)"
                } else {
                    ""
                }
                val deletedLabel = if (deleteSourcesAfterSuccess) {
                    " • Deleted $deletedSourceCount source(s)"
                } else {
                    ""
                }
                onShowMessage(
                    "Created $finalCreatedName$lockLabel (${FormatUtils.formatFileSize(finalCreatedBytes)})$deletedLabel"
                )
            } finally {
                runCatching { stagingDir.deleteRecursively() }
                runCatching { tempOutArchive?.delete() }
            }
        }
    }

    private fun resolveDefaultParentTarget(entry: FileEntry): ExtractTarget {
        val localPath = entry.localPath
        if (localPath != null) {
            val filesDirPath = activity.filesDir.absolutePath
            val cacheDirPath = activity.cacheDir.absolutePath
            val isInternalSandboxFile =
                localPath.startsWith(filesDirPath) || localPath.startsWith(cacheDirPath)
            if (!isInternalSandboxFile) {
                val parent = File(localPath).parentFile
                    ?: File(viewModel.storageRepository.getInternalStorageRoot().rootPath)
                return ExtractTarget.Local(parent)
            }
        }
        val current = viewModel.uiState.value.currentLocation
        if (current is BrowserLocation.SafDirectory) {
            return ExtractTarget.Saf(current)
        }
        if (current is BrowserLocation.ArchiveDirectory) {
            when (val parentLoc = current.parentLocation) {
                is BrowserLocation.LocalDirectory -> return ExtractTarget.Local(File(parentLoc.path))
                is BrowserLocation.SafDirectory -> return ExtractTarget.Saf(parentLoc)
                is BrowserLocation.ArchiveDirectory -> Unit
            }
        }
        val sdCard = viewModel.uiState.value.sdCardInfo
        if (sdCard?.hasSafAccess == true &&
            entry.parentTreeUri?.toString() == sdCard.treeUriString
        ) {
            viewModel.storageRepository.createSdCardRootLocation(sdCard)?.let {
                return ExtractTarget.Saf(it)
            }
        }
        return ExtractTarget.Local(File(viewModel.storageRepository.getInternalStorageRoot().rootPath))
    }

    private fun extractHere(entry: FileEntry) {
        val parentTarget = resolveDefaultParentTarget(entry)
        runExtractionWithProgress(entry, parentTarget)
    }

    fun showExtractDestinationDialog(entry: FileEntry) {
        val parentTarget = resolveDefaultParentTarget(entry)
        val b = DialogExtractDestinationBinding.inflate(LayoutInflater.from(activity))
        b.textExtractArchiveName.text = entry.name
        b.textExtractCurrentDir.text = parentTarget.displayPath

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_destination_title)
            .setView(b.root)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        b.optionExtractHere.setOnClickListener {
            dialog.dismiss()
            runExtractionWithProgress(entry, parentTarget)
        }

        b.optionExtractNewFolder.setOnClickListener {
            dialog.dismiss()
            promptNewExtractionFolder(entry, parentTarget)
        }

        b.optionExtractExistingFolder.setOnClickListener {
            dialog.dismiss()
            promptExistingSubfolder(entry, parentTarget)
        }

        b.optionExtractCustomLocation.setOnClickListener {
            dialog.dismiss()
            showFolderPickerDialog(parentTarget) { chosenTarget ->
                runExtractionWithProgress(entry, chosenTarget)
            }
        }

        dialog.show()
    }

    private fun promptNewExtractionFolder(entry: FileEntry, parentTarget: ExtractTarget) {
        val inputBinding = DialogTextInputBinding.inflate(LayoutInflater.from(activity))
        val suggested = stripArchiveExtension(entry.name)
        inputBinding.textInputLayout.hint = activity.getString(R.string.dialog_new_folder_hint)
        inputBinding.editDialogInput.setText(suggested)
        inputBinding.editDialogInput.selectAll()

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_new_folder_dialog_title)
            .setView(inputBinding.root)
            .setPositiveButton(R.string.btn_extract) { _, _ ->
                val name = inputBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty() || name.contains('/') || name.contains('\\')) {
                    onShowMessage(activity.getString(R.string.msg_invalid_name))
                } else {
                    when (parentTarget) {
                        is ExtractTarget.Local -> {
                            val destDir = File(parentTarget.dir, name)
                            if (!destDir.exists() && !destDir.mkdirs()) {
                                onShowMessage("Could not create folder \"$name\"")
                            } else {
                                runExtractionWithProgress(entry, ExtractTarget.Local(destDir))
                            }
                        }
                        is ExtractTarget.Saf -> {
                            activity.lifecycleScope.launch {
                                viewModel.storageRepository.createFolder(parentTarget.location, name)
                                    .onSuccess { createdDir ->
                                        val childUri = createdDir.contentUri?.toString() ?: return@onSuccess
                                        val nextLoc = parentTarget.location.copy(
                                            uriString = childUri,
                                            folderName = createdDir.name,
                                            pathSegments = parentTarget.location.pathSegments + createdDir.name,
                                            parentUriStack = parentTarget.location.parentUriStack +
                                                (parentTarget.location.uriString to parentTarget.location.folderName)
                                        )
                                        runExtractionWithProgress(entry, ExtractTarget.Saf(nextLoc))
                                    }
                                    .onFailure { err ->
                                        onShowMessage(err.message ?: "Could not create folder \"$name\"")
                                    }
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun promptExistingSubfolder(entry: FileEntry, parentTarget: ExtractTarget) {
        when (parentTarget) {
            is ExtractTarget.Local -> {
                val subfolders = parentTarget.dir.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith(".") }
                    ?.sortedBy { it.name.lowercase(Locale.US) }
                    .orEmpty()

                if (subfolders.isEmpty()) {
                    showNoSubfoldersDialog(entry, parentTarget)
                    return
                }
                val names = subfolders.map { it.name }.toTypedArray()
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.extract_existing_folder_dialog_title)
                    .setItems(names) { _, which ->
                        runExtractionWithProgress(entry, ExtractTarget.Local(subfolders[which]))
                    }
                    .setNeutralButton(R.string.extract_opt_custom_location) { _, _ ->
                        showFolderPickerDialog(parentTarget) { chosenTarget ->
                            runExtractionWithProgress(entry, chosenTarget)
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }

            is ExtractTarget.Saf -> {
                activity.lifecycleScope.launch {
                    val childrenRes = viewModel.storageRepository.listDirectory(parentTarget.location)
                    val subfolders = childrenRes.getOrDefault(emptyList())
                        .filter { it.isDirectory && !it.name.startsWith(".") && it.contentUri != null }
                        .sortedBy { it.name.lowercase(Locale.US) }

                    if (subfolders.isEmpty()) {
                        showNoSubfoldersDialog(entry, parentTarget)
                        return@launch
                    }
                    val names = subfolders.map { it.name }.toTypedArray()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.extract_existing_folder_dialog_title)
                        .setItems(names) { _, which ->
                            val chosen = subfolders[which]
                            val nextLoc = parentTarget.location.copy(
                                uriString = chosen.contentUri.toString(),
                                folderName = chosen.name,
                                pathSegments = parentTarget.location.pathSegments + chosen.name,
                                parentUriStack = parentTarget.location.parentUriStack +
                                    (parentTarget.location.uriString to parentTarget.location.folderName)
                            )
                            runExtractionWithProgress(entry, ExtractTarget.Saf(nextLoc))
                        }
                        .setNeutralButton(R.string.extract_opt_custom_location) { _, _ ->
                            showFolderPickerDialog(parentTarget) { chosenTarget ->
                                runExtractionWithProgress(entry, chosenTarget)
                            }
                        }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
                }
            }
        }
    }

    private fun showNoSubfoldersDialog(entry: FileEntry, parentTarget: ExtractTarget) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_existing_folder_dialog_title)
            .setMessage(R.string.extract_no_existing_folders)
            .setPositiveButton(R.string.extract_opt_custom_location) { _, _ ->
                showFolderPickerDialog(parentTarget) { chosenTarget ->
                    runExtractionWithProgress(entry, chosenTarget)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showArchivePasswordDialog(
        entry: FileEntry,
        destTarget: ExtractTarget,
        showError: Boolean
    ) {
        val pwdBinding = DialogArchivePasswordBinding.inflate(LayoutInflater.from(activity))
        if (showError) {
            pwdBinding.textPasswordError.visibility = View.VISIBLE
            pwdBinding.textPasswordError.setText(R.string.error_incorrect_password)
        } else {
            pwdBinding.textPasswordError.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_password_title)
            .setView(pwdBinding.root)
            .setPositiveButton(R.string.btn_extract, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            pwdBinding.tilExtractPassword.error = null
            val entered = pwdBinding.editExtractPassword.text?.toString().orEmpty()
            if (entered.isEmpty()) {
                pwdBinding.tilExtractPassword.error = activity.getString(R.string.error_password_empty)
                return@setOnClickListener
            }
            dialog.dismiss()
            runExtractionWithProgress(entry, destTarget, password = entered)
        }
    }

    private suspend fun promptDuplicateConflict(
        fileName: String,
        displayPath: String
    ): ConflictDecision = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val conflictBinding = DialogExtractConflictBinding.inflate(LayoutInflater.from(activity))
            conflictBinding.textConflictMessage.text = activity.getString(
                R.string.conflict_dialog_message,
                fileName
            )
            conflictBinding.textConflictPath.text = displayPath

            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.conflict_dialog_title)
                .setView(conflictBinding.root)
                .setCancelable(true)
                .create()

            fun finishWith(action: ConflictAction) {
                val applyAll = conflictBinding.checkboxConflictApplyAll.isChecked
                dialog.dismiss()
                if (cont.isActive) {
                    cont.resume(ConflictDecision(action = action, applyToAll = applyAll))
                }
            }

            conflictBinding.btnConflictReplace.setOnClickListener { finishWith(ConflictAction.REPLACE) }
            conflictBinding.btnConflictSkip.setOnClickListener { finishWith(ConflictAction.SKIP) }
            conflictBinding.btnConflictRename.setOnClickListener { finishWith(ConflictAction.RENAME) }

            dialog.setOnCancelListener {
                if (cont.isActive) {
                    cont.cancel(CancellationException("Extraction cancelled"))
                }
            }
            cont.invokeOnCancellation {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            }
            dialog.show()
        }
    }

    private fun runExtractionWithProgress(
        entry: FileEntry,
        destTarget: ExtractTarget,
        password: String? = null
    ) {
        val progressBinding = DialogArchiveProgressBinding.inflate(LayoutInflater.from(activity))
        progressBinding.textArchiveProgressTitle.setText(R.string.archive_progress_extracting)
        progressBinding.progressArchiveBar.progress = 0
        progressBinding.textArchivePercent.text = "0%"
        progressBinding.textArchiveCurrentItem.text = entry.name

        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(progressBinding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                job?.cancel()
            }
            .create()
        dialog.show()

        job = activity.lifecycleScope.launch {
            val tempResult = viewModel.storageRepository.materializeToCacheFile(entry, "extract_")
            val stagingDir = File(activity.cacheDir, "extract_stage_${System.currentTimeMillis()}")
            try {
                val archiveFile = tempResult.getOrElse { err ->
                    dialog.dismiss()
                    onShowMessage(err.message ?: "Unable to read archive")
                    return@launch
                }

                when (destTarget) {
                    is ExtractTarget.Local -> {
                        val extractResult = ArchiveManager.extractArchive(
                            archiveFile = archiveFile,
                            displayName = entry.name,
                            destDir = destTarget.dir,
                            password = password,
                            onConflict = { existing, _ ->
                                promptDuplicateConflict(existing.name, existing.absolutePath)
                            },
                            onProgress = { progress ->
                                activity.runOnUiThread {
                                    progressBinding.progressArchiveBar.progress = progress.percent
                                    progressBinding.textArchivePercent.text = "${progress.percent}%"
                                    progressBinding.textArchiveCurrentItem.text = progress.currentItem
                                }
                            }
                        )
                        dialog.dismiss()
                        handleExtractionResult(extractResult, entry, destTarget)
                    }

                    is ExtractTarget.Saf -> {
                        stagingDir.mkdirs()
                        val extractStageResult = ArchiveManager.extractArchive(
                            archiveFile = archiveFile,
                            displayName = entry.name,
                            destDir = stagingDir,
                            password = password,
                            onConflict = { existing, _ ->
                                promptDuplicateConflict(existing.name, existing.name)
                            },
                            onProgress = { progress ->
                                val pct = (progress.percent * 65) / 100
                                activity.runOnUiThread {
                                    progressBinding.progressArchiveBar.progress = pct
                                    progressBinding.textArchivePercent.text = "$pct%"
                                    progressBinding.textArchiveCurrentItem.text = progress.currentItem
                                }
                            }
                        )
                        if (extractStageResult.isFailure) {
                            dialog.dismiss()
                            handleExtractionResult(extractStageResult, entry, destTarget)
                            return@launch
                        }

                        val safCopyResult = viewModel.storageRepository.copyExtractedTreeToSaf(
                            stagingRoot = stagingDir,
                            destSaf = destTarget.location,
                            onConflict = { existingName, pathLabel ->
                                promptDuplicateConflict(existingName, pathLabel)
                            },
                            onProgress = { itemName, written, total ->
                                val pct = 65 + ((written * 35) / total.coerceAtLeast(1))
                                activity.runOnUiThread {
                                    progressBinding.progressArchiveBar.progress = pct.coerceIn(65, 100)
                                    progressBinding.textArchivePercent.text = "${pct.coerceIn(65, 100)}%"
                                    progressBinding.textArchiveCurrentItem.text = itemName
                                }
                            }
                        )
                        dialog.dismiss()
                        handleExtractionResult(safCopyResult, entry, destTarget)
                    }
                }
            } finally {
                runCatching { stagingDir.deleteRecursively() }
            }
        }
    }

    private fun handleExtractionResult(
        result: Result<Int>,
        entry: FileEntry,
        destTarget: ExtractTarget
    ) {
        result.onSuccess { count ->
            viewModel.refreshCurrentDirectory()
            onShowMessage("Extracted $count file(s) to ${destTarget.folderLabel}")
        }.onFailure { err ->
            when (err) {
                is CancellationException -> onShowMessage("Extraction cancelled")
                is ArchivePasswordRequiredException ->
                    showArchivePasswordDialog(entry, destTarget, showError = false)
                is ArchiveIncorrectPasswordException ->
                    showArchivePasswordDialog(entry, destTarget, showError = true)
                else -> onShowMessage(err.message ?: "Extraction failed")
            }
        }
    }

    private fun resolveArchiveSelectionStartTarget(): ExtractTarget {
        val loc = viewModel.uiState.value.currentLocation
        if (loc is BrowserLocation.ArchiveDirectory) {
            return resolveDefaultParentTarget(loc.archiveEntry)
        }
        return ExtractTarget.Local(File(viewModel.storageRepository.getInternalStorageRoot().rootPath))
    }

    fun extractArchiveSubEntriesHere(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val target = resolveArchiveSelectionStartTarget()
        runSubEntryExtractionWithProgress(entries, target)
    }

    fun showExtractArchiveSelectionDialog(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val startTarget = resolveArchiveSelectionStartTarget()
        showFolderPickerDialog(
            startTarget = startTarget,
            positiveButtonTextRes = R.string.btn_extract_here_dest
        ) { chosen ->
            runSubEntryExtractionWithProgress(entries, chosen)
        }
    }

    private fun showSubEntryPasswordDialog(
        entries: List<FileEntry>,
        destTarget: ExtractTarget,
        showError: Boolean
    ) {
        val pwdBinding = DialogArchivePasswordBinding.inflate(LayoutInflater.from(activity))
        if (showError) {
            pwdBinding.textPasswordError.visibility = View.VISIBLE
            pwdBinding.textPasswordError.setText(R.string.error_incorrect_password)
        } else {
            pwdBinding.textPasswordError.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_password_title)
            .setView(pwdBinding.root)
            .setPositiveButton(R.string.btn_extract, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            pwdBinding.tilExtractPassword.error = null
            val entered = pwdBinding.editExtractPassword.text?.toString().orEmpty()
            if (entered.isEmpty()) {
                pwdBinding.tilExtractPassword.error = activity.getString(R.string.error_password_empty)
                return@setOnClickListener
            }
            dialog.dismiss()
            runSubEntryExtractionWithProgress(entries, destTarget, password = entered)
        }
    }

    private fun runSubEntryExtractionWithProgress(
        entries: List<FileEntry>,
        destTarget: ExtractTarget,
        password: String? = null
    ) {
        val first = entries.firstOrNull() ?: return
        val archivePath = first.archivePath ?: return
        val archiveFile = File(archivePath)
        if (!archiveFile.exists()) {
            onShowMessage("Archive file is no longer available")
            return
        }
        val displayName = first.archiveDisplayName ?: archiveFile.name
        val selectedPaths = entries.mapNotNull { entry ->
            entry.archiveEntryPath?.let { it to entry.isDirectory }
        }
        if (selectedPaths.isEmpty()) return

        val effectivePassword = password ?: first.archivePassword
        val currentArchiveLoc = viewModel.uiState.value.currentLocation as? BrowserLocation.ArchiveDirectory
        val baseInnerPath = currentArchiveLoc?.innerPath ?: ""

        val progressBinding = DialogArchiveProgressBinding.inflate(LayoutInflater.from(activity))
        progressBinding.textArchiveProgressTitle.setText(R.string.archive_progress_extracting)
        progressBinding.progressArchiveBar.progress = 0
        progressBinding.textArchivePercent.text = "0%"
        progressBinding.textArchiveCurrentItem.text = first.name

        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(progressBinding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                job?.cancel()
            }
            .create()
        dialog.show()

        job = activity.lifecycleScope.launch {
            val stagingDir = File(activity.cacheDir, "extract_sub_${System.currentTimeMillis()}")
            try {
                when (destTarget) {
                    is ExtractTarget.Local -> {
                        val res = ArchiveManager.extractSelectedArchiveEntries(
                            archiveFile = archiveFile,
                            displayName = displayName,
                            selectedPaths = selectedPaths,
                            baseInnerPath = baseInnerPath,
                            destDir = destTarget.dir,
                            password = effectivePassword,
                            onConflict = { existing, _ ->
                                promptDuplicateConflict(existing.name, existing.absolutePath)
                            },
                            onProgress = { progress ->
                                activity.runOnUiThread {
                                    progressBinding.progressArchiveBar.progress = progress.percent
                                    progressBinding.textArchivePercent.text = "${progress.percent}%"
                                    progressBinding.textArchiveCurrentItem.text = progress.currentItem
                                }
                            }
                        )
                        dialog.dismiss()
                        viewModel.exitSelectionMode()
                        res.onSuccess { count ->
                            onShowMessage("Extracted $count file(s) to ${destTarget.folderLabel}")
                        }.onFailure { err ->
                            when (err) {
                                is CancellationException -> onShowMessage("Extraction cancelled")
                                is ArchivePasswordRequiredException ->
                                    showSubEntryPasswordDialog(entries, destTarget, showError = false)
                                is ArchiveIncorrectPasswordException ->
                                    showSubEntryPasswordDialog(entries, destTarget, showError = true)
                                else -> onShowMessage(err.message ?: "Extraction failed")
                            }
                        }
                    }

                    is ExtractTarget.Saf -> {
                        stagingDir.mkdirs()
                        val stageRes = ArchiveManager.extractSelectedArchiveEntries(
                            archiveFile = archiveFile,
                            displayName = displayName,
                            selectedPaths = selectedPaths,
                            baseInnerPath = baseInnerPath,
                            destDir = stagingDir,
                            password = effectivePassword,
                            onConflict = { existing, _ ->
                                promptDuplicateConflict(existing.name, existing.name)
                            },
                            onProgress = { progress ->
                                val pct = (progress.percent * 65) / 100
                                activity.runOnUiThread {
                                    progressBinding.progressArchiveBar.progress = pct
                                    progressBinding.textArchivePercent.text = "$pct%"
                                    progressBinding.textArchiveCurrentItem.text = progress.currentItem
                                }
                            }
                        )
                        if (stageRes.isFailure) {
                            dialog.dismiss()
                            viewModel.exitSelectionMode()
                            val err = stageRes.exceptionOrNull()
                            when (err) {
                                is CancellationException -> onShowMessage("Extraction cancelled")
                                is ArchivePasswordRequiredException ->
                                    showSubEntryPasswordDialog(entries, destTarget, showError = false)
                                is ArchiveIncorrectPasswordException ->
                                    showSubEntryPasswordDialog(entries, destTarget, showError = true)
                                else -> onShowMessage(err?.message ?: "Extraction failed")
                            }
                            return@launch
                        }

                        val safCopyResult = viewModel.storageRepository.copyExtractedTreeToSaf(
                            stagingRoot = stagingDir,
                            destSaf = destTarget.location,
                            onConflict = { existingName, pathLabel ->
                                promptDuplicateConflict(existingName, pathLabel)
                            },
                            onProgress = { itemName, written, total ->
                                val pct = 65 + ((written * 35) / total.coerceAtLeast(1))
                                activity.runOnUiThread {
                                    progressBinding.progressArchiveBar.progress = pct.coerceIn(65, 100)
                                    progressBinding.textArchivePercent.text = "${pct.coerceIn(65, 100)}%"
                                    progressBinding.textArchiveCurrentItem.text = itemName
                                }
                            }
                        )
                        dialog.dismiss()
                        viewModel.exitSelectionMode()
                        safCopyResult.onSuccess { count ->
                            onShowMessage("Extracted $count file(s) to ${destTarget.folderLabel}")
                        }.onFailure { err ->
                            when (err) {
                                is CancellationException -> onShowMessage("Extraction cancelled")
                                else -> onShowMessage(err.message ?: "Extraction failed")
                            }
                        }
                    }
                }
            } finally {
                runCatching { stagingDir.deleteRecursively() }
            }
        }
    }

    fun pickDestinationFolderAndSaveIncoming(cachedEntries: List<FileEntry>) {
        if (cachedEntries.isEmpty()) return
        val currentLoc = viewModel.uiState.value.currentLocation
        val startTarget: ExtractTarget = when (currentLoc) {
            is BrowserLocation.SafDirectory -> ExtractTarget.Saf(currentLoc)
            is BrowserLocation.LocalDirectory -> ExtractTarget.Local(File(currentLoc.path))
            is BrowserLocation.ArchiveDirectory, null -> ExtractTarget.Local(
                File(viewModel.storageRepository.getInternalStorageRoot().rootPath)
            )
        }
        showFolderPickerDialog(
            startTarget = startTarget,
            positiveButtonTextRes = R.string.btn_save
        ) { target ->
            val destLocation: BrowserLocation = when (target) {
                is ExtractTarget.Local -> viewModel.storageRepository.getInternalStorageRoot()
                    .copy(path = target.dir.absolutePath)
                is ExtractTarget.Saf -> target.location
            }
            activity.lifecycleScope.launch {
                var savedCount = 0
                var lastSavedName = ""
                var lastError: String? = null
                for (item in cachedEntries) {
                    val srcFile = item.localPath?.let(::File) ?: continue
                    viewModel.storageRepository.saveCachedFileToLocation(
                        sourceFile = srcFile,
                        displayName = item.name,
                        destinationLocation = destLocation
                    ).onSuccess { saved ->
                        savedCount++
                        lastSavedName = saved.name
                    }.onFailure { err ->
                        lastError = err.message
                    }
                }
                viewModel.refreshCurrentDirectory()
                if (savedCount == 1) {
                    onShowMessage(activity.getString(R.string.shared_saved_message, lastSavedName))
                } else if (savedCount > 1) {
                    onShowMessage(
                        activity.getString(
                            R.string.shared_saved_multiple_message,
                            savedCount,
                            target.folderLabel
                        )
                    )
                } else {
                    onShowMessage(lastError ?: "Unable to save shared file(s)")
                }
            }
        }
    }

    private fun showFolderPickerDialog(
        startTarget: ExtractTarget,
        positiveButtonTextRes: Int = R.string.btn_extract_here_dest,
        onFolderSelected: (ExtractTarget) -> Unit
    ) {
        val internalRootLoc = viewModel.storageRepository.getInternalStorageRoot()
        val internalRootDir = File(internalRootLoc.rootPath)
        val sdCard = viewModel.uiState.value.sdCardInfo
        val sdRootLoc = if (sdCard?.hasSafAccess == true) {
            viewModel.storageRepository.createSdCardRootLocation(sdCard)
        } else {
            null
        }

        var currentTarget: ExtractTarget = when (startTarget) {
            is ExtractTarget.Local -> if (startTarget.dir.exists() && startTarget.dir.isDirectory) {
                startTarget
            } else {
                ExtractTarget.Local(internalRootDir)
            }
            is ExtractTarget.Saf -> startTarget
        }

        val pickerBinding = DialogFolderPickerBinding.inflate(LayoutInflater.from(activity))
        val folderItems = ArrayList<PickerFolderItem>()
        lateinit var folderAdapter: PickerFolderAdapter

        if (sdRootLoc != null && viewModel.storageRepository.hasInternalStoragePermission()) {
            pickerBinding.btnPickerSwitchStorage.visibility = View.VISIBLE
        } else {
            pickerBinding.btnPickerSwitchStorage.visibility = View.GONE
        }

        fun updateHeaderUi() {
            pickerBinding.textPickerPath.text = currentTarget.displayPath
            val canUp = when (val t = currentTarget) {
                is ExtractTarget.Local -> runCatching {
                    t.dir.canonicalPath != internalRootDir.canonicalPath && t.dir.parentFile != null
                }.getOrDefault(false)
                is ExtractTarget.Saf -> t.location.parentUriStack.isNotEmpty()
            }
            pickerBinding.btnPickerUp.isEnabled = canUp
            pickerBinding.btnPickerUp.alpha = if (canUp) 1f else 0.35f
            pickerBinding.btnPickerSwitchStorage.setImageResource(
                if (currentTarget is ExtractTarget.Saf) R.drawable.ic_storage else R.drawable.ic_sd_card
            )
        }

        fun reload() {
            updateHeaderUi()
            val showHidden = viewModel.uiState.value.settings.showHiddenFiles
            when (val t = currentTarget) {
                is ExtractTarget.Local -> {
                    val children = runCatching {
                        t.dir.listFiles()
                            ?.filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) }
                            ?.sortedBy { it.name.lowercase(Locale.US) }
                            ?.map { PickerFolderItem(name = it.name, localFile = it) }
                            .orEmpty()
                    }.getOrDefault(emptyList())
                    folderItems.clear()
                    folderItems.addAll(children)
                    folderAdapter.notifyDataSetChanged()
                }

                is ExtractTarget.Saf -> {
                    val capturedUri = t.location.uriString
                    activity.lifecycleScope.launch {
                        val listed = viewModel.storageRepository.listDirectory(t.location)
                            .getOrDefault(emptyList())
                        if ((currentTarget as? ExtractTarget.Saf)?.location?.uriString != capturedUri) {
                            return@launch
                        }
                        val children = listed
                            .filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) && it.contentUri != null }
                            .sortedBy { it.name.lowercase(Locale.US) }
                            .map { child ->
                                val nextLoc = t.location.copy(
                                    uriString = child.contentUri.toString(),
                                    folderName = child.name,
                                    pathSegments = t.location.pathSegments + child.name,
                                    parentUriStack = t.location.parentUriStack +
                                        (t.location.uriString to t.location.folderName)
                                )
                                PickerFolderItem(name = child.name, safLocation = nextLoc)
                            }
                        folderItems.clear()
                        folderItems.addAll(children)
                        folderAdapter.notifyDataSetChanged()
                    }
                }
            }
        }

        folderAdapter = PickerFolderAdapter(folderItems) { clicked ->
            when {
                clicked.localFile != null -> {
                    currentTarget = ExtractTarget.Local(clicked.localFile)
                    reload()
                }
                clicked.safLocation != null -> {
                    currentTarget = ExtractTarget.Saf(clicked.safLocation)
                    reload()
                }
            }
        }
        pickerBinding.recyclerPickerFolders.layoutManager = LinearLayoutManager(activity)
        pickerBinding.recyclerPickerFolders.addItemDecoration(
            DividerItemDecoration(activity, LinearLayoutManager.VERTICAL)
        )
        pickerBinding.recyclerPickerFolders.adapter = folderAdapter
        reload()

        pickerBinding.btnPickerSwitchStorage.setOnClickListener {
            currentTarget = if (currentTarget is ExtractTarget.Saf) {
                ExtractTarget.Local(internalRootDir)
            } else if (sdRootLoc != null) {
                ExtractTarget.Saf(sdRootLoc)
            } else {
                currentTarget
            }
            reload()
        }

        pickerBinding.btnPickerUp.setOnClickListener {
            when (val t = currentTarget) {
                is ExtractTarget.Local -> {
                    val parent = t.dir.parentFile
                    val isAtRoot = runCatching { t.dir.canonicalPath == internalRootDir.canonicalPath }.getOrDefault(true)
                    if (parent != null && !isAtRoot) {
                        currentTarget = ExtractTarget.Local(parent)
                        reload()
                    }
                }
                is ExtractTarget.Saf -> {
                    if (t.location.parentUriStack.isNotEmpty()) {
                        val (parentUriStr, parentName) = t.location.parentUriStack.last()
                        val nextStack = t.location.parentUriStack.dropLast(1)
                        val nextSegs = if (t.location.pathSegments.size > 1) {
                            t.location.pathSegments.dropLast(1)
                        } else {
                            listOf(t.location.rootLabel)
                        }
                        currentTarget = ExtractTarget.Saf(
                            t.location.copy(
                                uriString = parentUriStr,
                                folderName = parentName,
                                pathSegments = nextSegs,
                                parentUriStack = nextStack
                            )
                        )
                        reload()
                    }
                }
            }
        }

        pickerBinding.btnPickerNewFolder.setOnClickListener {
            val inputBinding = DialogTextInputBinding.inflate(LayoutInflater.from(activity))
            inputBinding.textInputLayout.hint = activity.getString(R.string.dialog_new_folder_hint)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.dialog_new_folder_title)
                .setView(inputBinding.root)
                .setPositiveButton(R.string.btn_create) { _, _ ->
                    val name = inputBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                    if (name.isEmpty() || name.contains('/') || name.contains('\\')) {
                        onShowMessage(activity.getString(R.string.msg_invalid_name))
                    } else {
                        when (val t = currentTarget) {
                            is ExtractTarget.Local -> {
                                val newFolder = File(t.dir, name)
                                if (newFolder.mkdir()) {
                                    currentTarget = ExtractTarget.Local(newFolder)
                                    reload()
                                } else {
                                    onShowMessage("Could not create folder")
                                }
                            }
                            is ExtractTarget.Saf -> {
                                activity.lifecycleScope.launch {
                                    viewModel.storageRepository.createFolder(t.location, name)
                                        .onSuccess { createdDir ->
                                            val childUri = createdDir.contentUri?.toString()
                                            if (childUri != null) {
                                                currentTarget = ExtractTarget.Saf(
                                                    t.location.copy(
                                                        uriString = childUri,
                                                        folderName = createdDir.name,
                                                        pathSegments = t.location.pathSegments + createdDir.name,
                                                        parentUriStack = t.location.parentUriStack +
                                                            (t.location.uriString to t.location.folderName)
                                                    )
                                                )
                                            }
                                            reload()
                                        }
                                        .onFailure { err ->
                                            onShowMessage(err.message ?: "Could not create folder")
                                        }
                                }
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.folder_picker_title)
            .setView(pickerBinding.root)
            .setPositiveButton(positiveButtonTextRes) { _, _ ->
                onFolderSelected(currentTarget)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    fun showApkInstallerSheet(entry: FileEntry, isBundle: Boolean) {
        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetApkInstallerBinding.inflate(LayoutInflater.from(activity))
        b.textApkSheetHeader.setText(
            if (isBundle) R.string.xapk_installer_title else R.string.apk_installer_title
        )
        b.textApkAppName.text = entry.name
        b.textApkPackageName.text = "Inspecting package…"
        b.btnApkInstall.isEnabled = false
        b.btnApkSecondary.setText(
            if (isBundle) R.string.apk_extract_bundle_button else R.string.apk_system_installer_button
        )

        fun refreshPermissionCard() {
            val allowed = ApkPackageInspector.canRequestPackageInstalls(activity)
            b.cardUnknownAppPermission.visibility = if (allowed) View.GONE else View.VISIBLE
        }
        refreshPermissionCard()
        activeApkSheetRefresh = { refreshPermissionCard() }

        b.btnAllowUnknownApps.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                runCatching { unknownSourcesLauncher.launch(intent) }
                    .onFailure { onShowMessage("Open Android Settings to allow installing unknown apps.") }
            }
        }

        sheet.setContentView(b.root)
        sheet.show()

        var loadedDetails: ApkDetails? = null
        var loadedLocalFile: File? = null
        var activeSessionId = -1

        val statusCollectorJob = activity.lifecycleScope.launch {
            InstallStatusBus.events.collect { event ->
                when (event) {
                    is InstallSessionEvent.PendingUserAction -> {
                        if (event.sessionId == activeSessionId) {
                            b.progressApkInstall.progress = 100
                            b.textApkInstallStatus.text = "Confirm installation in Android system dialog…"
                            runCatching { activity.startActivity(event.confirmIntent) }
                                .onFailure { err ->
                                    b.btnApkInstall.isEnabled = true
                                    b.textApkInstallStatus.text = err.message ?: "Unable to show system confirmation."
                                }
                        }
                    }

                    is InstallSessionEvent.Completed -> {
                        if (event.sessionId == activeSessionId) {
                            b.progressApkInstall.progress = if (event.success) 100 else 0
                            b.textApkInstallStatus.text = event.message
                            b.btnApkInstall.isEnabled = true
                            onShowMessage(event.message)
                        }
                    }
                }
            }
        }
        sheet.setOnDismissListener {
            activeApkSheetRefresh = null
            statusCollectorJob.cancel()
        }

        activity.lifecycleScope.launch {
            val tempRes = viewModel.storageRepository.materializeToCacheFile(entry, "pkg_")
            tempRes.onFailure { err ->
                b.textApkPackageName.text = err.message ?: "Unable to read package file"
            }.onSuccess { file ->
                loadedLocalFile = file
                val details = if (isBundle) {
                    ApkPackageInspector.inspectXapkBundle(activity, file, entry.name)
                } else {
                    ApkPackageInspector.inspectApk(activity, file, entry.name)
                }
                loadedDetails = details

                b.textApkAppName.text = details.appName
                b.textApkPackageName.text = details.packageName
                b.textApkVersion.text = activity.getString(
                    R.string.apk_version_format,
                    details.versionName,
                    details.versionCode
                )
                val minSdkLabel = details.minSdk?.toString() ?: "?"
                val targetSdkLabel = details.targetSdk?.toString() ?: "?"
                val sizeLabel = FormatUtils.formatFileSize(details.fileSizeBytes)
                b.textApkSdkAndSize.text =
                    "${activity.getString(R.string.apk_sdk_format, minSdkLabel, targetSdkLabel)}  •  $sizeLabel"

                if (details.icon != null) {
                    b.imageApkIcon.setImageDrawable(details.icon)
                } else {
                    b.imageApkIcon.setImageResource(R.drawable.ic_apk)
                    b.imageApkIcon.setColorFilter(ContextCompat.getColor(activity, R.color.badge_data))
                }

                if (details.isBundle) {
                    b.textApkBundleInfo.visibility = View.VISIBLE
                    b.textApkBundleInfo.text = activity.getString(
                        R.string.xapk_bundle_summary,
                        details.splitApkNames.size,
                        details.obbEntries.size
                    )
                } else {
                    b.textApkBundleInfo.visibility = View.GONE
                }

                if (details.parseError != null) {
                    b.textApkPermissions.text = details.parseError
                    b.btnApkInstall.isEnabled = false
                } else {
                    val permNames = details.permissions.take(6).map { it.substringAfterLast('.') }
                    b.textApkPermissions.text = if (permNames.isEmpty()) {
                        "No special permissions declared"
                    } else {
                        val suffix = if (details.permissions.size > 6) " +${details.permissions.size - 6} more" else ""
                        "Permissions: ${permNames.joinToString(", ")}$suffix"
                    }
                    b.btnApkInstall.isEnabled = true
                }
            }
        }

        b.btnApkSecondary.setOnClickListener {
            if (isBundle) {
                sheet.dismiss()
                showExtractDestinationDialog(entry)
            } else {
                val cachedApk = loadedLocalFile
                sheet.dismiss()
                if (cachedApk != null && cachedApk.exists()) {
                    when (val res = ExternalAppHelper.openFileWithDefaultSystemFlow(
                        activity,
                        cachedApk,
                        entry.name,
                        "application/vnd.android.package-archive"
                    )) {
                        is ExternalOpenResult.Launched -> Unit
                        is ExternalOpenResult.NoCompatibleApp -> onShowMessage(res.message)
                        is ExternalOpenResult.Error -> onShowMessage(res.message)
                    }
                } else {
                    openExternalWithDefaultFlow(entry)
                }
            }
        }

        b.btnApkInstall.setOnClickListener {
            val details = loadedDetails ?: return@setOnClickListener
            if (!ApkPackageInspector.canRequestPackageInstalls(activity)) {
                refreshPermissionCard()
                onShowMessage("Please allow \"Install unknown apps\" permission first.")
                return@setOnClickListener
            }
            b.btnApkInstall.isEnabled = false
            b.layoutApkProgress.visibility = View.VISIBLE
            b.progressApkInstall.progress = 5
            b.textApkInstallStatus.text = "Preparing installation…"

            activity.lifecycleScope.launch {
                val res = ApkPackageInspector.installPackage(
                    context = activity,
                    details = details,
                    onSessionCreated = { sessionId ->
                        activeSessionId = sessionId
                    },
                    onProgress = { msg, pct ->
                        activity.runOnUiThread {
                            b.progressApkInstall.progress = pct
                            b.textApkInstallStatus.text = msg
                        }
                    }
                )
                res.onSuccess { prep ->
                    activeSessionId = prep.sessionId
                    if (prep.obbMessage != null) {
                        onShowMessage(prep.obbMessage)
                    }
                }.onFailure { err ->
                    b.btnApkInstall.isEnabled = true
                    b.progressApkInstall.progress = 0
                    val msg = err.message ?: "Failed to start installation"
                    b.textApkInstallStatus.text = msg
                    onShowMessage(msg)
                }
            }
        }
    }

    private fun stripArchiveExtension(name: String): String {
        val lower = name.lowercase(Locale.US)
        return when {
            lower.endsWith(".tar.zstd") -> name.dropLast(9)
            lower.endsWith(".tar.gz") -> name.dropLast(7)
            lower.endsWith(".tar.bz2") -> name.dropLast(8)
            lower.endsWith(".tar.xz") -> name.dropLast(7)
            lower.endsWith(".tar.lz4") -> name.dropLast(8)
            lower.endsWith(".tar.zst") -> name.dropLast(8)
            lower.endsWith(".tlz4") -> name.dropLast(5)
            lower.endsWith(".tzst") -> name.dropLast(5)
            lower.endsWith(".tbz2") -> name.dropLast(5)
            lower.endsWith(".tgz") -> name.dropLast(4)
            lower.endsWith(".txz") -> name.dropLast(4)
            else -> name.substringBeforeLast('.', name)
        }.ifBlank { "Extracted" }
    }

    private fun resolveUniqueArchiveOutput(
        parent: File,
        archiveName: String,
        format: ArchiveCreateFormat
    ): File {
        var candidate = File(parent, archiveName)
        if (!candidate.exists()) return candidate
        val ext = ".${format.extension}"
        val base = if (archiveName.lowercase(Locale.US).endsWith(ext)) {
            archiveName.dropLast(ext.length)
        } else {
            archiveName.substringBeforeLast('.')
        }
        var counter = 1
        while (candidate.exists()) {
            candidate = File(parent, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun iconAndColorForCategory(category: FileCategory): Pair<Int, Int> {
        return when (category) {
            FileCategory.PDF -> R.drawable.ic_pdf to R.color.badge_unsaved
            FileCategory.AUDIO -> R.drawable.ic_audio to R.color.accent_recent
            FileCategory.IMAGE -> R.drawable.ic_image to R.color.badge_data
            FileCategory.VIDEO -> R.drawable.ic_video to R.color.badge_code
            FileCategory.APK, FileCategory.XAPK_BUNDLE -> R.drawable.ic_apk to R.color.badge_data
            FileCategory.ARCHIVE -> R.drawable.ic_archive to R.color.accent_favorite
            FileCategory.TEXT_OR_CODE -> R.drawable.ic_file_code to R.color.badge_code
            else -> R.drawable.ic_file_text to R.color.badge_text
        }
    }

    private class CompatibleAppsAdapter(
        private val items: List<CompatibleApp>,
        private val onClick: (CompatibleApp) -> Unit
    ) : RecyclerView.Adapter<CompatibleAppsAdapter.VH>() {

        class VH(val binding: ItemCompatibleAppBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemCompatibleAppBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.imageAppIcon.setImageDrawable(item.icon)
            holder.binding.textAppLabel.text = item.label
            holder.binding.textAppPackage.text = item.packageName
            holder.binding.root.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size
    }

    private class PickerFolderAdapter(
        private val folders: List<PickerFolderItem>,
        private val onClick: (PickerFolderItem) -> Unit
    ) : RecyclerView.Adapter<PickerFolderAdapter.VH>() {

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(android.R.id.icon)
            val title: TextView = view.findViewById(android.R.id.text1)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx: Context = parent.context
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = (48 * ctx.resources.displayMetrics.density).toInt()
                val pad = (12 * ctx.resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, pad / 2)
                val outValue = android.util.TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                if (outValue.resourceId != 0) {
                    setBackgroundResource(outValue.resourceId)
                }
            }
            val iconView = ImageView(ctx).apply {
                id = android.R.id.icon
                val size = (24 * ctx.resources.displayMetrics.density).toInt()
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size)
                setImageResource(R.drawable.ic_folder)
                setColorFilter(ContextCompat.getColor(ctx, R.color.badge_folder))
            }
            val textView = TextView(ctx).apply {
                id = android.R.id.text1
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = (12 * ctx.resources.displayMetrics.density).toInt()
                }
                textSize = 14f
                setTextColor(ContextCompat.getColor(ctx, R.color.md_on_surface))
            }
            row.addView(iconView)
            row.addView(textView)
            return VH(row)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = folders[position]
            holder.title.text = item.name
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = folders.size
    }
}
