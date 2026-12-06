package com.barkfluff.client.adapter

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.chatlist.bindFolderIcon
import com.barkfluff.client.data.FolderTabStyle
import com.google.android.material.color.MaterialColors

/**
 * Вкладки папок в выбранном стиле: подчёркивание, иконка над названием, только иконки, плитки.
 * Все стили используют один layout; размеры и видимость частей задаёт [FolderTabStyle].
 */
class FolderTabsAdapter(
    private val onSelect: (folderId: String?) -> Unit
) : RecyclerView.Adapter<FolderTabsAdapter.VH>() {

    data class Item(
        val id: String?,
        val iconKey: String,
        val icon: String,
        val name: String,
        val unreadCount: Int
    )

    private val items = mutableListOf<Item>()
    private var style: FolderTabStyle = FolderTabStyle.DEFAULT
    private var selectedId: String? = null

    /** Дробная позиция полосы подчёркивания: индекс вкладки плюс доля перехода до следующей. */
    var indicatorPosition: Float = 0f
        private set

    /** Полосу рисует [com.barkfluff.client.chatlist.FolderUnderlineDecoration], а не сама вкладка. */
    val isUnderline: Boolean get() = style == FolderTabStyle.UNDERLINE

    fun setIndicatorPosition(position: Float) {
        indicatorPosition = position
    }

    fun submit(newItems: List<Item>, style: FolderTabStyle, selected: String?) {
        if (newItems == items && style == this.style) {
            updateSelection(selected)
            return
        }
        items.clear()
        items.addAll(newItems)
        this.style = style
        selectedId = selected
        notifyDataSetChanged()
    }

    /** Меняем только две вкладки: старую и новую выбранную. Полная перерисовка рвёт жест листания. */
    fun updateSelection(selected: String?) {
        if (selectedId == selected) return
        val previous = items.indexOfFirst { it.id == selectedId }
        val next = items.indexOfFirst { it.id == selected }
        selectedId = selected
        if (previous >= 0) notifyItemChanged(previous, PAYLOAD_SELECTION)
        if (next >= 0) notifyItemChanged(next, PAYLOAD_SELECTION)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.root.isSelected = items[position].id == selectedId
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_folder_tab, parent, false)
        return VH(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val isSelected = item.id == selectedId
        val context = holder.root.context
        val labelColors = ContextCompat.getColorStateList(context, R.color.folder_tab_text_color)

        holder.root.isSelected = isSelected
        applyStyle(holder)

        bindFolderIcon(holder.iconImage, holder.iconEmoji, item.iconKey, item.icon)
        holder.iconImage.imageTintList = labelColors
        holder.name.text = item.name
        holder.name.setTextColor(labelColors)
        // В стиле «Только иконки» название не выводится: TalkBack читает его из описания вкладки.
        holder.root.contentDescription = if (style == FolderTabStyle.ICON_ONLY) item.name else null

        val showIconBadge = style == FolderTabStyle.ICON_ABOVE || style == FolderTabStyle.ICON_ONLY
        bindBadge(holder.iconBadge, if (showIconBadge) item.unreadCount else 0)
        bindBadge(holder.labelBadge, if (showIconBadge) 0 else item.unreadCount)

        holder.root.setOnClickListener {
            if (item.id != selectedId) {
                onSelect(item.id)
            }
        }
    }

    private fun applyStyle(holder: VH) {
        val isTiles = style == FolderTabStyle.TILES
        val isUnderline = style == FolderTabStyle.UNDERLINE
        val isIconOnly = style == FolderTabStyle.ICON_ONLY
        val density = holder.root.resources.displayMetrics.density

        holder.root.orientation = if (isTiles) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        holder.root.setBackgroundResource(if (isTiles) R.drawable.bg_folder_tab else 0)
        holder.iconArea.isVisible = !isUnderline
        holder.label.isVisible = !isIconOnly
        // Место под полосу сохраняем, чтобы декорация знала координаты; сама полоса рисуется отдельно.
        holder.indicator.isInvisible = true
        holder.label.updateLayoutParams<LinearLayout.LayoutParams> {
            topMargin = (if (isTiles) 0f else 2 * density).toInt()
            marginStart = (if (isTiles) 6 * density else 0f).toInt()
        }
    }

    private fun bindBadge(badge: TextView, count: Int) {
        badge.isVisible = count > 0
        if (count > 0) badge.text = if (count > 99) "99+" else count.toString()
    }

    private companion object {
        const val PAYLOAD_SELECTION = "selection"
    }

    class VH(itemView: android.view.View) : RecyclerView.ViewHolder(itemView) {
        val root: LinearLayout = itemView.findViewById(R.id.folderTabRoot)
        val iconArea: FrameLayout = itemView.findViewById(R.id.folderIconArea)
        val iconImage: ImageView = itemView.findViewById(R.id.folderIconImage)
        val iconEmoji: TextView = itemView.findViewById(R.id.folderIcon)
        val iconBadge: TextView = itemView.findViewById(R.id.folderIconBadge)
        val label: LinearLayout = itemView.findViewById(R.id.folderLabelRow)
        val name: TextView = itemView.findViewById(R.id.folderName)
        val labelBadge: TextView = itemView.findViewById(R.id.folderUnreadBadge)
        val indicator: android.view.View = itemView.findViewById(R.id.folderIndicator)
    }
}
