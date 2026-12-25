package com.barkfluff.client

import android.content.ContextWrapper
import androidx.lifecycle.SavedStateHandle
import barkfluff.files.FilesApiOuterClass
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.grpc.UserErrorCodes
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.ChatMember
import java.io.File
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
class CreateGroupChatViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun groupCreateIsSingleFlightAndKnownChatIdCanBeRestored() = runTest(dispatcher) {
        val savedState = SavedStateHandle()
        val pending = CompletableDeferred<Result<ChatSummary>>()
        val gateway = FakeChatDirectoryGateway(pending)
        val viewModel = viewModel(gateway, savedState)

        viewModel.createGroup(listOf(2L, 3L), "Team", null, null)
        runCurrent()
        viewModel.createGroup(listOf(2L, 3L), "Team", null, null)
        runCurrent()
        assertEquals(1, gateway.createCount)

        pending.complete(Result.success(chat("group-1", "Team")))
        advanceUntilIdle()
        assertTrue(viewModel.state.value is GroupCreationState.Created)

        val restored = viewModel(FakeChatDirectoryGateway(), copyState(savedState))
        val restoredResult = restored.state.value as GroupCreationState.Created
        assertEquals("group-1", restoredResult.chat.id)
        assertEquals("Team", restoredResult.chat.title)
        assertTrue(restored.claimCreatedResult())
        assertTrue(!restored.claimCreatedResult())
    }

    @Test
    fun processDeathWithUnknownCreateResultDoesNotResubmit() = runTest(dispatcher) {
        val savedState = SavedStateHandle()
        val pending = CompletableDeferred<Result<ChatSummary>>()
        val originalGateway = FakeChatDirectoryGateway(pending)
        val original = viewModel(originalGateway, savedState)
        original.createGroup(listOf(2L), "Team", null, null)
        runCurrent()

        val restoredGateway = FakeChatDirectoryGateway()
        val restored = viewModel(restoredGateway, copyState(savedState))
        restored.createGroup(listOf(2L), "Team", null, null)
        advanceUntilIdle()

        assertEquals(GroupCreationState.Uncertain, restored.state.value)
        assertEquals(0, restoredGateway.createCount)
        pending.complete(Result.success(chat("group-1", "Team")))
        advanceUntilIdle()
    }

    @Test
    fun failedCreateWithUnknownServerOutcomeIsUncertain() = runTest(dispatcher) {
        val gateway = FakeChatDirectoryGateway(
            CompletableDeferred(Result.failure(IllegalStateException("response lost"))),
        )
        val viewModel = viewModel(gateway, SavedStateHandle())

        viewModel.createGroup(listOf(2L), "Team", null, null)
        advanceUntilIdle()

        assertEquals(GroupCreationState.Uncertain, viewModel.state.value)
        assertEquals(1, gateway.createCount)
    }

    @Test
    fun privacyRefusalIsDefinitiveAndAllowsRetry() = runTest(dispatcher) {
        val refusal = StatusRuntimeException(
            Status.FAILED_PRECONDITION,
            Metadata().apply {
                put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER), UserErrorCodes.PRIVACY_RESTRICTED)
            },
        )
        val gateway = FakeChatDirectoryGateway(CompletableDeferred(Result.failure(refusal)))
        val state = SavedStateHandle()
        val viewModel = viewModel(gateway, state)

        viewModel.createGroup(listOf(2L), "Team", null, null)
        advanceUntilIdle()

        assertEquals(GroupCreationState.PrivacyRestricted, viewModel.state.value)
        assertTrue(viewModel.consumePrivacyNotice())
        assertEquals(GroupCreationState.Idle, viewModel(gateway, copyState(state)).state.value)
        viewModel.createGroup(listOf(3L), "Team", null, null)
        advanceUntilIdle()
        assertEquals(2, gateway.createCount)
    }

    private fun viewModel(gateway: FakeChatDirectoryGateway, state: SavedStateHandle) =
        CreateGroupChatViewModel(ContextWrapper(null), gateway, FakeFileMediaGateway(), state)

    private fun copyState(state: SavedStateHandle) =
        SavedStateHandle(state.keys().associateWith { state.get<Any?>(it) })

    private class FakeChatDirectoryGateway(
        private val createResult: CompletableDeferred<Result<ChatSummary>> =
            CompletableDeferred(Result.success(chat("group-1", "Team"))),
    ) : ChatDirectoryGateway {
        var createCount = 0

        override suspend fun chats(offset: Int, size: Int) = Result.failure<com.barkfluff.client.domain.model.ChatPage>(UnsupportedOperationException())
        override suspend fun chat(chatId: String) = Result.failure<ChatSummary>(UnsupportedOperationException())
        override suspend fun members(chatId: String) = Result.failure<List<ChatMember>>(UnsupportedOperationException())
        override suspend fun addMember(chatId: String, userId: Long) = Result.failure<Unit>(UnsupportedOperationException())
        override suspend fun removeMember(chatId: String, userId: Long) = Result.failure<Unit>(UnsupportedOperationException())
        override suspend fun createGroup(userIds: List<Long>, title: String, pictureFileId: String?): Result<ChatSummary> {
            createCount++
            return createResult.await()
        }
        override suspend fun updateGroup(chatId: String, title: String?, pictureFileId: String?) =
            Result.failure<ChatSummary>(UnsupportedOperationException())
    }

    private class FakeFileMediaGateway : FileMediaGateway {
        override suspend fun downloadUrl(fileId: String, originServer: String) = Result.failure<String>(UnsupportedOperationException())
        override suspend fun uploadUrl(fileType: FilesApiOuterClass.UploadFileType) =
            Result.failure<com.barkfluff.client.domain.model.MediaUpload>(UnsupportedOperationException())
        override suspend fun upload(bytes: ByteArray, fileType: FilesApiOuterClass.UploadFileType) =
            Result.failure<String>(UnsupportedOperationException())
        override suspend fun upload(file: File, fileType: FilesApiOuterClass.UploadFileType) =
            Result.failure<String>(UnsupportedOperationException())
        override suspend fun download(fileId: String, originServer: String, onProgress: (Int) -> Unit): File? = null
        override suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit): File? = null
    }

    private companion object {
        fun chat(id: String, title: String) = ChatSummary(
            id = id,
            title = title,
            picture = "",
            isGroupChat = true,
            lastMessage = null,
            memberIds = listOf(2L),
            countUnread = 0L,
            firstUnreadMessageId = 0L,
        )
    }
}
