package com.barkfluff.client.editor

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.DeferredCreateTeardown

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ActivityMediaEditorBinding
import com.yalantis.ucrop.callback.BitmapCropCallback
import com.yalantis.ucrop.view.CropImageView
import com.yalantis.ucrop.view.OverlayView
import com.yalantis.ucrop.view.TransformImageView
import com.yalantis.ucrop.view.UCropView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Полноценный редактор картинок: ViewPager2 по всему списку картинок галереи
 * + чекбокс выбора + caption + инструменты обрезки/поворота/отражения/рисования.
 *
 * Возвращает в caller (ImagePickerBottomSheet) обновлённый список выбранных URIs
 * и обновлённый текст caption. Если был нажат кнопка "Отправить" — флаг EXTRA_SEND=true.
 */
class MediaEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMediaEditorBinding
    private lateinit var adapter: MediaEditorPagerAdapter

    private val allUris = mutableListOf<Uri>()
    private val selectedUris = mutableListOf<Uri>()

    private enum class Tool { NONE, CROP, ROTATE, FLIP, DRAW }
    private var currentTool: Tool = Tool.NONE

    /** Bitmap текущей страницы в edit-mode (rotate/flip/draw). Перед confirm — отображается на PhotoView. */
    private var workingBitmap: Bitmap? = null

    private var activeUCropView: UCropView? = null
    private var cropOutputFile: File? = null
    private var cropInputFile: File? = null
    private var restoredPage = 0
    private var pendingRestoredTool: Tool? = null
    private var editorCheckpointFile: File? = null
    private var restoredBrushColor = 0
    private var restoredBrushWidth = 0f
    private var restoredCropTransform: CropTransformSnapshot? = null
    private var cropTransformRestoreRequired = false
    private val failedUris = mutableSetOf<Uri>()

    companion object {
        private const val TAG = "MediaEditor"
        const val EXTRA_ALL_URIS = "all_uris"
        const val EXTRA_START_URI = "start_uri"
        const val EXTRA_PRESELECTED_URIS = "preselected_uris"
        const val EXTRA_CAPTION = "caption"
        const val EXTRA_RESULT_URIS = "result_uris"
        const val EXTRA_RESULT_CAPTION = "result_caption"
        const val EXTRA_RESULT_SEND = "result_send"
        private const val STATE_ALL_URIS = "media_editor_all_uris"
        private const val STATE_SELECTED_URIS = "media_editor_selected_uris"
        private const val STATE_PAGE = "media_editor_page"
        private const val STATE_CAPTION = "media_editor_caption"
        private const val STATE_TOOL = "media_editor_tool"
        private const val STATE_BITMAP_FILE = "media_editor_bitmap_file"
        private const val STATE_BRUSH_COLOR = "media_editor_brush_color"
        private const val STATE_BRUSH_WIDTH = "media_editor_brush_width"
        private const val STATE_CROP_TRANSFORM = "media_editor_crop_transform"

        fun newIntent(
            context: Context,
            allUris: List<Uri>,
            startUri: Uri,
            preselected: List<Uri>,
            caption: String
        ): Intent {
            return Intent(context, MediaEditorActivity::class.java).apply {
                putParcelableArrayListExtra(EXTRA_ALL_URIS, ArrayList(allUris))
                putExtra(EXTRA_START_URI, startUri)
                putParcelableArrayListExtra(EXTRA_PRESELECTED_URIS, ArrayList(preselected))
                putExtra(EXTRA_CAPTION, caption)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityMediaEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        readIntentData(savedInstanceState)
        applyStatusBarInsets()
        setupViewPager(savedInstanceState)
        setupTopBar()
        setupBottomBar()
        setupToolButtons()
        setupBackPress()
    }

    private fun readIntentData(savedInstanceState: Bundle?) {
        val all: ArrayList<Uri>? = savedInstanceState?.getParcelableArrayList(STATE_ALL_URIS)
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(EXTRA_ALL_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(EXTRA_ALL_URIS)
        }
        val pre: ArrayList<Uri>? = savedInstanceState?.getParcelableArrayList(STATE_SELECTED_URIS)
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(EXTRA_PRESELECTED_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(EXTRA_PRESELECTED_URIS)
        }
        val start: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_START_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_START_URI)
        }

        if (all == null || all.isEmpty() || start == null) {
            finish()
            return
        }
        allUris.addAll(all)
        pre?.let { selectedUris.addAll(it) }
        // Если стартовая ещё не выбрана — добавим (auto-select on open)
        if (savedInstanceState == null && !selectedUris.contains(start)) selectedUris.add(start)

        binding.captionEditText.setText(
            savedInstanceState?.getString(STATE_CAPTION) ?: intent.getStringExtra(EXTRA_CAPTION).orEmpty(),
        )
        if (savedInstanceState != null) {
            restoredPage = savedInstanceState.getInt(STATE_PAGE).coerceIn(0, allUris.lastIndex)
            pendingRestoredTool = savedInstanceState.getString(STATE_TOOL)?.let { value ->
                Tool.entries.firstOrNull { it.name == value && it != Tool.NONE }
            }
            editorCheckpointFile = savedInstanceState.getString(STATE_BITMAP_FILE)?.let(::File)
            restoredBrushColor = savedInstanceState.getInt(STATE_BRUSH_COLOR)
            restoredBrushWidth = savedInstanceState.getFloat(STATE_BRUSH_WIDTH)
            restoredCropTransform = CropTransformSnapshot.fromStateValues(
                savedInstanceState.getFloatArray(STATE_CROP_TRANSFORM),
            )
            cropTransformRestoreRequired = pendingRestoredTool == Tool.CROP && restoredCropTransform == null
        }
    }

    private fun applyStatusBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            binding.topBar.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                updateMargins(top = sysBars.top)
            }
            binding.confirmFab.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                updateMargins(top = sysBars.top + dp(8))
            }
            // Когда клавиатура поднята — поле ввода и инструменты сидят над ней
            val bottomMargin = maxOf(ime, sysBars.bottom)
            binding.bottomBar.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                updateMargins(bottom = bottomMargin)
            }
            insets
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!this::binding.isInitialized) {
            super.onSaveInstanceState(outState)
            return
        }
        outState.putParcelableArrayList(STATE_ALL_URIS, ArrayList(allUris))
        outState.putParcelableArrayList(STATE_SELECTED_URIS, ArrayList(selectedUris))
        outState.putInt(STATE_PAGE, binding.viewPager.currentItem)
        outState.putString(STATE_CAPTION, binding.captionEditText.text?.toString().orEmpty())
        currentTool.takeIf { it != Tool.NONE }?.let { tool ->
            outState.putString(STATE_TOOL, tool.name)
            outState.putInt(STATE_BRUSH_COLOR, binding.colorPalette.selectedColor())
            outState.putFloat(STATE_BRUSH_WIDTH, binding.brushSlider.currentWidthPx())
            savePendingBitmap()?.let { outState.putString(STATE_BITMAP_FILE, it.absolutePath) }
            if (tool == Tool.CROP) {
                saveCropTransform()?.let { outState.putFloatArray(STATE_CROP_TRANSFORM, it.toStateValues()) }
            }
        }
        super.onSaveInstanceState(outState)
    }

    private fun savePendingBitmap(): File? {
        val holder = currentHolder()
        val bitmap = if (currentTool == Tool.DRAW) {
            holder?.drawingOverlay?.renderResultBitmap() ?: workingBitmap
        } else {
            workingBitmap ?: holder?.currentBitmap
        } ?: return editorCheckpointFile?.takeIf(File::isFile)

        val directory = File(noBackupFilesDir, "media-editor-checkpoints")
        if (!directory.exists() && !directory.mkdirs()) return null
        val target = editorCheckpointFile ?: File(directory, "${UUID.randomUUID()}.jpg")
        return try {
            FileOutputStream(target).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) return null
                output.fd.sync()
            }
            editorCheckpointFile = target
            target
        } catch (e: Exception) {
            Log.e(TAG, "Could not save editor checkpoint", e)
            null
        }
    }

    private fun restoreEditorCheckpoint() {
        val tool = pendingRestoredTool ?: return
        val file = editorCheckpointFile
        val bitmap = file?.takeIf(File::isFile)?.let { BitmapFactory.decodeFile(it.absolutePath) }
        if (bitmap == null) {
            Toast.makeText(this, R.string.media_load_failed, Toast.LENGTH_LONG).show()
            pendingRestoredTool = null
            file?.delete()
            editorCheckpointFile = null
            return
        }
        val holder = currentHolder() ?: run {
            binding.viewPager.doOnNextLayout { restoreEditorCheckpoint() }
            return
        }

        holder.currentBitmap = bitmap
        holder.photoView.setImageBitmap(bitmap)
        workingBitmap = bitmap
        currentTool = tool
        showEditModeUi(true, tool)
        when (tool) {
            Tool.CROP -> startCrop(holder, bitmap)
            Tool.DRAW -> {
                if (restoredBrushColor != 0) binding.colorPalette.selectColor(restoredBrushColor)
                if (restoredBrushWidth > 0f) binding.brushSlider.setCurrentWidthPx(restoredBrushWidth)
                startDraw(holder, bitmap)
            }
            Tool.ROTATE, Tool.FLIP -> Unit
            Tool.NONE -> Unit
        }
        pendingRestoredTool = null
        file.delete()
        editorCheckpointFile = null
    }

    private fun setupViewPager(savedInstanceState: Bundle?) {
        adapter = MediaEditorPagerAdapter(allUris) { uri ->
            val bitmap = loadBitmapDownsampled(uri)
            if (bitmap == null && failedUris.add(uri)) {
                runOnUiThread { Toast.makeText(this, R.string.media_load_failed, Toast.LENGTH_SHORT).show() }
            }
            bitmap
        }
        binding.viewPager.adapter = adapter
        binding.viewPager.offscreenPageLimit = 1

        // Стартовая позиция
        val start: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_START_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_START_URI)
        }
        val idx = if (savedInstanceState != null) restoredPage else start?.let { allUris.indexOf(it) } ?: 0
        binding.viewPager.setCurrentItem(idx.coerceAtLeast(0), false)

        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                // При свайпе сбрасываем активный инструмент
                resetTool()
                updateTopBar()
            }
        })

        updateTopBar()
        if (pendingRestoredTool != null) binding.viewPager.post(::restoreEditorCheckpoint)
    }

    private fun setupTopBar() {
        binding.closeButton.setOnClickListener { finishWithResult(send = false) }
        binding.checkboxTouchTarget.setOnClickListener { toggleCurrentSelection() }
    }

    private fun setupBottomBar() {
        binding.sendButton.setOnClickListener { finishWithResult(send = true) }
    }

    private fun setupToolButtons() {
        binding.btnCrop.setOnClickListener { activateTool(Tool.CROP) }
        binding.btnRotate.setOnClickListener { activateTool(Tool.ROTATE) }
        binding.btnFlip.setOnClickListener { activateTool(Tool.FLIP) }
        binding.btnDraw.setOnClickListener { activateTool(Tool.DRAW) }
        binding.btnUndo.setOnClickListener { onUndo() }
        binding.confirmFab.setOnClickListener { confirmTool() }
    }

    private fun setupBackPress() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTool != Tool.NONE) {
                    cancelTool()
                } else {
                    finishWithResult(send = false)
                }
            }
        })
    }

    private fun toggleCurrentSelection() {
        val uri = currentUri() ?: return
        if (selectedUris.contains(uri)) {
            if (selectedUris.size <= 1) {
                // Не позволяем снять единственный выбор — без выбора нечего отправлять
                return
            }
            selectedUris.remove(uri)
        } else {
            selectedUris.add(uri)
        }
        updateTopBar()
    }

    private fun updateTopBar() {
        val uri = currentUri()
        val pos = binding.viewPager.currentItem + 1
        binding.counterText.text = getString(R.string.media_counter, pos, allUris.size)

        val idx = uri?.let { selectedUris.indexOf(it) } ?: -1
        binding.checkboxTouchTarget.contentDescription = getString(
            if (idx >= 0) R.string.cd_media_deselect else R.string.cd_media_select,
            getString(R.string.media_photo_label)
        )
        if (idx >= 0) {
            binding.selectionIndicator.setBackgroundResource(R.drawable.selection_indicator_selected_background)
            binding.checkIcon.visibility = View.GONE
            binding.selectionNumber.visibility = View.VISIBLE
            binding.selectionNumber.text = (idx + 1).toString()
        } else {
            binding.selectionIndicator.setBackgroundResource(R.drawable.selection_indicator_background)
            binding.checkIcon.visibility = View.GONE
            binding.selectionNumber.visibility = View.GONE
        }
    }

    private fun currentUri(): Uri? = allUris.getOrNull(binding.viewPager.currentItem)

    private fun currentHolder(): MediaEditorPagerAdapter.PageHolder? {
        val rv = binding.viewPager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView
            ?: return null
        return rv.findViewHolderForAdapterPosition(binding.viewPager.currentItem)
                as? MediaEditorPagerAdapter.PageHolder
    }

    // ===== Tools =====

    private fun activateTool(tool: Tool) {
        // Повторный тап в режиме ROTATE/FLIP — добавляет ещё одно преобразование
        if (currentTool == tool && (tool == Tool.ROTATE || tool == Tool.FLIP)) {
            val holder = currentHolder() ?: return
            if (tool == Tool.ROTATE) applyRotate(holder, 90) else applyFlip(holder)
            return
        }
        if (currentTool == tool) {
            cancelTool()
            return
        }
        if (currentTool != Tool.NONE) cancelTool()
        currentTool = tool
        showEditModeUi(true, tool)

        val holder = currentHolder() ?: run { cancelTool(); return }
        val source = holder.currentBitmap ?: run { cancelTool(); return }
        workingBitmap = source

        when (tool) {
            Tool.CROP -> startCrop(holder, source)
            Tool.ROTATE -> applyRotate(holder, 90)
            Tool.FLIP -> applyFlip(holder)
            Tool.DRAW -> startDraw(holder, source)
            Tool.NONE -> Unit
        }
    }

    private fun showEditModeUi(editing: Boolean, tool: Tool = Tool.NONE) {
        // bottomBar (caption + send) скрываем во время редактирования, чтобы случайно не отправить
        binding.bottomBar.visibility = if (editing) View.GONE else View.VISIBLE
        // toolsBar (crop/rotate/flip/draw) — ВСЕГДА виден, чтобы пользователь мог переключаться между инструментами
        binding.toolsBar.visibility = View.VISIBLE
        binding.confirmFab.visibility = if (editing) View.VISIBLE else View.GONE
        binding.btnUndo.visibility = if (editing && tool == Tool.DRAW) View.VISIBLE else View.GONE
        binding.colorPalette.visibility = if (editing && tool == Tool.DRAW) View.VISIBLE else View.GONE
        binding.brushSlider.visibility = if (editing && tool == Tool.DRAW) View.VISIBLE else View.GONE
        binding.checkboxTouchTarget.visibility = if (editing) View.GONE else View.VISIBLE

        // Подсветка активной кнопки в toolsBar (alpha)
        binding.btnCrop.alpha = if (editing && tool == Tool.CROP) 1f else 0.6f
        binding.btnRotate.alpha = if (editing && tool == Tool.ROTATE) 1f else 0.6f
        binding.btnFlip.alpha = if (editing && tool == Tool.FLIP) 1f else 0.6f
        binding.btnDraw.alpha = if (editing && tool == Tool.DRAW) 1f else 0.6f
        if (!editing) {
            binding.btnCrop.alpha = 1f
            binding.btnRotate.alpha = 1f
            binding.btnFlip.alpha = 1f
            binding.btnDraw.alpha = 1f
        }

        // Блокировка свайпа pager в режиме редактирования
        binding.viewPager.isUserInputEnabled = !editing
    }

    private fun cancelTool() {
        val holder = currentHolder()
        when (currentTool) {
            Tool.CROP -> teardownCrop(holder)
            Tool.DRAW -> teardownDraw(holder)
            else -> Unit
        }
        // Откатываем PhotoView к актуальному bitmap (из кеша или оригинал)
        holder?.let { rebindCurrentBitmap(it) }
        currentTool = Tool.NONE
        workingBitmap = null
        restoredCropTransform = null
        cropTransformRestoreRequired = false
        showEditModeUi(false)
    }

    private fun confirmTool() {
        val holder = currentHolder() ?: run { cancelTool(); return }
        when (currentTool) {
            Tool.CROP -> finishCrop(holder)
            Tool.ROTATE, Tool.FLIP -> {
                val bmp = workingBitmap ?: run { cancelTool(); return }
                saveEditedToCache(bmp, rotated = currentTool == Tool.ROTATE, flipped = currentTool == Tool.FLIP)
                finishToolNonAsync(holder)
            }
            Tool.DRAW -> finishDraw(holder)
            Tool.NONE -> Unit
        }
    }

    private fun finishToolNonAsync(holder: MediaEditorPagerAdapter.PageHolder) {
        currentTool = Tool.NONE
        workingBitmap = null
        restoredCropTransform = null
        cropTransformRestoreRequired = false
        showEditModeUi(false)
        rebindCurrentBitmap(holder)
    }

    // ----- CROP -----
    private fun startCrop(holder: MediaEditorPagerAdapter.PageHolder, src: Bitmap) {
        try {
            // Сохраняем src в tempFile — UCropView требует input URI
            val inFile = File.createTempFile("crop_in_", ".jpg", cacheDir)
            FileOutputStream(inFile).use { src.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            val outFile = File.createTempFile("crop_out_", ".jpg", cacheDir)
            cropInputFile = inFile
            cropOutputFile = outFile

            val uCropView = UCropView(this, null)
            val cropImageView = uCropView.cropImageView
            val overlayView = uCropView.overlayView
            overlayView.setShowCropFrame(true)
            overlayView.setShowCropGrid(true)
            // Freestyle: каждая сторона/угол двигается независимо, без жёстких пропорций
            overlayView.setFreestyleCropMode(OverlayView.FREESTYLE_CROP_MODE_ENABLE)
            cropImageView.targetAspectRatio = CropImageView.SOURCE_IMAGE_ASPECT_RATIO
            val cropToRestore = restoredCropTransform
            if (cropToRestore != null || cropTransformRestoreRequired) {
                cropImageView.setTransformImageListener(object : TransformImageView.TransformImageListener {
                    override fun onLoadComplete() {
                        uCropView.post {
                            overlayView.doOnLayout {
                                val savedTransform = cropToRestore
                                if (savedTransform == null) {
                                    failCropTransformRestore()
                                    return@doOnLayout
                                }
                                overlayView.setTargetAspectRatio(savedTransform.cropAspectRatio)
                                val cropRect = overlayView.cropViewRect
                                val matrix = savedTransform.matrixFor(
                                    floatArrayOf(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom),
                                )
                                if (matrix == null) {
                                    failCropTransformRestore()
                                    return@doOnLayout
                                }
                                cropImageView.cancelAllAnimations()
                                cropImageView.setImageMatrix(Matrix().apply { setValues(matrix) })
                                cropTransformRestoreRequired = false
                            }
                        }
                    }

                    override fun onLoadFailure(exception: Exception) = Unit
                    override fun onRotate(currentAngle: Float) = Unit
                    override fun onScale(currentScale: Float) = Unit
                })
                restoredCropTransform = null
            }
            cropImageView.setImageUri(Uri.fromFile(inFile), Uri.fromFile(outFile))

            // Отступы от краёв — чтобы ручки не были вплотную к рёбрам, где Android ловит back-swipe / recents
            val pad = dp(28)
            holder.cropContainer.setPadding(pad, pad, pad, pad)
            // Доп. защита: explicit system gesture exclusion на всю область UCropView
            uCropView.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t))
                }
            }

            holder.cropContainer.removeAllViews()
            holder.cropContainer.addView(uCropView)
            holder.cropContainer.visibility = View.VISIBLE
            holder.photoView.visibility = View.GONE
            activeUCropView = uCropView
        } catch (e: Exception) {
            Log.e(TAG, "startCrop failed", e)
            cancelTool()
        }
    }

    private fun teardownCrop(holder: MediaEditorPagerAdapter.PageHolder?) {
        if (holder != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activeUCropView?.systemGestureExclusionRects = emptyList()
        }
        holder?.cropContainer?.setPadding(0, 0, 0, 0)
        holder?.cropContainer?.removeAllViews()
        holder?.cropContainer?.visibility = View.GONE
        holder?.photoView?.visibility = View.VISIBLE
        cropInputFile?.delete()
        cropOutputFile?.delete()
        cropInputFile = null
        cropOutputFile = null
        activeUCropView = null
    }

    private fun saveCropTransform(): CropTransformSnapshot? {
        val overlay = activeUCropView?.overlayView ?: return null
        val cropImageView = activeUCropView?.cropImageView ?: return null
        val rect = overlay.cropViewRect
        if (overlay.width <= 0 || overlay.height <= 0 || rect.isEmpty) return null
        val matrix = FloatArray(9)
        cropImageView.imageMatrix.getValues(matrix)
        return CropTransformSnapshot.capture(
            matrix,
            floatArrayOf(rect.left, rect.top, rect.right, rect.bottom),
        )
    }

    private fun failCropTransformRestore() {
        Toast.makeText(this, R.string.media_load_failed, Toast.LENGTH_LONG).show()
        cancelTool()
    }

    private fun finishCrop(holder: MediaEditorPagerAdapter.PageHolder) {
        val cropView = activeUCropView ?: run { cancelTool(); return }
        cropView.cropImageView.cropAndSaveImage(
            Bitmap.CompressFormat.JPEG,
            92,
            object : BitmapCropCallback {
                override fun onBitmapCropped(
                    resultUri: Uri,
                    offsetX: Int,
                    offsetY: Int,
                    imageWidth: Int,
                    imageHeight: Int
                ) {
                    lifecycleScope.launch {
                        val bytes = withContext(Dispatchers.IO) {
                            try {
                                val f = File(resultUri.path ?: return@withContext null)
                                f.readBytes()
                            } catch (e: Exception) { null }
                        } ?: run { cancelTool(); return@launch }
                        val uri = currentUri() ?: run { cancelTool(); return@launch }
                        val prev = MediaEditCache.get(uri)
                        MediaEditCache.put(
                            uri,
                            MediaEditCache.EditedImage(
                                bytes = bytes,
                                wasCropped = true,
                                wasRotated = prev?.wasRotated == true,
                                wasFlipped = prev?.wasFlipped == true,
                                wasDrawn = prev?.wasDrawn == true
                            )
                        )
                        teardownCrop(holder)
                        finishToolNonAsync(holder)
                    }
                }

                override fun onCropFailure(t: Throwable) {
                    Log.e(TAG, "crop failed", t)
                    cancelTool()
                }
            }
        )
    }

    // ----- ROTATE / FLIP -----
    private fun applyRotate(holder: MediaEditorPagerAdapter.PageHolder, degrees: Int) {
        val src = workingBitmap ?: return
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        workingBitmap = out
        holder.photoView.setImageBitmap(out)
    }

    private fun applyFlip(holder: MediaEditorPagerAdapter.PageHolder) {
        val src = workingBitmap ?: return
        val matrix = Matrix().apply { preScale(-1f, 1f) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        workingBitmap = out
        holder.photoView.setImageBitmap(out)
    }

    // ----- DRAW -----
    private fun startDraw(holder: MediaEditorPagerAdapter.PageHolder, src: Bitmap) {
        // DrawingOverlayView сам рисует bitmap (с pinch-zoom/pan) — PhotoView под ней нужно скрыть
        holder.drawingOverlay.setSourceBitmap(src)
        holder.drawingOverlay.brushColor = binding.colorPalette.selectedColor()
        holder.drawingOverlay.brushWidthPx = binding.brushSlider.currentWidthPx()
        holder.drawingOverlay.visibility = View.VISIBLE
        holder.photoView.visibility = View.GONE

        binding.colorPalette.onColorSelected = { c ->
            holder.drawingOverlay.brushColor = c
            binding.brushSlider.brushColor = c
        }
        binding.brushSlider.onWidthChanged = { w ->
            holder.drawingOverlay.brushWidthPx = w
        }
        binding.brushSlider.brushColor = binding.colorPalette.selectedColor()
    }

    private fun teardownDraw(holder: MediaEditorPagerAdapter.PageHolder?) {
        holder?.drawingOverlay?.visibility = View.GONE
        holder?.drawingOverlay?.clearAll()
        holder?.drawingOverlay?.setSourceBitmap(null)
        holder?.photoView?.visibility = View.VISIBLE
        binding.colorPalette.onColorSelected = null
        binding.brushSlider.onWidthChanged = null
    }

    private fun onUndo() {
        if (currentTool != Tool.DRAW) return
        currentHolder()?.drawingOverlay?.undo()
    }

    private fun finishDraw(holder: MediaEditorPagerAdapter.PageHolder) {
        val result = holder.drawingOverlay.renderResultBitmap() ?: workingBitmap
        if (result == null) { cancelTool(); return }
        if (!holder.drawingOverlay.hasDrawings()) {
            // Ничего не рисовали — просто закрываем
            teardownDraw(holder)
            finishToolNonAsync(holder)
            return
        }
        saveEditedToCache(result, drawn = true)
        teardownDraw(holder)
        finishToolNonAsync(holder)
    }

    // ===== Helpers =====

    private fun saveEditedToCache(
        bmp: Bitmap,
        cropped: Boolean = false,
        rotated: Boolean = false,
        flipped: Boolean = false,
        drawn: Boolean = false
    ) {
        val uri = currentUri() ?: return
        val baos = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, baos)
        val prev = MediaEditCache.get(uri)
        MediaEditCache.put(
            uri,
            MediaEditCache.EditedImage(
                bytes = baos.toByteArray(),
                wasCropped = cropped || prev?.wasCropped == true,
                wasRotated = rotated || prev?.wasRotated == true,
                wasFlipped = flipped || prev?.wasFlipped == true,
                wasDrawn = drawn || prev?.wasDrawn == true
            )
        )
    }

    private fun rebindCurrentBitmap(holder: MediaEditorPagerAdapter.PageHolder) {
        val uri = currentUri() ?: return
        val edited = MediaEditCache.get(uri)?.bytes
        if (edited != null) {
            val bmp = BitmapFactory.decodeByteArray(edited, 0, edited.size)
            holder.currentBitmap = bmp
            holder.photoView.setImageBitmap(bmp)
        } else {
            holder.currentBitmap?.let { holder.photoView.setImageBitmap(it) }
        }
    }

    private fun resetTool() {
        if (currentTool != Tool.NONE) cancelTool()
    }

    private suspend fun loadBitmapDownsampled(uri: Uri, maxDim: Int = 2048): Bitmap? =
        withContext(Dispatchers.IO) {
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
                val w = opts.outWidth
                val h = opts.outHeight
                if (w <= 0 || h <= 0) return@withContext null
                var sample = 1
                while (w / sample > maxDim || h / sample > maxDim) sample *= 2
                val opts2 = BitmapFactory.Options().apply { inSampleSize = sample }
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts2)
                }
            } catch (e: Exception) {
                Log.e(TAG, "loadBitmap failed", e)
                null
            }
        }

    private fun finishWithResult(send: Boolean) {
        editorCheckpointFile?.delete()
        editorCheckpointFile = null
        val data = Intent().apply {
            putParcelableArrayListExtra(EXTRA_RESULT_URIS, ArrayList(selectedUris))
            putExtra(EXTRA_RESULT_CAPTION, binding.captionEditText.text.toString())
            putExtra(EXTRA_RESULT_SEND, send)
        }
        setResult(RESULT_OK, data)
        finish()
    }

    override fun onDestroy() {
        DeferredCreateTeardown.run(
            isDeferredCreate = { AppLockGate.isDeferredCreate(this) },
            superOnDestroy = { super.onDestroy() },
            cleanup = {
                adapter.cancelAll()
                cropInputFile?.delete()
                cropOutputFile?.delete()
                if (isFinishing) editorCheckpointFile?.delete()
            },
        )
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
