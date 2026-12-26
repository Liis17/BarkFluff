package com.barkfluff.client

import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.databinding.MessageGesturesSettingsBinding
import com.barkfluff.client.security.AppLockGate
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class MessageGesturesActivity : AppCompatActivity() {
    private lateinit var binding: MessageGesturesSettingsBinding
    private lateinit var settings: MessageGestures

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = MessageGesturesSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        settings = MessageGestures.load(this)
        render()
    }

    private fun update(value: MessageGestures) {
        settings = value
        settings.save(this)
        render()
    }

    private fun render() {
        val swipe = settings.swipe
        val size = (48 * resources.displayMetrics.density).toInt()
        binding.swipeActions.removeAllViews()
        (swipe + (MessageGesture.entries - swipe)).forEachIndexed { index, action ->
            val row = LinearLayout(this)
            val label = getString(action.label)
            row.addView(MaterialCheckBox(this).apply {
                text = label
                isChecked = action in swipe
                minHeight = size
                setOnCheckedChangeListener { _, checked ->
                    update(settings.copy(swipe = if (checked) swipe + action else swipe - action))
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            fun arrow(offset: Int, icon: Int, description: Int) {
                row.addView(ImageButton(this).apply {
                    setImageResource(icon)
                    imageTintList = getColorStateList(R.color.profile_settings_on_surface)
                    setBackgroundResource(android.R.color.transparent)
                    contentDescription = getString(description, label)
                    if (index !in swipe.indices || index + offset !in swipe.indices) visibility = View.INVISIBLE
                    setOnClickListener {
                        val reordered = swipe.toMutableList()
                        reordered.add(index + offset, reordered.removeAt(index))
                        update(settings.copy(swipe = reordered))
                    }
                }, size, size)
            }
            arrow(-1, R.drawable.icon_chevron_up, R.string.message_gestures_up)
            arrow(1, R.drawable.icon_chevron_down, R.string.message_gestures_down)
            binding.swipeActions.addView(row)
        }
        bindDoubleTap(false)
        bindDoubleTap(true)
    }

    private fun bindDoubleTap(own: Boolean) {
        val button = if (own) binding.own else binding.incoming
        val title = getString(if (own) R.string.message_gestures_own else R.string.message_gestures_incoming)
        val selected = if (own) settings.own else settings.incoming
        val options = listOf(null) + MessageGesture.entries.filter { own || it != MessageGesture.EDIT }
        val labels = options.map { getString(it?.label ?: R.string.message_gestures_off) }.toTypedArray()
        val index = options.indexOf(selected).coerceAtLeast(0)
        button.text = getString(R.string.message_gestures_assignment, title, labels[index])
        button.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setSingleChoiceItems(labels, index) { dialog, i ->
                    val action = options[i]
                    update(if (own) settings.copy(own = action) else settings.copy(incoming = action))
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }
}
