package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.app.Activity
import android.content.res.ColorStateList
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.chatlist.FolderIconCatalog
import com.barkfluff.client.chatlist.folderVectorResId
import com.barkfluff.client.databinding.ActivityFolderEditBinding
import com.barkfluff.client.databinding.ItemFolderIconBinding
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.google.android.material.color.MaterialColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/**
 * Создание/редактирование одной папки чатов.
 * Поля: имя, иконка (векторная из пака Icons/ с emoji-фолбэком), список чатов (через FolderChatPickerActivity).
 */
@AndroidEntryPoint
class FolderEditActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FOLDER_ID = "folder_id"        // null/missing = create
        const val EXTRA_FOLDER_NAME = "folder_name"
        const val EXTRA_FOLDER_ICON = "folder_icon"
        const val EXTRA_FOLDER_ICON_KEY = "folder_icon_key"
        const val EXTRA_FOLDER_CHATS = "folder_chats"   // ArrayList<String>
        private const val STATE_SELECTED_ICON = "selected_icon"
        private const val STATE_SELECTED_ICON_KEY = "selected_icon_key"
        private const val STATE_SELECTED_CHAT_IDS = "selected_chat_ids"

    }

    private lateinit var binding: ActivityFolderEditBinding
    private val folderEditViewModel: FolderEditViewModel by viewModels()

    private var folderId: String? = null
    private var selectedIcon: String = ""
    private var selectedIconKey: String = ""
    private var selectedChatIds: MutableList<String> = mutableListOf()

    private val chatPickerLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val ids = result.data?.getStringArrayListExtra(FolderChatPickerActivity.RESULT_SELECTED_CHAT_IDS) ?: arrayListOf()
            selectedChatIds = ids.toMutableList()
            updateChatsCount()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityFolderEditBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()

        folderId = intent.getStringExtra(EXTRA_FOLDER_ID)
        val initialName = intent.getStringExtra(EXTRA_FOLDER_NAME).orEmpty()
        selectedIcon = savedInstanceState?.getString(STATE_SELECTED_ICON)
            ?: intent.getStringExtra(EXTRA_FOLDER_ICON).orEmpty()
        selectedIconKey = savedInstanceState?.getString(STATE_SELECTED_ICON_KEY)
            ?: intent.getStringExtra(EXTRA_FOLDER_ICON_KEY).orEmpty()
        selectedChatIds = savedInstanceState?.getStringArrayList(STATE_SELECTED_CHAT_IDS)?.toMutableList()
            ?: intent.getStringArrayListExtra(EXTRA_FOLDER_CHATS)?.toMutableList()
            ?: mutableListOf()

        binding.toolbar.title = if (folderId == null) {
            getString(R.string.folder_new_title)
        } else {
            getString(R.string.folder_edit_existing_title)
        }
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.deleteButton.visibility = if (folderId != null) View.VISIBLE else View.GONE

        binding.nameInput.setText(initialName)
        setupIconsGrid()
        updateChatsCount()

        binding.managechatsButton.setOnClickListener {
            val intent = Intent(this, FolderChatPickerActivity::class.java)
                .putStringArrayListExtra(
                    FolderChatPickerActivity.EXTRA_INITIAL_SELECTED,
                    ArrayList(selectedChatIds)
                )
            chatPickerLauncher.launch(intent)
        }

        binding.saveButton.setOnClickListener { onSaveClicked() }
        binding.deleteButton.setOnClickListener { confirmDelete() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                folderEditViewModel.state.collect { state ->
                    val busyOrFinished = state == FolderEditOperationState.Saving ||
                        state == FolderEditOperationState.Deleting ||
                        state == FolderEditOperationState.Saved ||
                        state == FolderEditOperationState.Deleted ||
                        state == FolderEditOperationState.Uncertain
                    binding.saveButton.isEnabled = !busyOrFinished
                    binding.deleteButton.isEnabled = !busyOrFinished
                    when (state) {
                        FolderEditOperationState.Saved, FolderEditOperationState.Deleted -> {
                            if (folderEditViewModel.claimResult()) {
                                setResult(Activity.RESULT_OK)
                                finish()
                            }
                        }
                        FolderEditOperationState.Failed -> if (folderEditViewModel.claimNotice() != null) {
                            Toast.makeText(this@FolderEditActivity, R.string.folder_save_error, Toast.LENGTH_SHORT).show()
                        }
                        FolderEditOperationState.Uncertain -> if (folderEditViewModel.claimNotice() != null) {
                            Toast.makeText(this@FolderEditActivity, R.string.folder_save_uncertain, Toast.LENGTH_LONG).show()
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SELECTED_ICON, selectedIcon)
        outState.putString(STATE_SELECTED_ICON_KEY, selectedIconKey)
        outState.putStringArrayList(STATE_SELECTED_CHAT_IDS, ArrayList(selectedChatIds))
        super.onSaveInstanceState(outState)
    }

    private fun setupIconsGrid() {
        binding.iconsRecyclerView.layoutManager = GridLayoutManager(this, 5)
        binding.iconsRecyclerView.adapter = IconsAdapter()
    }

    private fun updateChatsCount() {
        val n = selectedChatIds.size
        binding.chatsCount.text = when {
            n == 0 -> getString(R.string.folder_chats_empty)
            else -> resources.getQuantityString(R.plurals.folder_chat_count, n, n)
        }
    }

    private fun onSaveClicked() {
        val name = binding.nameInput.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            binding.nameInput.error = getString(R.string.folder_name_required)
            return
        }
        if (name.length > 64) {
            binding.nameInput.error = getString(R.string.folder_name_too_long)
            return
        }

        folderEditViewModel.save(folderId, name, selectedIcon, selectedChatIds.toList(), selectedIconKey)
    }

    private fun confirmDelete() {
        val id = folderId ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.folder_delete_title)
            .setMessage(R.string.folder_delete_message)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                folderEditViewModel.delete(id)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private inner class IconsAdapter : RecyclerView.Adapter<IconsAdapter.VH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemFolderIconBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(binding)
        }

        override fun getItemCount() = FolderIconCatalog.keys.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val key = FolderIconCatalog.keys[position]
            val isSelected = key == selectedIconKey
            val context = holder.binding.root.context
            holder.binding.iconImage.setImageResource(folderVectorResId(context, key))
            holder.binding.iconImage.imageTintList = ColorStateList.valueOf(
                MaterialColors.getColor(
                    holder.binding.root,
                    if (isSelected) com.google.android.material.R.attr.colorOnPrimaryContainer
                    else com.google.android.material.R.attr.colorOnSurfaceVariant,
                )
            )
            holder.binding.iconBackground.setBackgroundResource(R.drawable.bg_circle_btn)
            holder.binding.iconBackground.background?.setTint(
                MaterialColors.getColor(
                    holder.binding.root,
                    if (isSelected) com.google.android.material.R.attr.colorPrimaryContainer
                    else com.google.android.material.R.attr.colorSurfaceContainer,
                )
            )
            holder.binding.root.setOnClickListener {
                // Повторный тап снимает иконку: папка останется без иконки или с emoji старого клиента.
                selectedIconKey = if (isSelected) "" else key
                selectedIcon = if (isSelected) "" else FolderIconCatalog.emojiFor(key)
                notifyDataSetChanged()
            }
        }

        inner class VH(val binding: ItemFolderIconBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
