package com.barkfluff.client.stickers

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import barkfluff.files.FilesApiOuterClass.GetStickerPackResponse
import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.R
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.DialogStickerPackBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.StickerGateway
import com.barkfluff.client.domain.model.StickerPackErrorException
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.view.M3ContextMenu
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Окно набора стикеров: обложка, описание, сетка стикеров, добавление/удаление набора и ссылка.
 * Открывается по клику на стикер в чате, из вкладки панели или по ссылке /addstickers/<имя>.
 * Результаты уходят в host: отправленный стикер — через [RESULT_KEY], изменение списка наборов — через [PACKS_CHANGED_KEY].
 */
@AndroidEntryPoint
class StickerPackSheet : BottomSheetDialogFragment() {

    @Inject lateinit var stickerGateway: StickerGateway
    @Inject lateinit var fileMediaGateway: FileMediaGateway

    enum class Source { ID, FILE, SHORT_NAME }

    private var _binding: DialogStickerPackBinding? = null
    private val binding get() = _binding!!

    private val source: Source by lazy { Source.valueOf(requireArguments().getString(ARG_SOURCE)!!) }
    private val value: String by lazy { requireArguments().getString(ARG_VALUE)!! }
    private val allowSend: Boolean by lazy { requireArguments().getBoolean(ARG_ALLOW_SEND) }

    private var response: GetStickerPackResponse? = null
    private var packAdded = false
    private var stickerAdapter: StickerGridAdapter? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogStickerPackBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            maxHeight = (resources.displayMetrics.heightPixels * 0.85f).toInt()
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val adapter = StickerGridAdapter(
            loadImage = { imageView, sticker -> loadStickerImage(imageView, sticker.fileId) },
            onClick = if (allowSend) ::sendSticker else null,
        )
        stickerAdapter = adapter
        binding.stickerPackGrid.apply {
            layoutManager = GridLayoutManager(requireContext(), 4)
            this.adapter = adapter
        }

        binding.stickerPackClose.setOnClickListener { dismiss() }
        M3ContextMenu.bindOverflow(binding.stickerPackMore, ::showMenu)
        binding.stickerPackAddButton.setOnClickListener { if (packAdded) dismiss() else addPack() }
        binding.stickerPackRetryButton.setOnClickListener { load() }

        load()
    }

    override fun onDestroyView() {
        binding.stickerPackGrid.adapter = null
        stickerAdapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun load() {
        showStatus(loading = true, messageRes = null)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = when (source) {
                Source.ID -> stickerGateway.packById(value)
                Source.FILE -> stickerGateway.packByFile(value)
                Source.SHORT_NAME -> stickerGateway.packByShortName(value)
            }
            if (_binding == null) return@launch
            result
                .onSuccess { bind(it) }
                .onFailure { error ->
                    val notFound = (error as? StickerPackErrorException)?.isNotFound == true
                    showStatus(
                        loading = false,
                        messageRes = if (notFound) R.string.sticker_pack_not_found else R.string.stickers_load_failed,
                        retry = !notFound,
                    )
                }
        }
    }

    private fun bind(data: GetStickerPackResponse) {
        response = data
        packAdded = data.isAdded
        val pack = data.pack
        val stickers = data.stickersList

        binding.stickerPackName.text = pack.name
        val count = resources.getQuantityString(R.plurals.sticker_count, stickers.size, stickers.size)
        binding.stickerPackDesc.text = listOf(count, pack.description)
            .filter { it.isNotBlank() }
            .joinToString(" · ")

        val cover = stickers.firstOrNull { it.id == pack.coverStickerId } ?: stickers.firstOrNull()
        if (cover != null && cover.fileId.isNotBlank()) {
            loadStickerImage(binding.stickerPackCover, cover.fileId)
        }

        if (stickers.isEmpty()) {
            showStatus(loading = false, messageRes = R.string.sticker_pack_empty)
        } else {
            showStatus(loading = false, messageRes = null)
            stickerAdapter?.submitList(stickers)
        }
        updateActions()
    }

    private fun showStatus(loading: Boolean, messageRes: Int?, retry: Boolean = false) {
        binding.stickerPackLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.stickerPackStatus.visibility = if (messageRes == null) View.GONE else View.VISIBLE
        messageRes?.let { binding.stickerPackStatus.setText(it) }
        binding.stickerPackRetryButton.visibility = if (retry) View.VISIBLE else View.GONE
        // Без статуса сетка видима: после ошибки повтор должен вернуть её.
        binding.stickerPackGrid.visibility = if (messageRes == null) View.VISIBLE else View.GONE
    }

    private fun updateActions() {
        val data = response ?: return
        binding.stickerPackAddButton.visibility = View.VISIBLE
        binding.stickerPackAddButton.setText(if (packAdded) R.string.btn_done else R.string.sticker_add_pack)
        binding.stickerPackAddButton.isEnabled = true
        binding.stickerPackMore.visibility = if (packAdded || shareLink(data) != null) View.VISIBLE else View.GONE
    }

    private fun showMenu(anchor: View): M3ContextMenu? {
        val data = response ?: return null
        val link = shareLink(data)
        return M3ContextMenu.show(
            anchor = anchor,
            items = buildList {
                if (link != null) add(M3ContextMenu.Item(MENU_COPY_LINK, getString(R.string.sticker_copy_link), R.drawable.icon_link))
                if (packAdded) add(M3ContextMenu.Item(MENU_REMOVE, getString(R.string.sticker_remove_pack), R.drawable.icon_delete, danger = true))
            },
            alignEnd = true,
            onItemSelected = { item ->
                when (item.id) {
                    MENU_COPY_LINK -> copyLink(link)
                    MENU_REMOVE -> removePack()
                }
            },
        )
    }

    /** Ссылка на набор по адресу ноды: https://<хост ноды>/addstickers/<short_name>. */
    private fun shareLink(data: GetStickerPackResponse): String? {
        val shortName = data.pack.shortName.takeIf { it.isNotBlank() } ?: return null
        val origin = nodeOrigin() ?: return null
        return "$origin/addstickers/$shortName"
    }

    private fun nodeOrigin(): String? {
        val identity = Uri.parse(GlobalParam(requireContext()).socketIdentity)
        val scheme = identity.scheme ?: return null
        val authority = identity.authority?.takeIf { it.isNotBlank() } ?: return null
        return "$scheme://$authority"
    }

    private fun copyLink(link: String?) {
        if (link == null) return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(null, link))
        Toast.makeText(requireContext(), R.string.sticker_link_copied, Toast.LENGTH_SHORT).show()
    }

    private fun addPack() {
        val packId = response?.pack?.id ?: return
        binding.stickerPackAddButton.isEnabled = false
        changePack(packId, add = true)
    }

    private fun removePack() {
        val packId = response?.pack?.id ?: return
        changePack(packId, add = false)
    }

    /**
     * Запрос идёт в scope активности: закрытие окна во время запроса не отменяет его, и список наборов
     * в чате всё равно обновляется. Поэтому сообщения идут через активность, а вид обновляется только если он жив.
     */
    private fun changePack(packId: String, add: Boolean) {
        val activity = requireActivity()
        val fragmentManager = parentFragmentManager
        activity.lifecycleScope.launch {
            val result = if (add) stickerGateway.addPack(packId) else stickerGateway.removePack(packId)
            result
                .onSuccess {
                    packAdded = add
                    fragmentManager.setFragmentResult(PACKS_CHANGED_KEY, bundleOf())
                    val messageRes = if (add) R.string.sticker_pack_added else R.string.sticker_pack_removed
                    Toast.makeText(activity, messageRes, Toast.LENGTH_SHORT).show()
                }
                .onFailure { error ->
                    val limitReached = (error as? StickerPackErrorException)?.isLimitExceeded == true
                    val messageRes = if (limitReached) R.string.sticker_pack_limit_exceeded else R.string.sticker_pack_action_failed
                    Toast.makeText(activity, messageRes, Toast.LENGTH_SHORT).show()
                }
            if (_binding != null) updateActions()
        }
    }

    private fun sendSticker(sticker: StickerInfo) {
        parentFragmentManager.setFragmentResult(
            RESULT_KEY,
            bundleOf(RESULT_STICKER to sticker.toByteArray()),
        )
        dismiss()
    }

    private fun loadStickerImage(imageView: ImageView, fileId: String) {
        ImageLoadHelper.loadByFileId(
            imageView = imageView,
            fileId = fileId,
            getUrlCallback = { fileMediaGateway.downloadUrl(fileId).getOrNull() },
        )
    }

    companion object {
        const val TAG = "sticker_pack_sheet"
        const val RESULT_KEY = "sticker_pack_sheet_result"
        const val RESULT_STICKER = "sticker"
        const val PACKS_CHANGED_KEY = "sticker_pack_sheet_packs_changed"

        private const val ARG_SOURCE = "source"
        private const val ARG_VALUE = "value"
        private const val ARG_ALLOW_SEND = "allow_send"
        private const val MENU_COPY_LINK = 1
        private const val MENU_REMOVE = 2

        /** [allowSend] — в чате стикер отправляется в текущий диалог; из deep link отправка недоступна. */
        fun newInstance(source: Source, value: String, allowSend: Boolean): StickerPackSheet =
            StickerPackSheet().apply {
                arguments = bundleOf(ARG_SOURCE to source.name, ARG_VALUE to value, ARG_ALLOW_SEND to allowSend)
            }
    }
}

private class StickerGridAdapter(
    private val loadImage: (ImageView, StickerInfo) -> Unit,
    private val onClick: ((StickerInfo) -> Unit)?,
) : ListAdapter<StickerInfo, StickerGridAdapter.Holder>(object : DiffUtil.ItemCallback<StickerInfo>() {
    override fun areItemsTheSame(oldItem: StickerInfo, newItem: StickerInfo) = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: StickerInfo, newItem: StickerInfo) = oldItem == newItem
}) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_sticker, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val sticker = getItem(position)
        loadImage(holder.image, sticker)
        holder.itemView.isClickable = onClick != null
        holder.itemView.setOnClickListener(onClick?.let { click -> View.OnClickListener { click(sticker) } })
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val image: ImageView = itemView.findViewById(R.id.stickerImageView)
    }
}
