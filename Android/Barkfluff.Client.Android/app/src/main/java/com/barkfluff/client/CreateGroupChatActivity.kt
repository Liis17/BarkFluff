package com.barkfluff.client

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import barkfluff.files.FilesApiOuterClass
import com.barkfluff.client.adapter.GroupMemberPickerAdapter
import com.barkfluff.client.adapter.SelectedGroupMemberAdapter
import com.barkfluff.client.databinding.ActivityCreateGroupChatBinding
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.yalantis.ucrop.UCrop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@AndroidEntryPoint
class CreateGroupChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCreateGroupChatBinding
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var adapter: GroupMemberPickerAdapter
    private lateinit var selectedAdapter: SelectedGroupMemberAdapter
    private val selectedUsers = linkedMapOf<Long, UserProfile>()
    private var searchResults: List<UserProfile> = emptyList()
    private var searchJob: Job? = null
    private var avatarUri: Uri? = null

    private val pickAvatar = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(::startUCrop)
    }

    private val cropAvatar = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handleCropResult(result)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCreateGroupChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()

        adapter = GroupMemberPickerAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onToggle = ::toggleUser,
        )
        selectedAdapter = SelectedGroupMemberAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onRemove = ::toggleUser,
        )
        binding.usersRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.usersRecyclerView.adapter = adapter
        binding.selectedUsersRecyclerView.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.selectedUsersRecyclerView.adapter = selectedAdapter
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.avatarButton.setOnClickListener { pickAvatar.launch("image/*") }
        binding.createButton.setOnClickListener { createGroup() }
        binding.searchEditText.doAfterTextChanged { query -> scheduleSearch(query?.toString().orEmpty()) }
        binding.titleEditText.doAfterTextChanged { value ->
            val hasTitle = !value?.toString().isNullOrBlank()
            binding.createButton.isEnabled = hasTitle
            if (hasTitle) binding.titleLayout.error = null
        }
    }

    private fun scheduleSearch(rawQuery: String) {
        searchJob?.cancel()
        binding.loadingIndicator.visibility = View.GONE
        val query = rawQuery.trim()
        if (query.length < 3) {
            searchResults = emptyList()
            adapter.submit(searchResults, selectedUsers.keys)
            return
        }
        searchJob = lifecycleScope.launch {
            delay(300)
            binding.loadingIndicator.visibility = View.VISIBLE
            val users = userDirectoryGateway.search(query).getOrDefault(emptyList())
            searchResults = users.filter { it.userId != com.barkfluff.client.data.GlobalParam(this@CreateGroupChatActivity).userId }
            adapter.submit(searchResults, selectedUsers.keys)
            binding.loadingIndicator.visibility = View.GONE
        }
    }

    private fun toggleUser(user: UserProfile) {
        if (selectedUsers.remove(user.userId) == null) selectedUsers[user.userId] = user
        adapter.submit(searchResults, selectedUsers.keys)
        val hasSelection = selectedUsers.isNotEmpty()
        binding.selectedHeading.visibility = if (hasSelection) View.VISIBLE else View.GONE
        binding.selectedUsersRecyclerView.visibility = if (hasSelection) View.VISIBLE else View.GONE
        selectedAdapter.submit(selectedUsers.values.toList())
    }

    private fun startUCrop(uri: Uri) {
        val destinationUri = Uri.fromFile(File(cacheDir, "cropped_group_avatar_${System.currentTimeMillis()}.jpg"))
        val options = UCrop.Options().apply {
            setCompressionFormat(Bitmap.CompressFormat.JPEG)
            setCompressionQuality(80)
            withAspectRatio(1f, 1f)
            withMaxResultSize(512, 512)
        }
        cropAvatar.launch(
            UCrop.of(uri, destinationUri)
                .withAspectRatio(1f, 1f)
                .withMaxResultSize(512, 512)
                .withOptions(options)
                .getIntent(this)
        )
    }

    private fun handleCropResult(result: ActivityResult) {
        if (result.resultCode == RESULT_OK && result.data != null) {
            UCrop.getOutput(result.data!!)?.let { uri ->
                avatarUri = uri
                binding.groupAvatarPreview.setImageURI(uri)
                binding.groupAvatarPreview.visibility = View.VISIBLE
                binding.avatarPlaceholder.visibility = View.GONE
            }
        } else if (result.resultCode == UCrop.RESULT_ERROR && result.data != null) {
            Toast.makeText(this, UCrop.getError(result.data!!)?.message ?: getString(R.string.create_group_avatar_failed), Toast.LENGTH_LONG).show()
        }
    }

    private fun createGroup() {
        val title = binding.titleEditText.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            binding.titleLayout.error = getString(R.string.create_group_name_required)
            return
        }
        if (selectedUsers.isEmpty()) {
            Toast.makeText(this, R.string.create_group_members_required, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            binding.createButton.isEnabled = false
            binding.loadingIndicator.visibility = View.VISIBLE
            val pictureId = avatarUri?.let { uploadAvatar(it) }
            if (avatarUri != null && pictureId == null) {
                binding.createButton.isEnabled = true
                binding.loadingIndicator.visibility = View.GONE
                return@launch
            }
            val result = chatDirectoryGateway.createGroup(selectedUsers.keys.toList(), title, pictureId)
            result.onSuccess { chat ->
                startActivity(Intent(this@CreateGroupChatActivity, ChatActivity::class.java).apply {
                    putExtra("chat_id", chat.id)
                    putExtra("chat_title", chat.title)
                    putExtra("is_group_chat", true)
                })
                finish()
            }.onFailure {
                Toast.makeText(this@CreateGroupChatActivity, getString(R.string.create_group_failed, it.message.orEmpty()), Toast.LENGTH_LONG).show()
            }
            binding.createButton.isEnabled = true
            binding.loadingIndicator.visibility = View.GONE
        }
    }

    private suspend fun uploadAvatar(uri: Uri): String? {
        val bytes = withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)?.use { it.readBytes() } }
        if (bytes == null) return null
        val result = fileMediaGateway.upload(bytes, FilesApiOuterClass.UploadFileType.CHAT_PICTURE)
        if (result.isFailure) Toast.makeText(this, R.string.create_group_avatar_failed, Toast.LENGTH_LONG).show()
        return result.getOrNull()
    }

    override fun onDestroy() {
        searchJob?.cancel()
        super.onDestroy()
    }
}
