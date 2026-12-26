package com.barkfluff.client

import android.content.ContentResolver
import android.content.ContentUris
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.barkfluff.client.databinding.QuickMediaStripBinding
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.StickerCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class QuickMediaPicker(
    private val host: FrameLayout,
    private val scope: CoroutineScope,
    private val userId: Long,
    private val canSend: () -> Boolean,
    private val stickerUrl: suspend (String) -> String?,
    private val send: (QuickMedia) -> Unit,
) {
    private val context = host.context
    private val selection = QuickMediaSelection()
    private val cells = mutableMapOf<ImageView, QuickMedia>()
    private var strip: QuickMediaStripBinding? = null
    private var loading: Job? = null
    private var source: View? = null
    private var highlighted: ImageView? = null
    private var commit: ((QuickMedia) -> Unit)? = null

    fun bind(button: View, photos: Boolean) {
        // Observe the native press sequence without replacing the button's click handling.
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancel()
                    source = view
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancel()
                MotionEvent.ACTION_MOVE -> if (source == view && strip != null) {
                    val hit = hitTest(event)
                    if (hit !== highlighted) {
                        highlighted = hit
                        selection.move(cells[hit])
                        cells.keys.forEach { it.alpha = if (hit == null || hit == it) 1f else 0.45f }
                        strip?.preview?.apply {
                            setImageDrawable(hit?.drawable?.constantState?.newDrawable())
                            visibility = if (hit == null) View.INVISIBLE else View.VISIBLE
                        }
                    }
                }
                MotionEvent.ACTION_UP -> if (source == view) {
                    val item = selection.finish(cells[hitTest(event)])
                    val action = commit
                    cancel()
                    if (item != null && view.isShown && view.isEnabled && canSend()) action?.invoke(item)
                }
            }
            false
        }
        button.setOnLongClickListener {
            if (source === it) open(it, photos)
            true
        }
    }

    private fun hitTest(event: MotionEvent): ImageView? {
        val location = IntArray(2)
        return cells.keys.firstOrNull { cell ->
            cell.getLocationOnScreen(location)
            event.rawX >= location[0] && event.rawX < location[0] + cell.width &&
                event.rawY >= location[1] && event.rawY < location[1] + cell.height
        }
    }

    fun cancel() {
        loading?.cancel()
        loading = null
        selection.finish(null)
        highlighted = null
        cells.clear()
        strip?.let { host.removeView(it.root) }
        strip = null
        source = null
        commit = null
    }

    private fun open(button: View, photos: Boolean) {
        if (!canSend()) {
            Toast.makeText(context, R.string.quick_media_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val token = MediaSessionGate.capture(FileCache.currentScopeId()) ?: return
        commit = { if (MediaSessionGate.isCurrent(token)) send(it) }
        val panel = QuickMediaStripBinding.inflate(LayoutInflater.from(context), host, false)
        strip = panel
        val position = IntArray(2)
        button.getLocationInWindow(position)
        val top = position[1]
        host.getLocationInWindow(position)
        val available = top - position[1]
        val density = context.resources.displayMetrics.density
        panel.preview.layoutParams.height = (available - (132 * density).toInt())
            .coerceIn(0, panel.preview.layoutParams.height)
        val params = panel.root.layoutParams as FrameLayout.LayoutParams
        params.gravity = Gravity.BOTTOM
        params.bottomMargin = host.height - available
        host.addView(panel.root, params)

        val limit = (host.width / (64 * density)).toInt().coerceIn(1, 6)
        val empty = if (photos) R.string.quick_media_no_photos else R.string.quick_media_no_stickers
        loading = scope.launch {
            val items = if (photos) recentPhotos(limit) else withContext(Dispatchers.IO) {
                val ids = StickerCache.recentStickerIds(userId)
                if (ids.isEmpty()) emptyList() else recentQuickStickers(ids, StickerCache.loadPacks().orEmpty()).take(limit)
            }
            if (!MediaSessionGate.isCurrent(token) || strip !== panel) return@launch
            var remaining = items.size
            if (remaining == 0) panel.hint.setText(empty)
            items.forEach { item ->
                val cell = ImageView(context)
                cell.scaleType = ImageView.ScaleType.FIT_CENTER
                val padding = (4 * density).toInt()
                cell.setPadding(padding, padding, padding, padding)
                panel.choices.addView(cell, LinearLayout.LayoutParams(host.width / limit, LinearLayout.LayoutParams.MATCH_PARENT))
                fun ready(success: Boolean) {
                    if (strip !== panel || !MediaSessionGate.isCurrent(token)) return
                    remaining--
                    if (success) {
                        cells[cell] = item
                        if (highlighted != null) cell.alpha = 0.45f
                        panel.hint.setText(R.string.quick_media_hint)
                    } else if (remaining == 0 && cells.isEmpty()) panel.hint.setText(empty)
                }
                val size = (132 * density).toInt()
                when (item) {
                    is QuickMedia.Photo -> launch {
                        val bitmap = withContext(Dispatchers.IO) {
                            runCatching { context.contentResolver.loadThumbnail(item.uri, Size(size, size), null) }.getOrNull()
                        }
                        cell.setImageBitmap(bitmap)
                        ready(bitmap != null)
                    }
                    is QuickMedia.Sticker -> ImageLoadHelper.loadByFileId(
                        cell, item.info.fileId, { stickerUrl(item.info.fileId) },
                        onSuccess = { ready(true) }, onError = { ready(false) },
                        size = size, expectedSessionToken = token,
                    )
                }
            }
        }
    }

    private suspend fun recentPhotos(limit: Int) = withContext(Dispatchers.IO) {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val id = MediaStore.Images.Media._ID
        // MediaStore applies the current grant, including partial access. Never request permissions here.
        try {
            val args = Bundle().apply {
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Images.Media.DATE_ADDED, id))
                putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            }
            context.contentResolver.query(collection, arrayOf(id, MediaStore.Images.Media.DATE_ADDED), args, null)?.use { cursor ->
                buildList {
                    while (size < limit && cursor.moveToNext()) {
                        add(QuickMedia.Photo(ContentUris.withAppendedId(collection, cursor.getLong(0))))
                    }
                }
            }.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
    }
}
