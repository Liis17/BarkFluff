package com.barkfluff.client.adapter

import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.R
import com.barkfluff.client.utils.ImageLoadHelper

class StickerPanelAdapter(
    private val getFileUrl: suspend (String) -> String?,
    private val onStickerClick: (StickerInfo) -> Unit,
    private val onStickerLongPress: (StickerInfo) -> Unit,
    private val onSectionOpen: (String) -> Unit,
    private val onAddByLink: () -> Unit,
    private val onRetry: () -> Unit,
) : ListAdapter<StickerPanelItem, RecyclerView.ViewHolder>(DiffCallback()) {

    companion object {
        private const val TAG = "StickerPanelAdapter"
        const val VIEW_TYPE_SECTION_HEADER = 0
        const val VIEW_TYPE_STICKER = 1
        const val VIEW_TYPE_LOADING = 2
        const val VIEW_TYPE_EMPTY = 3
        const val VIEW_TYPE_ERROR = 4
        const val VIEW_TYPE_NO_MATCHES = 5
        private const val LONG_PRESS_DURATION_MS = 1500L
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is StickerPanelItem.SectionHeader -> VIEW_TYPE_SECTION_HEADER
            is StickerPanelItem.Sticker -> VIEW_TYPE_STICKER
            is StickerPanelItem.Loading -> VIEW_TYPE_LOADING
            is StickerPanelItem.Empty -> VIEW_TYPE_EMPTY
            is StickerPanelItem.NoMatches -> VIEW_TYPE_NO_MATCHES
            is StickerPanelItem.Error -> VIEW_TYPE_ERROR
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_SECTION_HEADER -> SectionHeaderViewHolder(
                inflater.inflate(R.layout.item_sticker_pack_header, parent, false),
                onSectionOpen,
            )
            VIEW_TYPE_STICKER -> StickerViewHolder(
                inflater.inflate(R.layout.item_sticker, parent, false)
            )
            VIEW_TYPE_LOADING -> LoadingViewHolder(
                inflater.inflate(R.layout.item_sticker_loading, parent, false)
            )
            VIEW_TYPE_ERROR -> ErrorViewHolder(
                inflater.inflate(R.layout.item_sticker_error, parent, false),
                onRetry,
            )
            VIEW_TYPE_NO_MATCHES -> StatusViewHolder(
                inflater.inflate(R.layout.item_sticker_status, parent, false)
            )
            else -> EmptyViewHolder(
                inflater.inflate(R.layout.item_sticker_empty, parent, false),
                onAddByLink,
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is StickerPanelItem.SectionHeader -> (holder as SectionHeaderViewHolder).bind(item)
            is StickerPanelItem.Sticker -> (holder as StickerViewHolder).bind(item)
            is StickerPanelItem.Loading -> {}
            is StickerPanelItem.Empty -> {}
            is StickerPanelItem.NoMatches -> {}
            is StickerPanelItem.Error -> (holder as ErrorViewHolder).bind()
        }
    }

    /**
     * Загружает изображение в ImageView, пробуя URL-ы по приоритету:
     * 1. directUrl (если не пустой)
     * 2. gRPC GetTempDownloadUrl через getFileUrl
     * Cache keys и callbacks включают область endpoint+user.
     */
    private fun loadStickerImage(imageView: ImageView, fileId: String, directUrl: String, size: Int) {
        if (fileId.isBlank()) {
            Log.w(TAG, "loadStickerImage: fileId is blank, skipping")
            return
        }

        val direct = directUrl.takeIf(String::isNotBlank)
        ImageLoadHelper.loadByFileId(
            imageView = imageView,
            fileId = fileId,
            getUrlCallback = { direct ?: getFileUrl(fileId) },
            size = size,
            fallbackUrlCallback = direct?.let { { getFileUrl(fileId) } },
            onError = { Log.e(TAG, "loadStickerImage: failed to load sticker $fileId") },
        )
    }

    inner class SectionHeaderViewHolder(
        itemView: View,
        private val onSectionOpen: (String) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val coverImage: ImageView = itemView.findViewById(R.id.packCoverImage)
        private val nameText: TextView = itemView.findViewById(R.id.packNameText)
        private val countText: TextView = itemView.findViewById(R.id.packCountText)
        private val openButton: View = itemView.findViewById(R.id.packOpenButton)

        fun bind(header: StickerPanelItem.SectionHeader) {
            nameText.text = header.title
            countText.text = itemView.context.resources.getQuantityString(
                R.plurals.sticker_count,
                header.stickerCount,
                header.stickerCount
            )

            if (header.coverFileId.isNotBlank()) {
                coverImage.visibility = View.VISIBLE
                loadStickerImage(coverImage, header.coverFileId, "", 64)
            } else {
                coverImage.visibility = View.GONE
            }

            val packId = header.packId
            openButton.visibility = if (packId == null) View.GONE else View.VISIBLE
            openButton.setOnClickListener(if (packId == null) null else View.OnClickListener { onSectionOpen(packId) })
        }
    }

    inner class StickerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val imageView: ImageView = itemView.findViewById(R.id.stickerImageView)
        private var longPressRunnable: Runnable? = null
        private var longPressTriggered = false
        private var downX = 0f
        private var downY = 0f
        private var scrolling = false

        fun bind(item: StickerPanelItem.Sticker) {
            val sticker = item.stickerInfo
            // Используем оригинальный fileId — превью не имеют записи в БД и не доступны
            val fileId = sticker.fileId

            Log.d(TAG, "StickerViewHolder.bind: id=${sticker.id}, fileId=$fileId")

            loadStickerImage(imageView, fileId, "", 128)

            itemView.setOnClickListener {
                onStickerClick(sticker)
            }

            val touchSlop = ViewConfiguration.get(itemView.context).scaledTouchSlop

            itemView.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        longPressTriggered = false
                        scrolling = false
                        downX = event.rawX
                        downY = event.rawY
                        longPressRunnable = Runnable {
                            longPressTriggered = true
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            onStickerLongPress(sticker)
                        }
                        v.postDelayed(longPressRunnable!!, LONG_PRESS_DURATION_MS)
                        v.isPressed = true
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!longPressTriggered && !scrolling) {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            if (dx * dx + dy * dy > touchSlop * touchSlop) {
                                scrolling = true
                                longPressRunnable?.let { v.removeCallbacks(it) }
                                longPressRunnable = null
                                v.isPressed = false
                            }
                        }
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        longPressRunnable?.let { v.removeCallbacks(it) }
                        longPressRunnable = null
                        if (!longPressTriggered && !scrolling) {
                            v.performClick()
                        }
                        longPressTriggered = false
                        scrolling = false
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        longPressRunnable?.let { v.removeCallbacks(it) }
                        longPressRunnable = null
                        longPressTriggered = false
                        scrolling = false
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    else -> false
                }
            }
        }
    }

    class LoadingViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)
    class StatusViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)

    class EmptyViewHolder(
        itemView: View,
        private val onAddByLink: () -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        init {
            itemView.findViewById<View>(R.id.stickerEmptyAddButton).setOnClickListener { onAddByLink() }
        }
    }

    class ErrorViewHolder(
        itemView: View,
        private val onRetry: () -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        fun bind() {
            itemView.findViewById<View>(R.id.stickerErrorRetryButton).setOnClickListener { onRetry() }
        }
    }

    private class DiffCallback : DiffUtil.ItemCallback<StickerPanelItem>() {
        override fun areItemsTheSame(oldItem: StickerPanelItem, newItem: StickerPanelItem): Boolean {
            return when {
                oldItem is StickerPanelItem.SectionHeader && newItem is StickerPanelItem.SectionHeader ->
                    oldItem.sectionId == newItem.sectionId
                oldItem is StickerPanelItem.Sticker && newItem is StickerPanelItem.Sticker ->
                    oldItem.sectionId == newItem.sectionId && oldItem.stickerInfo.id == newItem.stickerInfo.id
                oldItem is StickerPanelItem.Loading && newItem is StickerPanelItem.Loading -> true
                oldItem is StickerPanelItem.Empty && newItem is StickerPanelItem.Empty -> true
                oldItem is StickerPanelItem.NoMatches && newItem is StickerPanelItem.NoMatches -> true
                oldItem is StickerPanelItem.Error && newItem is StickerPanelItem.Error -> true
                else -> false
            }
        }

        override fun areContentsTheSame(oldItem: StickerPanelItem, newItem: StickerPanelItem): Boolean {
            return oldItem == newItem
        }
    }
}
