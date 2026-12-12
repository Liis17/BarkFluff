package com.barkfluff.client

internal enum class ChatOfflineBannerPresentation {
    HIDDEN,
    NO_NETWORK,
    SAVED_MESSAGES,
    LOCAL_NETWORK,
}

internal enum class ChatEmptyPresentation {
    HIDDEN,
    EMPTY_HISTORY,
    NO_LOCAL_MESSAGES,
    LOCAL_NO_MESSAGES,
}

internal fun chatOfflineBannerPresentation(
    availability: NetworkAvailability,
    hasSavedMessages: Boolean,
): ChatOfflineBannerPresentation = when (availability) {
    NetworkAvailability.INTERNET -> ChatOfflineBannerPresentation.HIDDEN
    NetworkAvailability.LOCAL -> ChatOfflineBannerPresentation.LOCAL_NETWORK
    NetworkAvailability.NONE -> if (hasSavedMessages) {
        ChatOfflineBannerPresentation.SAVED_MESSAGES
    } else {
        ChatOfflineBannerPresentation.NO_NETWORK
    }
}

internal fun chatEmptyPresentation(
    availability: NetworkAvailability,
    isLoading: Boolean,
    hasVisibleMessages: Boolean,
    hasConfirmedEmptyHistory: Boolean,
): ChatEmptyPresentation {
    if (isLoading || hasVisibleMessages) return ChatEmptyPresentation.HIDDEN
    return when {
        availability == NetworkAvailability.NONE -> ChatEmptyPresentation.NO_LOCAL_MESSAGES
        hasConfirmedEmptyHistory -> ChatEmptyPresentation.EMPTY_HISTORY
        availability == NetworkAvailability.LOCAL -> ChatEmptyPresentation.LOCAL_NO_MESSAGES
        else -> ChatEmptyPresentation.HIDDEN
    }
}
