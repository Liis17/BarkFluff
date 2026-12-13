package com.barkfluff.client

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Bundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import coil.load
import com.barkfluff.client.data.ChatBackgroundCrop
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityChatBackgroundEditorBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Настройка кадрирования картинки фона: экран выглядит как переписка с заглушками, пальцами
 * фон двигается и масштабируется. «Сохранить» пишет кадрирование локально в [GlobalParam]
 * по fileId, «назад» ничего не меняет.
 */
@AndroidEntryPoint
class ChatBackgroundEditorActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_FILE_ID = "file_id"

        fun intent(context: Context, fileId: String): Intent =
            Intent(context, ChatBackgroundEditorActivity::class.java).putExtra(EXTRA_FILE_ID, fileId)
    }

    @Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var binding: ActivityChatBackgroundEditorBinding
    private lateinit var globalParam: GlobalParam
    private lateinit var fileId: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileId = intent.getStringExtra(EXTRA_FILE_ID).orEmpty()
        if (fileId.isBlank()) {
            finish()
            return
        }
        binding = ActivityChatBackgroundEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        globalParam = GlobalParam(this)

        setupInsets()
        setupChrome()
        binding.backgroundImage.crop = globalParam.chatBackgroundCrop(fileId)
        loadBackground()
        setupGestures()

        binding.btnBack.setOnClickListener { finish() }
        binding.saveButton.setOnClickListener {
            globalParam.setChatBackgroundCrop(fileId, binding.backgroundImage.crop)
            setResult(RESULT_OK)
            finish()
        }
    }

    /** Фон на весь экран, как в чате: шапка ниже статус-бара, кнопка выше навигации. */
    private fun setupInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val headerTop = binding.headerBar.paddingTop
        val saveMargin = (binding.saveButton.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.headerBar.updatePadding(top = headerTop + bars.top)
            binding.saveButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = saveMargin + bars.bottom
                leftMargin = saveMargin + bars.left
                rightMargin = saveMargin + bars.right
            }
            binding.messagesColumn.updatePadding(
                bottom = binding.saveButton.layoutParams.height + saveMargin * 2 + bars.bottom,
            )
            insets
        }
    }

    /** Шапка, пузыри и затемнение в тех же цветах и формах, что в переписке. */
    private fun setupChrome() {
        val surface = MaterialColors.getColor(binding.headerBar, com.google.android.material.R.attr.colorSurfaceContainer)
        binding.headerBar.setBackgroundColor(
            Color.argb((255 * 0.9f).toInt(), Color.red(surface), Color.green(surface), Color.blue(surface)),
        )
        binding.avatarPlaceholder.text = getString(R.string.background_editor_contact_name).take(1)

        val radius = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, globalParam.chatMessageCornerRadius.toFloat(), resources.displayMetrics,
        )
        listOf(binding.bubble1, binding.bubble2, binding.bubble3, binding.bubble4, binding.bubble5)
            .forEach { bubble: MaterialCardView -> bubble.radius = radius }

        val dim = globalParam.chatBackgroundDim
        if (dim > 0) {
            val value = TypedValue()
            theme.resolveAttribute(android.R.attr.colorBackground, value, true)
            val alpha = (dim / 100f * 255).toInt().coerceIn(0, 255)
            binding.dimOverlay.setBackgroundColor(
                Color.argb(alpha, Color.red(value.data), Color.green(value.data), Color.blue(value.data)),
            )
            binding.dimOverlay.visibility = View.VISIBLE
        }
    }

    private fun loadBackground() {
        lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) { FileCache.getFile(fileId) }
            val source: Any = if (cached != null && cached.exists()) cached
            else fileMediaGateway.downloadUrl(fileId).getOrNull() ?: return@launch
            binding.backgroundImage.load(source, AvatarLoader.getImageLoader(this@ChatBackgroundEditorActivity)) {
                crossfade(true)
            }
            // Как в ChatActivity: размытие фона той же силы.
            if (globalParam.chatBackgroundBlur) {
                binding.backgroundImage.setRenderEffect(RenderEffect.createBlurEffect(20f, 20f, Shader.TileMode.CLAMP))
            }
        }
    }

    /** Один палец двигает фон, два — двигают и масштабируют относительно центра. */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val image = binding.backgroundImage
        fun updateCrop(transform: (ChatBackgroundCrop, Float, Float, Float, Float) -> ChatBackgroundCrop) {
            val drawable = image.drawable ?: return
            val imageW = drawable.intrinsicWidth.toFloat()
            val imageH = drawable.intrinsicHeight.toFloat()
            if (imageW <= 0f || imageH <= 0f) return
            image.crop = transform(image.crop, image.width.toFloat(), image.height.toFloat(), imageW, imageH)
        }
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                updateCrop { crop, vw, vh, iw, ih ->
                    crop.copy(scale = crop.scale * detector.scaleFactor).clampedFor(vw, vh, iw, ih)
                }
                return true
            }
        })
        var lastX = 0f
        var lastY = 0f
        fun focal(event: MotionEvent): Pair<Float, Float> {
            val skip = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
            var sumX = 0f
            var sumY = 0f
            var count = 0
            for (i in 0 until event.pointerCount) {
                if (i == skip) continue
                sumX += event.getX(i)
                sumY += event.getY(i)
                count++
            }
            return if (count == 0) lastX to lastY else sumX / count to sumY / count
        }
        binding.gestureLayer.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            val (x, y) = focal(event)
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                val dx = x - lastX
                val dy = y - lastY
                updateCrop { crop, vw, vh, iw, ih -> crop.panned(dx, dy, vw, vh, iw, ih) }
            }
            lastX = x
            lastY = y
            true
        }
    }
}
