package com.barkfluff.client.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ItemSelectedGroupMemberBinding
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile

class SelectedGroupMemberAdapter(
    private val getFileUrl: suspend (String) -> String?,
    private val onRemove: (UserProfile) -> Unit,
) : RecyclerView.Adapter<SelectedGroupMemberAdapter.ViewHolder>() {

    private var users: List<UserProfile> = emptyList()

    fun submit(users: List<UserProfile>) {
        this.users = users
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        ItemSelectedGroupMemberBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(users[position])

    override fun getItemCount(): Int = users.size

    inner class ViewHolder(private val binding: ItemSelectedGroupMemberBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(user: UserProfile) {
            val name = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
            val avatarFileId = if (user.accountStatus == AccountStatus.ACTIVE) {
                user.profilePicturePreviewFileId
                    .ifBlank { user.profilePictureFileId }
                    .ifBlank { user.profilePicturePreviewUrl }
                    .ifBlank { user.profilePictureUrl }
                    .ifBlank { null }
            } else {
                null
            }
            binding.selectedUserAvatar.loadAvatarByFileId(
                fileId = avatarFileId,
                displayName = name,
                userId = user.userId,
                size = 96,
                getUrlCallback = {
                    avatarFileId?.takeUnless { it.startsWith("http://") || it.startsWith("https://") }
                        ?.let { getFileUrl(it) }
                },
            )
            binding.selectedUserName.text = name
            binding.root.contentDescription = binding.root.context.getString(
                R.string.create_group_remove_selected_member,
                name,
            )
            binding.root.setOnClickListener { onRemove(user) }
        }
    }
}
