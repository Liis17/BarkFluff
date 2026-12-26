package com.barkfluff.client.picker

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.barkfluff.client.R
import com.barkfluff.client.adapter.ImagePickerAdapter
import com.barkfluff.client.adapter.MediaItem
import com.barkfluff.client.databinding.BottomSheetImagePickerBinding
import com.barkfluff.client.editor.EditedVideoSpec
import com.barkfluff.client.editor.MediaEditCache
import com.barkfluff.client.editor.MediaEditorActivity
import com.barkfluff.client.editor.VideoEditCache
import com.barkfluff.client.editor.VideoEditorActivity
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.barkfluff.client.utils.configureImeInsets
import com.barkfluff.client.view.M3ContextMenu
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Полноэкранный BottomSheet для выбора фото и видео.
 *
 * Особенности:
 * - Сразу разворачивается на весь экран (STATE_EXPANDED, height=MATCH_PARENT)
 * - Сетка 3 колонки: первые 3 ячейки — Камера, Системный photo picker, Файлы; далее фото и видео из MediaStore
 * - Видео-плитки имеют первый кадр + иконку play и длительность
 * - Множественный выбор до 10 элементов с пронумерованным селектором
 * - Тап по превью (вне чекбокса) — открывает PreviewImage/VideoActivity
 * - Внизу всегда строка ввода подписи + кнопка отправки (отправка возможна только при наличии выбранных)
 * - Меню «3 точки»: Отправить без сжатия / Отправить без группировки
 */
class ImagePickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetImagePickerBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: ImagePickerAdapter

    private var sendAsFile: Boolean = false
    private var sendSeparately: Boolean = false
    private var restoredFromState = false
    private var resultPublished = false
    private var restoredCaption: String? = null
    private var restoredSelection: List<Uri> = emptyList()
    private var restoredVideoSpecs: List<com.barkfluff.client.editor.EditedVideoSpec> = emptyList()

    // Pending camera URI для full-res capture (FileProvider)
    private var pendingCameraUri: Uri? = null

    private lateinit var cameraLauncher: ActivityResultLauncher<Uri>
    private lateinit var systemPickerLauncher: ActivityResultLauncher<PickVisualMediaRequest>
    private lateinit var permissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var cameraPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var filePickerLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var editorLauncher: ActivityResultLauncher<Intent>

    override fun onAttach(context: Context) {
        super.onAttach(context)
        val activity = context as? ComponentActivity
            ?: error("Image picker requires a ComponentActivity host")
        cameraLauncher = AppLockGate.registerActivityResult(
            activity, this, RESULT_KEY_CAMERA, ActivityResultContracts.TakePicture(),
        ) { success ->
            AppLockGate.consumePickerResultWasLocked(activity)
            val storedUri = AppLockGate.consumePendingPickerCameraUri(activity)?.let(Uri::parse)
            val uri = pendingCameraUri ?: storedUri
            pendingCameraUri = null
            if (success && uri != null) {
                publishResult(
                    ImagePickerResult(
                        uris = listOf(uri),
                        sendAsFile = false,
                        sendSeparately = false,
                        fromCamera = true,
                        captionText = "",
                        isDocuments = false,
                    ),
                )
                dismiss()
            } else {
                uri?.path?.let(::File)?.delete()
            }
        }

        // Системный photo picker — фото и видео в одном диалоге
        systemPickerLauncher = AppLockGate.registerActivityResult(
            activity, this, RESULT_KEY_SYSTEM_PICKER,
            ActivityResultContracts.PickMultipleVisualMedia(MAX_SELECTION),
        ) { uris ->
            val wasLocked = AppLockGate.consumePickerResultWasLocked(activity)
            if (uris.isNotEmpty()) {
                uris.forEach(::takePersistedReadGrant)
                if (wasLocked) {
                    adapter.setSelectionFromUris(uris)
                    updateSelectionUI()
                } else {
                    publishResult(
                        ImagePickerResult(
                            uris = uris,
                            sendAsFile = sendAsFile,
                            sendSeparately = sendSeparately,
                            fromCamera = false,
                            captionText = "",
                            isDocuments = false,
                        ),
                    )
                    dismiss()
                }
            }
        }

        permissionLauncher = AppLockGate.registerActivityResult(
            activity, this, RESULT_KEY_MEDIA_PERMISSION, ActivityResultContracts.RequestMultiplePermissions(),
        ) { permissions ->
            AppLockGate.consumePickerResultWasLocked(activity)
            if (permissions.entries.all { it.value }) loadMedia() else showPermissionDenied()
        }

        cameraPermissionLauncher = AppLockGate.registerActivityResult(
            activity, this, RESULT_KEY_CAMERA_PERMISSION, ActivityResultContracts.RequestPermission(),
        ) { isGranted ->
            val wasLocked = AppLockGate.consumePickerResultWasLocked(activity)
            if (isGranted && !wasLocked) {
                doOpenCamera()
            } else if (!isGranted) {
                Toast.makeText(requireContext(), R.string.picker_camera_permission_denied, Toast.LENGTH_SHORT).show()
            }
        }

        filePickerLauncher = AppLockGate.registerActivityResult(
            activity, this, RESULT_KEY_DOCUMENT_PICKER, ActivityResultContracts.OpenMultipleDocuments(),
        ) { uris ->
            AppLockGate.consumePickerResultWasLocked(activity)
            if (uris.isNotEmpty()) {
                uris.forEach(::takePersistedReadGrant)
                publishResult(
                    ImagePickerResult(
                        uris = uris,
                        sendAsFile = false,
                        sendSeparately = false,
                        fromCamera = false,
                        captionText = "",
                        isDocuments = true,
                    ),
                )
                dismiss()
            }
        }

        editorLauncher = AppLockGate.registerActivityResult(
            activity, this, RESULT_KEY_EDITOR, ActivityResultContracts.StartActivityForResult(),
        ) { res -> onEditorResult(res, AppLockGate.consumePickerResultWasLocked(activity)) }
    }

    companion object {
        private const val TAG = "ImagePickerBottomSheet"
        const val RESULT_REQUEST_KEY = "image_picker_result"
        private const val STATE_SELECTION = "picker_selection"
        private const val STATE_CAPTION = "picker_caption"
        private const val STATE_SEND_AS_FILE = "picker_send_as_file"
        private const val STATE_SEND_SEPARATELY = "picker_send_separately"
        private const val STATE_CAMERA_URI = "picker_camera_uri"
        private const val STATE_VIDEO_SPECS = "picker_video_specs"
        private const val RESULT_URIS = "result_uris"
        private const val RESULT_SEND_AS_FILE = "result_send_as_file"
        private const val RESULT_SEND_SEPARATELY = "result_send_separately"
        private const val RESULT_FROM_CAMERA = "result_from_camera"
        private const val RESULT_CAPTION = "result_caption"
        private const val RESULT_IS_DOCUMENTS = "result_is_documents"
        private const val RESULT_HAS_VIDEO = "result_has_video"
        const val MAX_SELECTION = 10
        private const val RESULT_KEY_CAMERA = "barkfluff:image-picker:camera"
        private const val RESULT_KEY_SYSTEM_PICKER = "barkfluff:image-picker:system-picker"
        private const val RESULT_KEY_MEDIA_PERMISSION = "barkfluff:image-picker:media-permission"
        private const val RESULT_KEY_CAMERA_PERMISSION = "barkfluff:image-picker:camera-permission"
        private const val RESULT_KEY_DOCUMENT_PICKER = "barkfluff:image-picker:document-picker"
        private const val RESULT_KEY_EDITOR = "barkfluff:image-picker:editor"

        fun newInstance(): ImagePickerBottomSheet = ImagePickerBottomSheet()

        fun resultFromBundle(result: Bundle): ImagePickerResult = ImagePickerResult(
            uris = result.getParcelableArrayList<Uri>(RESULT_URIS).orEmpty(),
            sendAsFile = result.getBoolean(RESULT_SEND_AS_FILE),
            sendSeparately = result.getBoolean(RESULT_SEND_SEPARATELY),
            fromCamera = result.getBoolean(RESULT_FROM_CAMERA),
            captionText = result.getString(RESULT_CAPTION).orEmpty(),
            isDocuments = result.getBoolean(RESULT_IS_DOCUMENTS),
            hasVideo = result.getBoolean(RESULT_HAS_VIDEO),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoredFromState = savedInstanceState != null
        savedInstanceState?.let { state ->
            restoredCaption = state.getString(STATE_CAPTION)
            restoredSelection = state.getParcelableArrayList<Uri>(STATE_SELECTION).orEmpty()
            sendAsFile = state.getBoolean(STATE_SEND_AS_FILE)
            sendSeparately = state.getBoolean(STATE_SEND_SEPARATELY)
            pendingCameraUri = state.getString(STATE_CAMERA_URI)?.let(Uri::parse)
            restoredVideoSpecs = state.getParcelableArrayList<Bundle>(STATE_VIDEO_SPECS)
                .orEmpty()
                .mapNotNull(::videoSpecFromState)
            VideoEditCache.restore(restoredVideoSpecs)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::adapter.isInitialized) {
            outState.putParcelableArrayList(STATE_SELECTION, ArrayList(adapter.getSelectedUrisForSending()))
        }
        outState.putString(STATE_CAPTION, _binding?.captionEditText?.text?.toString().orEmpty())
        outState.putBoolean(STATE_SEND_AS_FILE, sendAsFile)
        outState.putBoolean(STATE_SEND_SEPARATELY, sendSeparately)
        outState.putString(STATE_CAMERA_URI, pendingCameraUri?.toString())
        outState.putParcelableArrayList(
            STATE_VIDEO_SPECS,
            ArrayList(VideoEditCache.snapshot().map(::videoSpecToState)),
        )
        super.onSaveInstanceState(outState)
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        restoredCaption?.let(binding.captionEditText::setText)
        restoredCaption = null
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetImagePickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupRecyclerView()
        setupButtons()
        setupAnimation()
        updateSelectionUI()
        binding.root.applyImeInsetsToBottomPadding()

        if (!AppLockGate.hasPendingPickerResult(requireContext())) checkPermissionsAndLoad()
    }

    override fun onStart() {
        super.onStart()
        val dialog = dialog as? com.google.android.material.bottomsheet.BottomSheetDialog ?: return
        dialog.configureImeInsets()
        val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return

        // Фулскрин
        bottomSheet.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
        bottomSheet.requestLayout()

        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    private fun setupRecyclerView() {
        adapter = ImagePickerAdapter(
            onCameraClick = {
                // По запуску камеры сбрасываем текущее выделение в пикере
                adapter.clearSelection()
                updateSelectionUI()
                openCamera()
            },
            onSystemPickerClick = { openSystemPicker() },
            onFileClick = { openFilePicker() },
            onCheckboxClick = { updateSelectionUI() },
            onMediaPreviewClick = { item -> openPreview(item) },
            maxSelection = MAX_SELECTION
        )

        binding.imagesRecyclerView.apply {
            layoutManager = GridLayoutManager(requireContext(), 3)
            adapter = this@ImagePickerBottomSheet.adapter
        }
    }

    private fun setupButtons() {
        M3ContextMenu.bindOverflow(binding.menuButton, ::showOptionsMenu)
        binding.sendButton.setOnClickListener { sendSelected() }
        binding.requestPermissionButton.setOnClickListener { requestPermissions() }
    }

    private fun setupAnimation() {
        dialog?.window?.attributes?.windowAnimations = R.style.ImagePickerAnimation
    }

    private fun checkPermissionsAndLoad() {
        if (hasMediaPermissions()) {
            loadMedia()
        } else {
            requestPermissions()
        }
    }

    private fun hasMediaPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestPermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        launchPendingResult { permissionLauncher.launch(permissions) }
    }

    private fun showPermissionDenied() {
        binding.permissionDeniedLayout.visibility = View.VISIBLE
        binding.imagesRecyclerView.visibility = View.GONE
        binding.loadingProgress.visibility = View.GONE
        binding.emptyStateLayout.visibility = View.GONE
    }

    private fun loadMedia() {
        binding.permissionDeniedLayout.visibility = View.GONE
        binding.loadingProgress.visibility = View.VISIBLE
        binding.imagesRecyclerView.visibility = View.GONE
        binding.emptyStateLayout.visibility = View.GONE

        lifecycleScope.launch {
            try {
                val items = loadMediaFromMediaStore()
                showMedia(items)
            } catch (e: Exception) {
                Log.e(TAG, "Error loading media", e)
                showEmptyState()
            }
        }
    }

    private suspend fun loadMediaFromMediaStore(): List<MediaItem> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MediaItem>()
        val collectionUri = MediaStore.Files.getContentUri("external")

        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DURATION
        )
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
        val selectionArgs = arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
        )
        val sortOrder = "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"

        requireContext().contentResolver.query(
            collectionUri, projection, selection, selectionArgs, sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val typeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DURATION)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val dateAdded = cursor.getLong(dateCol) * 1000L
                val name = cursor.getString(nameCol) ?: ""
                val mediaType = cursor.getInt(typeCol)
                val mime = cursor.getString(mimeCol)
                val duration = cursor.getLong(durationCol)
                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO

                val itemUri = if (isVideo) {
                    ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                }

                results.add(
                    MediaItem(
                        uri = itemUri,
                        id = id,
                        dateAdded = dateAdded,
                        displayName = name,
                        isVideo = isVideo,
                        durationMs = if (isVideo) duration else 0L,
                        mimeType = mime
                    )
                )
            }
        }
        results
    }

    private fun showMedia(items: List<MediaItem>) {
        binding.loadingProgress.visibility = View.GONE
        binding.imagesRecyclerView.visibility = View.VISIBLE
        binding.emptyStateLayout.visibility = View.GONE
        adapter.setMedia(items)
        if (restoredSelection.isNotEmpty()) {
            adapter.setSelectionFromUris(restoredSelection)
            restoredSelection = emptyList()
            updateSelectionUI()
        }
    }

    private fun publishResult(result: ImagePickerResult) {
        resultPublished = true
        parentFragmentManager.setFragmentResult(
            RESULT_REQUEST_KEY,
            Bundle().apply {
                putParcelableArrayList(RESULT_URIS, ArrayList(result.uris))
                putBoolean(RESULT_SEND_AS_FILE, result.sendAsFile)
                putBoolean(RESULT_SEND_SEPARATELY, result.sendSeparately)
                putBoolean(RESULT_FROM_CAMERA, result.fromCamera)
                putString(RESULT_CAPTION, result.captionText)
                putBoolean(RESULT_IS_DOCUMENTS, result.isDocuments)
                putBoolean(RESULT_HAS_VIDEO, result.hasVideo)
            },
        )
    }

    private fun takePersistedReadGrant(uri: Uri) {
        runCatching {
            requireContext().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }

    private fun videoSpecToState(spec: EditedVideoSpec): Bundle = Bundle().apply {
        putString("uri", spec.uri.toString())
        putLong("trim_start_ms", spec.trimStartMs)
        putLong("trim_end_ms", spec.trimEndMs)
        putBoolean("compress_to_480p", spec.compressTo480p)
    }

    private fun videoSpecFromState(state: Bundle): EditedVideoSpec? =
        state.getString("uri")?.let(Uri::parse)?.let { uri ->
            EditedVideoSpec(
                uri = uri,
                trimStartMs = state.getLong("trim_start_ms"),
                trimEndMs = state.getLong("trim_end_ms", -1L),
                compressTo480p = state.getBoolean("compress_to_480p", true),
            )
        }

    private fun showEmptyState() {
        binding.loadingProgress.visibility = View.GONE
        binding.imagesRecyclerView.visibility = View.GONE
        // Даже на пустом MediaStore оставляем сетку с тремя служебными плитками
        binding.imagesRecyclerView.visibility = View.VISIBLE
        adapter.setMedia(emptyList())
    }

    private fun openCamera() {
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            doOpenCamera()
        } else {
            launchPendingResult { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
        }
    }

    private fun doOpenCamera() {
        try {
            val tempFile = File.createTempFile(
                "camera_${System.currentTimeMillis()}",
                ".jpg",
                requireContext().cacheDir
            )
            pendingCameraUri = androidx.core.content.FileProvider.getUriForFile(
                requireContext(),
                "${requireContext().packageName}.fileprovider",
                tempFile
            )
            val uri = requireNotNull(pendingCameraUri)
            if (!AppLockGate.savePendingPickerCameraUri(requireContext(), uri.toString())) {
                throw IllegalStateException("Unable to keep camera result URI")
            }
            if (!launchPendingResult { cameraLauncher.launch(uri) }) {
                throw IllegalStateException("Unable to launch camera")
            }
        } catch (e: Exception) {
            AppLockGate.consumePendingPickerCameraUri(requireContext())
            AppLockGate.clearPendingPickerResult(requireContext())
            pendingCameraUri = null
            Log.e(TAG, "Error opening camera", e)
            Toast.makeText(requireContext(), R.string.picker_camera_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSystemPicker() {
        try {
            if (!launchPendingResult { systemPickerLauncher.launch(
                PickVisualMediaRequest(
                    ActivityResultContracts.PickVisualMedia.ImageAndVideo
                )
            ) }) return
        } catch (e: Exception) {
            AppLockGate.clearPendingPickerResult(requireContext())
            Log.e(TAG, "Error opening system photo picker", e)
            Toast.makeText(requireContext(), R.string.picker_gallery_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openFilePicker() {
        try {
            if (!launchPendingResult { filePickerLauncher.launch(arrayOf("*/*")) }) return
        } catch (e: Exception) {
            AppLockGate.clearPendingPickerResult(requireContext())
            Log.e(TAG, "Error opening file picker", e)
            Toast.makeText(requireContext(), R.string.picker_file_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onEditorResult(res: androidx.activity.result.ActivityResult, wasLocked: Boolean) {
        if (res.resultCode != android.app.Activity.RESULT_OK) return
        val data = res.data ?: return

        val uris: ArrayList<android.net.Uri>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                data.getParcelableArrayListExtra(
                    MediaEditorActivity.EXTRA_RESULT_URIS,
                    android.net.Uri::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                data.getParcelableArrayListExtra(MediaEditorActivity.EXTRA_RESULT_URIS)
            }
        val caption = data.getStringExtra(MediaEditorActivity.EXTRA_RESULT_CAPTION) ?: ""
        val send = data.getBooleanExtra(MediaEditorActivity.EXTRA_RESULT_SEND, false)

        // Применяем результат к UI пикера
        adapter.setSelectionFromUris(uris ?: emptyList())
        binding.captionEditText.setText(caption)
        adapter.refreshEditedIndicators()
        updateSelectionUI()

        val suppressRestoredSend = restoredFromState
        restoredFromState = false
        if (send && !wasLocked && !suppressRestoredSend) sendSelected()
    }

    private fun openPreview(item: MediaItem) {
        val caption = binding.captionEditText.text?.toString().orEmpty()
        val preselected = adapter.getSelectedUrisForSending()
        val intent = if (item.isVideo) {
            VideoEditorActivity.newIntent(
                requireContext(),
                allUris = adapter.getAllVideoUris(),
                startUri = item.uri,
                preselected = preselected,
                caption = caption
            )
        } else {
            MediaEditorActivity.newIntent(
                requireContext(),
                allUris = adapter.getAllImageUris(),
                startUri = item.uri,
                preselected = preselected,
                caption = caption
            )
        }
        launchPendingResult { editorLauncher.launch(intent) }
    }

    private inline fun launchPendingResult(launch: () -> Unit): Boolean {
        if (!AppLockGate.markPendingPickerResult(requireContext())) return false
        try {
            launch()
            return true
        } catch (error: RuntimeException) {
            AppLockGate.clearPendingPickerResult(requireContext())
            throw error
        }
    }

    private fun updateSelectionUI() {
        val count = adapter.getSelectionCount()

        if (count > 0) {
            binding.selectionCountTextView.visibility = View.VISIBLE
            binding.selectionCountTextView.text = getString(
                R.string.selected_count,
                count,
                MAX_SELECTION
            )
            binding.menuButton.visibility = View.VISIBLE
            binding.sendButton.isEnabled = true
            binding.sendButton.alpha = 1.0f
            binding.titleTextView.text = resources.getQuantityString(
                R.plurals.photos_selected,
                count,
                count
            )
        } else {
            binding.selectionCountTextView.visibility = View.GONE
            binding.menuButton.visibility = View.GONE
            binding.sendButton.isEnabled = false
            binding.sendButton.alpha = 0.5f
            binding.titleTextView.setText(R.string.select_media)
        }
    }

    private fun showOptionsMenu(anchor: View): M3ContextMenu? {
        return M3ContextMenu.show(
            anchor = anchor,
            items = listOf(
                M3ContextMenu.Item(
                    id = R.id.action_send_as_file,
                    title = getString(R.string.send_as_file),
                    icon = R.drawable.icon_save,
                    checked = sendAsFile,
                ),
                M3ContextMenu.Item(
                    id = R.id.action_send_separately,
                    title = getString(R.string.send_separately),
                    icon = R.drawable.icon_forward,
                    checked = sendSeparately,
                ),
            ),
            alignEnd = true,
            onItemSelected = { item ->
                when (item.id) {
                R.id.action_send_as_file -> {
                    sendAsFile = !sendAsFile
                }
                R.id.action_send_separately -> {
                    sendSeparately = !sendSeparately
                }
                else -> Unit
            }
            },
        )
    }

    private fun sendSelected() {
        val count = adapter.getSelectionCount()
        if (count == 0) return

        val uris = adapter.getSelectedUrisForSending()
        val captionText = binding.captionEditText.text.toString().trim()
        val selectedItems = adapter.getSelectedItems()
        val hasVideo = selectedItems.any { it.isVideo }

        publishResult(
            ImagePickerResult(
                uris = uris,
                sendAsFile = sendAsFile,
                sendSeparately = sendSeparately,
                fromCamera = false,
                captionText = captionText,
                isDocuments = false,
                hasVideo = hasVideo
            )
        )
        dismiss()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        if ((isRemoving || activity?.isFinishing == true) && activity?.isChangingConfigurations != true && !resultPublished) {
            pendingCameraUri?.path?.let(::File)?.delete()
            pendingCameraUri = null
            MediaEditCache.clearAll()
            VideoEditCache.clearAll()
        }
    }
}

/**
 * Результат выбора медиа.
 */
data class ImagePickerResult(
    val uris: List<Uri>,
    val sendAsFile: Boolean,
    val sendSeparately: Boolean,
    val fromCamera: Boolean = false,
    val captionText: String = "",
    val isDocuments: Boolean = false,
    val hasVideo: Boolean = false
)
