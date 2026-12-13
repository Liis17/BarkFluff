package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.ChatCacheStats
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import barkfluff.shared.Shared
import com.barkfluff.client.data.AutoDownloadSettingsStore
import com.barkfluff.client.domain.media.AutoDownloadMode
import com.barkfluff.client.domain.media.AutoDownloadSettings
import com.barkfluff.client.databinding.ActivityStorageSettingsBinding
import com.barkfluff.client.databinding.ItemAutoDownloadSettingBinding
import com.barkfluff.client.databinding.DialogAutoDownloadLimitBinding
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.model.StorageInfo
import com.barkfluff.client.drafts.ChatDraftRepository
import com.barkfluff.client.drafts.ComposerAttachmentStore
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.OfflineMediaStore
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.SkeletonPulse
import com.barkfluff.client.utils.configureImeInsets
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AlertDialog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

@AndroidEntryPoint
class StorageSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStorageSettingsBinding
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var autoDownloadSettings: AutoDownloadSettingsStore
    @javax.inject.Inject lateinit var outgoingMessageQueue: OutgoingMessageQueue
    @javax.inject.Inject lateinit var chatDraftRepository: ChatDraftRepository
    @javax.inject.Inject lateinit var composerAttachmentStore: ComposerAttachmentStore
    private lateinit var chatCacheRepository: ChatCacheRepository
    private val autoDownloadRows = linkedMapOf<Shared.MessageAttachmentType, ItemAutoDownloadSettingBinding>()
    private lateinit var autoDownloadLimitRow: ItemAutoDownloadSettingBinding
    private lateinit var offlineMediaLimitRow: ItemAutoDownloadSettingBinding
    private val serverSkeletonPulse = SkeletonPulse()
    private val localSkeletonPulse = SkeletonPulse()

    companion object {
        private const val TAG = "StorageSettings"
    }

    private data class StorageCategory(
        val labelRes: Int,
        val color: Int,
        val typeNames: Set<String>,
        val iconRes: Int
    )

    private val categories = listOf(
        StorageCategory(R.string.storage_category_images, Color.parseColor("#3AA655"), setOf("MESSAGE_ATTACHMENT_IMAGE", "MESSAGE_ATTACHMENT_GIF"), R.drawable.icon_image),
        StorageCategory(R.string.storage_category_videos, Color.parseColor("#2F7DE1"), setOf("MESSAGE_ATTACHMENT_VIDEO"), R.drawable.icon_video),
        StorageCategory(R.string.storage_category_audio, Color.parseColor("#F39C12"), setOf("MESSAGE_ATTACHMENT_AUDIO", "MESSAGE_ATTACHMENT_VOICE"), R.drawable.icon_document),
        StorageCategory(R.string.storage_category_documents, Color.parseColor("#9B30C9"), setOf("MESSAGE_ATTACHMENT_DOCUMENT"), R.drawable.icon_document),
        StorageCategory(R.string.storage_category_stickers, Color.parseColor("#16B8C4"), setOf("MESSAGE_ATTACHMENT_STICKER"), R.drawable.icon_sticker),
        StorageCategory(R.string.storage_category_avatars, Color.parseColor("#5F7D8C"), setOf("USER_AVATAR", "CHAT_PICTURE"), R.drawable.icon_personal)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityStorageSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)

        chatCacheRepository = (application as BarkFluffApplication).chatCacheRepository

        setupToolbar()
        setupClickListeners()
        setupAutoDownload()
        setupOfflineMedia()
        showServerSkeleton()
        showLocalCacheSkeleton()
        loadStorageInfo()
        updateCacheSize()
        loadOfflineMedia()
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        if (::binding.isInitialized) loadOfflineMedia()
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        serverSkeletonPulse.stop()
        localSkeletonPulse.stop()
        super.onDestroy()
    }

    /** Заглушки серверного блока: итог, лимит и строки категорий, пока идёт запрос. */
    private fun showServerSkeleton() {
        binding.textStorageUsage.visibility = View.GONE
        binding.textStorageLimit.visibility = View.GONE
        binding.skeletonStorageUsage.visibility = View.VISIBLE
        binding.skeletonStorageLimit.visibility = View.VISIBLE

        binding.storageLegendLayout.removeAllViews()
        val pulseViews = mutableListOf<View>(binding.skeletonStorageUsage, binding.skeletonStorageLimit)
        val inflater = LayoutInflater.from(this)
        categories.indices.forEach { index ->
            val row = inflater.inflate(R.layout.item_storage_legend_skeleton, binding.storageLegendLayout, false) as ViewGroup
            (0 until row.childCount).map(row::getChildAt).filterNot { it is Space }.forEach(pulseViews::add)
            addLegendRow(row, index, categories.lastIndex)
        }
        serverSkeletonPulse.start(pulseViews)
    }

    private fun hideServerSkeleton() {
        serverSkeletonPulse.stop()
        binding.skeletonStorageUsage.visibility = View.GONE
        binding.skeletonStorageLimit.visibility = View.GONE
        binding.textStorageUsage.visibility = View.VISIBLE
        binding.textStorageLimit.visibility = View.VISIBLE
    }

    private fun showLocalCacheSkeleton() {
        val skeletons = listOf(
            binding.skeletonLocalCacheUsage,
            binding.skeletonLocalCacheSummary,
            binding.skeletonImageCacheSize,
            binding.skeletonChatCacheSize
        )
        localCacheValueViews().forEach { it.visibility = View.GONE }
        skeletons.forEach { it.visibility = View.VISIBLE }
        localSkeletonPulse.start(skeletons)
    }

    private fun hideLocalCacheSkeleton() {
        localSkeletonPulse.stop()
        binding.skeletonLocalCacheUsage.visibility = View.GONE
        binding.skeletonLocalCacheSummary.visibility = View.GONE
        binding.skeletonImageCacheSize.visibility = View.GONE
        binding.skeletonChatCacheSize.visibility = View.GONE
        localCacheValueViews().forEach { it.visibility = View.VISIBLE }
    }

    private fun localCacheValueViews(): List<View> = listOf(
        binding.textLocalCacheUsage,
        binding.textLocalCacheSummary,
        binding.textImageCacheSize,
        binding.textChatCacheSize
    )

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun setupClickListeners() {
        binding.buttonClearCache.setOnClickListener {
            showClearCacheDialog()
        }
    }

    private fun loadStorageInfo() {
        lifecycleScope.launch {
            val result = userProfileGateway.storageInfo()
            hideServerSkeleton()
            if (result.isSuccess) {
                val info = result.getOrNull()!!
                binding.textStorageUsage.text = formatBytes(info.totalUsed)
                binding.textStorageLimit.text = getString(
                    R.string.storage_of_limit,
                    formatBytes(info.limit)
                )

                populateStorageBar(info)
                populateStorageLegend(info)
            } else {
                Log.e(TAG, "Ошибка получения данных хранилища", result.exceptionOrNull())
                binding.textStorageUsage.text = getString(R.string.storage_load_error)
                binding.textStorageLimit.text = ""
                binding.storageLegendLayout.removeAllViews()
            }
        }
    }

    private fun setupAutoDownload() {
        val container = binding.autoDownloadSettingsLayout
        AutoDownloadSettings.TYPES.forEachIndexed { index, type ->
            val row = ItemAutoDownloadSettingBinding.inflate(layoutInflater, container, false)
            row.settingTitle.setText(when (type) {
                Shared.MessageAttachmentType.IMAGE -> R.string.auto_download_photos
                Shared.MessageAttachmentType.GIF -> R.string.auto_download_gifs
                Shared.MessageAttachmentType.VIDEO -> R.string.auto_download_videos
                Shared.MessageAttachmentType.AUDIO -> R.string.auto_download_audio
                Shared.MessageAttachmentType.VOICE -> R.string.auto_download_voice
                else -> R.string.auto_download_documents
            })
            row.root.setBackgroundResource(if (index == 0) R.drawable.bg_settings_item_top else R.drawable.bg_settings_item_middle)
            row.root.setOnClickListener { showAutoDownloadMode(type, row.settingTitle.text.toString()) }
            autoDownloadRows[type] = row
            container.addView(row.root)
            container.addView(Space(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    resources.getDimensionPixelSize(R.dimen.settings_split_gap))
            })
        }
        autoDownloadLimitRow = ItemAutoDownloadSettingBinding.inflate(layoutInflater, container, false)
        autoDownloadLimitRow.settingTitle.setText(R.string.auto_download_limit)
        autoDownloadLimitRow.root.setBackgroundResource(R.drawable.bg_settings_item_bottom)
        autoDownloadLimitRow.root.setOnClickListener { showAutoDownloadLimit() }
        container.addView(autoDownloadLimitRow.root)
        renderAutoDownload(autoDownloadSettings.settings.value)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                autoDownloadSettings.settings.collect(::renderAutoDownload)
            }
        }
    }

    private fun setupOfflineMedia() {
        offlineMediaLimitRow = ItemAutoDownloadSettingBinding.inflate(
            layoutInflater,
            binding.offlineMediaSettingsLayout,
            false,
        )
        offlineMediaLimitRow.settingTitle.setText(R.string.offline_media_limit)
        offlineMediaLimitRow.root.setBackgroundResource(R.drawable.bg_settings_item_top)
        offlineMediaLimitRow.root.setOnClickListener { showOfflineMediaLimit() }
        binding.offlineMediaSettingsLayout.addView(offlineMediaLimitRow.root)
    }

    private fun loadOfflineMedia() {
        val scope = CacheScope.from(GlobalParam(this)) ?: run {
            binding.offlineMediaUsageText.text = ""
            binding.offlineSavedFilesLayout.removeAllViews()
            return
        }
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { OfflineMediaStore.snapshot(scope.id) }
            if (!isFinishing && CacheScope.from(GlobalParam(this@StorageSettingsActivity)) == scope) {
                renderOfflineMedia(scope, snapshot)
            }
        }
    }

    private fun renderOfflineMedia(scope: CacheScope, snapshot: com.barkfluff.client.utils.OfflineMediaSnapshot) {
        val limitMb = (snapshot.limitBytes / (1024L * 1024L)).toInt()
        offlineMediaLimitRow.settingValue.text = getString(R.string.offline_media_limit_value, limitMb)
        offlineMediaLimitRow.root.contentDescription = getString(R.string.cd_offline_media_limit, limitMb)
        binding.offlineMediaUsageText.text = getString(
            if (snapshot.acceptingSaves) R.string.offline_media_usage else R.string.offline_media_saves_paused,
            formatBytes(snapshot.usedBytes),
            formatBytes(snapshot.limitBytes),
        )
        binding.offlineSavedFilesLayout.removeAllViews()
        if (snapshot.files.isEmpty()) {
            binding.offlineSavedFilesLayout.addView(TextView(this).apply {
                text = getString(R.string.offline_media_empty)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(com.google.android.material.color.MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                ))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                val density = resources.displayMetrics.density
                setPadding((20 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
            })
            return
        }
        snapshot.files.forEachIndexed { index, record ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                val density = resources.displayMetrics.density
                setPadding((20 * density).toInt(), 0, (8 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (56 * resources.displayMetrics.density).toInt(),
                )
                setBackgroundResource(
                    when {
                        snapshot.files.size == 1 -> R.drawable.bg_settings_item_top
                        index == 0 -> R.drawable.bg_settings_item_top
                        index == snapshot.files.lastIndex -> R.drawable.bg_settings_item_bottom
                        else -> R.drawable.bg_settings_item_middle
                    },
                )
            }
            row.addView(TextView(this).apply {
                text = "${record.fileName}  ·  ${formatBytes(record.sizeBytes)}"
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                setTextColor(com.google.android.material.color.MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorOnSurface,
                ))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            row.addView(ImageButton(this).apply {
                setImageResource(R.drawable.icon_delete)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    com.google.android.material.color.MaterialColors.getColor(
                        binding.root,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ),
                )
                background = null
                contentDescription = getString(R.string.offline_media_remove)
                setOnClickListener {
                    lifecycleScope.launch {
                        if (CacheScope.from(GlobalParam(this@StorageSettingsActivity)) != scope) return@launch
                        val removed = OfflineMediaStore.delete(record.fileId, scope.id)
                        if (!removed) {
                            Snackbar.make(binding.root, R.string.offline_media_save_failed, Snackbar.LENGTH_SHORT).show()
                        }
                        loadOfflineMedia()
                    }
                }
            }, LinearLayout.LayoutParams(
                (48 * resources.displayMetrics.density).toInt(),
                (48 * resources.displayMetrics.density).toInt(),
            ))
            binding.offlineSavedFilesLayout.addView(row)
            if (index != snapshot.files.lastIndex) {
                binding.offlineSavedFilesLayout.addView(Space(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        resources.getDimensionPixelSize(R.dimen.settings_split_gap),
                    )
                })
            }
        }
    }

    private fun showOfflineMediaLimit() {
        val scope = CacheScope.from(GlobalParam(this)) ?: return
        val sessionToken = MediaSessionGate.capture(scope.id) ?: return
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { OfflineMediaStore.snapshot(scope.id) }
            if (!MediaSessionGate.isCurrent(sessionToken)) return@launch
            val input = DialogAutoDownloadLimitBinding.inflate(layoutInflater)
            input.autoDownloadLimitInput.setText((snapshot.limitBytes / (1024L * 1024L)).toString())
            input.autoDownloadLimitInput.selectAll()
            val dialog = MaterialAlertDialogBuilder(this@StorageSettingsActivity)
                .setTitle(R.string.offline_media_limit)
                .setView(input.root)
                .setPositiveButton(R.string.btn_save, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .create()
            dialog.configureImeInsets()
            dialog.setOnShowListener {
                dialog.configureImeInsets()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val size = input.autoDownloadLimitInput.text?.toString()?.trim()?.toIntOrNull()
                    if (size == null || size !in 64..4096) {
                        input.autoDownloadLimitInput.error = getString(R.string.offline_media_limit_error)
                    } else {
                        lifecycleScope.launch {
                            if (CacheScope.from(GlobalParam(this@StorageSettingsActivity)) != scope ||
                                !MediaSessionGate.isCurrent(sessionToken)
                            ) return@launch
                            try {
                                OfflineMediaStore.setLimit(size * 1024L * 1024L, scope.id, sessionToken)
                            } catch (error: IOException) {
                                Log.w(TAG, "Could not save the offline media limit", error)
                                input.autoDownloadLimitInput.error = getString(R.string.save_failed)
                                return@launch
                            }
                            dialog.dismiss()
                            loadOfflineMedia()
                        }
                    }
                }
            }
            dialog.show()
        }
    }

    private fun modeLabel(mode: AutoDownloadMode): String = getString(when (mode) {
        AutoDownloadMode.WIFI_ONLY -> R.string.auto_download_wifi
        AutoDownloadMode.ANY_NETWORK -> R.string.auto_download_any_network
        AutoDownloadMode.MANUAL -> R.string.auto_download_manual
    })

    private fun renderAutoDownload(settings: AutoDownloadSettings) {
        autoDownloadRows.forEach { (type, row) ->
            val mode = modeLabel(settings.mode(type))
            row.settingValue.text = mode
            row.root.contentDescription = getString(R.string.cd_auto_download_mode, row.settingTitle.text, mode)
        }
        autoDownloadLimitRow.settingValue.text = getString(R.string.auto_download_limit_value, settings.maxSizeMb)
        autoDownloadLimitRow.root.contentDescription = getString(R.string.cd_auto_download_limit, settings.maxSizeMb)
    }

    private fun showAutoDownloadMode(type: Shared.MessageAttachmentType, title: String) {
        val modes = AutoDownloadMode.entries
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(modes.map(::modeLabel).toTypedArray(), modes.indexOf(autoDownloadSettings.settings.value.mode(type))) { dialog, index ->
                autoDownloadSettings.setMode(type, modes[index])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showAutoDownloadLimit() {
        val input = DialogAutoDownloadLimitBinding.inflate(layoutInflater)
        input.autoDownloadLimitInput.setText(autoDownloadSettings.settings.value.maxSizeMb.toString())
        input.autoDownloadLimitInput.selectAll()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_download_limit)
            .setView(input.root)
            .setPositiveButton(R.string.btn_save, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()
        dialog.configureImeInsets()
        dialog.setOnShowListener {
            dialog.configureImeInsets()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val size = input.autoDownloadLimitInput.text?.toString()?.trim()?.toIntOrNull()
                if (size == null || size !in 1..512) {
                    input.root.error = getString(R.string.auto_download_limit_error)
                } else {
                    autoDownloadSettings.setMaxSizeMb(size)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun populateStorageBar(info: StorageInfo) {
        binding.storageBarLayout.removeAllViews()

        if (info.limit <= 0) return

        val categoryBytes = storageCategoryBytes(info)

        for ((cat, bytes) in categoryBytes) {
            val segment = View(this)
            segment.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, bytes.toFloat())
            segment.setBackgroundColor(cat.color)
            binding.storageBarLayout.addView(segment)
        }

        // Свободное место
        val freeBytes = (info.limit - info.totalUsed).coerceAtLeast(0)
        if (freeBytes > 0) {
            val freeSegment = View(this)
            freeSegment.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, freeBytes.toFloat())
            freeSegment.setBackgroundColor(Color.TRANSPARENT)
            binding.storageBarLayout.addView(freeSegment)
        }
    }

    private fun populateStorageLegend(info: StorageInfo) {
        binding.storageLegendLayout.removeAllViews()

        val categoryBytes = storageCategoryBytes(info)

        val inflater = LayoutInflater.from(this)
        for ((index, entry) in categoryBytes.withIndex()) {
            val (cat, bytes) = entry
            val itemView = inflater.inflate(R.layout.item_storage_legend, binding.storageLegendLayout, false)

            itemView.findViewById<ImageView>(R.id.legendIcon).apply {
                setImageResource(cat.iconRes)
                setColorFilter(cat.color)
            }

            itemView.findViewById<TextView>(R.id.legendLabel).text = getString(cat.labelRes)
            itemView.findViewById<TextView>(R.id.legendSize).text = formatBytes(bytes)

            addLegendRow(itemView, index, categoryBytes.lastIndex)
        }
    }

    /** Добавляет строку в группу категорий: фон по позиции (верх/середина/низ) и зазор между строками. */
    private fun addLegendRow(row: View, index: Int, lastIndex: Int) {
        row.background = getDrawable(
            when (index) {
                0 -> R.drawable.bg_settings_item_top
                lastIndex -> R.drawable.bg_settings_item_bottom
                else -> R.drawable.bg_settings_item_middle
            }
        )
        binding.storageLegendLayout.addView(row)
        if (index != lastIndex) {
            binding.storageLegendLayout.addView(Space(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    resources.getDimensionPixelSize(R.dimen.settings_split_gap)
                )
            })
        }
    }

    private fun storageCategoryBytes(info: StorageInfo): List<Pair<StorageCategory, Long>> =
        categories.map { category ->
            category to category.typeNames.sumOf { typeName -> info.byType[typeName] ?: 0L }
        }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> getString(R.string.file_size_bytes, bytes)
            bytes < 1024 * 1024 -> getString(R.string.file_size_kilobytes, bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> getString(
                R.string.file_size_megabytes,
                bytes / (1024.0 * 1024.0)
            )
            else -> getString(
                R.string.file_size_gigabytes,
                bytes / (1024.0 * 1024.0 * 1024.0)
            )
        }
    }

    private fun updateCacheSize() {
        lifecycleScope.launch {
            val (imageCacheSize, chatCacheStats) = withContext(Dispatchers.IO) {
                calculateCacheSize() to chatCacheRepository.stats()
            }
            renderCacheSize(imageCacheSize, chatCacheStats)
            hideLocalCacheSkeleton()
        }
    }

    private fun renderCacheSize(imageCacheSize: Long, chatCacheStats: ChatCacheStats) {
        val chatCacheSize = chatCacheStats.sizeBytes
        val totalSize = imageCacheSize + chatCacheSize
        binding.textLocalCacheUsage.text = formatBytes(totalSize)
        binding.textLocalCacheSummary.text = getString(
            R.string.storage_cache_summary,
            chatCacheStats.chatCount,
            chatCacheStats.messageCount
        )
        binding.textImageCacheSize.text = formatBytes(imageCacheSize)
        binding.textChatCacheSize.text = formatBytes(chatCacheSize)
        binding.buttonClearCache.text = getString(
            R.string.storage_clear_cache_with_size,
            formatBytes(totalSize)
        )

        binding.localCacheBarLayout.removeAllViews()
        if (totalSize > 0) {
            addCacheSegment(imageCacheSize, Color.parseColor("#3AA655"))
            addCacheSegment(chatCacheSize, Color.parseColor("#F39C12"))
        }
    }

    private fun addCacheSegment(size: Long, color: Int) {
        if (size <= 0L) return
        binding.localCacheBarLayout.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                size.toFloat()
            )
            setBackgroundColor(color)
        })
    }

    private fun calculateCacheSize(): Long {
        var totalSize = 0L
        val imageCacheDir = File(cacheDir, "image_cache")
        val bitmapCacheDir = File(cacheDir, "bitmap_cache")

        totalSize += getDirSize(imageCacheDir)
        totalSize += getDirSize(bitmapCacheDir)

        return totalSize + FileCache.sizeBytes()
    }

    private fun getDirSize(dir: File): Long {
        if (!dir.exists()) return 0
        var size = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile) {
                size += file.length()
            }
        }
        return size
    }

    private fun showClearCacheDialog() {
        lifecycleScope.launch {
            val scope = CacheScope.from(GlobalParam(this@StorageSettingsActivity)) ?: return@launch
            val (options, mediaCacheSize) = withContext(Dispatchers.IO) {
                val imageCacheSize = getDirSize(File(cacheDir, "image_cache"))
                val bitmapCacheSize = getDirSize(File(cacheDir, "bitmap_cache"))
                chatCacheRepository.clearOptions() to (imageCacheSize + bitmapCacheSize + FileCache.sizeBytes(scope.id))
            }

            val labels = arrayOf<CharSequence>(
                getString(R.string.storage_clear_option_media, formatBytes(mediaCacheSize)),
                getString(R.string.storage_clear_option_history, pluralCount(R.plurals.storage_clear_count_messages, options.historyMessages)),
                getString(R.string.storage_clear_option_secret, pluralCount(R.plurals.storage_clear_count_messages, options.secretMessages)),
                getString(R.string.storage_clear_option_outgoing, pluralCount(R.plurals.storage_clear_count_outgoing, options.pendingOutgoing)),
                getString(R.string.storage_clear_option_drafts, pluralCount(R.plurals.storage_clear_count_drafts, options.drafts)),
            )
            val checked = BooleanArray(labels.size)
            lateinit var dialog: AlertDialog
            dialog = MaterialAlertDialogBuilder(this@StorageSettingsActivity)
                .setTitle(R.string.storage_clear_cache)
                .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked.any { it }
                }
                .setPositiveButton(R.string.storage_clear_confirm) { _, _ ->
                    val selected = checked.copyOf()
                    if (selected.indices.any { it >= 2 && selected[it] }) {
                        MaterialAlertDialogBuilder(this@StorageSettingsActivity)
                            .setTitle(R.string.storage_clear_confirm)
                            .setMessage(R.string.storage_clear_warning_irreversible)
                            .setPositiveButton(R.string.storage_clear_confirm) { _, _ ->
                                clearSelectedCache(selected, scope)
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    } else {
                        clearSelectedCache(selected, scope)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked.any { it }
            }
            dialog.show()
        }
    }

    private fun pluralCount(pluralRes: Int, count: Int): String =
        resources.getQuantityString(pluralRes, count, count)

    private fun clearSelectedCache(checked: BooleanArray, scope: CacheScope) {
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    withContext(NonCancellable) {
                        check(CacheScope.from(GlobalParam(this@StorageSettingsActivity)) == scope) { "Cache scope changed before cleanup" }
                        if (checked[0]) {
                            AvatarLoader.clearAllCaches(this@StorageSettingsActivity)
                            File(cacheDir, "bitmap_cache").deleteRecursively()
                            FileCache.clearAll(scope.id)
                        }
                        if (checked[1]) chatCacheRepository.clearHistoryCache()
                        if (checked[2]) chatCacheRepository.clearSecretHistory()
                        if (checked[3]) outgoingMessageQueue.cancelPendingOutgoing()
                        if (checked[4]) {
                            val failures = listOfNotNull(
                                runCatching { chatCacheRepository.clearProtectedChatDrafts(scope = scope) }.exceptionOrNull(),
                                runCatching { chatDraftRepository.wipeAll(scope) }.exceptionOrNull(),
                                runCatching { composerAttachmentStore.clearScope(scope) }.exceptionOrNull(),
                            )
                            failures.firstOrNull()?.let { first ->
                                failures.drop(1).forEach(first::addSuppressed)
                                throw first
                            }
                        }
                        if (checked.indices.any { it in 1..4 && checked[it] }) {
                            chatCacheRepository.compact()
                        }
                    }
                }
            }
            if (result.isFailure) {
                Log.e(TAG, "Could not clear cache", result.exceptionOrNull())
                Snackbar.make(binding.root, R.string.storage_clear_failed, Snackbar.LENGTH_SHORT).show()
                return@launch
            }

            updateCacheSize()
            Snackbar.make(binding.root, R.string.storage_cache_cleared, Snackbar.LENGTH_SHORT).show()
        }
    }
}
