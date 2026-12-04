package com.barkfluff.client.dialog

import android.app.Dialog
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.adapter.ForwardChatPickerAdapter
import com.barkfluff.client.databinding.BottomSheetForwardChatsBinding
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.barkfluff.client.utils.configureImeInsets
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Модалка для пересылки сообщений в один или несколько чатов.
 * Принимает ID исходных сообщений и отправляет их одним сообщением в каждый выбранный чат.
 */
@AndroidEntryPoint
class ForwardChatPickerBottomSheet : BottomSheetDialogFragment() {

    companion object {
        private const val TAG = "ForwardPicker"
        private const val ARG_MESSAGE_IDS = "messageIds"
        private const val STATE_SELECTED_CHAT_IDS = "selected_chat_ids"
        private const val STATE_COMMENT = "forward_comment"
        private const val STATE_LIST_POSITION = "forward_list_position"
        private const val STATE_LIST_OFFSET = "forward_list_offset"

        fun newInstance(messageId: Long): ForwardChatPickerBottomSheet = newInstance(longArrayOf(messageId))

        fun newInstance(messageIds: LongArray): ForwardChatPickerBottomSheet {
            return ForwardChatPickerBottomSheet().apply {
                arguments = Bundle().apply {
                    putLongArray(ARG_MESSAGE_IDS, messageIds)
                }
            }
        }
    }

    private var _binding: BottomSheetForwardChatsBinding? = null
    private val binding get() = _binding!!

    @javax.inject.Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private val forwardViewModel: ForwardMessagesViewModel by viewModels()
    private lateinit var adapter: ForwardChatPickerAdapter
    private var messageIds: LongArray = longArrayOf()
    private var restoredSelection: List<String> = emptyList()
    private var restoredListPosition = RecyclerView.NO_POSITION
    private var restoredListOffset = 0

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.configureImeInsets()
        dialog.setOnShowListener {
            dialog.configureImeInsets()
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                BottomSheetBehavior.from(it).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetForwardChatsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.applyImeInsetsToBottomPadding()

        messageIds = arguments?.getLongArray(ARG_MESSAGE_IDS) ?: longArrayOf()
        if (messageIds.isEmpty()) {
            dismissAllowingStateLoss()
            return
        }
        restoredSelection = savedInstanceState?.getStringArrayList(STATE_SELECTED_CHAT_IDS).orEmpty()
        restoredListPosition = savedInstanceState?.getInt(STATE_LIST_POSITION, RecyclerView.NO_POSITION)
            ?: RecyclerView.NO_POSITION
        restoredListOffset = savedInstanceState?.getInt(STATE_LIST_OFFSET) ?: 0
        binding.commentEditText.setText(savedInstanceState?.getString(STATE_COMMENT).orEmpty())

        adapter = ForwardChatPickerAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onSelectionChanged = { count ->
                binding.sendButton.isEnabled = count > 0
                binding.sendButton.text = if (count > 0) {
                    getString(R.string.forward_button_count, count)
                } else {
                    getString(R.string.forward_button)
                }
            }
        )

        binding.chatsRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@ForwardChatPickerBottomSheet.adapter
        }

        binding.sendButton.setOnClickListener {
            performForward()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                forwardViewModel.state.collect { state ->
                    when (state) {
                        ForwardMessagesState.Ready -> Unit
                        ForwardMessagesState.Sending -> {
                            binding.sendButton.isEnabled = false
                            binding.chatsRecyclerView.isEnabled = false
                            binding.sendButton.text = getString(R.string.forward_loading)
                        }
                        ForwardMessagesState.Interrupted -> if (forwardViewModel.claimInterruptedNotice()) {
                            Toast.makeText(requireContext(), R.string.forward_interrupted, Toast.LENGTH_LONG).show()
                            dismissAllowingStateLoss()
                        }
                        is ForwardMessagesState.Completed -> if (forwardViewModel.claimCompletion()) {
                            showForwardResult(state.successCount, state.failCount)
                            dismissAllowingStateLoss()
                        }
                    }
                }
            }
        }

        loadChats()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::adapter.isInitialized) {
            outState.putStringArrayList(STATE_SELECTED_CHAT_IDS, ArrayList(adapter.getSelectedIds()))
            val layoutManager = binding.chatsRecyclerView.layoutManager as? LinearLayoutManager
            val position = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
            outState.putInt(STATE_LIST_POSITION, position)
            outState.putInt(
                STATE_LIST_OFFSET,
                if (position != RecyclerView.NO_POSITION) layoutManager?.findViewByPosition(position)?.top ?: 0 else 0,
            )
        }
        outState.putString(STATE_COMMENT, _binding?.commentEditText?.text?.toString().orEmpty())
        super.onSaveInstanceState(outState)
    }

    private fun loadChats() {
        binding.loadingProgress.visibility = View.VISIBLE
        binding.chatsRecyclerView.visibility = View.GONE
        lifecycleScope.launch {
            val result = chatDirectoryGateway.chats()
            binding.loadingProgress.visibility = View.GONE
            binding.chatsRecyclerView.visibility = View.VISIBLE
            if (result.isSuccess) {
                val chats = result.getOrNull()?.chats.orEmpty()
                adapter.submitList(chats) {
                    adapter.restoreSelectedIds(restoredSelection)
                    restoredSelection = emptyList()
                    if (restoredListPosition != RecyclerView.NO_POSITION) {
                        (binding.chatsRecyclerView.layoutManager as? LinearLayoutManager)
                            ?.scrollToPositionWithOffset(restoredListPosition, restoredListOffset)
                        restoredListPosition = RecyclerView.NO_POSITION
                    }
                }
            } else {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.settings_error_detail, result.exceptionOrNull()?.message.orEmpty()),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun performForward() {
        val selected = adapter.getSelectedIds()
        if (selected.isEmpty()) return

        val comment = binding.commentEditText.text?.toString()?.trim().orEmpty()
        forwardViewModel.forward(selected, messageIds.toList(), comment)
    }

    private fun showForwardResult(successCount: Int, failCount: Int) {
        val msg = when {
            failCount == 0 -> getString(
                R.string.forward_success,
                resources.getQuantityString(R.plurals.forward_chat_count, successCount, successCount),
            )
            successCount == 0 -> getString(R.string.forward_failed)
            else -> getString(R.string.forward_partial, successCount, failCount)
        }
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        if (failCount > 0) Log.w(TAG, "Some forwards failed: success=$successCount, failed=$failCount")
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
