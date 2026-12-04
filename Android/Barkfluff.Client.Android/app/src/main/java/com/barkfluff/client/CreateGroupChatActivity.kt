package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import barkfluff.files.FilesApiOuterClass
import com.barkfluff.client.adapter.GroupMemberPickerAdapter
import com.barkfluff.client.adapter.SelectedGroupMemberAdapter
import com.barkfluff.client.databinding.ActivityCreateGroupChatBinding
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.search.SearchViewModel
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.yalantis.ucrop.UCrop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@AndroidEntryPoint
class CreateGroupChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCreateGroupChatBinding
    private val searchViewModel: SearchViewModel by viewModels()
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var adapter: GroupMemberPickerAdapter
    private lateinit var selectedAdapter: SelectedGroupMemberAdapter
    private val selectedUsers = linkedMapOf<Long, UserProfile>()
    private var searchResults: List<UserProfile> = emptyList()
    private var showingRecentProfiles = false
    private var searchJob: Job? = null
    private var avatarUri: Uri? = null
    private var uploadedAvatarId: String? = null
    private var pendingAvatarUri: Uri? = null
    private var isSearching = false
    private var isCreating = false

    private val pickAvatar = AppLockGate.registerActivityResult(this, ActivityResultContracts.GetContent()) { uri ->
        uri?.let(::startUCrop)
    }

    private val cropAvatar = AppLockGate.registerActivityResult(this, ActivityResultContracts.StartActivityForResult()) { result ->
        handleCropResult(result)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityCreateGroupChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()

        adapter = GroupMemberPickerAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onToggle = ::toggleUser,
            onRemoveRecent = { searchViewModel.removeRecentProfile(it.userId) },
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
        savedInstanceState?.getParcelableArrayList<Bundle>(STATE_SELECTED_USERS)
            ?.mapNotNull(::userProfileFromState)
            ?.forEach { selectedUsers[it.userId] = it }
        avatarUri = savedInstanceState?.getString(STATE_AVATAR_URI)?.let(Uri::parse)
        uploadedAvatarId = savedInstanceState?.getString(STATE_UPLOADED_AVATAR_ID)
        pendingAvatarUri = savedInstanceState?.getString(STATE_PENDING_AVATAR_URI)?.let(Uri::parse)
        binding.titleEditText.doAfterTextChanged { value ->
            val hasTitle = !value?.toString().isNullOrBlank()
            binding.createButton.isEnabled = hasTitle && !isCreating
            if (hasTitle) binding.titleLayout.error = null
        }
        renderSelectedUsers()
        avatarUri?.let(::showAvatarPreview) ?: uploadedAvatarId?.let(::showUploadedAvatarPreview)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                searchViewModel.uiState.collect { state ->
                    if (binding.searchEditText.text.isNullOrBlank()) {
                        searchResults = state.recentProfiles.map { it.userData }
                            .filterNot { it.userId == com.barkfluff.client.data.GlobalParam(this@CreateGroupChatActivity).userId }
                        showingRecentProfiles = true
                        renderSelectedUsers()
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onSaveInstanceState(outState)
            return
        }
        outState.putParcelableArrayList(
            STATE_SELECTED_USERS,
            ArrayList(selectedUsers.values.map { it.toStateBundle() }),
        )
        outState.putString(STATE_AVATAR_URI, avatarUri?.toString())
        outState.putString(STATE_UPLOADED_AVATAR_ID, uploadedAvatarId)
        outState.putString(STATE_PENDING_AVATAR_URI, pendingAvatarUri?.toString())
        super.onSaveInstanceState(outState)
    }

    private fun scheduleSearch(rawQuery: String) {
        searchJob?.cancel()
        isSearching = false
        updateLoadingIndicator()
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            searchResults = searchViewModel.uiState.value.recentProfiles.map { it.userData }
                .filterNot { it.userId == com.barkfluff.client.data.GlobalParam(this).userId }
            showingRecentProfiles = true
            adapter.submit(searchResults, selectedUsers.keys, showingRecentProfiles = true)
            return
        }
        showingRecentProfiles = false
        if (query.length < 3) {
            searchResults = emptyList()
            adapter.submit(searchResults, selectedUsers.keys, showingRecentProfiles = false)
            return
        }
        searchJob = lifecycleScope.launch {
            delay(300)
            isSearching = true
            updateLoadingIndicator()
            try {
                val users = userDirectoryGateway.search(query).getOrDefault(emptyList())
                searchResults = users.filter { it.userId != com.barkfluff.client.data.GlobalParam(this@CreateGroupChatActivity).userId }
                adapter.submit(searchResults, selectedUsers.keys)
            } finally {
                isSearching = false
                updateLoadingIndicator()
            }
        }
    }

    private fun toggleUser(user: UserProfile) {
        if (selectedUsers.remove(user.userId) == null) {
            selectedUsers[user.userId] = user
            searchViewModel.recordRecentProfile(user)
        }
        renderSelectedUsers()
    }

    private fun renderSelectedUsers() {
        adapter.submit(searchResults, selectedUsers.keys, showingRecentProfiles)
        val hasSelection = selectedUsers.isNotEmpty()
        binding.selectedHeading.visibility = if (hasSelection) View.VISIBLE else View.GONE
        binding.selectedUsersRecyclerView.visibility = if (hasSelection) View.VISIBLE else View.GONE
        selectedAdapter.submit(selectedUsers.values.toList())
    }

    private fun startUCrop(uri: Uri) {
        pendingAvatarUri?.let(::deleteCroppedAvatar)
        val destinationUri = Uri.fromFile(File(cacheDir, "cropped_group_avatar_${System.currentTimeMillis()}.jpg"))
        pendingAvatarUri = destinationUri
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
                avatarUri?.takeIf { it != uri }?.let(::deleteCroppedAvatar)
                avatarUri = uri
                uploadedAvatarId = null
                pendingAvatarUri = null
                showAvatarPreview(uri)
                return
            }
        } else if (result.resultCode == UCrop.RESULT_ERROR && result.data != null) {
            Toast.makeText(this, UCrop.getError(result.data!!)?.message ?: getString(R.string.create_group_avatar_failed), Toast.LENGTH_LONG).show()
        }
        pendingAvatarUri?.let(::deleteCroppedAvatar)
        pendingAvatarUri = null
    }

    private fun createGroup() {
        if (isCreating) return
        val title = binding.titleEditText.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            binding.titleLayout.error = getString(R.string.create_group_name_required)
            return
        }
        if (selectedUsers.isEmpty()) {
            Toast.makeText(this, R.string.create_group_members_required, Toast.LENGTH_SHORT).show()
            return
        }
        isCreating = true
        binding.createButton.isEnabled = false
        updateLoadingIndicator()
        lifecycleScope.launch {
            try {
                val hasAvatar = avatarUri != null || uploadedAvatarId != null
                val pictureId = uploadedAvatarId ?: avatarUri?.let { uri ->
                    uploadAvatar(uri)?.also { fileId ->
                        uploadedAvatarId = fileId
                        deleteCroppedAvatar(uri)
                        avatarUri = null
                        showUploadedAvatarPreview(fileId)
                    }
                }
                if (hasAvatar && pictureId == null) return@launch
                val result = chatDirectoryGateway.createGroup(selectedUsers.keys.toList(), title, pictureId)
                result.onSuccess { chat ->
                    cleanupCroppedAvatarFiles()
                    avatarUri = null
                    uploadedAvatarId = null
                    pendingAvatarUri = null
                    startActivity(Intent(this@CreateGroupChatActivity, ChatActivity::class.java).apply {
                        putExtra("chat_id", chat.id)
                        putExtra("chat_title", chat.title)
                        putExtra("is_group_chat", true)
                    })
                    finish()
                }.onFailure {
                    Toast.makeText(this@CreateGroupChatActivity, getString(R.string.create_group_failed, it.message.orEmpty()), Toast.LENGTH_LONG).show()
                }
            } finally {
                isCreating = false
                binding.createButton.isEnabled = !binding.titleEditText.text.isNullOrBlank()
                updateLoadingIndicator()
            }
        }
    }

    private fun updateLoadingIndicator() {
        binding.loadingIndicator.visibility = if (isCreating || isSearching) View.VISIBLE else View.GONE
    }

    private fun showAvatarPreview(uri: Uri) {
        binding.groupAvatarPreview.setImageURI(uri)
        binding.groupAvatarPreview.visibility = View.VISIBLE
        binding.avatarPlaceholder.visibility = View.GONE
    }

    private fun showUploadedAvatarPreview(fileId: String) {
        binding.groupAvatarPreview.visibility = View.VISIBLE
        AvatarLoader.loadByFileId(
            imageView = binding.groupAvatarPreview,
            placeholderView = binding.avatarPlaceholder,
            fileId = fileId,
            displayName = binding.titleEditText.text?.toString().orEmpty(),
            size = 512,
        ) {
            fileMediaGateway.downloadUrl(fileId).getOrNull()
        }
    }

    private fun deleteCroppedAvatar(uri: Uri) {
        if (uri.scheme == "file") {
            File(uri.path.orEmpty()).takeIf { it.name.startsWith(CROPPED_AVATAR_PREFIX) }?.delete()
        }
    }

    private fun cleanupCroppedAvatarFiles() {
        cacheDir.listFiles()?.filter { it.name.startsWith(CROPPED_AVATAR_PREFIX) }?.forEach(File::delete)
    }

    private fun UserProfile.toStateBundle() = Bundle().apply {
        putLong("userId", userId)
        putString("username", username)
        putString("firstName", firstName)
        putString("lastName", lastName)
        putString("bio", bio)
        putString("profilePictureUrl", profilePictureUrl)
        putString("profilePicturePreviewUrl", profilePicturePreviewUrl)
        putString("profilePictureFileId", profilePictureFileId)
        putString("profilePicturePreviewFileId", profilePicturePreviewFileId)
        putString("profilePosterFileId", profilePosterFileId)
        putLong("registrationDate", registrationDate)
        putString("accountStatus", accountStatus.name)
    }

    private fun userProfileFromState(state: Bundle): UserProfile? {
        if (!state.containsKey("userId")) return null
        val accountStatus = AccountStatus.entries.firstOrNull {
            it.name == state.getString("accountStatus")
        } ?: AccountStatus.UNKNOWN
        return UserProfile(
            userId = state.getLong("userId"),
            username = state.getString("username").orEmpty(),
            firstName = state.getString("firstName").orEmpty(),
            lastName = state.getString("lastName").orEmpty(),
            bio = state.getString("bio").orEmpty(),
            profilePictureUrl = state.getString("profilePictureUrl").orEmpty(),
            profilePicturePreviewUrl = state.getString("profilePicturePreviewUrl").orEmpty(),
            profilePictureFileId = state.getString("profilePictureFileId").orEmpty(),
            profilePicturePreviewFileId = state.getString("profilePicturePreviewFileId").orEmpty(),
            profilePosterFileId = state.getString("profilePosterFileId").orEmpty(),
            registrationDate = state.getLong("registrationDate"),
            accountStatus = accountStatus,
        )
    }

    private suspend fun uploadAvatar(uri: Uri): String? {
        val bytes = withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)?.use { it.readBytes() } }
        if (bytes == null) return null
        val result = fileMediaGateway.upload(bytes, FilesApiOuterClass.UploadFileType.CHAT_PICTURE)
        if (result.isFailure) Toast.makeText(this, R.string.create_group_avatar_failed, Toast.LENGTH_LONG).show()
        return result.getOrNull()
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        searchJob?.cancel()
        if (isFinishing) cleanupCroppedAvatarFiles()
        super.onDestroy()
    }

    companion object {
        private const val STATE_SELECTED_USERS = "selectedUsers"
        private const val STATE_AVATAR_URI = "avatarUri"
        private const val STATE_UPLOADED_AVATAR_ID = "uploadedAvatarId"
        private const val STATE_PENDING_AVATAR_URI = "pendingAvatarUri"
        private const val CROPPED_AVATAR_PREFIX = "cropped_group_avatar_"
    }
}
