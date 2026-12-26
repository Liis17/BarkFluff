package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.graphics.RenderEffect
import android.graphics.Shader
import android.util.Log
import android.view.View
import android.widget.GridLayout
import android.widget.EditText
import android.widget.CompoundButton
import android.view.ViewGroup
import androidx.core.view.updateLayoutParams
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import coil.load
import com.barkfluff.client.adapter.ChatBackgroundAdapter
import com.barkfluff.client.adapter.ChatBackgroundItem
import com.barkfluff.client.chatlist.folderTabStyleOption
import com.barkfluff.client.data.FolderTabStyle
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.StickerTabsLayout
import com.barkfluff.client.databinding.ActivityPersonalizationSettingsBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import barkfluff.files.FilesApiOuterClass
import com.yalantis.ucrop.UCrop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

@AndroidEntryPoint
class PersonalizationSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPersonalizationSettingsBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var userSettingsGateway: UserSettingsGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var backgroundAdapter: ChatBackgroundAdapter

    private val appearanceStore by lazy { AppearanceStore(this) }
    private var style = ChatAppearance()

    /** Локальный список fileId фонов (синхронизируется с сервером) */
    private val backgroundFileIds = mutableListOf<String>()
    private var backgroundsExpanded = false

    private var currentPosterFileId: String = ""

    companion object {
        private const val TAG = "PersonalizationActivity"
        private const val MAX_COLLAPSED_BACKGROUNDS = 9
    }

    private val pickImageLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) uploadBackgroundImage(uri)
    }

    private val backgroundEditorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) updatePreviewBackground(globalParam.chatBackgroundFileId)
    }

    private val pickPosterLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) startPosterCrop(uri)
    }

    private val ucropPosterLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = UCrop.getOutput(result.data!!)
            if (uri != null) uploadPosterFromUri(uri)
        } else if (result.resultCode == UCrop.RESULT_ERROR) {
            val error = UCrop.getError(result.data!!)
            Toast.makeText(this, getString(R.string.settings_error_detail, error?.message.orEmpty()), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) binding.currentIcon.setImageResource(currentLauncherIcon())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityPersonalizationSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)

        globalParam = GlobalParam(this)

        setupToolbar()
        setupPoster()
        setupAppearance()
        setupCornerRadiusSlider()
        setupBlurToggle()
        setupDimSlider()
        binding.launcherIcons.setOnClickListener {
            startActivity(android.content.Intent(this, LauncherIconsActivity::class.java))
        }
        setupFolderSettings()
        setupMainTabSettings()
        setupOnlineTimeSettings()
        setupStickerSizeSlider()
        setupStickerTabsSettings()
        setupBackgroundsGrid()
        loadPersonalizationFromServer()
    }

    private fun setupFolderSettings() {
        renderFolderTabStyleOptions()
        binding.switchShowEmptyFolders.isChecked = globalParam.showEmptyFolders
        binding.switchShowEmptyFolders.setOnCheckedChangeListener { _, checked ->
            globalParam.showEmptyFolders = checked
        }
        binding.switchExcludeFromAll.isChecked = globalParam.excludeFolderChatsFromAll
        binding.switchExcludeFromAll.setOnCheckedChangeListener { _, isChecked ->
            globalParam.excludeFolderChatsFromAll = isChecked
        }
    }

    private fun setupMainTabSettings() {
        globalParam.mainTabChatsVisible = true
        globalParam.mainTabProfileVisible = true

        binding.switchMainTabChats.isChecked = true
        binding.switchMainTabCalls.isChecked = globalParam.mainTabCallsVisible
        binding.switchMainTabProfile.isChecked = true

        binding.switchMainTabChats.isEnabled = false
        binding.switchMainTabProfile.isEnabled = false

        binding.switchMainTabCalls.setOnCheckedChangeListener { _, isChecked ->
            globalParam.mainTabCallsVisible = isChecked
        }
    }

    private fun setupOnlineTimeSettings() {
        binding.switchRelativeOnlineTime.isChecked = globalParam.relativeOnlineTime
        binding.switchRelativeOnlineTime.setOnCheckedChangeListener { _, isChecked ->
            globalParam.relativeOnlineTime = isChecked
        }
    }

    /** Варианты вида вкладок папок с мини-образцами; выбор сохраняется сразу. */
    private fun renderFolderTabStyleOptions() {
        val container = binding.folderTabStyleOptions
        container.removeAllViews()
        val current = globalParam.folderTabStyle
        val margin = (4 * resources.displayMetrics.density).toInt()
        FolderTabStyle.entries.forEach { style ->
            val option = folderTabStyleOption(
                context = this,
                style = style,
                label = getString(folderTabStyleLabelRes(style)),
                selected = style == current,
            ) {
                globalParam.folderTabStyle = style
                renderFolderTabStyleOptions()
            }
            container.addView(
                option,
                GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f),
                ).apply {
                    width = 0
                    setMargins(margin, margin, margin, margin)
                },
            )
        }
    }

    private fun folderTabStyleLabelRes(style: FolderTabStyle): Int = when (style) {
        FolderTabStyle.UNDERLINE -> R.string.folder_tab_style_underline
        FolderTabStyle.ICON_ABOVE -> R.string.folder_tab_style_icon_above
        FolderTabStyle.ICON_ONLY -> R.string.folder_tab_style_icon_only
        FolderTabStyle.TILES -> R.string.folder_tab_style_tiles
    }

    private fun setupStickerSizeSlider() {
        val saved = globalParam.chatStickerSizeDp
        binding.stickerSizeSlider.value = saved.toFloat()
        updateStickerSizePreview(saved)

        binding.stickerSizeSlider.addOnChangeListener { _, value, fromUser ->
            val size = value.toInt()
            updateStickerSizePreview(size)
            if (fromUser) globalParam.chatStickerSizeDp = size
        }
    }

    private fun setupStickerTabsSettings() {
        binding.stickerTabsPreview.layout = globalParam.stickerTabsLayout
        binding.stickerTabsToggle.check(
            when (globalParam.stickerTabsLayout) {
                StickerTabsLayout.BOTTOM -> binding.stickerTabsBottom.id
                StickerTabsLayout.SIDE -> binding.stickerTabsSide.id
                StickerTabsLayout.TOP -> binding.stickerTabsTop.id
            },
        )
        binding.stickerTabsToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                globalParam.stickerTabsLayout = when (checkedId) {
                    binding.stickerTabsSide.id -> StickerTabsLayout.SIDE
                    binding.stickerTabsTop.id -> StickerTabsLayout.TOP
                    else -> StickerTabsLayout.BOTTOM
                }
                binding.stickerTabsPreview.layout = globalParam.stickerTabsLayout
            }
        }
    }

    private fun updateStickerSizePreview(sizeDp: Int) {
        binding.stickerSizeValue.text = getString(R.string.personalization_sticker_size_value, sizeDp)
        val sizePx = (sizeDp * resources.displayMetrics.density + 0.5f).toInt()
        val params = binding.stickerSizePreviewImage.layoutParams
        params.width = sizePx
        params.height = sizePx
        binding.stickerSizePreviewImage.layoutParams = params
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    // ─── Блок 0: постер профиля ──────────────────────────────────────────

    private fun setupPoster() {
        binding.buttonSetPoster.setOnClickListener {
            pickPosterLauncher.launch("image/*")
        }
        loadCurrentUserForPoster()
    }

    private fun loadCurrentUserForPoster() {
        lifecycleScope.launch {
            try {
                val result = userProfileGateway.currentUser()
                if (result.isSuccess) {
                    val userData = result.getOrNull() ?: return@launch
                    val displayName = "${userData.firstName} ${userData.lastName}".trim()
                    currentPosterFileId = userData.profilePosterFileId

                    val avatarUrl = userData.profilePictureUrl
                    if (avatarUrl.isNotBlank()) {
                        AvatarLoader.load(
                            imageView = binding.profilePreviewAvatarImage,
                            placeholderView = binding.profilePreviewAvatarPlaceholder,
                            avatarUrl = avatarUrl,
                            displayName = displayName,
                            userId = userData.userId
                        )
                    } else if (userData.profilePictureFileId.isNotEmpty()) {
                        val fileId = userData.profilePictureFileId
                        AvatarLoader.loadByFileId(
                            binding.profilePreviewAvatarImage,
                            binding.profilePreviewAvatarPlaceholder,
                            fileId, displayName, userData.userId, size = 192
                        ) {
                            fileMediaGateway.downloadUrl(fileId).getOrNull()
                        }
                    } else {
                        AvatarLoader.showPlaceholder(
                            binding.profilePreviewAvatarPlaceholder, displayName, userData.userId
                        )
                        binding.profilePreviewAvatarImage.visibility = View.GONE
                    }

                    loadPosterPreview()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка загрузки данных пользователя", e)
            }
        }
    }

    private fun loadPosterPreview() {
        if (currentPosterFileId.isEmpty()) {
            binding.profilePosterPreviewImage.visibility = View.GONE
            binding.profilePosterPreviewPlaceholder.visibility = View.VISIBLE
            return
        }

        // Сначала проверяем кэш URL
        val cachedUrl = AvatarLoader.urlCache[currentPosterFileId]
            ?: AvatarLoader.getUrlFromCache(currentPosterFileId)

        if (cachedUrl != null) {
            binding.profilePosterPreviewPlaceholder.visibility = View.GONE
            binding.profilePosterPreviewImage.visibility = View.VISIBLE
            binding.profilePosterPreviewImage.load(
                cachedUrl, AvatarLoader.getImageLoader(this)
            ) { crossfade(true) }
            return
        }

        lifecycleScope.launch {
            try {
                val urlResult = fileMediaGateway.downloadUrl(currentPosterFileId)
                if (urlResult.isSuccess) {
                    val url = urlResult.getOrNull() ?: return@launch
                    // Кэшируем URL
                    AvatarLoader.urlCache[currentPosterFileId] = url
                    AvatarLoader.putUrlInCache(currentPosterFileId, url)

                    binding.profilePosterPreviewPlaceholder.visibility = View.GONE
                    binding.profilePosterPreviewImage.visibility = View.VISIBLE
                    binding.profilePosterPreviewImage.load(
                        url, AvatarLoader.getImageLoader(this@PersonalizationSettingsActivity)
                    ) { crossfade(true) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка загрузки постера", e)
            }
        }
    }

    private fun startPosterCrop(uri: Uri) {
        val destUri = Uri.fromFile(File(cacheDir, "cropped_poster_${System.currentTimeMillis()}.jpg"))
        val options = UCrop.Options().apply {
            setCompressionFormat(Bitmap.CompressFormat.JPEG)
            setCompressionQuality(90)
            setToolbarColor(getColor(android.R.color.white))
            setStatusBarColor(getColor(android.R.color.black))
            setFreeStyleCropEnabled(false)
        }
        UCrop.of(uri, destUri)
            .withAspectRatio(3f, 1f)
            .withMaxResultSize(2400, 800)
            .withOptions(options)
            .let { ucropPosterLauncher.launch(it.getIntent(this)) }
    }

    private fun uploadPosterFromUri(uri: Uri) {
        lifecycleScope.launch {
            try {
                binding.buttonSetPoster.isEnabled = false
                binding.buttonSetPoster.text = getString(R.string.loading_dots)

                // UCrop уже сохранил обрезанное изображение как JPEG 90%, читаем байты напрямую
                val jpegBytes = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: run {
                    Toast.makeText(this@PersonalizationSettingsActivity, R.string.account_image_read_error, Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val uploadResult = userProfileGateway.uploadProfilePoster(jpegBytes)
                if (uploadResult.isFailure) {
                    Toast.makeText(this@PersonalizationSettingsActivity, R.string.personalization_poster_upload_failed, Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val fileId = uploadResult.getOrNull()!!
                val setResult = userProfileGateway.setProfilePoster(fileId)
                if (setResult.isSuccess) {
                    currentPosterFileId = fileId
                    loadPosterPreview()
                    Toast.makeText(this@PersonalizationSettingsActivity, R.string.personalization_poster_installed, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@PersonalizationSettingsActivity, R.string.personalization_poster_set_failed, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка загрузки постера", e)
                Toast.makeText(this@PersonalizationSettingsActivity, getString(R.string.settings_error_detail, e.message.orEmpty()), Toast.LENGTH_SHORT).show()
            } finally {
                binding.buttonSetPoster.isEnabled = true
                binding.buttonSetPoster.text = getString(R.string.personalization_set_new_poster)
            }
        }
    }

    // ─── Блок 1: обновление превью ──────────────────────────────────────

    private fun setupAppearance() = with(binding) {
        style = appearanceStore.style
        updatePreviewStyle()
        fun toggle(button: CompoundButton, checked: Boolean, change: (Boolean) -> ChatAppearance) {
            button.setOnCheckedChangeListener(null)
            button.isChecked = checked
            button.setOnCheckedChangeListener { _, value -> saveStyle(change(value)) }
        }
        toggle(appearanceTails, style.tails) { style.copy(tails = it) }
        toggle(appearanceReplies, style.coloredReplies) { style.copy(coloredReplies = it) }
        toggle(appearanceGroup, style.groupAvatars) { style.copy(groupAvatars = it) }
        toggle(appearanceCompact, style.compact) { style.copy(compact = it) }
        toggle(appearanceSeconds, style.seconds) { style.copy(seconds = it) }
        toggle(appearanceIcons, style.alternateIcons) { style.copy(alternateIcons = it) }
        appearanceAvatar.setOnClickListener {
            MaterialAlertDialogBuilder(this@PersonalizationSettingsActivity)
                .setSingleChoiceItems(R.array.appearance_shapes, style.avatar.ordinal) { dialog, index ->
                    saveStyle(style.copy(avatar = AvatarShape.entries[index]))
                    dialog.dismiss()
                }.show()
        }
        appearanceMenu.setOnClickListener {
            val names = listOf(R.string.nav_chats, R.string.nav_calls, R.string.nav_profile)
            val calls = globalParam.mainTabCallsVisible
            val orders = if (calls) ChatAppearance.orders else listOf(style.menuOrder, style.menuOrder.reversed())
            val labels = orders.map { order ->
                style.copy(menuOrder = order).visibleTabs(calls).joinToString(" · ") { getString(names[it]) }
            }
            MaterialAlertDialogBuilder(this@PersonalizationSettingsActivity)
                .setTitle(R.string.appearance_menu)
                .setSingleChoiceItems(labels.toTypedArray(), orders.indexOf(style.menuOrder)) { dialog, index ->
                    saveStyle(style.copy(menuOrder = orders[index]))
                    dialog.dismiss()
                }.show()
        }
        appearanceTransfer.setOnClickListener { transferAppearance() }
        appearanceReset.setOnClickListener {
            MaterialAlertDialogBuilder(this@PersonalizationSettingsActivity)
                .setMessage(R.string.appearance_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.appearance_reset) { _, _ -> applyPreset(AppearancePreset()) }
                .show()
        }
    }

    private fun saveStyle(value: ChatAppearance) {
        style = value
        appearanceStore.style = value
        updatePreviewStyle()
        updatePreviewCorners(binding.cornerRadiusSlider.value)
    }

    private fun transferAppearance() {
        val preset = AppearancePreset(style, globalParam.chatMessageCornerRadius, globalParam.chatStickerSizeDp,
            globalParam.folderTabStyle, globalParam.mainTabCallsVisible)
        val input = EditText(this).apply {
            setText(preset.encode())
            setSelectAllOnFocus(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(128))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.appearance_transfer)
            .setMessage(R.string.appearance_hint)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.appearance_apply, null)
            .show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val imported = AppearancePreset.decode(input.text.toString().trim())
            if (imported == null) input.error = getString(R.string.appearance_invalid)
            else {
                dialog.dismiss()
                applyPreset(imported)
            }
        }
    }

    private fun applyPreset(preset: AppearancePreset) {
        appearanceStore.style = preset.style
        globalParam.chatMessageCornerRadius = preset.radius
        globalParam.chatStickerSizeDp = preset.sticker
        globalParam.folderTabStyle = preset.folders
        globalParam.mainTabCallsVisible = preset.calls
        setupAppearance()
        binding.switchMainTabCalls.isChecked = preset.calls
        binding.cornerRadiusSlider.value = preset.radius.toFloat()
        binding.stickerSizeSlider.value = preset.sticker.toFloat()
        renderFolderTabStyleOptions()
        updatePreviewCorners(preset.radius.toFloat())
    }

    private fun updatePreviewStyle() = with(binding) {
        val density = resources.displayMetrics.density
        val shape = resources.getStringArray(R.array.appearance_shapes)[style.avatar.ordinal]
        appearanceAvatar.text = getString(R.string.appearance_avatar, shape)
        previewAvatar.setTag(R.id.appearance_avatar_shape, style.avatar)
        AvatarLoader.showPlaceholder(previewAvatar, getString(R.string.appearance_name), 1L)
        previewAvatar.visibility = if (style.groupAvatars) View.VISIBLE else View.GONE
        previewReply.setTextColor(style.replyColor(previewReply, 1L))
        previewTime.text = if (style.seconds) "18:42:07" else "18:42"
        previewMsg1.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            bottomMargin = ((if (style.compact) 4 else 8) * density).toInt()
        }
    }

    private fun updatePreviewCorners(dp: Float) = with(binding) {
        val density = resources.displayMetrics.density
        style.bindBubble(previewMsg1, false, style.corners(dp, density, true, true, false))
        style.bindBubble(previewMsg2, true, style.corners(dp, density, true, true, true))
    }

    private val previewBackgroundImages get() =
        listOf(binding.previewBackgroundImage, binding.stickerPreviewBackgroundImage)

    private val previewDimOverlays get() =
        listOf(binding.previewDimOverlay, binding.stickerPreviewDimOverlay)

    /** Загружает фоновую картинку в превью, потом применяет блюр */
    private fun updatePreviewBackground(fileId: String) {
        val custom = fileId.isNotEmpty()
        binding.switchBlurBackground.isEnabled = custom
        binding.blurRadiusSlider.isEnabled = custom
        binding.dimSlider.isEnabled = custom
        binding.blurControls.alpha = if (custom) 1f else 0.45f
        binding.dimControls.alpha = binding.blurControls.alpha

        if (fileId.isEmpty()) {
            previewBackgroundImages.forEach { image ->
                image.visibility = View.GONE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) image.setRenderEffect(null)
            }
            updatePreviewDim()
            return
        }
        val crop = globalParam.chatBackgroundCrop(fileId)
        previewBackgroundImages.forEach {
            it.crop = crop
            it.visibility = View.VISIBLE
        }
        lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) { FileCache.getFile(fileId) }
            val source: Any? = if (cached != null && cached.exists()) {
                cached
            } else {
                fileMediaGateway.downloadUrl(fileId).getOrNull()
            }
            if (source != null) {
                val loader = AvatarLoader.getImageLoader(this@PersonalizationSettingsActivity)
                previewBackgroundImages.forEach { it.load(source, loader) { crossfade(true) } }
            }
            updatePreviewBlur()
            updatePreviewDim()
        }
    }

    /** Применяет RenderEffect blur (API 31+) к фоновому изображению превью */
    private fun updatePreviewBlur() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            previewBackgroundImages.forEach { image ->
                if (globalParam.chatBackgroundBlur && image.visibility == View.VISIBLE) {
                    val r = globalParam.chatBackgroundBlurRadius.toFloat()
                    image.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
                } else {
                    image.setRenderEffect(null)
                }
            }
        }
    }

    /** Обновляет alpha затемняющего оверлея исходя из текущего значения dim (0–100%) */
    private fun updatePreviewDim() {
        val pct = if (globalParam.chatBackgroundFileId.isEmpty()) 0 else globalParam.chatBackgroundDim
        if (pct == 0) {
            previewDimOverlays.forEach { it.background = null }
        } else {
            val alpha = (pct / 100f * 255).toInt().coerceIn(0, 255)
            // Используем цвет фона окна из темы (светлый/тёмный в зависимости от темы)
            val typedValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.colorBackground, typedValue, true)
            val bgColor = typedValue.data
            val dimColor = android.graphics.Color.argb(
                alpha,
                android.graphics.Color.red(bgColor),
                android.graphics.Color.green(bgColor),
                android.graphics.Color.blue(bgColor)
            )
            previewDimOverlays.forEach { it.setBackgroundColor(dimColor) }
        }
    }

    // ─── Блок 2: слайдер закругления ─────────────────────────────────────────

    private fun setupCornerRadiusSlider() {
        val saved = globalParam.chatMessageCornerRadius
        binding.cornerRadiusSlider.value = saved.toFloat()
        binding.cornerRadiusValue.text = saved.toString()
        updatePreviewCorners(saved.toFloat())

        binding.cornerRadiusSlider.addOnChangeListener { _, value, fromUser ->
            binding.cornerRadiusValue.text = value.toInt().toString()
            updatePreviewCorners(value)
            if (fromUser) globalParam.chatMessageCornerRadius = value.toInt()
        }
    }

    // ─── Блок 2: тогл размытия + слайдер силы ────────────────────────────────

    private fun setupBlurToggle() {
        val blurEnabled = globalParam.chatBackgroundBlur
        val blurRadius = globalParam.chatBackgroundBlurRadius

        binding.switchBlurBackground.isChecked = blurEnabled
        binding.blurRadiusSection.visibility = if (blurEnabled) View.VISIBLE else View.GONE
        binding.blurRadiusSlider.value = blurRadius.toFloat()
        binding.blurRadiusValue.text = blurRadius.toString()

        binding.switchBlurBackground.setOnCheckedChangeListener { _, isChecked ->
            globalParam.chatBackgroundBlur = isChecked
            binding.blurRadiusSection.visibility = if (isChecked) View.VISIBLE else View.GONE
            updatePreviewBlur()
        }

        binding.blurRadiusSlider.addOnChangeListener { _, value, fromUser ->
            binding.blurRadiusValue.text = value.toInt().toString()
            if (fromUser) globalParam.chatBackgroundBlurRadius = value.toInt()
            updatePreviewBlur()
        }
    }

    // ─── Блок 2: слайдер затемнения ───────────────────────────────────────────

    private fun setupDimSlider() {
        val saved = globalParam.chatBackgroundDim
        binding.dimSlider.value = saved.toFloat()
        binding.dimValue.text = getString(R.string.personalization_percentage, saved)
        updatePreviewDim()

        binding.dimSlider.addOnChangeListener { _, value, fromUser ->
            val pct = value.toInt()
            binding.dimValue.text = getString(R.string.personalization_percentage, pct)
            if (fromUser) globalParam.chatBackgroundDim = pct
            updatePreviewDim()
        }
    }

    // ─── Блок 3: сетка фонов ──────────────────────────────────────────────────

    private fun setupBackgroundsGrid() {
        backgroundAdapter = ChatBackgroundAdapter(
            scope = lifecycleScope,
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onSelect = { fileId ->
                lifecycleScope.launch {
                    val result = userSettingsGateway.setGlobalChatBackground(fileId)
                    if (result.isSuccess) {
                        globalParam.chatBackgroundFileId = fileId
                        backgroundAdapter.selectedFileId = fileId
                        updatePreviewBackground(fileId)
                    } else {
                        Toast.makeText(this@PersonalizationSettingsActivity, R.string.profile_background_set_error, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDelete = { fileId ->
                deleteBackground(fileId)
            },
            onEdit = { fileId ->
                backgroundEditorLauncher.launch(ChatBackgroundEditorActivity.intent(this, fileId))
            },
        )
        backgroundAdapter.selectedFileId = globalParam.chatBackgroundFileId

        binding.backgroundsRecyclerView.apply {
            layoutManager = GridLayoutManager(this@PersonalizationSettingsActivity, 3)
            adapter = backgroundAdapter
            isNestedScrollingEnabled = false
        }

        binding.buttonAddBackground.setOnClickListener {
            if (backgroundAdapter.isInDeleteMode()) {
                backgroundAdapter.cancelDeleteMode()
            } else {
                pickImageLauncher.launch("image/*")
            }
        }
        binding.buttonToggleBackgrounds.setOnClickListener {
            backgroundsExpanded = !backgroundsExpanded
            refreshBackgroundList()
        }

        // Показываем превью сохранённого фона сразу при открытии
        updatePreviewBackground(globalParam.chatBackgroundFileId)
    }

    // ─── Загрузка с сервера ───────────────────────────────────────────────────

    private fun loadPersonalizationFromServer() {
        lifecycleScope.launch {
            try {
                val result = userSettingsGateway.personalization()
                if (result.isSuccess) {
                    val ids = result.getOrNull() ?: emptyList()
                    backgroundFileIds.clear()
                    backgroundFileIds.addAll(ids)
                    refreshBackgroundList()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка загрузки персонализации", e)
            }
        }
    }

    private fun refreshBackgroundList() {
        val allItems = listOf(ChatBackgroundItem("")) + backgroundFileIds.map { ChatBackgroundItem(it) }
        val hasHiddenItems = allItems.size > MAX_COLLAPSED_BACKGROUNDS
        val visibleItems = if (hasHiddenItems && !backgroundsExpanded) {
            allItems.take(MAX_COLLAPSED_BACKGROUNDS)
        } else {
            allItems
        }

        backgroundAdapter.submitList(visibleItems)
        binding.buttonToggleBackgrounds.visibility = if (hasHiddenItems) View.VISIBLE else View.GONE
        binding.buttonToggleBackgrounds.text = getString(
            if (backgroundsExpanded) R.string.personalization_collapse_backgrounds
            else R.string.personalization_expand_backgrounds
        )
    }

    // ─── Удаление фона ────────────────────────────────────────────────────────

    private fun deleteBackground(fileId: String) {
        backgroundFileIds.remove(fileId)
        // Кадрирование локальное: убираем его вместе с картинкой, если её не держит фон отдельного чата.
        if (fileId !in globalParam.chatBackgroundOverrides.values) globalParam.setChatBackgroundCrop(fileId, null)
        if (globalParam.chatBackgroundFileId == fileId) {
            globalParam.chatBackgroundFileId = ""
            backgroundAdapter.selectedFileId = ""
            updatePreviewBackground("")
        }
        refreshBackgroundList()
        syncPersonalizationToServer()
    }

    // ─── Загрузка нового фона ────────────────────────────────────────────────

    private fun uploadBackgroundImage(uri: Uri) {
        lifecycleScope.launch {
            try {
                binding.buttonAddBackground.isEnabled = false
                binding.buttonAddBackground.text = getString(R.string.loading_dots)

                val bytes = withContext(Dispatchers.IO) {
                    compressToJpeg85(uri)
                } ?: run {
                    Toast.makeText(
                        this@PersonalizationSettingsActivity,
                        R.string.account_image_read_error,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }

                val uploadResult = fileMediaGateway.upload(
                    bytes,
                    FilesApiOuterClass.UploadFileType.MESSAGE_ATTACHMENT_IMAGE
                )

                if (uploadResult.isSuccess) {
                    val fileId = uploadResult.getOrNull()!!
                    backgroundFileIds.add(fileId)
                    if (backgroundFileIds.size + 1 > MAX_COLLAPSED_BACKGROUNDS) {
                        backgroundsExpanded = true
                    }
                    refreshBackgroundList()
                    syncPersonalizationToServer()
                } else {
                    Toast.makeText(
                        this@PersonalizationSettingsActivity,
                        R.string.personalization_background_upload_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка при загрузке фона", e)
                Toast.makeText(
                    this@PersonalizationSettingsActivity,
                    getString(R.string.settings_error_detail, e.message.orEmpty()),
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                binding.buttonAddBackground.isEnabled = true
                binding.buttonAddBackground.text = getString(R.string.personalization_add_background)
            }
        }
    }

    private fun compressToJpeg85(uri: Uri): ByteArray? {
        return try {
            val inputStream = contentResolver.openInputStream(uri) ?: return null
            val bitmap = android.graphics.BitmapFactory.decodeStream(inputStream)
            inputStream.close()
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
            bitmap.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка сжатия изображения", e)
            null
        }
    }

    // ─── Синхронизация с сервером ─────────────────────────────────────────────

    private fun syncPersonalizationToServer() {
        lifecycleScope.launch {
            try {
                val result = userSettingsGateway.updatePersonalizationBackgrounds(backgroundFileIds.toList())
                if (result.isSuccess) {
                    userSettingsGateway.syncedChatBackgrounds().onSuccess { settings ->
                        globalParam.applyChatBackgroundSettings(
                            settings.globalChatBackgroundFileId,
                            settings.chatBackgroundFileIds
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка синхронизации персонализации", e)
            }
        }
    }
}
