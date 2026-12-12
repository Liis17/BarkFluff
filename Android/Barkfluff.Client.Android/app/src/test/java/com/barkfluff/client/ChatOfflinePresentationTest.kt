package com.barkfluff.client

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatOfflinePresentationTest {
    @Test
    fun offlineBannerDistinguishesSavedHistoryAndLocalNetwork() {
        assertEquals(
            ChatOfflineBannerPresentation.SAVED_MESSAGES,
            chatOfflineBannerPresentation(NetworkAvailability.NONE, hasSavedMessages = true),
        )
        assertEquals(
            ChatOfflineBannerPresentation.NO_NETWORK,
            chatOfflineBannerPresentation(NetworkAvailability.NONE, hasSavedMessages = false),
        )
        assertEquals(
            ChatOfflineBannerPresentation.LOCAL_NETWORK,
            chatOfflineBannerPresentation(NetworkAvailability.LOCAL, hasSavedMessages = false),
        )
        assertEquals(
            ChatOfflineBannerPresentation.HIDDEN,
            chatOfflineBannerPresentation(NetworkAvailability.INTERNET, hasSavedMessages = true),
        )
    }

    @Test
    fun emptyChatDistinguishesOfflineCacheMissFromConfirmedEmptyHistory() {
        assertEquals(
            ChatEmptyPresentation.NO_LOCAL_MESSAGES,
            chatEmptyPresentation(NetworkAvailability.NONE, isLoading = false, hasVisibleMessages = false, hasConfirmedEmptyHistory = false),
        )
        assertEquals(
            ChatEmptyPresentation.EMPTY_HISTORY,
            chatEmptyPresentation(NetworkAvailability.INTERNET, isLoading = false, hasVisibleMessages = false, hasConfirmedEmptyHistory = true),
        )
        assertEquals(
            ChatEmptyPresentation.LOCAL_NO_MESSAGES,
            chatEmptyPresentation(NetworkAvailability.LOCAL, isLoading = false, hasVisibleMessages = false, hasConfirmedEmptyHistory = false),
        )
    }

    @Test
    fun emptyChatStateStaysHiddenDuringLoadingAfterFailureAndWhenMessagesRemain() {
        assertEquals(
            ChatEmptyPresentation.HIDDEN,
            chatEmptyPresentation(NetworkAvailability.INTERNET, isLoading = true, hasVisibleMessages = false, hasConfirmedEmptyHistory = false),
        )
        assertEquals(
            ChatEmptyPresentation.HIDDEN,
            chatEmptyPresentation(NetworkAvailability.INTERNET, isLoading = false, hasVisibleMessages = false, hasConfirmedEmptyHistory = false),
        )
        assertEquals(
            ChatEmptyPresentation.HIDDEN,
            chatEmptyPresentation(NetworkAvailability.NONE, isLoading = false, hasVisibleMessages = true, hasConfirmedEmptyHistory = false),
        )
    }
}
