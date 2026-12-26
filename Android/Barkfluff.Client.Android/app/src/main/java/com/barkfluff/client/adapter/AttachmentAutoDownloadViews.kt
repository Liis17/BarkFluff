package com.barkfluff.client.adapter

import android.graphics.Rect
import android.view.View
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import barkfluff.shared.Shared
import com.barkfluff.client.data.AutoDownloadSettingsStore
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** View/lifecycle bridge shared by message rows and profile/gallery rows. */
class AttachmentAutoDownloadViews(
    loader: AttachmentLoader,
    owner: LifecycleOwner,
    settings: AutoDownloadSettingsStore,
    network: AutoDownloadNetworkState,
) {
    private val controller = AttachmentAutoDownloadController(loader, owner.lifecycleScope) { attachment ->
        withContext(Dispatchers.IO) { loader.fileForDisplay(attachment) }
    }
    private val bounds = Rect()
    private val views = mutableMapOf<View, AttachmentAutoDownloadController.Binding>()
    private var recyclerView: RecyclerView? = null
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { refresh() }
    // The profile scrolls its parent, while chat rows scroll inside RecyclerView.
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { refresh() }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { views[view]?.setVisible(isVisible(view)) }
        override fun onViewDetachedFromWindow(view: View) { views[view]?.setVisible(false) }
    }

    init {
        controller.update(settings.settings.value, network.network.value)
        owner.lifecycleScope.launch {
            // The translucent viewer leaves the chat STARTED while it streams the same video.
            owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                controller.update(settings.settings.value, network.network.value)
                refresh()
                controller.setActive(true)
                try {
                    combine(settings.settings, network.network) { config, connection -> config to connection }
                        .collect { (config, connection) -> controller.update(config, connection) }
                } finally {
                    controller.setActive(false)
                }
            }
        }
    }

    fun recheck(fileIds: Set<String>) = controller.recheck(fileIds)

    fun bind(
        view: View,
        attachment: Shared.MessageAttachment,
        replayOnLookup: Boolean = false,
        onState: (AttachmentDownloadState) -> Unit,
    ) {
        views.remove(view)?.close()
        view.removeOnAttachStateChangeListener(attachListener)
        views[view] = controller.bind(attachment, onState).also { it.replayOnLookup = replayOnLookup }
        view.addOnAttachStateChangeListener(attachListener)
        views[view]?.setVisible(isVisible(view))
    }

    fun attach(recyclerView: RecyclerView) {
        this.recyclerView = recyclerView
        recyclerView.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        recyclerView.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        refresh()
    }

    fun detach(recyclerView: RecyclerView) {
        if (recyclerView.viewTreeObserver.isAlive) recyclerView.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
        if (recyclerView.viewTreeObserver.isAlive) recyclerView.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        this.recyclerView = null
        views.keys.toList().forEach(::remove)
    }

    fun recycleTree(root: View) {
        views.keys.filter { it === root || isDescendant(it, root) }.forEach(::remove)
    }

    fun cancelDownload(view: View) {
        views[view]?.cancelDownload()
    }

    fun setManualDownloading(view: View, value: Boolean) {
        views[view]?.setManualDownloading(value)
    }

    private fun isVisible(view: View) = recyclerView != null && view.isAttachedToWindow &&
        view.isShown && view.getGlobalVisibleRect(bounds)

    fun refresh() {
        views.forEach { (view, binding) -> binding.setVisible(isVisible(view)) }
    }

    private fun remove(view: View) {
        views.remove(view)?.close()
        view.removeOnAttachStateChangeListener(attachListener)
    }

    private fun isDescendant(view: View, root: View): Boolean {
        var parent = view.parent
        while (parent is View) {
            if (parent === root) return true
            parent = parent.parent
        }
        return false
    }
}
