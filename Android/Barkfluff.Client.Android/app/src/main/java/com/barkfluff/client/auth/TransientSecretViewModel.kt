package com.barkfluff.client.auth

import androidx.lifecycle.ViewModel

/** Holds form secrets across Activity recreation without writing them to saved state. */
class TransientSecretViewModel : ViewModel() {
    var primary: String = ""
    var confirmation: String = ""

    fun clear() {
        primary = ""
        confirmation = ""
    }

    override fun onCleared() {
        clear()
        super.onCleared()
    }
}
