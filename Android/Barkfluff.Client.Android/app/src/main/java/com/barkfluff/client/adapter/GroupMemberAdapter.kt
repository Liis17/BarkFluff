package com.barkfluff.client.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.badges.PrimaryBadgeView
import com.barkfluff.client.databinding.ItemGroupMemberBinding
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.view.M3ContextMenu

/**
 * Адаптер списка участников группового чата.
 */
class GroupMemberAdapter(
    private val getFileUrl: suspend (String) -> String?,
    private val onMemberClick: (MemberItem) -> Unit,
    private val onRemove: (MemberItem) -> Unit
) : ListAdapter<GroupMemberAdapter.MemberItem, GroupMemberAdapter.MemberViewHolder>(DiffCallback()) {

    data class MemberItem(
        val userId: Long,
        val name: String,
        val avatarFileId: String?,
        val canRemove: Boolean,
        val online: Boolean = false,
        val subtitle: String = ""
    )

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MemberViewHolder {
        val binding = ItemGroupMemberBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return MemberViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MemberViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class MemberViewHolder(
        private val binding: ItemGroupMemberBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: MemberItem) {
            binding.memberName.text = item.name
            PrimaryBadgeView.bind(binding.memberPrimaryBadge, item.userId)
            binding.memberSubtitle.text = item.subtitle
            binding.memberSubtitle.visibility = if (item.subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.memberPresenceDot.visibility = if (item.online) View.VISIBLE else View.GONE
            binding.root.setOnClickListener { onMemberClick(item) }

            AvatarLoader.loadByFileId(
                imageView = binding.memberAvatar,
                placeholderView = binding.memberAvatarPlaceholder,
                fileId = item.avatarFileId,
                displayName = item.name,
                userId = item.userId
            ) { item.avatarFileId?.let { fid -> getFileUrl(fid) } }

            binding.memberMenuButton.visibility = if (item.canRemove) View.VISIBLE else View.GONE
            M3ContextMenu.bindOverflow(binding.memberMenuButton) { anchor ->
                M3ContextMenu.show(
                    anchor = anchor,
                    items = listOf(M3ContextMenu.Item(
                        id = 1,
                        title = anchor.context.getString(R.string.group_remove_member),
                        icon = R.drawable.icon_delete,
                        danger = true,
                    )),
                    alignEnd = true,
                    onItemSelected = { onRemove(item) },
                )
            }
        }
    }

    class DiffCallback : DiffUtil.ItemCallback<MemberItem>() {
        override fun areItemsTheSame(oldItem: MemberItem, newItem: MemberItem): Boolean =
            oldItem.userId == newItem.userId

        override fun areContentsTheSame(oldItem: MemberItem, newItem: MemberItem): Boolean =
            oldItem == newItem
    }
}
