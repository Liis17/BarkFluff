package com.barkfluff.client.stickers

import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import com.barkfluff.client.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Диалог «Добавить по ссылке»: принимает ссылку /addstickers/<имя> или короткое имя набора. */
object StickerLinkDialog {

    /** [onShortName] получает короткое имя набора; некорректный ввод показывает сообщение о ненайденном наборе. */
    fun show(context: Context, onShortName: (String) -> Unit) {
        val padding = (20 * context.resources.displayMetrics.density).toInt()
        val input = EditText(context).apply {
            hint = context.getString(R.string.sticker_link_hint)
            setSingleLine()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val content = FrameLayout(context).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.sticker_add_by_link)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.sticker_open_pack) { _, _ ->
                val shortName = StickerLink.parseShortName(input.text.toString())
                if (shortName == null) {
                    Toast.makeText(context, R.string.sticker_pack_not_found, Toast.LENGTH_SHORT).show()
                } else {
                    onShortName(shortName)
                }
            }
            .show()
    }
}
