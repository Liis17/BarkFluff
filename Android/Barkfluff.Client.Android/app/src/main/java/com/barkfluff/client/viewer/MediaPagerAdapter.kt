package com.barkfluff.client.viewer

import android.graphics.drawable.Animatable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.doOnLayout
import androidx.recyclerview.widget.RecyclerView
import barkfluff.shared.Shared
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ItemMediaPageImageBinding
import com.barkfluff.client.databinding.ItemMediaPageVideoBinding
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.MediaSessionGate
import com.google.android.material.button.MaterialButton
import java.io.File

/** Если превью недоступно, оригинал запрашивается один раз после выбора страницы или по повтору. */
internal class PhotoPageLoad(private val loadOriginal: () -> Unit) {
    private var selected = false
    private var pending = false

    fun requestOriginal() {
        pending = !selected
        if (selected) loadOriginal()
    }

    fun select() {
        selected = true
        if (pending) requestOriginal()
    }

    fun leave() {
        selected = false
    }
}

/** Адаптер показывает фото и превью. Загрузкой GIF и видео управляет Activity. */
class MediaPagerAdapter(
    private val items: List<MediaGalleryItem>,
    private val downloadUrl: suspend (String) -> String?,
    private val onPageAttached: (Int, PageHolder) -> Unit,
    private val onVideoDoubleTap: (Boolean) -> Unit,
    private val onVideoTap: () -> Unit,
    private val onLoadRequested: (Int) -> Unit,
) : RecyclerView.Adapter<MediaPagerAdapter.PageHolder>() {

    override fun getItemCount() = items.size

    override fun getItemViewType(position: Int) = if (items[position].kind == MediaKind.VIDEO) TYPE_VIDEO else TYPE_IMAGE

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_VIDEO) VideoHolder(ItemMediaPageVideoBinding.inflate(inflater, parent, false))
        else ImageHolder(ItemMediaPageImageBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) = holder.bind(items[position])

    override fun onViewAttachedToWindow(holder: PageHolder) {
        holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { onPageAttached(it, holder) }
    }

    override fun onViewDetachedFromWindow(holder: PageHolder) {
        if (holder is ImageHolder) holder.leavePage()
    }

    override fun onViewRecycled(holder: PageHolder) = holder.release()

    abstract inner class PageHolder(
        root: View,
        private val progress: View,
        private val actionPanel: View,
        private val errorText: View,
        private val actionButton: MaterialButton,
    ) : RecyclerView.ViewHolder(root) {

        abstract fun bind(item: MediaGalleryItem)
        abstract fun release()

        fun showContent() {
            progress.visibility = View.GONE
            actionPanel.visibility = View.GONE
        }

        fun showLoading() {
            progress.visibility = View.VISIBLE
            actionPanel.visibility = View.GONE
        }

        fun showError(retry: () -> Unit = ::requestLoad) = showAction(R.string.action_retry, isError = true, retry)

        fun showPlay() = showAction(R.string.cd_play, isError = false, ::requestLoad)

        private fun showAction(text: Int, isError: Boolean, action: () -> Unit) {
            progress.visibility = View.GONE
            actionPanel.visibility = View.VISIBLE
            errorText.visibility = if (isError) View.VISIBLE else View.GONE
            actionButton.setText(text)
            actionButton.setOnClickListener { action() }
        }

        private fun requestLoad() {
            bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(onLoadRequested)
        }

        /** Ключ кеша всегда совпадает с загруженным файлом, иначе превью сошло бы в чате за оригинал. */
        protected fun load(view: ImageView, fileId: String, isVideo: Boolean = false, onSuccess: () -> Unit, onError: () -> Unit) {
            // Callback хранится в статическом кеше URL и не должен удерживать holder.
            val resolveUrl = downloadUrl
            ImageLoadHelper.loadByFileId(
                imageView = view,
                fileId = fileId,
                getUrlCallback = { resolveUrl(fileId) },
                size = PREVIEW_SIZE,
                isVideo = isVideo,
                onSuccess = onSuccess,
                onError = onError,
            )
        }
    }

    inner class ImageHolder(private val binding: ItemMediaPageImageBinding) : PageHolder(
        binding.root, binding.loadingProgress, binding.actionPanel, binding.errorText, binding.actionButton,
    ) {
        private var gifRequest: Any? = null
        private var photo: PhotoPageLoad? = null

        init {
            binding.photoView.maximumScale = 5f
            binding.photoView.mediumScale = 2.5f
        }

        override fun bind(item: MediaGalleryItem) {
            release()
            binding.photoView.setImageDrawable(null)
            binding.photoView.contentDescription = item.fileName
            val preview = item.previewId
            if (item.kind == MediaKind.GIF) {
                // Загрузку, ошибку и оригинал GIF показывает Activity, превью их не перекрывает.
                showContent()
                if (preview != null) load(binding.photoView, preview, onSuccess = {}, onError = {})
                return
            }
            showLoading()
            val page = PhotoPageLoad {
                showLoading()
                load(binding.photoView, item.fileId, onSuccess = ::showContent, onError = ::showPhotoError)
            }
            photo = page
            val cached = FileCache.getFile(item.fileId)
            when {
                cached != null -> {
                    val session = MediaSessionGate.capture(FileCache.currentScopeId()) ?: return
                    binding.photoView.doOnLayout {
                        if (photo !== page) return@doOnLayout
                        val attachment = Shared.MessageAttachment.newBuilder()
                            .setFileId(item.fileId).setType(Shared.MessageAttachmentType.IMAGE).build()
                        ImageLoadHelper.loadLocal(
                            binding.photoView, attachment, cached, expectedSessionToken = session,
                            onSuccess = ::showContent, onError = ::showPhotoError,
                        )
                    }
                }
                preview != null -> load(binding.photoView, preview, onSuccess = ::showContent, onError = page::requestOriginal)
                else -> page.requestOriginal()
            }
        }

        fun showPhoto() {
            photo?.select()
        }

        private fun showPhotoError() = showError { photo?.requestOriginal() }

        /** Превью GIF статичное, анимируется только оригинал. */
        fun showGif(item: MediaGalleryItem, file: File) {
            if (gifRequest != null) return
            val request = Any()
            gifRequest = request
            val attachment = Shared.MessageAttachment.newBuilder()
                .setFileId(item.fileId)
                .setType(Shared.MessageAttachmentType.GIF)
                .build()
            // Размер декодирования берётся из View, до первого layout он нулевой.
            binding.photoView.doOnLayout {
                if (gifRequest !== request) return@doOnLayout
                ImageLoadHelper.loadLocal(
                    binding.photoView, attachment, file,
                    onSuccess = {
                        if (gifRequest !== request) return@loadLocal
                        showContent()
                        (binding.photoView.drawable as? Animatable)?.start()
                    },
                    onError = {
                        if (gifRequest !== request) return@loadLocal
                        gifRequest = null
                        showError()
                    },
                )
            }
        }

        fun leavePage() {
            photo?.leave()
            // У соседней страницы с фото или статичным превью загрузка продолжается.
            if (gifRequest == null) return
            gifRequest = null
            binding.photoView.tag = null
            (binding.photoView.drawable as? Animatable)?.stop()
        }

        override fun release() {
            leavePage()
            photo = null
            binding.photoView.tag = null
        }
    }

    inner class VideoHolder(private val binding: ItemMediaPageVideoBinding) : PageHolder(
        binding.root, binding.loadingProgress, binding.actionPanel, binding.errorText, binding.actionButton,
    ) {
        val playerView get() = binding.playerView

        init {
            binding.root.setOnClickListener { onVideoTap() }
            val detector = android.view.GestureDetector(itemView.context, object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: android.view.MotionEvent) = true
                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                    if (playerView.player != null) binding.root.performClick()
                    return true
                }
                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    if (playerView.player != null) onVideoDoubleTap(e.x >= itemView.width / 2f)
                    return true
                }
            })
            binding.root.setOnTouchListener { _, event -> detector.onTouchEvent(event); true }
        }

        override fun bind(item: MediaGalleryItem) {
            binding.previewImage.tag = null
            binding.previewImage.setImageDrawable(null)
            showPreview(true)
            showContent()
            val preview = item.previewId
            when {
                preview != null -> load(binding.previewImage, preview, onSuccess = {}, onError = {})
                FileCache.hasFile(item.cacheKey) ->
                    load(binding.previewImage, item.cacheKey, isVideo = true, onSuccess = {}, onError = {})
            }
        }

        fun showPreview(visible: Boolean) {
            binding.previewImage.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }

        override fun release() {
            binding.previewImage.tag = null
            playerView.player = null
        }
    }

    private companion object {
        const val TYPE_IMAGE = 0
        const val TYPE_VIDEO = 1
        const val PREVIEW_SIZE = 1024
    }
}
