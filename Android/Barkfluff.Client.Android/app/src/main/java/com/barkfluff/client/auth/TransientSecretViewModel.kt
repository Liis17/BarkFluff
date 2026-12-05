package com.barkfluff.client.auth

import androidx.lifecycle.ViewModel

/** Holds form secrets across Activity recreation without writing them to saved state. */
class TransientSecretViewModel : ViewModel() {
    var primary: String = ""
    var confirmation: String = ""
    var rememberPrivateChatKey: Boolean = false
    var privateChatDialogUserId: Long? = null

    fun clear() {
        primary = ""
        confirmation = ""
        rememberPrivateChatKey = false
        privateChatDialogUserId = null
    }

    override fun onCleared() {
        clear()
        super.onCleared()
    }
}
