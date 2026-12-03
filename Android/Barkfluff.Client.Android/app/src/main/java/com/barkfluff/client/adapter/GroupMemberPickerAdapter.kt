package com.barkfluff.client.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ItemGroupMemberPickerBinding
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.utils.avatarSource
import com.barkfluff.client.utils.isAvatarUrl

class GroupMemberPickerAdapter(
    private val getFileUrl: suspend (String) -> String?,
    private val onToggle: (UserProfile) -> Unit,
    private val onRemoveRecent: (UserProfile) -> Unit,
) : RecyclerView.Adapter<GroupMemberPickerAdapter.ViewHolder>() {

    private var users: List<UserProfile> = emptyList()
    private var selectedIds: Set<Long> = emptySet()
    private var showingRecentProfiles = false

    fun submit(users: List<UserProfile>, selectedIds: Set<Long>, showingRecentProfiles: Boolean = false) {
        this.users = users
        this.selectedIds = selectedIds
        this.showingRecentProfiles = showingRecentProfiles
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        ItemGroupMemberPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(users[position])

    override fun getItemCount(): Int = users.size

    inner class ViewHolder(private val binding: ItemGroupMemberPickerBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(user: UserProfile) {
            val name = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
            binding.userName.text = name
            binding.userUsername.text = user.username.takeIf { it.isNotBlank() }
                ?.let { binding.root.context.getString(R.string.create_group_username, it) }.orEmpty()
            binding.userUsername.visibility = if (binding.userUsername.text.isNullOrBlank()) View.GONE else View.VISIBLE

            val avatarFileId = user.avatarSource()
            binding.userAvatar.loadAvatarByFileId(
                fileId = avatarFileId,
                displayName = name,
                userId = user.userId,
                size = 96,
                getUrlCallback = {
                    avatarFileId?.takeUnless { it.isAvatarUrl() }
                        ?.let { getFileUrl(it) }
                },
            )

            val isSelected = user.userId in selectedIds
            binding.userCheckbox.isChecked = isSelected
            binding.root.setOnClickListener { onToggle(user) }
            binding.userCheckbox.setOnClickListener { onToggle(user) }
            binding.root.setOnLongClickListener {
                if (showingRecentProfiles) onRemoveRecent(user)
                showingRecentProfiles
            }
        }
    }
}
