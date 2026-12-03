package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.cache.mergeCachedEncryptedMessageVersions
import com.barkfluff.client.repository.PrivateChatRepository

/** Owns the decrypted rows rendered by one private-chat screen. All changes publish fresh lists. */
internal class PrivateChatTimeline(private val chatId: String) {
    private val messagesById = linkedMapOf<Long, PrivateChatRepository.DecryptedPrivateMessage>()
    private val deletedMessageIds = mutableSetOf<Long>()

    fun upsert(message: PrivateChatRepository.DecryptedPrivateMessage) = upsertAll(listOf(message))

    fun upsertAll(messages: Iterable<PrivateChatRepository.DecryptedPrivateMessage>) {
        messages.forEach { incoming ->
            val raw = incoming.raw
            if (raw.chatId != chatId || raw.id <= 0L) return@forEach
            if (raw.isDeleted) {
                delete(raw.id)
                return@forEach
            }
            if (raw.id in deletedMessageIds) return@forEach

            val existing = messagesById[raw.id]
            if (existing == null) {
                messagesById[raw.id] = incoming
            } else {
                val selected = mergeCachedEncryptedMessageVersions(existing.raw, raw)
                messagesById[raw.id] = if (selected === raw) incoming else existing
            }
        }
    }

    fun upsertServerPage(
        serverMessages: Iterable<Shared.EncryptedMessage>,
        cacheAcceptedMessages: Iterable<PrivateChatRepository.DecryptedPrivateMessage>,
    ) {
        serverMessages.forEach { message ->
            if (message.chatId == chatId && message.isDeleted) delete(message.id)
        }
        upsertAll(cacheAcceptedMessages)
    }

    fun delete(messageId: Long) {
        if (messageId <= 0L) return
        deletedMessageIds += messageId
        messagesById.remove(messageId)
    }

    fun message(messageId: Long): PrivateChatRepository.DecryptedPrivateMessage? = messagesById[messageId]

    fun snapshot(): List<PrivateChatRepository.DecryptedPrivateMessage> =
        messagesById.values.sortedWith(PRIVATE_MESSAGE_CHRONOLOGY)

    fun visibleIncomingReadCutoff(visibleMessageIds: Collection<Long>, currentUserId: Long): Long? =
        visibleMessageIds.asSequence()
            .distinct()
            .mapNotNull(messagesById::get)
            .filter { message ->
                message.raw.id > 0L && message.raw.senderId != currentUserId &&
                    !message.raw.isDeleted && message.plaintext != null
            }
            .maxOfOrNull { it.raw.id }

    fun clear() {
        messagesById.clear()
        deletedMessageIds.clear()
    }

    private companion object {
        val PRIVATE_MESSAGE_CHRONOLOGY = compareBy<PrivateChatRepository.DecryptedPrivateMessage> {
            it.raw.sentAt.seconds
        }.thenBy { it.raw.sentAt.nanos }.thenBy { it.raw.id }
    }
}

/** Monotonic read-through receipts with one request in flight and retry on the next activation. */
internal class PrivateReadReceiptState {
    private var wasActive = false
    private var lastSuccessfulCutoff = 0L
    private var lastAttemptedInActivePeriod = 0L
    private var failedCutoff = 0L
    private var pendingCutoff = 0L
    private var inFlightCutoff: Long? = null

    fun observe(active: Boolean, eligibleCutoff: Long?): Long? {
        if (!active) {
            wasActive = false
            return null
        }

        if (!wasActive) {
            wasActive = true
            lastAttemptedInActivePeriod = lastSuccessfulCutoff
        }
        if (eligibleCutoff != null && eligibleCutoff > 0L) {
            pendingCutoff = maxOf(pendingCutoff, failedCutoff, eligibleCutoff)
        }
        return reserveNext()
    }

    fun complete(cutoff: Long, succeeded: Boolean, active: Boolean): Long? {
        if (inFlightCutoff != cutoff) return null
        inFlightCutoff = null
        if (succeeded) {
            lastSuccessfulCutoff = maxOf(lastSuccessfulCutoff, cutoff)
            if (failedCutoff <= lastSuccessfulCutoff) failedCutoff = 0L
            if (pendingCutoff <= lastSuccessfulCutoff) pendingCutoff = 0L
        } else {
            failedCutoff = maxOf(failedCutoff, cutoff)
        }
        return observe(active, null)
    }

    fun clear() {
        wasActive = false
        lastSuccessfulCutoff = 0L
        lastAttemptedInActivePeriod = 0L
        failedCutoff = 0L
        pendingCutoff = 0L
        inFlightCutoff = null
    }

    private fun reserveNext(): Long? {
        if (inFlightCutoff != null) return null
        if (pendingCutoff <= lastSuccessfulCutoff || pendingCutoff <= lastAttemptedInActivePeriod) {
            pendingCutoff = 0L
            return null
        }
        return pendingCutoff.also {
            pendingCutoff = 0L
            inFlightCutoff = it
            lastAttemptedInActivePeriod = it
        }
    }
}
