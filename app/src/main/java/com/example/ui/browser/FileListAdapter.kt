package com.example.ui.browser

import android.graphics.Outline
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemFileEntryBinding
import com.example.model.FileEntry
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import com.example.util.FileThumbnailLoader
import com.example.util.FormatUtils
import com.example.util.LoadedThumbnail
import com.example.util.ThumbnailKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FileListAdapter(
    private val onEntryClick: (FileEntry) -> Unit,
    private val onEntryMoreClick: (FileEntry, View) -> Unit,
    private val onToggleSelect: ((FileEntry) -> Unit)? = null,
    private val isRecentMode: Boolean = false
) : ListAdapter<FileEntry, FileListAdapter.FileViewHolder>(DiffCallback) {

    companion object {
        private const val PAYLOAD_SELECTION = "payload_selection"
        const val PAYLOAD_LOCATION = "payload_location"
    }

    var isSelectionMode: Boolean = false
        private set

    var selectedIds: Set<String> = emptySet()
        private set

    private var searchBasePath: String? = null
    private var currentFolderPath: String? = null
    private var selectableBgResId: Int? = null

    fun setLocationPaths(currentFolder: String?, searchBase: String?): Boolean {
        val changed = currentFolderPath != currentFolder || searchBasePath != searchBase
        currentFolderPath = currentFolder
        searchBasePath = searchBase
        return changed
    }

    fun setSearchBasePath(basePath: String?): Boolean {
        val changed = searchBasePath != basePath
        searchBasePath = basePath
        return changed
    }

    fun updateSelectionState(selectionMode: Boolean, selected: Set<String>) {
        val changed = isSelectionMode != selectionMode || selectedIds != selected
        isSelectionMode = selectionMode
        selectedIds = selected
        if (changed && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        if (selectableBgResId == null) {
            val outValue = android.util.TypedValue()
            val resolved = parent.context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                outValue,
                true
            )
            selectableBgResId = if (resolved) outValue.resourceId else 0
        }
        val binding = ItemFileEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return FileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(
        holder: FileViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        val entry = getItem(position)
        var handled = false
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.bindSelection(entry)
            handled = true
        }
        if (payloads.contains(PAYLOAD_LOCATION)) {
            holder.bindMetaAndThumbnail(entry)
            handled = true
        }
        if (!handled) {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: FileViewHolder) {
        holder.cancelPendingLoad()
        super.onViewRecycled(holder)
    }

    inner class FileViewHolder(
        private val binding: ItemFileEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var activeLoadJob: Job? = null
        private var activeLoadKey: String? = null

        private val density = binding.root.resources.displayMetrics.density
        private val defaultIconPx = (24f * density).toInt()
        private val appIconPx = (34f * density).toInt()
        private val cornerRadiusPx = 10f * density
        private val roundedOutlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }

        fun cancelPendingLoad() {
            activeLoadJob?.cancel()
            activeLoadJob = null
            activeLoadKey = null
        }

        fun bindSelection(entry: FileEntry) {
            val ctx = binding.root.context
            val isSelected = isSelectionMode && (entry.id in selectedIds)
            binding.checkboxSelect.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
            binding.checkboxSelect.isChecked = isSelected
            binding.btnEntryMore.visibility = if (isSelectionMode) View.GONE else View.VISIBLE

            if (isSelected) {
                binding.itemEntryRoot.setBackgroundColor(
                    ContextCompat.getColor(ctx, R.color.md_primary_container)
                )
            } else {
                val resId = selectableBgResId ?: 0
                if (resId != 0) {
                    binding.itemEntryRoot.setBackgroundResource(resId)
                } else {
                    binding.itemEntryRoot.background = null
                }
            }
        }

        fun bind(entry: FileEntry) {
            binding.textEntryName.text = entry.name
            bindSelection(entry)
            bindMetaAndThumbnail(entry)

            binding.root.setOnClickListener {
                if (bindingAdapterPosition == RecyclerView.NO_POSITION) return@setOnClickListener
                if (isSelectionMode) {
                    onToggleSelect?.invoke(entry)
                } else {
                    onEntryClick(entry)
                }
            }
            binding.root.setOnLongClickListener {
                if (bindingAdapterPosition == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                if (isSelectionMode) {
                    onToggleSelect?.invoke(entry)
                } else {
                    onEntryMoreClick(entry, binding.btnEntryMore)
                }
                true
            }
            binding.btnEntryMore.setOnClickListener {
                if (bindingAdapterPosition == RecyclerView.NO_POSITION) return@setOnClickListener
                onEntryMoreClick(entry, binding.btnEntryMore)
            }
        }

        fun bindMetaAndThumbnail(entry: FileEntry) {
            val ctx = binding.root.context
            cancelPendingLoad()

            val dateStr = FormatUtils.formatDate(entry.lastModifiedMillis)
            val relativeFolder = computeRelativeFolderHint(entry)
            if (entry.isDirectory) {
                val countStr = ctx.getString(R.string.count_items_format, entry.sizeBytes.toInt())
                binding.textEntryMeta.text = if (relativeFolder != null) {
                    "$countStr  •  $relativeFolder"
                } else {
                    "$countStr  •  $dateStr"
                }
                binding.textEntryExt.visibility = View.GONE
                binding.textEntryLocation.visibility = View.GONE
                applyVectorIcon(R.drawable.ic_folder, R.color.badge_folder)
            } else {
                val sizeStr = FormatUtils.formatFileSize(entry.sizeBytes)
                if (isRecentMode) {
                    val typeLabel = ExternalAppHelper.describeFileType(entry)
                    binding.textEntryMeta.text = ctx.getString(
                        R.string.recent_meta_format,
                        sizeStr,
                        typeLabel,
                        dateStr
                    )
                    val extLabel = if (entry.extension.isNotEmpty()) {
                        entry.extension.uppercase().take(6)
                    } else {
                        "FILE"
                    }
                    binding.textEntryExt.visibility = View.VISIBLE
                    binding.textEntryExt.text = extLabel

                    val locationText = entry.displayLocationHint?.takeIf { it.isNotBlank() }
                        ?: entry.localPath?.let { java.io.File(it).parent }?.takeIf { it.isNotBlank() }
                        ?: entry.sourceUriString?.takeIf { it.isNotBlank() }
                    if (!locationText.isNullOrBlank()) {
                        binding.textEntryLocation.visibility = View.VISIBLE
                        binding.textEntryLocation.text = locationText
                    } else {
                        binding.textEntryLocation.visibility = View.GONE
                    }
                } else {
                    binding.textEntryLocation.visibility = View.GONE
                    binding.textEntryMeta.text = if (relativeFolder != null) {
                        "$sizeStr  •  $relativeFolder"
                    } else {
                        "$sizeStr  •  $dateStr"
                    }
                    if (entry.extension.isNotEmpty()) {
                        binding.textEntryExt.visibility = View.VISIBLE
                        binding.textEntryExt.text = entry.extension.uppercase().take(6)
                    } else {
                        binding.textEntryExt.visibility = View.GONE
                    }
                }

                val (iconRes, tintRes) = iconAndColorForEntry(entry)
                applyVectorIcon(iconRes, tintRes)
            }

            val thumbKey = FileThumbnailLoader.cacheKeyFor(entry, currentFolderPath, searchBasePath)
            if (thumbKey != null) {
                val cached = FileThumbnailLoader.getFromMemoryCache(thumbKey)
                if (cached != null) {
                    applyLoadedThumbnail(cached)
                } else if (!FileThumbnailLoader.isNegativeCached(thumbKey)) {
                    activeLoadKey = thumbKey
                    val folderSnapshot = currentFolderPath
                    val searchSnapshot = searchBasePath
                    activeLoadJob = FileThumbnailLoader.loaderScope.launch {
                        val loaded = FileThumbnailLoader.loadThumbnail(
                            context = ctx.applicationContext,
                            entry = entry,
                            currentFolderPath = folderSnapshot,
                            searchBasePath = searchSnapshot
                        )
                        withContext(Dispatchers.Main) {
                            if (activeLoadKey == thumbKey && loaded != null) {
                                applyLoadedThumbnail(loaded)
                            }
                        }
                    }
                }
            }

            binding.root.setOnClickListener {
                if (isSelectionMode) {
                    onToggleSelect?.invoke(entry)
                } else {
                    onEntryClick(entry)
                }
            }
            binding.root.setOnLongClickListener {
                if (isSelectionMode) {
                    onToggleSelect?.invoke(entry)
                } else {
                    onEntryMoreClick(entry, binding.btnEntryMore)
                }
                true
            }
            binding.btnEntryMore.setOnClickListener {
                onEntryMoreClick(entry, binding.btnEntryMore)
            }
        }

        private fun applyVectorIcon(iconRes: Int, tintRes: Int) {
            val iv = binding.imageEntryIcon
            val lp = iv.layoutParams
            if (lp.width != defaultIconPx || lp.height != defaultIconPx) {
                lp.width = defaultIconPx
                lp.height = defaultIconPx
                iv.layoutParams = lp
            }
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            iv.clipToOutline = false
            iv.outlineProvider = ViewOutlineProvider.BACKGROUND
            iv.setColorFilter(ContextCompat.getColor(iv.context, tintRes))
            iv.setImageResource(iconRes)
        }

        private fun applyLoadedThumbnail(loaded: LoadedThumbnail) {
            val iv = binding.imageEntryIcon
            val lp = iv.layoutParams
            when (loaded.kind) {
                ThumbnailKind.IMAGE -> {
                    if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                        lp.height != ViewGroup.LayoutParams.MATCH_PARENT
                    ) {
                        lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                        lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                        iv.layoutParams = lp
                    }
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.outlineProvider = roundedOutlineProvider
                    iv.clipToOutline = true
                }

                ThumbnailKind.APP_ICON -> {
                    if (lp.width != appIconPx || lp.height != appIconPx) {
                        lp.width = appIconPx
                        lp.height = appIconPx
                        iv.layoutParams = lp
                    }
                    iv.scaleType = ImageView.ScaleType.FIT_CENTER
                    iv.clipToOutline = false
                    iv.outlineProvider = ViewOutlineProvider.BACKGROUND
                }
            }
            iv.clearColorFilter()
            iv.setImageBitmap(loaded.bitmap)
        }

        private fun computeRelativeFolderHint(entry: FileEntry): String? {
            if (!entry.displayLocationHint.isNullOrBlank()) {
                return entry.displayLocationHint
            }
            val base = searchBasePath ?: return null
            val path = entry.localPath ?: return null
            val parentPath = java.io.File(path).parent ?: return null
            if (parentPath == base) return null
            val rel = parentPath.removePrefix(base).trimStart(java.io.File.separatorChar)
            return rel.ifBlank { null }
        }

        private fun iconAndColorForEntry(entry: FileEntry): Pair<Int, Int> {
            return when (ExternalAppHelper.getFileCategory(entry)) {
                FileCategory.PDF -> R.drawable.ic_pdf to R.color.badge_unsaved
                FileCategory.AUDIO -> R.drawable.ic_audio to R.color.accent_recent
                FileCategory.IMAGE -> R.drawable.ic_image to R.color.badge_data
                FileCategory.VIDEO -> R.drawable.ic_video to R.color.badge_code
                FileCategory.APK, FileCategory.XAPK_BUNDLE -> R.drawable.ic_apk to R.color.badge_data
                FileCategory.ARCHIVE -> R.drawable.ic_archive to R.color.accent_favorite
                FileCategory.TEXT_OR_CODE -> when (entry.extension) {
                    "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx", "c", "cpp", "h", "cs", "go", "rs", "sh" ->
                        R.drawable.ic_file_code to R.color.badge_code
                    "json", "json5", "yaml", "yml", "toml", "ini", "conf", "properties", "sql", "env" ->
                        R.drawable.ic_file_code to R.color.badge_data
                    "xml", "html", "htm", "css", "scss", "svg" ->
                        R.drawable.ic_file_code to R.color.badge_web
                    else -> R.drawable.ic_file_text to R.color.badge_text
                }
                else -> R.drawable.ic_file_text to R.color.badge_text
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<FileEntry>() {
        override fun areItemsTheSame(oldItem: FileEntry, newItem: FileEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: FileEntry, newItem: FileEntry): Boolean =
            oldItem == newItem
    }
}
