package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import com.barkfluff.client.data.AutoDownloadSettingsStore
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import com.barkfluff.client.adapter.AttachmentAutoDownloadViews
import com.barkfluff.client.adapter.FileMediaAttachmentLoader
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.adapter.AttachmentPreviewAdapter
import com.barkfluff.client.adapter.GroupMemberAdapter
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityGroupInfoBinding
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.domain.gateway.PresenceGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.grpc.AccountRestrictionErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.OfflineMediaShareFile
import com.barkfluff.client.utils.FileMediaUrl
import com.barkfluff.client.utils.OnlineTimeFormatter
import com.barkfluff.client.utils.accountStatusLabel
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.barkfluff.client.utils.showImeAware
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.color.MaterialColors
import com.yalantis.ucrop.UCrop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Экран управления групповым чатом: аватар, название, участники, вложения.
 */
@AndroidEntryPoint
class GroupInfoActivity : AppCompatActivity() {

    @javax.inject.Inject lateinit var audioPlayback: com.barkfluff.client.audio.AudioPlayback
    private lateinit var binding: ActivityGroupInfoBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject lateinit var autoDownloadSettings: AutoDownloadSettingsStore
    @javax.inject.Inject lateinit var autoDownloadNetwork: AutoDownloadNetworkState
    @javax.inject.Inject lateinit var messageGateway: MessageGateway
    @javax.inject.Inject lateinit var presenceGateway: PresenceGateway
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var userSettingsGateway: UserSettingsGateway
    private lateinit var memberAdapter: GroupMemberAdapter
    private val membersPulse = com.barkfluff.client.utils.SkeletonPulse()
    private var loadingMembers = false
    private data class AttachmentsPanel(
        val container: View,
        val loading: View,
        val recyclerView: RecyclerView,
        val empty: TextView,
        val adapter: AttachmentPreviewAdapter
    )

    private lateinit var mediaAttachmentsPanel: AttachmentsPanel
    private lateinit var filesAttachmentsPanel: AttachmentsPanel
    private var selectedAttachmentTab: Tab = Tab.MEMBERS
    private var nameDialogOpen = false
    private var nameDialogDraft = ""
    private var fileSearchJob: Job? = null
    private val attachmentLoadVersions = mutableMapOf<Tab, Int>()

    private var chatId: String = ""
    private var chatTitle: String = ""
    private var chatAvatarFileId: String? = null

    private enum class Tab { MEMBERS, MEDIA, FILES }

    companion object {
        private const val TAG = "GroupInfoActivity"
        private const val STATE_ATTACHMENT_TAB = "group_info_attachment_tab"
        private const val STATE_CHAT_TITLE = "group_info_chat_title"
        private const val STATE_CHAT_AVATAR = "group_info_chat_avatar"
        private const val STATE_NAME_DIALOG_OPEN = "group_info_name_dialog_open"
        private const val STATE_NAME_DIALOG_DRAFT = "group_info_name_dialog_draft"
        private const val EXTRA_CHAT_ID = "chat_id"
        private const val EXTRA_CHAT_TITLE = "chat_title"
        private const val EXTRA_CHAT_AVATAR_FILE_ID = "chat_avatar_file_id"

        fun createIntent(
            context: Context,
            chatId: String,
            chatTitle: String,
            chatAvatarFileId: String?
        ): Intent {
            return Intent(context, GroupInfoActivity::class.java).apply {
                putExtra(EXTRA_CHAT_ID, chatId)
                putExtra(EXTRA_CHAT_TITLE, chatTitle)
                putExtra(EXTRA_CHAT_AVATAR_FILE_ID, chatAvatarFileId)
            }
        }
    }

    private val pickMedia = AppLockGate.registerActivityResult(this, ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startUCrop(uri)
        }
    }

    private val ucropLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = UCrop.getOutput(result.data!!)
            if (uri != null) uploadAndSetAvatar(uri)
        } else if (result.resultCode == UCrop.RESULT_ERROR) {
            val error = UCrop.getError(result.data!!)
            Toast.makeText(this, getString(R.string.settings_error_detail, error?.message.orEmpty()), Toast.LENGTH_SHORT).show()
        }
    }

    private val addMemberLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) loadMembers()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityGroupInfoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()

        globalParam = GlobalParam(this)

        chatId = intent.getStringExtra(EXTRA_CHAT_ID) ?: run { finish(); return }
        chatTitle = savedInstanceState?.getString(STATE_CHAT_TITLE)
            ?: intent.getStringExtra(EXTRA_CHAT_TITLE).orEmpty()
        chatAvatarFileId = savedInstanceState?.getString(STATE_CHAT_AVATAR)
            ?: intent.getStringExtra(EXTRA_CHAT_AVATAR_FILE_ID)

        binding.backButton.setOnClickListener { finish() }
        binding.changeAvatarButton.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        binding.changeNameButton.setOnClickListener { showChangeNameDialog() }
        binding.chooseBackgroundButton.setOnClickListener { showChatBackgroundDialog() }
        binding.addMemberButton.setOnClickListener {
            addMemberLauncher.launch(AddGroupMemberActivity.createIntent(this, chatId))
        }

        setupInfoCard()

        setupMembersList()
        setupAttachmentsRecycler()
        setupTabs(savedInstanceState)
        renderHeader()
        loadMembers()
        if (savedInstanceState?.getBoolean(STATE_NAME_DIALOG_OPEN) == true) {
            showChangeNameDialog(savedInstanceState.getString(STATE_NAME_DIALOG_DRAFT).orEmpty())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_ATTACHMENT_TAB, selectedAttachmentTab.name)
        outState.putString(STATE_CHAT_TITLE, chatTitle)
        outState.putString(STATE_CHAT_AVATAR, chatAvatarFileId)
        outState.putBoolean(STATE_NAME_DIALOG_OPEN, nameDialogOpen)
        if (nameDialogOpen) outState.putString(STATE_NAME_DIALOG_DRAFT, nameDialogDraft)
        super.onSaveInstanceState(outState)
    }

    private fun showChatBackgroundDialog() {
        lifecycleScope.launch {
            val fileIds = userSettingsGateway.personalization().getOrElse {
                Toast.makeText(this@GroupInfoActivity, R.string.profile_background_load_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val labels = listOf(getString(R.string.profile_use_global_background)) +
                fileIds.map { getString(R.string.profile_background_named, it.take(8)) }
            val current = globalParam.chatBackgroundOverrides[chatId]
            var selected = fileIds.indexOf(current).takeIf { it >= 0 }?.plus(1) ?: 0
            MaterialAlertDialogBuilder(this@GroupInfoActivity)
                .setTitle(R.string.profile_chat_background)
                .setSingleChoiceItems(labels.toTypedArray(), selected) { _, which -> selected = which }
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_apply) { _, _ ->
                    lifecycleScope.launch {
                        val fileId = if (selected == 0) "" else fileIds[selected - 1]
                        val result = userSettingsGateway.setChatBackground(chatId, fileId)
                        if (result.isSuccess) {
                            globalParam.setChatBackgroundOverride(chatId, fileId)
                            Toast.makeText(this@GroupInfoActivity, R.string.profile_background_updated, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@GroupInfoActivity, R.string.profile_background_set_error, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .show()
        }
    }

    private fun setupInfoCard() {
        val showIds = globalParam.showIdsInProfile
        val chatIdCard = binding.rowChatId.parent as View
        chatIdCard.visibility = if (showIds) View.VISIBLE else View.GONE
        if (showIds) {
            binding.groupChatIdValue.text = chatId
            binding.rowChatId.setOnClickListener { copyToClipboard(getString(R.string.profile_chat_id_label), chatId) }
        }
    }

    // ── Табы ──────────────────────────────────────────────────────────────────

    private fun setupTabs(savedInstanceState: Bundle?) {
        binding.tabMembers.setOnClickListener { selectTab(Tab.MEMBERS) }
        binding.tabMedia.setOnClickListener { selectTab(Tab.MEDIA) }
        binding.tabFiles.setOnClickListener { selectTab(Tab.FILES) }
        val restoredTab = savedInstanceState?.getString(STATE_ATTACHMENT_TAB)?.let {
            runCatching { Tab.valueOf(it) }.getOrNull()
        } ?: Tab.MEMBERS
        selectTab(restoredTab)
    }

    private fun selectTab(tab: Tab) {
        selectedAttachmentTab = tab
        styleTab(binding.tabMembers, tab == Tab.MEMBERS)
        styleTab(binding.tabMedia, tab == Tab.MEDIA)
        styleTab(binding.tabFiles, tab == Tab.FILES)

        val membersMode = tab == Tab.MEMBERS
        updateMembersSkeleton()
        binding.membersRecyclerView.visibility = if (membersMode) View.VISIBLE else View.GONE
        binding.addMemberButton.visibility = if (membersMode) View.VISIBLE else View.GONE
        binding.attachmentsContainer.visibility = if (membersMode) View.GONE else View.VISIBLE
        mediaAttachmentsPanel.container.visibility = if (tab == Tab.MEDIA) View.VISIBLE else View.GONE
        filesAttachmentsPanel.container.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE

        when (tab) {
            Tab.MEMBERS -> Unit
            Tab.MEDIA -> loadMedia()
            Tab.FILES -> loadFiles(binding.fileSearchEditText.text?.toString().orEmpty())
        }
    }

    private fun styleTab(view: TextView, selected: Boolean) {
        if (selected) {
            view.setBackgroundResource(R.drawable.bg_pill_selected)
            view.setTextColor(
                MaterialColors.getColor(view, com.google.android.material.R.attr.colorOnPrimary)
            )
        } else {
            view.background = null
            view.setTextColor(
                MaterialColors.getColor(view, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }
    }

    // ── Вложения ──────────────────────────────────────────────────────────────

    private fun setupAttachmentsRecycler() {
        mediaAttachmentsPanel = createAttachmentsPanel(
            binding.mediaAttachmentsPanel,
            binding.mediaAttachmentsLoading,
            binding.mediaAttachmentsRecyclerView,
            binding.mediaAttachmentsEmpty
        )
        filesAttachmentsPanel = createAttachmentsPanel(
            binding.filesAttachmentsPanel,
            binding.filesAttachmentsLoading,
            binding.filesAttachmentsRecyclerView,
            binding.filesAttachmentsEmpty
        )
        binding.mediaAttachmentsRecyclerView.layoutManager = GridLayoutManager(this, 3)
        binding.filesAttachmentsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.fileSearchEditText.doAfterTextChanged { rawQuery -> scheduleFileSearch(rawQuery?.toString().orEmpty()) }
    }

    private fun createAttachmentsPanel(
        container: View,
        loading: View,
        recyclerView: RecyclerView,
        empty: TextView
    ): AttachmentsPanel {
        lateinit var adapter: AttachmentPreviewAdapter
        adapter = AttachmentPreviewAdapter(
            playback = audioPlayback,
            playbackChatId = chatId,
            playbackChatTitle = chatTitle,
            playbackIsGroupChat = true,
            resolveSender = { userId ->
                userProfileGateway.user(userId).getOrNull()?.let { user ->
                    listOf(user.firstName, user.lastName).filter(String::isNotBlank).joinToString(" ").ifBlank { user.username }
                }
            },
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onAttachmentClick = { info -> openAttachment(info, adapter) },
            downloadToCache = { fileId -> FileCache.getFile(fileId) ?: fileMediaGateway.download(fileId) },
            scope = lifecycleScope,
            autoDownloadViews = AttachmentAutoDownloadViews(FileMediaAttachmentLoader(fileMediaGateway), this, autoDownloadSettings, autoDownloadNetwork),
        )
        recyclerView.adapter = adapter
        return AttachmentsPanel(container, loading, recyclerView, empty, adapter)
    }

    private fun openAttachment(
        info: barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo,
        adapter: AttachmentPreviewAdapter
    ) {
        val att = info.attachment
        when (att.type) {
            barkfluff.shared.Shared.MessageAttachmentType.IMAGE,
            barkfluff.shared.Shared.MessageAttachmentType.GIF -> {
                val allFileIds = adapter.currentList.map { it.attachment.fileId }
                val allPreviewUrls = adapter.currentList.map { FileMediaUrl.rewrite(this, it.attachment.previewUrl) }
                val position = adapter.currentList.indexOf(info).coerceAtLeast(0)
                startActivity(ImageViewerActivity.createIntent(this, allFileIds, allPreviewUrls, position))
            }
            barkfluff.shared.Shared.MessageAttachmentType.VIDEO -> {
                startActivity(
                    MediaViewerActivity.createIntent(
                        this,
                        att.fileId,
                        att.fileName.ifBlank { getString(R.string.attachment_video) },
                        com.barkfluff.client.utils.AttachmentOpenFile.capture(att.fileId),
                    )
                )
            }
            else -> {
                val scopeId = FileCache.currentScopeId() ?: return
                val sessionToken = OfflineMediaShareFile.captureSession(scopeId) ?: return
                lifecycleScope.launch {
                    try {
                        val file = withContext(Dispatchers.IO) {
                            FileCache.getFile(att.fileId, scopeId) ?: fileMediaGateway.download(att.fileId)
                        }
                        if (file != null) {
                            val shareFile = OfflineMediaShareFile.providerFile(
                                this@GroupInfoActivity, file, att.fileId, att.fileName, scopeId, sessionToken,
                            )
                            OfflineMediaShareFile.withCurrent(this@GroupInfoActivity, shareFile) { uri ->
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, "*/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(intent, getString(R.string.open_with)))
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.e(TAG, "Error opening file", e)
                    }
                }
            }
        }
    }

    private fun panelFor(tab: Tab): AttachmentsPanel = when (tab) {
        Tab.MEDIA -> mediaAttachmentsPanel
        Tab.FILES -> filesAttachmentsPanel
        Tab.MEMBERS -> error("Members tab has no attachments panel")
    }

    private fun showLoading(tab: Tab) {
        panelFor(tab).run {
            loading.visibility = View.VISIBLE
            recyclerView.visibility = View.GONE
            empty.visibility = View.GONE
        }
    }

    private fun showEmpty(tab: Tab, text: String) {
        panelFor(tab).run {
            loading.visibility = View.GONE
            recyclerView.visibility = View.GONE
            empty.visibility = View.VISIBLE
            empty.text = text
        }
    }

    private fun showList(tab: Tab, items: List<barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo>) {
        panelFor(tab).run {
            adapter.submitList(items)
            loading.visibility = View.GONE
            empty.visibility = View.GONE
            recyclerView.visibility = View.VISIBLE
        }
    }

    private fun loadMedia() {
        val version = nextLoadVersion(Tab.MEDIA)
        val requestedChatId = chatId
        showLoading(Tab.MEDIA)
        lifecycleScope.launch {
            try {
                val images = messageGateway.attachments(chatId, barkfluff.shared.Shared.MessageAttachmentType.IMAGE).getOrNull().orEmpty()
                val gifs = messageGateway.attachments(chatId, barkfluff.shared.Shared.MessageAttachmentType.GIF).getOrNull().orEmpty()
                val videos = messageGateway.attachments(chatId, barkfluff.shared.Shared.MessageAttachmentType.VIDEO).getOrNull().orEmpty()
                val merged = (images + gifs + videos).sortedByDescending { it.sentAt.seconds }
                if (!isCurrentLoad(Tab.MEDIA, version, requestedChatId)) return@launch
                if (merged.isEmpty()) showEmpty(Tab.MEDIA, getString(R.string.media_no_attachments)) else showList(Tab.MEDIA, merged)
            } catch (e: Exception) {
                Log.e(TAG, "Error loading media", e)
                if (isCurrentLoad(Tab.MEDIA, version, requestedChatId)) {
                    showEmpty(Tab.MEDIA, getString(R.string.media_no_attachments))
                }
            }
        }
    }

    private fun loadFiles(rawQuery: String) {
        val query = rawQuery.trim()
        val version = nextLoadVersion(Tab.FILES)
        val requestedChatId = chatId
        showLoading(Tab.FILES)
        lifecycleScope.launch {
            try {
                val attachments = messageGateway.attachments(
                    chatId,
                    barkfluff.shared.Shared.MessageAttachmentType.DOCUMENT,
                    pageSize = if (query.isBlank()) 100 else 30,
                    fileNameQuery = query
                ).getOrNull()
                if (!isCurrentLoad(Tab.FILES, version, requestedChatId)) return@launch
                if (attachments.isNullOrEmpty()) {
                    showEmpty(Tab.FILES, getString(if (query.isBlank()) R.string.media_no_attachments else R.string.profile_files_not_found))
                } else showList(Tab.FILES, attachments)
            } catch (e: Exception) {
                Log.e(TAG, "Error loading attachments", e)
                if (isCurrentLoad(Tab.FILES, version, requestedChatId)) {
                    showEmpty(Tab.FILES, getString(if (query.isBlank()) R.string.media_no_attachments else R.string.profile_files_not_found))
                }
            }
        }
    }

    private fun scheduleFileSearch(rawQuery: String) {
        fileSearchJob?.cancel()
        invalidateLoad(Tab.FILES)
        fileSearchJob = lifecycleScope.launch {
            delay(300)
            if (selectedAttachmentTab == Tab.FILES) loadFiles(rawQuery)
        }
    }

    private fun nextLoadVersion(tab: Tab): Int {
        val next = (attachmentLoadVersions[tab] ?: 0) + 1
        attachmentLoadVersions[tab] = next
        return next
    }

    private fun invalidateLoad(tab: Tab) {
        nextLoadVersion(tab)
    }

    private fun isCurrentLoad(tab: Tab, version: Int, requestedChatId: String): Boolean =
        selectedAttachmentTab == tab && attachmentLoadVersions[tab] == version && chatId == requestedChatId

    // ── Участники ─────────────────────────────────────────────────────────────

    private fun setupMembersList() {
        memberAdapter = GroupMemberAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onMemberClick = { member -> openMemberProfile(member) },
            onRemove = { member -> confirmRemove(member) }
        )
        binding.membersRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@GroupInfoActivity)
            adapter = memberAdapter
        }
    }

    private fun renderHeader() {
        binding.groupName.text = chatTitle
        AvatarLoader.loadByFileId(
            imageView = binding.groupAvatar,
            placeholderView = binding.groupAvatarPlaceholder,
            fileId = chatAvatarFileId,
            displayName = chatTitle,
            userId = 0
        ) { chatAvatarFileId?.let { fileMediaGateway.downloadUrl(it).getOrNull() } }
    }

    private fun updateMembersSkeleton() {
        membersPulse.stop()
        val visible = loadingMembers && selectedAttachmentTab == Tab.MEMBERS
        binding.membersSkeleton.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            membersPulse.start(listOf(binding.membersSkeleton))
        }
    }

    override fun onStart() {
        super.onStart()
        if (::binding.isInitialized) updateMembersSkeleton()
    }

    override fun onStop() {
        membersPulse.stop()
        super.onStop()
    }

    private fun loadMembers() {
        loadingMembers = memberAdapter.itemCount == 0
        updateMembersSkeleton()
        lifecycleScope.launch {
            try {
                fetchMembers()
            } finally {
                loadingMembers = false
                updateMembersSkeleton()
            }
        }
    }

    private suspend fun fetchMembers() = kotlinx.coroutines.coroutineScope {
        val result = chatDirectoryGateway.members(chatId)
        if (result.isFailure) {
            Toast.makeText(this@GroupInfoActivity, R.string.group_members_load_error, Toast.LENGTH_SHORT).show()
            return@coroutineScope
        }

        val members = result.getOrNull() ?: emptyList()
        val currentUserId = globalParam.userId

        val profiles = members.map { member ->
            async(Dispatchers.IO) {
                member to userProfileGateway.user(member.userId).getOrNull()
            }
        }.awaitAll()
        val activeMemberIds = profiles.filter { (_, user) ->
            user?.accountStatus == AccountStatus.ACTIVE
        }.map { (member, _) -> member.userId }
        val statuses = loadOnlineStatuses(activeMemberIds)

        val items = profiles.map { (member, user) ->
            val restricted = user?.accountStatus?.let { it != AccountStatus.ACTIVE } == true
            val name = if (restricted) {
                accountStatusLabel(user!!.accountStatus)
            } else {
                "${user?.firstName ?: member.firstName} ${user?.lastName ?: member.lastName}".trim()
            }.ifBlank {
                getString(R.string.group_member_id, member.userId)
            }
            val avatarFileId = user?.takeUnless { restricted }?.let(::avatarSourceFor)
            val status = statuses[member.userId]
            GroupMemberAdapter.MemberItem(
                userId = member.userId,
                name = name,
                avatarFileId = avatarFileId,
                canRemove = member.userId != currentUserId,
                online = !restricted && status?.first == true,
                subtitle = if (restricted) "" else memberSubtitle(status)
            )
        }

        memberAdapter.submitList(items)

        val onlineCount = items.count { it.online }
        binding.groupSubtitle.text = getString(R.string.group_online_count, items.size, onlineCount)
    }

    private fun avatarSourceFor(user: UserProfile): String? {
        return user.profilePicturePreviewUrl
            .ifBlank { user.profilePictureUrl }
            .ifBlank { user.profilePicturePreviewFileId }
            .ifBlank { user.profilePictureFileId }
            .ifBlank { null }
    }

    private fun openMemberProfile(member: GroupMemberAdapter.MemberItem) {
        lifecycleScope.launch {
            val personalChatResult = if (member.userId != globalParam.userId) {
                userDirectoryGateway.personChatId(member.userId)
            } else {
                null
            }
            val error = personalChatResult?.exceptionOrNull()
            if (error != null && exitToLoginIfAccountRestricted(error)) return@launch
            val unavailable = error?.grpcErrorCode().equals(AccountRestrictionErrorCodes.USER_UNAVAILABLE, ignoreCase = true)
            val personalChatId = if (unavailable) "" else personalChatResult?.getOrNull() ?: chatId

            startActivity(
                UserProfileActivity.createIntent(
                    this@GroupInfoActivity,
                    chatId = personalChatId,
                    otherUserId = member.userId,
                    isGroupChat = false,
                    chatTitle = member.name,
                    chatAvatarFileId = member.avatarFileId
                )
            )
        }
    }

    /** Возвращает карту userId -> (isOnline, lastSeenMs). */
    private suspend fun loadOnlineStatuses(userIds: List<Long>): Map<Long, Pair<Boolean, Long>> {
        if (userIds.isEmpty()) return emptyMap()
        return try {
            presenceGateway.status(userIds).getOrNull().orEmpty().associate { status ->
                status.userId to (status.isOnline to status.lastSeenEpochMillis)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading online statuses", e)
            emptyMap()
        }
    }

    private fun memberSubtitle(status: Pair<Boolean, Long>?): String {
        if (status == null) return ""
        return if (status.first) getString(R.string.profile_online) else OnlineTimeFormatter.formatLastSeen(this, status.second)
    }

    private fun confirmRemove(member: GroupMemberAdapter.MemberItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.group_remove_member)
            .setMessage(getString(R.string.group_remove_member_message, member.name))
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                lifecycleScope.launch {
                    val result = chatDirectoryGateway.removeMember(chatId, member.userId)
                    if (result.isSuccess) {
                        loadMembers()
                    } else {
                        Toast.makeText(this@GroupInfoActivity, getString(R.string.settings_error_detail, result.exceptionOrNull()?.message.orEmpty()), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showChangeNameDialog(restoredDraft: String? = null) {
        val editText = EditText(this).apply {
            setText(restoredDraft ?: chatTitle)
            setSelection(text.length)
        }
        nameDialogOpen = true
        nameDialogDraft = editText.text?.toString().orEmpty()
        editText.doAfterTextChanged { nameDialogDraft = it?.toString().orEmpty() }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.group_change_name)
            .setView(editText)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                nameDialogOpen = false
                val newName = editText.text.toString().trim()
                if (newName.isEmpty()) {
                    Toast.makeText(this, R.string.group_name_empty, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val result = chatDirectoryGateway.updateGroup(chatId, title = newName)
                    if (result.isSuccess) {
                        chatTitle = newName
                        binding.groupName.text = newName
                    } else {
                        Toast.makeText(this@GroupInfoActivity, getString(R.string.settings_error_detail, result.exceptionOrNull()?.message.orEmpty()), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> nameDialogOpen = false }
            .showImeAware()
        dialog.setOnCancelListener { if (!isChangingConfigurations) nameDialogOpen = false }
    }

    private fun startUCrop(uri: Uri) {
        val destinationUri = Uri.fromFile(File(cacheDir, "cropped_group_avatar_${System.currentTimeMillis()}.jpg"))
        val options = UCrop.Options().apply {
            setCompressionFormat(Bitmap.CompressFormat.JPEG)
            setCompressionQuality(80)
            withAspectRatio(1f, 1f)
            withMaxResultSize(512, 512)
        }
        val uCrop = UCrop.of(uri, destinationUri)
            .withAspectRatio(1f, 1f)
            .withMaxResultSize(512, 512)
            .withOptions(options)
        ucropLauncher.launch(uCrop.getIntent(this))
    }

    private fun uploadAndSetAvatar(uri: Uri) {
        lifecycleScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val inputStream = contentResolver.openInputStream(uri)
                    val bitmap = BitmapFactory.decodeStream(inputStream)
                    inputStream?.close()
                    val outputStream = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 80, outputStream)
                    outputStream.toByteArray()
                }

                val uploadResult = fileMediaGateway.upload(
                    bytes,
                    barkfluff.files.FilesApiOuterClass.UploadFileType.CHAT_PICTURE
                )
                if (uploadResult.isFailure) {
                    Toast.makeText(this@GroupInfoActivity, getString(R.string.settings_error_detail, uploadResult.exceptionOrNull()?.message.orEmpty()), Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val fileId = uploadResult.getOrNull()!!
                val updateResult = chatDirectoryGateway.updateGroup(chatId, pictureFileId = fileId)
                if (updateResult.isSuccess) {
                    chatAvatarFileId = updateResult.getOrNull()?.pictureFileId?.ifBlank { fileId } ?: fileId
                    renderHeader()
                    Toast.makeText(this@GroupInfoActivity, R.string.group_avatar_updated, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@GroupInfoActivity, getString(R.string.settings_error_detail, updateResult.exceptionOrNull()?.message.orEmpty()), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка обновления аватара группы", e)
                Toast.makeText(this@GroupInfoActivity, R.string.group_avatar_update_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, getString(R.string.profile_copied), Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        binding.mediaAttachmentsRecyclerView.adapter = null
        binding.filesAttachmentsRecyclerView.adapter = null
        fileSearchJob?.cancel()
        super.onDestroy()
    }
}
