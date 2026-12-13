package com.barkfluff.client.stickers

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.adapter.StickerPanelItem
import com.barkfluff.client.data.StickerTabsLayout
import com.barkfluff.client.utils.ImageLoadHelper
import com.google.android.material.color.MaterialColors

/**
 * Вкладки разделов панели стикеров: «Недавние», добавленные наборы и кнопка «Добавить по ссылке».
 * Расположение — снизу или слева (настройка персонализации); переставляет [applyLayout].
 */
class StickerPanelTabs(
    private val body: LinearLayout,
    private val main: LinearLayout,
    private val tabsView: RecyclerView,
    private val getFileUrl: suspend (String) -> String?,
    private val onTabClick: (String) -> Unit,
    private val onAddByLink: () -> Unit,
) {
    private val adapter = TabAdapter()
    private var tabs: List<Tab> = emptyList()
    private var activeId: String? = null
    private var appliedLayout: StickerTabsLayout? = null

    private val tabSizePx = (TAB_SIZE_DP * tabsView.resources.displayMetrics.density).toInt()

    init {
        tabsView.adapter = adapter
    }

    /** Ставит вкладки слева, сверху или снизу; пересборка только при смене варианта. */
    fun applyLayout(layout: StickerTabsLayout) {
        if (appliedLayout == layout) return
        appliedLayout = layout
        val side = layout == StickerTabsLayout.SIDE
        body.removeAllViews()
        if (side) {
            body.orientation = LinearLayout.HORIZONTAL
            body.addView(tabsView, LinearLayout.LayoutParams(tabSizePx, LinearLayout.LayoutParams.MATCH_PARENT))
            body.addView(main, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            tabsView.layoutManager = LinearLayoutManager(tabsView.context, LinearLayoutManager.VERTICAL, false)
        } else {
            body.orientation = LinearLayout.VERTICAL
            body.addView(main, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            val index = if (layout == StickerTabsLayout.TOP) 0 else 1
            body.addView(tabsView, index, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, tabSizePx))
            tabsView.layoutManager = LinearLayoutManager(tabsView.context, LinearLayoutManager.HORIZONTAL, false)
        }
    }

    /** Вкладки по видимым заголовкам разделов ленты. */
    fun submit(headers: List<StickerPanelItem.SectionHeader>) {
        tabs = headers.map {
            Tab(
                sectionId = it.sectionId,
                title = it.title,
                coverFileId = it.coverFileId,
                isRecent = it.sectionId == StickerPanelLayout.RECENT_SECTION_ID,
            )
        }
        adapter.notifyDataSetChanged()
    }

    /** Подсвечивает вкладку раздела и прокручивает ряд вкладок, чтобы она была видна. */
    fun setActive(sectionId: String?) {
        if (activeId == sectionId) return
        val previous = tabs.indexOfFirst { it.sectionId == activeId }
        val current = tabs.indexOfFirst { it.sectionId == sectionId }
        activeId = sectionId
        if (previous >= 0) adapter.notifyItemChanged(previous)
        if (current >= 0) {
            adapter.notifyItemChanged(current)
            tabsView.smoothScrollToPosition(current)
        }
    }

    private data class Tab(
        val sectionId: String,
        val title: String,
        val coverFileId: String,
        val isRecent: Boolean,
    )

    private inner class TabAdapter : RecyclerView.Adapter<TabViewHolder>() {
        override fun getItemCount(): Int = tabs.size + 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TabViewHolder =
            TabViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_sticker_tab, parent, false))

        override fun onBindViewHolder(holder: TabViewHolder, position: Int) {
            if (position == tabs.size) {
                holder.bindAdd()
            } else {
                holder.bindTab(tabs[position], selected = tabs[position].sectionId == activeId)
            }
        }
    }

    private inner class TabViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val icon: ImageView = itemView.findViewById(R.id.stickerTabIcon)
        private val letter: TextView = itemView.findViewById(R.id.stickerTabLetter)

        fun bindAdd() {
            applySelection(selected = false)
            itemView.contentDescription = itemView.context.getString(R.string.sticker_add_by_link)
            showIcon(R.drawable.icon_add)
            itemView.setOnClickListener { onAddByLink() }
        }

        fun bindTab(tab: Tab, selected: Boolean) {
            applySelection(selected)
            itemView.contentDescription = tab.title
            itemView.setOnClickListener { onTabClick(tab.sectionId) }
            when {
                tab.isRecent -> showIcon(R.drawable.icon_history)
                tab.coverFileId.isBlank() -> showLetter(tab.title)
                else -> showCover(tab.coverFileId)
            }
        }

        private fun applySelection(selected: Boolean) {
            itemView.setBackgroundResource(
                if (selected) R.drawable.bg_sticker_tab_selected else R.drawable.bg_sticker_tab_unselected
            )
        }

        private fun showIcon(drawableRes: Int) {
            letter.visibility = View.GONE
            icon.visibility = View.VISIBLE
            icon.setImageResource(drawableRes)
            icon.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(itemView, com.google.android.material.R.attr.colorOnSurface))
        }

        private fun showLetter(title: String) {
            icon.visibility = View.GONE
            letter.visibility = View.VISIBLE
            letter.text = title.firstOrNull()?.uppercase() ?: "?"
        }

        private fun showCover(fileId: String) {
            letter.visibility = View.GONE
            icon.visibility = View.VISIBLE
            icon.imageTintList = null
            icon.setImageDrawable(null)
            ImageLoadHelper.loadByFileId(
                imageView = icon,
                fileId = fileId,
                getUrlCallback = { getFileUrl(fileId) },
                size = 64,
            )
        }
    }

    companion object {
        private const val TAB_SIZE_DP = 56
    }
}
