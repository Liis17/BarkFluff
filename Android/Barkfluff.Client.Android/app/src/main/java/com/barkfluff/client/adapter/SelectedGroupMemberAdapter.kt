package com.barkfluff.client.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ItemSelectedGroupMemberBinding
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.utils.avatarSource
import com.barkfluff.client.utils.isAvatarUrl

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
            val avatarFileId = user.avatarSource()
            binding.selectedUserAvatar.loadAvatarByFileId(
                fileId = avatarFileId,
                displayName = name,
                userId = user.userId,
                size = 96,
                getUrlCallback = {
                    avatarFileId?.takeUnless { it.isAvatarUrl() }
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
