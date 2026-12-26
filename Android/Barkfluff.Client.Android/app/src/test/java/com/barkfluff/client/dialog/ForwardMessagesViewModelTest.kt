package com.barkfluff.client.dialog

import androidx.lifecycle.SavedStateHandle
import barkfluff.shared.Shared
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.domain.model.ChatInfo
import com.barkfluff.client.domain.model.PinnedMessagePage
import com.barkfluff.client.domain.model.FederatedSendReceipt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForwardMessagesViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun forwardIsSingleFlightWhileTheFragmentRecreates() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<Shared.Message>>()
        val gateway = FakeMessageGateway(pending)
        val viewModel = ForwardMessagesViewModel(gateway, SavedStateHandle())

        viewModel.forward(listOf("chat-1"), listOf(10L), "note")
        runCurrent()
        viewModel.forward(listOf("chat-1"), listOf(10L), "note")
        runCurrent()

        assertEquals(1, gateway.sendCalls)
        assertEquals(ForwardMessagesState.Sending, viewModel.state.value)
        pending.complete(Result.failure(IllegalStateException("unavailable")))
        advanceUntilIdle()
        assertEquals(ForwardMessagesState.Completed(0, 1), viewModel.state.value)
    }

    @Test
    fun processDeathDuringForwardDoesNotSubmitAgain() = runTest(dispatcher) {
        val savedState = SavedStateHandle()
        val pending = CompletableDeferred<Result<Shared.Message>>()
        val originalGateway = FakeMessageGateway(pending)
        val original = ForwardMessagesViewModel(originalGateway, savedState)
        original.forward(listOf("chat-1"), listOf(10L), "note")
        runCurrent()

        val restoredGateway = FakeMessageGateway()
        val restored = ForwardMessagesViewModel(
            restoredGateway,
            SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) }),
        )
        restored.forward(listOf("chat-1"), listOf(10L), "note")

        assertEquals(ForwardMessagesState.Interrupted, restored.state.value)
        assertEquals(0, restoredGateway.sendCalls)
        pending.complete(Result.failure(IllegalStateException("unavailable")))
        advanceUntilIdle()
    }

    private class FakeMessageGateway(
        private val sendResult: CompletableDeferred<Result<Shared.Message>> =
            CompletableDeferred(Result.failure(UnsupportedOperationException())),
    ) : MessageGateway {
        var sendCalls = 0

        override suspend fun sendMessage(
            chatId: String,
            text: String,
            fileIds: List<String>,
            replyToMessageId: Long,
            forwardedMessageIds: List<Long>,
            clientOperationId: String?,
            replyQuote: Shared.ReplyQuote?,
        ): Result<Shared.Message> {
            sendCalls++
            return sendResult.await()
        }

        override suspend fun loadMessages(chatId: String, fromMessageId: Long, offsetBefore: Int, offsetAfter: Int, count: Int) = failure<List<Shared.Message>>()
        override suspend fun sendFirstFederatedMessage(userUuid: String, text: String, clientOperationId: String) = failure<FederatedSendReceipt>()
        override suspend fun editMessage(messageId: Long, text: String, fileIds: List<String>) = failure<Shared.Message>()
        override suspend fun deleteMessage(messageId: Long) = failure<Unit>()
        override suspend fun markAsRead(messageIds: List<Long>) = failure<Unit>()
        override suspend fun markChatAsReadUpTo(chatId: String, upToMessageId: Long) = failure<Boolean>()
        override suspend fun chatInfo(chatId: String) = failure<ChatInfo>()
        override suspend fun pinnedMessages(chatId: String, offset: Int, size: Int) = failure<PinnedMessagePage>()
        override suspend fun pinMessage(chatId: String, messageId: Long) = failure<Shared.PinnedMessageInfo>()
        override suspend fun unpinMessage(chatId: String, messageId: Long) = failure<Unit>()
        override suspend fun unpinAllMessages(chatId: String) = failure<Int>()
        override suspend fun attachments(
            chatId: String,
            type: Shared.MessageAttachmentType,
            pageSize: Int,
            fileNameQuery: String,
        ) = failure<List<barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo>>()

        private fun <T> failure() = Result.failure<T>(UnsupportedOperationException())
    }
}
