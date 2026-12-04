package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityFolderChatPickerBinding
import com.barkfluff.client.databinding.ItemPickerChatBinding
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.utils.AvatarLoader
import kotlinx.coroutines.launch
import dagger.hilt.android.AndroidEntryPoint

/**
 * Полноэкранный экран мультивыбора чатов для добавления в папку.
 * Возвращает выбранные ID через RESULT_SELECTED_CHAT_IDS.
 */
@AndroidEntryPoint
class FolderChatPickerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_SELECTED = "initial_selected"
        const val RESULT_SELECTED_CHAT_IDS = "selected_chat_ids"
        private const val TAG = "FolderChatPicker"
        private const val STATE_SELECTED_IDS = "folder_picker_selected_ids"
        private const val STATE_LIST_POSITION = "folder_picker_list_position"
        private const val STATE_LIST_OFFSET = "folder_picker_list_offset"
    }

    private lateinit var binding: ActivityFolderChatPickerBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var adapter: PickerAdapter

    private var allChats: List<ChatSummary> = emptyList()
    private val selectedIds = LinkedHashSet<String>()
    private var restoredListPosition: Int? = null
    private var restoredListOffset = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityFolderChatPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        globalParam = GlobalParam(this)

        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList(STATE_SELECTED_IDS)?.let(selectedIds::addAll)
            restoredListPosition = savedInstanceState.getInt(STATE_LIST_POSITION, -1).takeIf { it >= 0 }
            restoredListOffset = savedInstanceState.getInt(STATE_LIST_OFFSET)
        } else {
            intent.getStringArrayListExtra(EXTRA_INITIAL_SELECTED)?.let { selectedIds.addAll(it) }
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        adapter = PickerAdapter()
        binding.chatsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.chatsRecyclerView.adapter = adapter

        binding.doneButton.setOnClickListener {
            val data = Intent().putStringArrayListExtra(RESULT_SELECTED_CHAT_IDS, ArrayList(selectedIds))
            setResult(Activity.RESULT_OK, data)
            finish()
        }

        loadChats()
        updateToolbarTitle()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!this::binding.isInitialized) {
            super.onSaveInstanceState(outState)
            return
        }
        outState.putStringArrayList(STATE_SELECTED_IDS, ArrayList(selectedIds))
        val layoutManager = binding.chatsRecyclerView.layoutManager as? LinearLayoutManager
        val firstPosition = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        outState.putInt(STATE_LIST_POSITION, firstPosition)
        outState.putInt(
            STATE_LIST_OFFSET,
            if (firstPosition != RecyclerView.NO_POSITION) layoutManager?.findViewByPosition(firstPosition)?.top ?: 0 else 0,
        )
        super.onSaveInstanceState(outState)
    }

    private fun updateToolbarTitle() {
        val n = selectedIds.size
        binding.toolbar.title = if (n == 0) {
            getString(R.string.folder_chat_picker_select_chats)
        } else {
            getString(R.string.folder_chat_picker_selected, n)
        }
    }

    private fun loadChats() {
        binding.loadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = chatDirectoryGateway.chats(size = 100)
            binding.loadingIndicator.visibility = View.GONE
            if (result.isFailure) {
                Toast.makeText(this@FolderChatPickerActivity, R.string.folder_chat_load_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            allChats = result.getOrNull()?.chats ?: emptyList()
            adapter.notifyDataSetChanged()
            restoreListPosition()
        }
    }

    private fun restoreListPosition() {
        val position = restoredListPosition ?: return
        restoredListPosition = null
        (binding.chatsRecyclerView.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset(position, restoredListOffset)
    }

    private inner class PickerAdapter : RecyclerView.Adapter<PickerAdapter.VH>() {

        override fun getItemCount() = allChats.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemPickerChatBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(allChats[position])
        }

        inner class VH(val binding: ItemPickerChatBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind(chat: ChatSummary) {
                val title = if (chat.title.isNotBlank()) chat.title else getString(R.string.chat_default_title)
                binding.chatTitle.text = title

                val avatarFileId = chat.picturePreviewFileId.ifBlank { chat.pictureFileId }
                AvatarLoader.showPlaceholder(binding.chatAvatarPlaceholder, title, chat.id.hashCode().toLong())
                binding.chatAvatar.visibility = View.GONE
                if (avatarFileId.isNotBlank()) {
                    AvatarLoader.loadByFileId(
                        imageView = binding.chatAvatar,
                        placeholderView = binding.chatAvatarPlaceholder,
                        fileId = avatarFileId,
                        displayName = title,
                        userId = chat.id.hashCode().toLong(),
                        size = 64
                    ) {
                        val r = fileMediaGateway.downloadUrl(avatarFileId)
                        if (r.isSuccess) r.getOrNull() else null
                    }
                }

                val isSelected = chat.id in selectedIds
                binding.checkBox.isChecked = isSelected
                binding.root.setOnClickListener {
                    if (chat.id in selectedIds) selectedIds.remove(chat.id) else selectedIds.add(chat.id)
                    binding.checkBox.isChecked = chat.id in selectedIds
                    updateToolbarTitle()
                }
            }
        }
    }
}
