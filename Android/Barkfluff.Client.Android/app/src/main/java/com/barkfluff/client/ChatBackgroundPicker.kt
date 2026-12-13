package com.barkfluff.client

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.adapter.ChatBackgroundAdapter
import com.barkfluff.client.adapter.ChatBackgroundItem
import com.google.android.material.dialog.MaterialAlertDialogBuilder

internal fun AppCompatActivity.showChatBackgroundPicker(
    fileIds: List<String>,
    current: String?,
    getFileUrl: suspend (String) -> String?,
    applySelection: (String) -> Unit,
) {
    lateinit var previews: ChatBackgroundAdapter
    previews = ChatBackgroundAdapter(
        scope = lifecycleScope,
        getFileUrl = getFileUrl,
        onSelect = { previews.selectedFileId = it },
        defaultLabel = R.string.profile_use_global_background,
    )
    previews.selectedFileId = current?.takeIf { it in fileIds }.orEmpty()
    previews.submitList((listOf("") + fileIds).distinct().map(::ChatBackgroundItem))
    val grid = RecyclerView(this).apply {
        val inset = (12 * resources.displayMetrics.density).toInt()
        setPadding(inset, inset, inset, inset)
        clipToPadding = false
        layoutManager = GridLayoutManager(context, if (resources.configuration.screenWidthDp < 380) 2 else 3)
        adapter = previews
        scrollToPosition(previews.currentList.indexOfFirst { it.fileId == previews.selectedFileId })
    }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.profile_chat_background)
        .setView(grid)
        .setNegativeButton(R.string.btn_cancel, null)
        .setPositiveButton(R.string.btn_apply) { _, _ -> applySelection(previews.selectedFileId) }
        .show()
}
