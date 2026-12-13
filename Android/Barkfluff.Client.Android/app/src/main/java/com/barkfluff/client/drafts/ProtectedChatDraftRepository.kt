package com.barkfluff.client.drafts

import android.util.Log
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.cache.ProtectedChatDraftContent
import com.barkfluff.client.cache.ProtectedChatDraftKey
import com.barkfluff.client.cache.ProtectedChatDraftKind
import com.barkfluff.client.cache.ProtectedChatDraftLease
import com.barkfluff.client.cache.ProtectedChatDraftRecord
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.repository.SecretChatRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Local-only journal for text in private and secret chat composers. */
@Singleton
class ProtectedChatDraftRepository @Inject constructor(
    private val cache: ChatCacheRepository,
) {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendRegistry = ProtectedChatDraftSendRegistry()
    private val writeQueue = LatestWriteQueue<ProtectedChatDraftKey, PendingProtectedDraftWrite>(
        applicationScope,
        writer = { _, request -> writeQueuedRequest(request) },
        isBarrier = { it.barrier },
    )

    private suspend fun writeQueuedRequest(request: PendingProtectedDraftWrite) {
        val saved = try {
            if (request.clearAfterSend) {
                cache.clearProtectedChatDraftAfterSend(request.lease, request.generation)
            } else {
                request.matchesExisting?.let { matches ->
                    val existing = cache.readProtectedChatDraft(request.lease)
                    if (existing?.generation == request.generation) {
                        request.completion?.complete(matches(existing.content) && cache.isProtectedDraftLeaseCurrent(request.lease))
                        return
                    }
                }
                val content = request.encode()
                if (content == null) {
                    request.completion?.complete(false)
                    return
                }
                cache.saveProtectedChatDraft(request.lease, request.generation, content)
            }
        } catch (e: Exception) {
            request.completion?.complete(false)
            throw e
        }
        request.completion?.complete(saved)
    }

    suspend fun open(key: ProtectedChatDraftKey, bindingId: String): ProtectedChatDraftLease {
        sendRegistry.await(key)
        writeQueue.await(key)
        return cache.openProtectedChatDraft(key, bindingId)
    }

    suspend fun read(lease: ProtectedChatDraftLease): ProtectedChatDraftRecord? {
        sendRegistry.await(lease.key)
        writeQueue.await(lease.key)
        return cache.readProtectedChatDraft(lease)
    }

    suspend fun save(
        lease: ProtectedChatDraftLease,
        generation: Long,
        content: ProtectedChatDraftContent,
    ): Boolean = cache.saveProtectedChatDraft(lease, generation, content)

    suspend fun clear(key: ProtectedChatDraftKey) = cache.clearProtectedChatDraft(key)

    internal val invalidations = cache.protectedDraftInvalidations

    internal suspend fun isCurrent(lease: ProtectedChatDraftLease) =
        cache.isProtectedDraftLeaseCurrent(lease)

    fun enqueueSave(
        lease: ProtectedChatDraftLease,
        generation: Long,
        encode: suspend () -> ProtectedChatDraftContent?,
    ) {
        writeQueue.enqueue(lease.key, PendingProtectedDraftWrite(lease, generation, encode))
    }

    internal fun beginSend(
        snapshot: ProtectedChatDraftSendSnapshot,
        matchesExisting: (suspend (ProtectedChatDraftContent) -> Boolean)? = null,
        encode: suspend () -> ProtectedChatDraftContent?,
    ): ProtectedChatDraftSend? {
        val lease = snapshot.lease ?: return null
        val identity = ProtectedChatDraftSendIdentity(
            key = lease.key,
            bindingId = snapshot.bindingId,
            databaseEpoch = lease.databaseEpoch,
            keyEpoch = lease.keyEpoch,
            generation = snapshot.generation,
        )
        if (!sendRegistry.tryBegin(identity)) return null
        val prepared = CompletableDeferred<Boolean>()
        writeQueue.enqueue(
            lease.key,
            PendingProtectedDraftWrite(
                lease = lease,
                generation = snapshot.generation,
                encode = encode,
                barrier = true,
                completion = prepared,
                matchesExisting = matchesExisting,
            ),
        )
        return ProtectedChatDraftSend(identity, lease, prepared)
    }

    internal suspend fun acknowledgeSend(send: ProtectedChatDraftSend): Boolean = withContext(NonCancellable) {
        try {
            enqueueClearAfterSend(send.lease, send.identity.generation).await()
        } finally {
            sendRegistry.complete(send.identity)
        }
    }

    internal fun completeSendWithoutAck(send: ProtectedChatDraftSend) {
        sendRegistry.complete(send.identity)
    }

    private fun enqueueClearAfterSend(lease: ProtectedChatDraftLease, generation: Long): Deferred<Boolean> {
        val completed = CompletableDeferred<Boolean>()
        writeQueue.enqueue(
            lease.key,
            PendingProtectedDraftWrite(
                lease = lease,
                generation = generation,
                encode = { null },
                clearAfterSend = true,
                barrier = true,
                completion = completed,
            ),
        )
        return completed
    }

    fun launchInApplication(block: suspend CoroutineScope.() -> Unit): Job = applicationScope.launch(block = block)

    companion object {
        private const val TAG = "ProtectedChatDraft"
    }
}

private data class PendingProtectedDraftWrite(
    val lease: ProtectedChatDraftLease,
    val generation: Long,
    val encode: suspend () -> ProtectedChatDraftContent?,
    val clearAfterSend: Boolean = false,
    val barrier: Boolean = false,
    val completion: CompletableDeferred<Boolean>? = null,
    val matchesExisting: (suspend (ProtectedChatDraftContent) -> Boolean)? = null,
)

internal data class ProtectedChatDraftSendIdentity(
    val key: ProtectedChatDraftKey,
    val bindingId: String,
    val databaseEpoch: Long,
    val keyEpoch: Long,
    val generation: Long,
)

internal data class ProtectedChatDraftSend(
    val identity: ProtectedChatDraftSendIdentity,
    internal val lease: ProtectedChatDraftLease,
    val prepared: Deferred<Boolean>,
)

internal class ProtectedChatDraftSendRegistry {
    private val lock = Any()
    private val active = mutableMapOf<ProtectedChatDraftSendIdentity, CompletableDeferred<Unit>>()

    fun tryBegin(identity: ProtectedChatDraftSendIdentity): Boolean = synchronized(lock) {
        if (identity in active) return@synchronized false
        active[identity] = CompletableDeferred()
        true
    }

    fun complete(identity: ProtectedChatDraftSendIdentity) {
        val completion = synchronized(lock) { active.remove(identity) }
        completion?.complete(Unit)
    }

    suspend fun await(key: ProtectedChatDraftKey) {
        while (true) {
            val pending = synchronized(lock) {
                active.filterKeys { it.key == key }.values.toList()
            }
            if (pending.isEmpty()) return
            pending.forEach { it.await() }
        }
    }
}

/** Coalesces queued edits per draft and gives restore a barrier for all writes already enqueued. */
internal class LatestWriteQueue<K : Any, V : Any>(
    private val scope: CoroutineScope,
    private val isBarrier: (V) -> Boolean = { false },
    private val writer: suspend (K, V) -> Unit,
) {
    private class Slot<V> {
        val pending = ArrayDeque<V>()
        var running = false
        val idle = CompletableDeferred<Unit>()
    }

    private val lock = Any()
    private val slots = mutableMapOf<K, Slot<V>>()

    fun enqueue(key: K, value: V) {
        val startWorker = synchronized(lock) {
            val slot = slots.getOrPut(key) { Slot() }
            if (!isBarrier(value) && slot.pending.isNotEmpty() && !isBarrier(slot.pending.last())) {
                slot.pending.removeLast()
            }
            slot.pending.addLast(value)
            if (slot.running) false else {
                slot.running = true
                true
            }
        }
        if (startWorker) scope.launch { drain(key) }
    }

    suspend fun await(key: K) {
        val idle = synchronized(lock) { slots[key]?.idle }
        idle?.await()
    }

    private suspend fun drain(key: K) {
        while (true) {
            var finished: CompletableDeferred<Unit>? = null
            val request = synchronized(lock) {
                val slot = slots[key] ?: return
                if (slot.pending.isEmpty()) {
                    slot.running = false
                    slots.remove(key)
                    finished = slot.idle
                    null
                } else {
                    slot.pending.removeFirst()
                }
            }
            if (finished != null) {
                finished?.complete(Unit)
                return
            }
            if (request == null) continue
            try {
                writer(key, request)
            } catch (e: kotlinx.coroutines.CancellationException) {
                var finished: CompletableDeferred<Unit>? = null
                var restart = false
                synchronized(lock) {
                    val slot = slots[key]
                    if (slot != null) {
                        if (slot.pending.isNotEmpty()) {
                            restart = true
                        } else {
                            slot.running = false
                            slots.remove(key)
                            finished = slot.idle
                        }
                    }
                }
                finished?.complete(Unit)
                if (restart) scope.launch { drain(key) }
                throw e
            } catch (e: Exception) {
                Log.w("ProtectedChatDraft", "Queued draft write failed", e)
            }
        }
    }
}

data class ProtectedChatDraftSendSnapshot(
    val text: String,
    val composerText: String,
    val generation: Long,
    val bindingId: String = "",
    internal val lease: ProtectedChatDraftLease? = null,
)

internal fun secretChatDraftBindingId(chat: SecretChatRepository.SecretChat): String =
    "secret-v1:${chat.id}:${chat.peerUserId}:${chat.peerDeviceId}:" +
        (chat.sessionBindingId ?: "unbound")

/** Composer-side revision tracking shared by both E2E chat controllers. */
internal class ProtectedChatDraftEditorState(initialGeneration: Long = 0L) {
    var generation: Long = initialGeneration
        private set
    var inputRevision: Long = 0L
        private set
    var lastUserText: String = ""
        private set

    fun edited(text: String): Long {
        inputRevision++
        generation++
        lastUserText = text
        return generation
    }

    fun includeStoredGeneration(storedGeneration: Long, changedSinceRead: Boolean) {
        generation = maxOf(generation, storedGeneration)
        if (changedSinceRead) generation++
    }

    fun snapshotInputRevision(): Long = inputRevision

    fun canRestore(snapshotRevision: Long, currentText: String): Boolean =
        inputRevision == snapshotRevision && currentText.isEmpty()

    fun restored(text: String, storedGeneration: Long) {
        generation = maxOf(generation, storedGeneration)
        lastUserText = text
    }

    fun setTextWithoutEdit(text: String) {
        lastUserText = text
    }

    fun captureForSend(currentText: String): ProtectedChatDraftSendSnapshot? {
        val text = currentText.trim()
        return text.takeIf(String::isNotEmpty)?.let {
            ProtectedChatDraftSendSnapshot(it, currentText, generation)
        }
    }

    fun isCurrent(snapshot: ProtectedChatDraftSendSnapshot): Boolean = generation == snapshot.generation
}

/**
 * Binds a text-only E2E composer to its local protected-draft row. The view hierarchy never saves
 * this field; private payloads are encrypted by the caller and secret payloads stay inside SQLCipher.
 */
class ProtectedChatComposerDraft internal constructor(
    private val activity: AppCompatActivity,
    private val editText: EditText,
    private val drafts: ProtectedChatDraftRepository,
    private val key: ProtectedChatDraftKey,
    private var bindingId: String,
    private val canAccess: suspend (String) -> Boolean = { true },
    private val encode: suspend (String) -> ProtectedChatDraftContent?,
    private val decode: suspend (ProtectedChatDraftContent) -> String?,
) : DefaultLifecycleObserver {

    private var lease: ProtectedChatDraftLease? = null
    private var state = ProtectedChatDraftEditorState()
    private var suppressChanges = false
    private var activated = false
    private var reopenAfterInvalidation = false
    private val activationMutex = Mutex()
    private val leaseEpoch = AtomicLong()

    val isActivated: Boolean get() = activated

    private val textWatcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (suppressChanges) return
            val generation = state.edited(s?.toString().orEmpty())
            persist(state.lastUserText, generation)
        }

        override fun afterTextChanged(s: android.text.Editable?) = Unit
    }

    init {
        editText.isSaveEnabled = false
        editText.addTextChangedListener(textWatcher)
        activity.lifecycle.addObserver(this)
        activity.lifecycleScope.launch {
            drafts.invalidations.collect {
                val current = lease ?: return@collect
                if (!drafts.isCurrent(current) && lease === current) {
                    revoke()
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) activate()
                    else reopenAfterInvalidation = true
                }
            }
        }
    }

    suspend fun activate() = activationMutex.withLock {
        if (activated) return
        val binding = bindingId
        val attemptEpoch = leaseEpoch.get()
        if (!canAccess(binding) || !isCurrentBinding(binding, attemptEpoch)) return
        val inputRevision = state.snapshotInputRevision()
        val opened = drafts.open(key, binding)
        if (!isCurrentBinding(binding, attemptEpoch)) return
        lease = opened
        val changedWhileOpening = state.inputRevision != inputRevision
        state.includeStoredGeneration(opened.generation, changedWhileOpening)

        val record = drafts.read(opened)
        if (!canAccess(binding) || !drafts.isCurrent(opened) ||
            !isCurrentBinding(binding, attemptEpoch) || lease !== opened
        ) {
            lease = null
            setTextWithoutEditing("")
            state = ProtectedChatDraftEditorState()
            return@withLock
        }
        if (record != null) {
            val restoredText = decode(record.content)
            if (restoredText != null && canAccess(binding) && drafts.isCurrent(opened) &&
                isCurrentBinding(binding, attemptEpoch) && lease === opened &&
                state.canRestore(inputRevision, editText.text?.toString().orEmpty())) {
                state.restored(restoredText, record.generation)
                setTextWithoutEditing(restoredText)
            } else if (changedWhileOpening) {
                persist(state.lastUserText, state.generation)
            }
        } else if (changedWhileOpening) {
            persist(state.lastUserText, state.generation)
        }
        val stillAllowed = canAccess(binding) && drafts.isCurrent(opened)
        if (stillAllowed && isCurrentBinding(binding, attemptEpoch) && lease === opened) activated = true
    }

    suspend fun rebind(newBindingId: String) {
        if (bindingId != newBindingId) {
            revoke()
            bindingId = newBindingId
        }
        activate()
    }

    fun revoke() {
        leaseEpoch.incrementAndGet()
        activated = false
        reopenAfterInvalidation = false
        lease = null
        state = ProtectedChatDraftEditorState()
        setTextWithoutEditing("")
    }

    fun captureForSend(): ProtectedChatDraftSendSnapshot? =
        if (activated && lease != null) {
            state.captureForSend(editText.text?.toString().orEmpty())?.copy(bindingId = bindingId, lease = lease)
        } else {
            null
        }

    internal fun beginSend(snapshot: ProtectedChatDraftSendSnapshot): ProtectedChatDraftSend? {
        val opened = snapshot.lease ?: return null
        if (!activated || snapshot.bindingId != bindingId || lease !== opened || !state.isCurrent(snapshot)) return null
        val binding = bindingId
        val expectedEpoch = leaseEpoch.get()
        val epoch = leaseEpoch
        val accessCheck = canAccess
        val encodeText = encode
        val decodeText = decode
        return drafts.beginSend(
            snapshot,
            matchesExisting = { content ->
                epoch.get() == expectedEpoch && accessCheck(binding) &&
                    decodeText(content) == snapshot.composerText &&
                    epoch.get() == expectedEpoch && accessCheck(binding)
            },
        ) {
            if (epoch.get() != expectedEpoch || !accessCheck(binding)) return@beginSend null
            val content = if (snapshot.composerText.isEmpty()) {
                ProtectedChatDraftContent()
            } else {
                encodeText(snapshot.composerText) ?: return@beginSend null
            }
            if (epoch.get() != expectedEpoch || !accessCheck(binding)) null else content
        }
    }

    internal suspend fun sendSucceeded(send: ProtectedChatDraftSend) {
        withContext(NonCancellable) {
            runCatching { drafts.acknowledgeSend(send) }
                .onFailure { Log.w(TAG, "Could not clear a sent protected chat draft", it) }
        }
        withContext(Dispatchers.Main.immediate) {
            if (send.identity.bindingId == bindingId && lease === send.lease &&
                state.generation == send.identity.generation
            ) {
                state.setTextWithoutEdit("")
                setTextWithoutEditing("")
            }
        }
    }

    internal fun sendFailed(send: ProtectedChatDraftSend) = drafts.completeSendWithoutAck(send)

    override fun onStop(owner: LifecycleOwner) {
        if (activated && state.generation > 0L) persist(state.lastUserText, state.generation)
    }

    override fun onResume(owner: LifecycleOwner) {
        val binding = bindingId
        val epoch = leaseEpoch.get()
        activity.lifecycleScope.launch {
            val allowed = canAccess(binding)
            if (!isCurrentBinding(binding, epoch)) return@launch
            if (!allowed) revoke()
            else if (reopenAfterInvalidation) {
                reopenAfterInvalidation = false
                activate()
            }
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        editText.removeTextChangedListener(textWatcher)
        owner.lifecycle.removeObserver(this)
    }

    private fun setTextWithoutEditing(text: String) {
        suppressChanges = true
        editText.setText(text)
        editText.setSelection(editText.text?.length ?: 0)
        suppressChanges = false
    }

    private fun persist(text: String, generation: Long) {
        val opened = lease ?: return
        val binding = bindingId
        val expectedEpoch = leaseEpoch.get()
        val epoch = leaseEpoch
        val accessCheck = canAccess
        val encodeText = encode
        drafts.enqueueSave(opened, generation) {
            if (epoch.get() != expectedEpoch || !accessCheck(binding)) return@enqueueSave null
            val content = if (text.isEmpty()) {
                ProtectedChatDraftContent()
            } else {
                encodeText(text) ?: return@enqueueSave null
            }
            if (epoch.get() != expectedEpoch || !accessCheck(binding)) null else content
        }
    }

    private fun isCurrentBinding(binding: String, epoch: Long): Boolean =
        leaseEpoch.get() == epoch && bindingId == binding

    companion object {
        private const val TAG = "ProtectedChatDraft"

        fun privateChat(
            activity: AppCompatActivity,
            editText: EditText,
            drafts: ProtectedChatDraftRepository,
            key: ProtectedChatDraftKey,
            scopeId: String,
            deviceId: String,
            chatId: String,
            canAccess: suspend (String) -> Boolean,
            encodePrivateText: (String) -> com.barkfluff.client.repository.PrivateChatRepository.EncryptedPrivateChatDraft?,
            decodePrivateText: (com.barkfluff.client.repository.PrivateChatRepository.EncryptedPrivateChatDraft) -> String?,
        ) = ProtectedChatComposerDraft(
            activity = activity,
            editText = editText,
            drafts = drafts,
            key = key,
            bindingId = "private-draft-v1",
            canAccess = canAccess,
            encode = { text ->
                withContext(Dispatchers.Default) {
                    encodePrivateText(text)?.let { ProtectedChatDraftContent(ciphertext = it.ciphertext, nonce = it.nonce) }
                }
            },
            decode = { content ->
                val ciphertext = content.ciphertext
                val nonce = content.nonce
                if (ciphertext == null || nonce == null) {
                    null
                } else {
                    withContext(Dispatchers.Default) {
                        decodePrivateText(com.barkfluff.client.repository.PrivateChatRepository.EncryptedPrivateChatDraft(ciphertext, nonce))
                    }
                }
            },
        )

        fun secretChat(
            activity: AppCompatActivity,
            editText: EditText,
            drafts: ProtectedChatDraftRepository,
            key: ProtectedChatDraftKey,
            bindingId: String,
            canAccess: suspend (String) -> Boolean,
        ) = ProtectedChatComposerDraft(
            activity = activity,
            editText = editText,
            drafts = drafts,
            key = key,
            bindingId = bindingId,
            canAccess = canAccess,
            encode = { text -> ProtectedChatDraftContent(plaintext = text) },
            decode = { content -> content.plaintext },
        )
    }
}
