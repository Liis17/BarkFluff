package com.barkfluff.client

import android.content.Intent
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.bft.BftProxyStatus
import com.barkfluff.client.calls.CallEventsService
import com.barkfluff.client.crypto.PrekeyManager
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.FragmentProfileBinding
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.repository.SecretChatRepository
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.LogoutHelper
import com.barkfluff.client.utils.UpdateChecker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.color.MaterialColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import java.util.Locale

@AndroidEntryPoint
class ProfileFragment : Fragment() {

    private var _binding: FragmentProfileBinding? = null
    private val binding get() = _binding!!

    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var authGateway: AuthGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var realtimeService: RealtimeService
    @javax.inject.Inject lateinit var callEventsService: CallEventsService
    @javax.inject.Inject lateinit var outgoingMessageQueue: OutgoingMessageQueue
    @javax.inject.Inject lateinit var chatCacheRepository: ChatCacheRepository
    @javax.inject.Inject lateinit var privateChatRepository: PrivateChatRepository
    @javax.inject.Inject lateinit var prekeyManager: PrekeyManager
    @javax.inject.Inject lateinit var secretChatRepository: SecretChatRepository
    private var previousMainBackground: Drawable? = null
    private var mainBackgroundCaptured = false

    companion object {
        private const val TAG = "ProfileFragment"
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentProfileBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // MainActivity already applies the system bars to mainRoot. Extend the scroll viewport through both insets.
        view.doOnLayout {
            val root = requireActivity().findViewById<View>(R.id.mainRoot)
            val inset = root.paddingTop
            view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = -inset
                bottomMargin = -root.paddingBottom
            }
            binding.profileScroll.updatePadding(top = inset, bottom = root.paddingBottom)
            val surface = ContextCompat.getColor(view.context, R.color.profile_settings_background)
            binding.statusBarScrim.updateLayoutParams { height = inset + inset / 3 }
            binding.statusBarScrim.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(surface, ColorUtils.setAlphaComponent(surface, 200), ColorUtils.setAlphaComponent(surface, 0))
            )
        }
        globalParam = GlobalParam(requireContext())

        setupClickListeners()
        setupSettingsSearch()
        updateUI()
        checkForUpdates()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                BftProxyManager.get(requireContext().applicationContext).state.collect { state ->
                    binding.textProxyStatus.setText(
                        when (state.status) {
                            BftProxyStatus.DISABLED -> R.string.bft_proxy_status_disabled
                            BftProxyStatus.CONNECTING -> R.string.bft_proxy_status_connecting
                            BftProxyStatus.CONNECTED -> R.string.bft_proxy_status_connected
                            BftProxyStatus.NO_CONNECTION -> R.string.bft_proxy_no_connection_summary
                            BftProxyStatus.KEY_REJECTED -> R.string.bft_proxy_key_rejected_summary
                            BftProxyStatus.SERVER_MISMATCH -> R.string.bft_proxy_status_server_mismatch
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyProfileSystemBarBackground()
        refreshUserData()
    }

    override fun onPause() {
        restoreMainBackground()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) restoreMainBackground() else applyProfileSystemBarBackground()
    }

    private fun setupSettingsSearch() {
        binding.profileScroll.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, y, _, oldY ->
            if (y != oldY && binding.settingsSearch.hasFocus()) binding.settingsSearch.clearFocus()
        })
        val results = binding.settingsResults
        val normalContent = binding.profileContent.children.filter {
            it !== binding.appBarLayout && it !== results && it !== binding.settingsEmpty
        }.toList()
        val index by lazy { SettingsIndex.entries.associateWith { it.tags(requireContext()) } }
        binding.settingsSearch.setOnQueryTextListener(object : androidx.appcompat.widget.SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean {
                binding.settingsSearch.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String): Boolean {
                val terms = newText.searchTerms()
                normalContent.forEach { it.isVisible = terms.isEmpty() }
                results.removeAllViews()
                val matches = if (terms.isEmpty()) emptyList() else index.filterValues { tags ->
                    terms.all { it in tags }
                }.keys.toList()
                results.isVisible = matches.isNotEmpty()
                binding.settingsEmpty.isVisible = terms.isNotEmpty() && matches.isEmpty()
                matches.forEachIndexed { position, entry ->
                    val row = layoutInflater.inflate(R.layout.item_setting_result, results, false) as TextView
                    row.setBackgroundResource(when {
                        matches.size == 1 -> R.drawable.bg_settings_item_single
                        position == 0 -> R.drawable.bg_settings_item_top
                        position == matches.lastIndex -> R.drawable.bg_settings_item_bottom
                        else -> R.drawable.bg_settings_item_middle
                    })
                    row.text = if (entry.title == entry.section) getString(entry.title)
                        else getString(R.string.settings_result_path, getString(entry.section), getString(entry.title))
                    row.setOnClickListener {
                        binding.settingsSearch.clearFocus()
                        entry.open(requireContext())
                    }
                    results.addView(row)
                }
                return true
            }
        })
    }

    private fun setupClickListeners() {
        binding.textUsername.setOnClickListener {
            val username = binding.textUsername.text
            if (username.isNotBlank()) {
                val clipboard = requireContext().getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(null, username))
                if (android.os.Build.VERSION.SDK_INT < 33) {
                    android.widget.Toast.makeText(requireContext(), R.string.profile_copied, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.itemAccount.setOnClickListener {
            startActivity(Intent(requireContext(), AccountSettingsActivity::class.java))
        }
        binding.itemBadges.setOnClickListener {
            startActivity(Intent(requireContext(), BadgesSettingsActivity::class.java))
        }
        binding.itemSecurity.setOnClickListener {
            startActivity(Intent(requireContext(), SecuritySettingsActivity::class.java))
        }
        binding.itemPrivacy.setOnClickListener {
            startActivity(Intent(requireContext(), PrivacySettingsActivity::class.java))
        }
        binding.itemPersonalization.setOnClickListener {
            startActivity(Intent(requireContext(), PersonalizationSettingsActivity::class.java))
        }
        binding.itemMessageGestures.setOnClickListener {
            startActivity(Intent(requireContext(), MessageGesturesActivity::class.java))
        }
        binding.itemWidgets.setOnClickListener {
            startActivity(Intent(requireContext(), WidgetsSettingsActivity::class.java))
        }
        binding.itemChatFolders.setOnClickListener {
            startActivity(Intent(requireContext(), ChatFoldersSettingsActivity::class.java))
        }
        binding.itemStorage.setOnClickListener {
            startActivity(Intent(requireContext(), StorageSettingsActivity::class.java))
        }
        binding.itemDevices.setOnClickListener {
            startActivity(Intent(requireContext(), DevicesActivity::class.java))
        }
        binding.itemProxy.setOnClickListener {
            startActivity(Intent(requireContext(), ProxySettingsActivity::class.java))
        }
        binding.itemNotifications.setOnClickListener {
            startActivity(Intent(requireContext(), NotificationSettingsActivity::class.java))
        }
        binding.itemLanguage.setOnClickListener {
            startActivity(Intent(requireContext(), LanguageSettingsActivity::class.java))
        }
        binding.itemUpdate.setOnClickListener {
            startActivity(Intent(requireContext(), UpdateActivity::class.java))
        }
        binding.itemAbout.setOnClickListener {
            startActivity(Intent(requireContext(), AboutActivity::class.java))
        }
        binding.itemTesting.setOnClickListener {
            startActivity(Intent(requireContext(), TestingSettingsActivity::class.java))
        }
        binding.buttonLogout.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.logout_dialog_title)
                .setMessage(R.string.logout_dialog_message)
                .setPositiveButton(R.string.logout_dialog_confirm) { _, _ ->
                    lifecycleScope.launch {
                        LogoutHelper.performFullLogout(
                            requireContext(),
                            authGateway,
                            realtimeService,
                            callEventsService,
                            outgoingMessageQueue,
                            chatCacheRepository,
                            privateChatRepository,
                            prekeyManager,
                            secretChatRepository,
                        )
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    private fun updateUI() {
        val fullName = "${globalParam.firstName} ${globalParam.lastName}".trim()
        binding.textFullName.text = fullName.ifEmpty { getString(R.string.profile_user_placeholder) }
        binding.textUsername.text = if (globalParam.userName.isNotEmpty()) {
            getString(R.string.register_username_format, globalParam.userName)
        } else ""
        binding.textLanguageValue.text = getLanguageDisplayName()

        loadAvatar()
    }

    private fun loadAvatar() {
        val fileId = globalParam.pictureFileId
        val displayName = "${globalParam.firstName} ${globalParam.lastName}".trim()

        Log.d(TAG, "loadAvatar: displayName='$displayName', userId=${globalParam.userId}")
        Log.d(TAG, "loadAvatar: hasProfilePictureUrl=${globalParam.profilePictureUrl.isNotBlank()}")
        Log.d(TAG, "loadAvatar: pictureFileId='$fileId'")

        val urlToUse = globalParam.profilePictureUrl

        // Основной аватар (tab Profile)
        if (urlToUse.isNotBlank()) {
            binding.avatarPlaceholderIcon.visibility = View.GONE
            AvatarLoader.load(
                imageView = binding.avatarImage,
                placeholderView = binding.avatarPlaceholder,
                avatarUrl = urlToUse,
                displayName = displayName,
                userId = globalParam.userId,
                circleCrop = false
            )
        } else if (fileId.isNotEmpty()) {
            binding.avatarPlaceholderIcon.visibility = View.GONE
            AvatarLoader.loadByFileId(
                binding.avatarImage,
                binding.avatarPlaceholder,
                fileId,
                displayName,
                globalParam.userId,
                size = 192,
                circleCrop = false
            ) {
                val result = fileMediaGateway.downloadUrl(fileId)
                if (result.isSuccess) result.getOrNull() else null
            }
        } else {
            binding.avatarPlaceholder.visibility = View.GONE
            binding.avatarPlaceholderIcon.visibility = View.VISIBLE
            binding.avatarImage.visibility = View.GONE
        }
    }

    private fun getLanguageDisplayName(): String {
        val locale = when (globalParam.appLanguage) {
            GlobalParam.LANGUAGE_RU -> Locale("ru")
            GlobalParam.LANGUAGE_EN -> Locale.ENGLISH
            GlobalParam.LANGUAGE_DE -> Locale.GERMAN
            GlobalParam.LANGUAGE_ES -> Locale("es")
            GlobalParam.LANGUAGE_ZH -> Locale.SIMPLIFIED_CHINESE
            else -> Locale.getDefault()
        }
        val displayName = locale.getDisplayLanguage(locale)
        return displayName.replaceFirstChar { character ->
            if (character.isLowerCase()) character.titlecase(locale) else character.toString()
        }
    }

    private fun applyProfileSystemBarBackground() {
        val mainRoot = activity?.findViewById<View>(R.id.mainRoot) ?: return
        if (!mainBackgroundCaptured) {
            previousMainBackground = mainRoot.background
            mainBackgroundCaptured = true
        }
        mainRoot.setBackgroundColor(
            MaterialColors.getColor(
                mainRoot,
                com.google.android.material.R.attr.colorSurfaceContainer
            )
        )
    }

    private fun restoreMainBackground() {
        if (!mainBackgroundCaptured) return
        activity?.findViewById<View>(R.id.mainRoot)?.background = previousMainBackground
        previousMainBackground = null
        mainBackgroundCaptured = false
    }

    private fun checkForUpdates() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val currentVersion = GlobalParam.getAppVersion(requireContext())
                val hasUpdate = UpdateChecker.hasUpdate(currentVersion, requireContext())
                if (_binding != null) {
                    binding.badgeUpdate.visibility = if (hasUpdate) View.VISIBLE else View.GONE
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error checking for updates", e)
            }
        }
    }

    private fun refreshUserData() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = userProfileGateway.currentUser()
                if (result.isSuccess) {
                    val userData = result.getOrNull() ?: return@launch
                    globalParam.userName = userData.username
                    globalParam.firstName = userData.firstName
                    globalParam.lastName = userData.lastName
                    globalParam.description = userData.bio
                    globalParam.pictureFileId = userData.profilePictureFileId
                    globalParam.picturePreviewFileId = userData.profilePicturePreviewFileId
                    globalParam.picturePreviewUrl = userData.profilePicturePreviewUrl
                    globalParam.profilePictureUrl = userData.profilePictureUrl

                    if (_binding != null) {
                        updateUI()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка обновления данных профиля", e)
            }
        }
    }

    override fun onDestroyView() {
        restoreMainBackground()
        super.onDestroyView()
        _binding = null
    }
}
