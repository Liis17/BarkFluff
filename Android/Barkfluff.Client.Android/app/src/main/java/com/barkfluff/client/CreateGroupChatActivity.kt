package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.barkfluff.client.adapter.GroupMemberPickerAdapter
import com.barkfluff.client.adapter.SelectedGroupMemberAdapter
import com.barkfluff.client.databinding.ActivityCreateGroupChatBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.search.SearchChatsGateway
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.yalantis.ucrop.UCrop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@AndroidEntryPoint
class CreateGroupChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCreateGroupChatBinding
    private val groupCreationViewModel: CreateGroupChatViewModel by viewModels()
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var searchChatsGateway: SearchChatsGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var adapter: GroupMemberPickerAdapter
    private lateinit var selectedAdapter: SelectedGroupMemberAdapter
    private val selectedUsers = linkedMapOf<Long, UserProfile>()
    private var searchResults: List<UserProfile> = emptyList()
    private var recentChatUsers: List<UserProfile> = emptyList()
    private var step = Step.DETAILS
    private var searchJob: Job? = null
    private var completedQuery: String? = null
    private var recentJob: Job? = null
    private var avatarUri: Uri? = null
    private var uploadedAvatarId: String? = null
    private var pendingAvatarUri: Uri? = null
    private var isSearching = false
    private var isLoadingRecent = false
    private var isCreating = false
    private val currentUserId by lazy { com.barkfluff.client.data.GlobalParam(this).userId }

    private val backToDetails = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showStep(Step.DETAILS)
    }

    private val pickAvatar = AppLockGate.registerActivityResult(this, ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            runCatching {
                contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startUCrop(it)
        }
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
        )
        selectedAdapter = SelectedGroupMemberAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onRemove = ::toggleUser,
        )
        binding.usersRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.usersRecyclerView.adapter = adapter
        binding.selectedUsersRecyclerView.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.selectedUsersRecyclerView.adapter = selectedAdapter
        onBackPressedDispatcher.addCallback(this, backToDetails)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.avatarButton.setOnClickListener { pickAvatar.launch(arrayOf("image/*")) }
        binding.primaryButton.setOnClickListener {
            if (step == Step.DETAILS) openMembersStep() else createGroup()
        }
        binding.titleEditText.setOnEditorActionListener { _, _, _ -> openMembersStep(); true }
        binding.searchEditText.doAfterTextChanged { query -> scheduleSearch(query?.toString().orEmpty()) }
        savedInstanceState?.getParcelableArrayList<Bundle>(STATE_SELECTED_USERS)
            ?.mapNotNull(::userProfileFromState)
            ?.forEach { selectedUsers[it.userId] = it }
        avatarUri = savedInstanceState?.getString(STATE_AVATAR_URI)?.let(Uri::parse)
        if (avatarUri?.let(::isAvatarAvailable) == false) {
            avatarUri = null
            Toast.makeText(this, R.string.create_group_avatar_missing, Toast.LENGTH_LONG).show()
        }
        uploadedAvatarId = savedInstanceState?.getString(STATE_UPLOADED_AVATAR_ID)
        pendingAvatarUri = savedInstanceState?.getString(STATE_PENDING_AVATAR_URI)?.let(Uri::parse)
        binding.titleEditText.doAfterTextChanged { value ->
            if (!value?.toString().isNullOrBlank()) binding.titleLayout.error = null
            updatePrimaryButton()
        }
        avatarUri?.let(::showAvatarPreview) ?: uploadedAvatarId?.let(::showUploadedAvatarPreview)
        val restoredStep = savedInstanceState?.getString(STATE_STEP)?.let { name -> Step.entries.firstOrNull { it.name == name } }
        showStep(restoredStep ?: Step.DETAILS)
        renderSelectedUsers()
        loadRecentChatUsers()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                groupCreationViewModel.state.collect { state ->
                    isCreating = state is GroupCreationState.Preparing || state is GroupCreationState.Creating
                    updatePrimaryButton()
                    updateLoadingIndicator()
                    when (state) {
                        is GroupCreationState.Created -> if (groupCreationViewModel.claimCreatedResult()) {
                            openCreatedGroup(state.chat.id, state.chat.title)
                        }
                        is GroupCreationState.Uncertain -> if (groupCreationViewModel.consumeUncertainNotice()) {
                            Toast.makeText(this@CreateGroupChatActivity, R.string.create_group_result_uncertain, Toast.LENGTH_LONG).show()
                        }
                        GroupCreationState.PrivacyRestricted -> if (groupCreationViewModel.consumePrivacyNotice()) {
                            Toast.makeText(this@CreateGroupChatActivity, R.string.group_privacy_restricted, Toast.LENGTH_LONG).show()
                        }
                        GroupCreationState.Failed -> Toast.makeText(
                            this@CreateGroupChatActivity,
                            R.string.create_group_avatar_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                        else -> Unit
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
        outState.putString(STATE_STEP, step.name)
        super.onSaveInstanceState(outState)
    }

    private fun openMembersStep() {
        if (binding.titleEditText.text.isNullOrBlank()) {
            binding.titleLayout.error = getString(R.string.create_group_name_required)
            return
        }
        showStep(Step.MEMBERS)
    }

    private fun showStep(newStep: Step) {
        step = newStep
        val members = step == Step.MEMBERS
        currentFocus?.let { focused ->
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(focused.windowToken, 0)
            focused.clearFocus()
        }
        binding.detailsStep.isVisible = !members
        binding.membersStep.isVisible = members
        binding.toolbar.setTitle(if (members) R.string.create_group_members_title else R.string.create_group_title)
        binding.primaryButton.setText(if (members) R.string.create_group_confirm else R.string.create_group_next)
        backToDetails.isEnabled = members
        updatePrimaryButton()
        updateLoadingIndicator()
    }

    private fun updatePrimaryButton() {
        binding.primaryButton.isEnabled = !isCreating && when (step) {
            Step.DETAILS -> !binding.titleEditText.text.isNullOrBlank()
            Step.MEMBERS -> selectedUsers.isNotEmpty() && canStartGroupCreation()
        }
    }

    /** Собеседники недавних личных чатов: показываются до ввода запроса, без ботов и групп. */
    private fun loadRecentChatUsers() {
        recentJob?.cancel()
        recentJob = lifecycleScope.launch {
            isLoadingRecent = true
            updateLoadingIndicator()
            try {
                val chats = searchChatsGateway.cached().ifEmpty {
                    searchChatsGateway.page(0, RECENT_CHATS_PAGE_SIZE).getOrNull()?.chats.orEmpty()
                }
                val peerIds = recentChatPeerIds(chats, currentUserId, RECENT_MEMBERS_LIMIT)
                val profiles = coroutineScope {
                    peerIds.map { id -> async { userProfileGateway.user(id).getOrNull() } }.awaitAll()
                }
                recentChatUsers = profiles.filterNotNull().filter { it.canJoinGroup(currentUserId) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Без недавних чатов участников по-прежнему можно найти поиском.
            } finally {
                isLoadingRecent = false
                updateLoadingIndicator()
                renderUsers()
            }
        }
    }

    private fun scheduleSearch(rawQuery: String) {
        searchJob?.cancel()
        isSearching = false
        updateLoadingIndicator()
        val query = rawQuery.trim()
        searchResults = emptyList()
        completedQuery = null
        renderUsers()
        if (query.length < 3) return
        searchJob = lifecycleScope.launch {
            delay(300)
            isSearching = true
            updateLoadingIndicator()
            try {
                val users = userDirectoryGateway.search(query).getOrDefault(emptyList())
                searchResults = users.filter { it.canJoinGroup(currentUserId) }
                completedQuery = query
            } finally {
                isSearching = false
                updateLoadingIndicator()
                renderUsers()
            }
        }
    }

    private fun toggleUser(user: UserProfile) {
        if (selectedUsers.remove(user.userId) == null) selectedUsers[user.userId] = user
        renderSelectedUsers()
    }

    private fun renderSelectedUsers() {
        renderUsers()
        val hasSelection = selectedUsers.isNotEmpty()
        binding.selectedHeading.isVisible = hasSelection
        binding.selectedUsersRecyclerView.isVisible = hasSelection
        selectedAdapter.submit(selectedUsers.values.toList())
        updatePrimaryButton()
    }

    /** Без запроса список показывает недавние чаты, с запросом — результаты поиска. */
    private fun renderUsers() {
        val query = binding.searchEditText.text?.toString()?.trim().orEmpty()
        val showingRecent = query.isEmpty()
        val users = if (showingRecent) recentChatUsers else searchResults
        adapter.submit(users, selectedUsers.keys)
        binding.listHeading.isVisible = showingRecent && users.isNotEmpty()
        val emptyText = when {
            users.isNotEmpty() || isSearching || isLoadingRecent -> null
            showingRecent -> getString(R.string.create_group_recent_empty)
            completedQuery == query -> getString(R.string.search_nothing_found)
            else -> null
        }
        binding.emptyText.text = emptyText
        binding.emptyText.isVisible = emptyText != null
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
        if (isCreating || !canStartGroupCreation()) return
        val title = binding.titleEditText.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            showStep(Step.DETAILS)
            binding.titleLayout.error = getString(R.string.create_group_name_required)
            return
        }
        if (selectedUsers.isEmpty()) {
            Toast.makeText(this, R.string.create_group_members_required, Toast.LENGTH_SHORT).show()
            return
        }
        isCreating = true
        updatePrimaryButton()
        updateLoadingIndicator()
        groupCreationViewModel.createGroup(
            userIds = selectedUsers.keys.toList(),
            title = title,
            pictureFileId = uploadedAvatarId,
            avatarUri = avatarUri,
        )
    }

    private fun canStartGroupCreation(): Boolean = when (groupCreationViewModel.state.value) {
        GroupCreationState.Idle, GroupCreationState.Failed, GroupCreationState.PrivacyRestricted -> true
        else -> false
    }

    private fun openCreatedGroup(chatId: String, title: String) {
        cleanupCroppedAvatarFiles()
        avatarUri = null
        uploadedAvatarId = null
        pendingAvatarUri = null
        startActivity(Intent(this, ChatActivity::class.java).apply {
            putExtra("chat_id", chatId)
            putExtra("chat_title", title)
            putExtra("is_group_chat", true)
        })
        finish()
    }

    private fun updateLoadingIndicator() {
        binding.loadingIndicator.isVisible = isCreating ||
            (step == Step.MEMBERS && (isSearching || isLoadingRecent))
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

    private fun isAvatarAvailable(uri: Uri): Boolean = when (uri.scheme) {
        "file" -> File(uri.path.orEmpty()).isFile
        "content" -> runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
        else -> false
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

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        searchJob?.cancel()
        recentJob?.cancel()
        if (isFinishing) cleanupCroppedAvatarFiles()
        super.onDestroy()
    }

    private enum class Step { DETAILS, MEMBERS }

    companion object {
        private const val STATE_STEP = "step"
        private const val RECENT_CHATS_PAGE_SIZE = 50
        private const val RECENT_MEMBERS_LIMIT = 30
        private const val STATE_SELECTED_USERS = "selectedUsers"
        private const val STATE_AVATAR_URI = "avatarUri"
        private const val STATE_UPLOADED_AVATAR_ID = "uploadedAvatarId"
        private const val STATE_PENDING_AVATAR_URI = "pendingAvatarUri"
        private const val CROPPED_AVATAR_PREFIX = "cropped_group_avatar_"
    }
}
