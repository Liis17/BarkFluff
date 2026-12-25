package com.barkfluff.client.chat

import android.content.res.ColorStateList
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import androidx.appcompat.app.AppCompatActivity
import androidx.core.util.Pair
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ViewChatSearchBottomBinding
import com.barkfluff.client.databinding.ViewChatSearchTopBinding
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.search.MessageSearchUiState
import com.barkfluff.client.search.MessageSearchViewModel
import com.barkfluff.client.search.SearchPhase
import com.google.android.material.color.MaterialColors
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Поле, фильтры, счётчик и переходы поиска внутри открытого чата. Лентой и композером управляет экран. */
class InChatSearchController(
    private val activity: AppCompatActivity,
    private val top: ViewChatSearchTopBinding,
    private val bottom: ViewChatSearchBottomBinding,
    private val search: MessageSearchViewModel,
    private val loadAuthors: suspend () -> List<MessageSearchAuthor>,
    onClose: () -> Unit,
) {
    private var authorJob: Job? = null

    init {
        top.chatSearchClose.setOnClickListener { onClose() }
        top.chatSearchClear.setOnClickListener { top.chatSearchInput.text?.clear() }
        top.chatSearchInput.doAfterTextChanged { text ->
            if (search.uiState.value.chatId.isNotEmpty()) search.onQueryChanged(text?.toString().orEmpty())
        }
        top.chatSearchInput.setOnEditorActionListener { view, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            WindowInsetsControllerCompat(activity.window, view).hide(WindowInsetsCompat.Type.ime())
            true
        }
        bottom.chatSearchOlder.setOnClickListener { search.selectOlder() }
        bottom.chatSearchNewer.setOnClickListener { search.selectNewer() }
        bottom.chatSearchDate.setOnClickListener { showDates() }
        bottom.chatSearchAuthor.setOnClickListener { showAuthors() }
        // Диалог дат переживает поворот, а его обработчики нет.
        @Suppress("UNCHECKED_CAST")
        (activity.supportFragmentManager.findFragmentByTag(DATES_TAG) as? MaterialDatePicker<Pair<Long, Long>>)
            ?.let(::bindDates)
    }

    fun focusInput() {
        top.chatSearchInput.requestFocus()
        WindowInsetsControllerCompat(activity.window, top.chatSearchInput).show(WindowInsetsCompat.Type.ime())
    }

    fun render(state: MessageSearchUiState, isGroupChat: Boolean) {
        if (top.chatSearchInput.text?.toString() != state.query) {
            top.chatSearchInput.setText(state.query)
            top.chatSearchInput.setSelection(top.chatSearchInput.text?.length ?: 0)
        }
        top.chatSearchClear.visibility = if (state.query.isEmpty()) View.INVISIBLE else View.VISIBLE
        bottom.chatSearchAuthor.visibility = if (isGroupChat) View.VISIBLE else View.GONE
        bottom.chatSearchDate.renderFilter(state.filters.fromEpochDay != null || state.filters.throughEpochDay != null)
        bottom.chatSearchAuthor.renderFilter(state.filters.author != null)
        bottom.chatSearchOlder.renderEnabled(state.canSelectOlder)
        bottom.chatSearchNewer.renderEnabled(state.canSelectNewer)
        renderCounter(state)
    }

    private fun renderCounter(state: MessageSearchUiState) {
        val counter = bottom.chatSearchCounter
        val canRetryPage = state.moreFailed && state.selectedIndex == state.hits.lastIndex
        val canRetry = state.phase == SearchPhase.Error || canRetryPage
        val text = when {
            canRetry -> activity.getString(R.string.search_retry)
            state.phase == SearchPhase.Loading -> activity.getString(R.string.loading)
            state.phase == SearchPhase.Empty -> activity.getString(
                if (state.isLocalScope) R.string.chat_search_nothing_found_saved else R.string.search_nothing_found
            )
            state.selectedIndex >= 0 -> activity.getString(
                if (state.isLocalScope) R.string.chat_search_count_saved else R.string.chat_search_count,
                state.selectedIndex + 1,
                state.matchCount,
            )
            else -> ""
        }
        if (counter.text.toString() != text) counter.text = text
        counter.setOnClickListener(if (canRetry) View.OnClickListener {
            if (canRetryPage) search.selectOlder() else search.retry()
        } else null)
        counter.isClickable = canRetry
    }

    private fun ImageButton.renderFilter(isActive: Boolean) {
        isSelected = isActive
        imageTintList = ColorStateList.valueOf(MaterialColors.getColor(this,
            if (isActive) androidx.appcompat.R.attr.colorPrimary
            else com.google.android.material.R.attr.colorOnSurfaceVariant))
    }

    private fun ImageButton.renderEnabled(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.38f
    }

    private fun showAuthors() {
        if (authorJob?.isActive == true) return
        authorJob = activity.lifecycleScope.launch {
            val selected = search.uiState.value.filters.author
            val authors = (loadAuthors() + listOfNotNull(selected) + search.uiState.value.hits.map { it.author })
                .distinctBy { it.key }
            if (search.uiState.value.chatId.isEmpty() || activity.isFinishing) return@launch
            val labels = listOf(activity.getString(R.string.search_author_any)) +
                authors.map { it.name.ifBlank { activity.getString(R.string.search_unknown_author) } }
            val checked = if (selected == null) 0 else authors.indexOfFirst { it.key == selected.key } + 1
            MaterialAlertDialogBuilder(activity).setTitle(R.string.search_filter_author)
                .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, index ->
                    dialog.dismiss()
                    search.setAuthor(if (index == 0) null else authors[index - 1])
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    private fun showDates() {
        val fragments = activity.supportFragmentManager
        if (fragments.isStateSaved || fragments.findFragmentByTag(DATES_TAG) != null) return
        val filters = search.uiState.value.filters
        val picker = MaterialDatePicker.Builder.dateRangePicker().setTitleText(R.string.search_filter_date)
            .setSelection(Pair(filters.fromEpochDay?.times(DAY_MS), filters.throughEpochDay?.times(DAY_MS)))
            .setNegativeButtonText(R.string.search_reset_filters).build()
        bindDates(picker)
        picker.show(fragments, DATES_TAG)
    }

    private fun bindDates(picker: MaterialDatePicker<Pair<Long, Long>>) {
        picker.addOnPositiveButtonClickListener { range ->
            search.setDates(range.first?.div(DAY_MS), range.second?.div(DAY_MS))
        }
        picker.addOnNegativeButtonClickListener { search.setDates(null, null) }
    }

    private companion object {
        const val DATES_TAG = "chat_search_dates"
        const val DAY_MS = 86_400_000L
    }
}
