package com.barkfluff.client

import android.net.NetworkCapabilities

enum class NetworkAvailability {
    NONE,
    LOCAL,
    INTERNET;

    fun isRestoredFrom(previous: NetworkAvailability): Boolean =
        this != previous && this != NONE && (previous == NONE || this == INTERNET)

    companion object {
        fun from(capabilities: NetworkCapabilities?): NetworkAvailability = when {
            capabilities == null -> NONE
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> INTERNET
            else -> LOCAL
        }
    }
}
