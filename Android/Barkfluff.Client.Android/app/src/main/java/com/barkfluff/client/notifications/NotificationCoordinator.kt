package com.barkfluff.client.notifications

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.NotificationIdEntity
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.OpenChatManager
import com.barkfluff.client.security.AppLockGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Only the channel consumer mutates a session. Timers and media never hold up a push or receipt. */
object NotificationCoordinator {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var session: Session? = null

    @Volatile private var published = emptyMap<String, NotificationCard>()

    init {
        worker.launch {
            for (command in commands) {
                try {
                    command()
                } catch (error: Exception) {
                    Log.e("Notifications", "Notification update failed", error)
                }
            }
        }
    }

    private fun submit(wait: Boolean = false, done: () -> Unit = {}, command: suspend () -> Unit) {
        val completion = if (wait && Looper.myLooper() != Looper.getMainLooper()) CompletableDeferred<Unit>() else null
        commands.trySend {
            try {
                command()
            } finally {
                completion?.complete(Unit)
                done()
            }
        }.getOrThrow()
        if (completion != null) runBlocking { completion.await() }
    }

    private fun update(
        context: Context, scopeId: String, wait: Boolean = false, done: () -> Unit = {},
        action: suspend Session.() -> Unit,
    ) {
        val app = context.applicationContext as BarkFluffApplication
        submit(wait, done) { sessionFor(app, scopeId)?.action() }
    }

    private suspend fun sessionFor(app: BarkFluffApplication, scopeId: String): Session? {
        if (scopeId.isBlank() || CacheScope.from(GlobalParam(app))?.id != scopeId) return null
        session?.takeIf { it.scope == scopeId }?.let { return it }
        session?.stop()
        session = null
        published = emptyMap()
        return Session(app, scopeId).also {
            it.restore()
            session = it
        }
    }

    // A flush only waits for the queue. A scan needs the result of its own command,
    // including failures while opening the session, without changing FCM's contract.
    private suspend fun <T> awaitUpdate(
        context: Context, scopeId: String, current: () -> Boolean, action: suspend Session.() -> T,
    ): T? {
        val app = context.applicationContext as BarkFluffApplication
        val caller = currentCoroutineContext()
        val reply = CompletableDeferred<T?>()
        submit {
            try {
                caller.ensureActive()
                val target = if (current()) sessionFor(app, scopeId) else null
                caller.ensureActive()
                reply.complete(if (target != null && current()) target.action() else null)
            } catch (error: Exception) {
                reply.completeExceptionally(error)
            }
        }
        return reply.await()
    }

    internal fun start(context: Context) {
        val scope = CacheScope.from(GlobalParam(context))?.id ?: return
        update(context, scope) {}
    }

    fun incoming(
        context: Context, input: RegularNotificationInput, fromPush: Boolean,
        activity: suspend () -> Boolean = { false },
    ) {
        val received = SystemClock.elapsedRealtime()
        update(context, input.scopeId, wait = fromPush) {
            receive(input.bounded(), fromPush, received, activity)
        }
    }

    internal fun post(context: Context, input: RegularNotificationInput, senderAvatar: Bitmap?, chatAvatar: Bitmap?) =
        update(context, input.scopeId, wait = true) {
            receive(input.bounded(), true, SystemClock.elapsedRealtime(), { false }, senderAvatar, chatAvatar)
        }

    fun enrich(context: Context, input: RegularNotificationInput, senderAvatar: Bitmap? = null, chatAvatar: Bitmap? = null) =
        update(context, input.scopeId) { enrich(input.bounded(), senderAvatar, chatAvatar) }

    fun read(context: Context, scopeId: String, chatId: String, ids: Set<Long>) {
        val exact = ids.filterTo(hashSetOf()) { it > 0 }
        if (exact.isNotEmpty()) update(context, scopeId) { remove(chatId, exact) }
    }

    fun deleted(context: Context, scopeId: String, chatId: String, messageId: Long) =
        read(context, scopeId, chatId, setOf(messageId))

    fun edited(context: Context, input: RegularNotificationInput) =
        update(context, input.scopeId) { edit(input.bounded()) }

    fun hidden(context: Context, scopeId: String, chatId: String, hiddenAtMillis: Long) =
        update(context, scopeId) { hide(chatId, hiddenAtMillis) }

    fun opened(context: Context, scopeId: String, chatId: String, generation: Long, cutoff: Long) =
        update(context, scopeId) {
            cancelPending(chatId) { true }
            if (generation > 0) dismiss(chatId, generation, cutoff.takeIf { it > 0 } ?: Long.MAX_VALUE)
        }

    fun generation(context: Context, scopeId: String, chatId: String): Long {
        if (CacheScope.from(GlobalParam(context))?.id != scopeId) return 0
        return published[chatId]?.takeIf { it.scopeId == scopeId }?.generation ?: 0
    }

    internal fun flush(context: Context, scopeId: String) = update(context, scopeId, wait = true) {}

    fun activeIds(context: Context, scopeId: String): Map<String, Set<Long>> {
        if (CacheScope.from(GlobalParam(context))?.id != scopeId) return emptyMap()
        flush(context, scopeId)
        return published.filterValues { it.scopeId == scopeId && it.ids.isNotEmpty() }.mapValues { it.value.ids.keys.toSet() }
    }

    /** Take both sets in one command so a timer cannot move a message between two reads. */
    internal suspend fun reconciliationTargets(
        context: Context, scopeId: String, current: () -> Boolean = { true },
    ): Map<String, Map<Long, Long?>> = awaitUpdate(context, scopeId, current) { targets() }.orEmpty()

    internal suspend fun applyReconciliation(
        context: Context, scopeId: String, chatId: String, stillCurrent: () -> Boolean,
        removed: Set<Long>, hiddenAt: Long = 0, edits: List<RegularNotificationInput> = emptyList(),
    ) {
        if (removed.isEmpty() && hiddenAt <= 0 && edits.isEmpty()) return
        val caller = currentCoroutineContext()
        awaitUpdate(context, scopeId, stillCurrent) {
            if (hiddenAt > 0) hide(chatId, hiddenAt)
            caller.ensureActive()
            if (removed.isNotEmpty() && stillCurrent()) remove(chatId, removed)
            for (input in edits) {
                caller.ensureActive()
                if (!stillCurrent()) break
                edit(input.bounded())
            }
        }
    }

    internal fun dismiss(context: Context, target: MessageNotificationTarget, done: () -> Unit = {}) =
        update(context, target.scopeId, done = done) {
            if (target.generation <= 0) return@update
            when (target.kind) {
                NotificationHelper.KIND_SUMMARY -> dismiss(null, target.generation, Long.MAX_VALUE)
                NotificationHelper.KIND_REGULAR -> dismiss(target.chatId, target.generation, target.eventId.toLongOrNull() ?: return@update)
            }
        }

    internal fun dismissChat(context: Context, scopeId: String, chatId: String) =
        update(context, scopeId) {
            cancelPending(chatId) { true }
            dismiss(chatId, Long.MAX_VALUE, Long.MAX_VALUE)
        }

    internal fun readThrough(context: Context, target: MessageNotificationTarget) =
        update(context, target.scopeId) {
            val cutoff = target.eventId.toLongOrNull()?.takeIf { it > 0 } ?: return@update
            val old = card(target.chatId)
            cancelPending(target.chatId) { it.messageId <= cutoff }
            val ids = old.ids.filterValues {
                it.messageId <= cutoff && (target.generation == 0L || it.generation <= target.generation)
            }.keys
            val now = System.currentTimeMillis()
            applyCard(old.remove(ids, now).copy(readThrough = maxOf(old.readThrough, cutoff), expiresAt = now + MARKER_TTL))
        }

    internal fun reply(
        context: Context, scopeId: String, chatId: String, operation: String, body: String,
        status: String?, onlyIfPresent: Boolean,
    ) = update(context, scopeId) {
        applyCard(card(chatId).reply(operation, body, status, onlyIfPresent, System.currentTimeMillis()))
    }

    internal fun error(context: Context, target: MessageNotificationTarget, message: Int) =
        update(context, target.scopeId) {
            val current = card(target.chatId)
            if (current.visible && (target.generation == 0L || target.generation == current.generation)) {
                render(current, error = message)
            }
        }

    internal fun lockChanged(context: Context, locked: Boolean) {
        val scope = CacheScope.from(GlobalParam(context))?.id ?: return
        if (locked) NotificationMedia.revoke(context.applicationContext, scope)
        update(context, scope) { refreshLock(locked) }
    }

    internal fun clear(context: Context, scopeId: String) {
        val app = context.applicationContext as BarkFluffApplication
        NotificationMedia.revoke(app, scopeId)
        submit {
            session?.takeIf { it.scope == scopeId }?.let {
                it.stop()
                session = null
                published = emptyMap()
            }
            NotificationHelper.forgetLegacyKeys(app, scopeId)
            app.chatCacheRepository.clearNotificationScope(scopeId)
        }
    }

    private fun RegularNotificationInput.bounded() = copy(
        text = text.take(2048), senderName = senderName.take(256), chatTitle = chatTitle.take(256),
        timestampMillis = timestampMillis.takeIf { it > 0 } ?: System.currentTimeMillis(),
    )

    private class Pending {
        val inputs = linkedMapOf<Long, RegularNotificationInput>()
        lateinit var timer: Job
    }

    private class Visuals {
        var senderId = 0L
        var sender: Bitmap? = null
        var chat: Bitmap? = null
        var preview: NotificationMedia.Preview? = null
        var job: Job? = null
        fun cancel() = job?.cancel()
    }

    private class Session(val app: BarkFluffApplication, val scope: String) {
        private val cache = app.chatCacheRepository
        private val global = GlobalParam(app)
        private val cards = mutableMapOf<String, NotificationCard>()
        private val pending = mutableMapOf<String, Pending>()
        private val visuals = mutableMapOf<String, Visuals>()
        private var sequence = 0L
        private var nextCleanup = 0L
        private var probing: Deferred<Boolean>? = null

        fun card(chat: String) = cards[chat] ?: NotificationCard(scope, chat)

        fun targets(): Map<String, Map<Long, Long?>> {
            val result = mutableMapOf<String, MutableMap<Long, Long?>>()
            for (card in cards.values) {
                if (!card.visible || card.ids.isEmpty()) continue
                // IDs outside the rendered history need receipts, but no text refresh.
                val revisions = mutableMapOf<Long, Long?>()
                for (id in card.ids.keys) revisions[id] = null
                for (line in card.history) {
                    if (line.operation.isEmpty()) revisions[line.input.messageId] = line.input.historyRevision
                }
                result[card.chatId] = revisions
            }
            for ((chat, batch) in pending) {
                val revisions = result.getOrPut(chat) { mutableMapOf() }
                for ((id, input) in batch.inputs) revisions[id] = input.historyRevision
            }
            return result
        }

        private fun current() = CacheScope.from(global)?.id == scope
        private fun allowed(chat: String) = current() && global.notificationsEnabled &&
            chat !in global.mutedChatIds && !OpenChatManager.isOpen(chat)

        private fun nextGeneration(now: Long): Long {
            sequence = maxOf(sequence + 1, now * 1000)
            return sequence
        }

        private fun publish() {
            published = cards.filterValues { it.visible }
        }

        private fun marker(chat: String, id: Long, now: Long, edit: String? = null) =
            NotificationIdEntity(scope, chat, id, 0, 0, now + MARKER_TTL, edit)

        suspend fun restore() {
            val now = System.currentTimeMillis()
            val manager = app.getSystemService(NotificationManager::class.java)
            val active = manager.activeNotifications.filter {
                val extras = it.notification.extras
                extras.getString(NotificationHelper.EXTRA_SCOPE_ID) == scope &&
                    extras.getString(NotificationHelper.EXTRA_KIND) == NotificationHelper.KIND_REGULAR
            }.associateBy { it.notification.extras.getString(NotificationHelper.EXTRA_CHAT_ID).orEmpty() }
            val legacy = NotificationHelper.legacyShownIds(app, scope)
            cache.notificationTransaction {
                pruneIds(now)
                pruneCards(now)
                val live = active(scope).groupBy { it.chatId }
                for (entity in cards(scope)) {
                    val restored = NotificationCard.restore(entity, live[entity.chatId].orEmpty())
                    sequence = maxOf(sequence, restored.generation)
                    this@Session.cards[entity.chatId] = restored
                }
                for ((chat, notice) in active) {
                    if (chat.isBlank() || chat in this@Session.cards) continue
                    val imported = LockedNotificationSnapshotStore.importCard(app, scope, chat, notice.notification,
                        nextGeneration(now)) ?: continue
                    sequence = maxOf(sequence, imported.generation)
                    this@Session.cards[chat] = imported
                    save(imported.entity())
                    saveIds(imported.ids.values.toList())
                }
                for ((chat, ids) in legacy) {
                    saveIds((ids - card(chat).ids.keys).map { marker(chat, it, now) })
                }
            }
            nextCleanup = now + CLEANUP_INTERVAL
            NotificationHelper.forgetLegacyKeys(app, scope)
            LockedNotificationSnapshotStore.removeScope(app, scope)
            // A cold deleteIntent can arrive after Application.onCreate and after Android has
            // already removed a replacement card. Keep missing rows private until it is handled.
            val missing = cards.values.filter { it.visible && it.chatId !in active }
            missing.forEach { cards.remove(it.chatId) }
            if (missing.isNotEmpty()) {
                orphans.putAll(missing.associateBy { it.chatId })
                worker.launch {
                    delay(3_000)
                    if (current()) submit { if (session === this@Session) retireMissing() }
                }
            }
            publish()
            if (AppLockGate.shouldHideMessageText(app)) NotificationHelper.removeShortcuts(app, scope, active.keys)
            for ((chat, notice) in active) {
                if (notice.tag == null && card(chat).visible) manager.cancel(notice.tag, notice.id)
                if (card(chat).visible) render(card(chat))
            }
            updateSummary()
        }

        private val orphans = mutableMapOf<String, NotificationCard>()

        private suspend fun retireMissing(only: String? = null) {
            for ((chat, old) in orphans.toMap()) {
                if (only != null && only != chat) continue
                val cleared = old.dismiss(Long.MAX_VALUE, Long.MAX_VALUE, System.currentTimeMillis())
                persist(old, cleared)
                orphans.remove(chat)
            }
        }

        suspend fun receive(
            input: RegularNotificationInput, push: Boolean, received: Long, activity: suspend () -> Boolean,
            senderAvatar: Bitmap? = null, chatAvatar: Bitmap? = null,
        ) {
            val chat = input.chatId
            val id = input.messageId
            val now = System.currentTimeMillis()
            if (chat.isBlank() || id <= 0 || input.senderId == global.userId || !allowed(chat)) return
            if (chat in orphans) retireMissing(chat)
            val old = card(chat)
            if (id in old.ids) {
                applyCard(old.update(input, false), force = setAvatars(input, senderAvatar, chatAvatar))
                return
            }
            if (!old.accepts(input, now)) return
            val guard = cache.notificationTransaction { marker(scope, chat, id, now) }
            if (guard != null && guard.edit == null) return
            val incoming = guard?.edit?.let { input.merge(JSONObject(it).input(scope, chat), true) } ?: input
            val batch = pending[chat]
            val merged = batch?.inputs?.get(id)?.merge(incoming, false) ?: incoming
            if (push) {
                cancelPending(chat) { it.messageId == id }
                setAvatars(merged, senderAvatar, chatAvatar)
                deliver(chat, listOf(merged))
                return
            }
            if (batch != null) {
                batch.inputs[id] = merged
                return
            }
            val waiting = Pending()
            pending[chat] = waiting
            waiting.inputs[id] = merged
            // The activity RPC concerns the account, so simultaneous chats share it.
            val probe = probing?.takeIf { it.isActive } ?: worker.async {
                withTimeoutOrNull(300) { runCatching { activity() }.getOrDefault(false) } == true
            }.also { probing = it }
            waiting.timer = worker.launch {
                waitForRealtime(received, SystemClock::elapsedRealtime) { probe.await() }
                submit {
                    if (session === this@Session && pending[chat] === waiting) {
                        pending.remove(chat)
                        deliver(chat, waiting.inputs.values)
                    }
                }
            }
        }

        private suspend fun deliver(chat: String, inputs: Collection<RegularNotificationInput>) {
            if (!allowed(chat)) return
            val now = System.currentTimeMillis()
            var next = card(chat)
            val alert = shouldAlert(next.lastAlert, now)
            for (input in inputs) {
                if (next.accepts(input, now)) next = next.append(input, nextGeneration(now), now, alert)
            }
            applyCard(next, alert = alert)
        }

        fun cancelPending(chat: String, predicate: (RegularNotificationInput) -> Boolean) {
            val waiting = pending[chat] ?: return
            waiting.inputs.values.removeAll(predicate)
            if (waiting.inputs.isEmpty()) {
                waiting.timer.cancel()
                pending.remove(chat)
                if (pending.isEmpty()) probing?.cancel()
            }
        }

        suspend fun enrich(input: RegularNotificationInput, sender: Bitmap?, chat: Bitmap?) {
            if (!allowed(input.chatId)) return
            val old = card(input.chatId)
            val waiting = pending[input.chatId]?.inputs
            val delayed = waiting?.get(input.messageId)
            if (delayed == null && input.messageId !in old.ids) return
            val changed = setAvatars(input, sender, chat)
            if (delayed != null) {
                waiting[input.messageId] = delayed.merge(input, false)
            } else {
                applyCard(old.update(input, false), force = changed)
            }
        }

        private fun setAvatars(input: RegularNotificationInput, sender: Bitmap?, chat: Bitmap?): Boolean {
            if (sender == null && chat == null) return false
            val icons = visuals.getOrPut(input.chatId, ::Visuals)
            if (sender != null) {
                icons.sender = NotificationHelper.thumbnail(sender)
                icons.senderId = input.senderId
            }
            if (chat != null) icons.chat = NotificationHelper.thumbnail(chat)
            return true
        }

        suspend fun edit(input: RegularNotificationInput) {
            val chat = input.chatId
            val id = input.messageId
            val now = System.currentTimeMillis()
            if (id <= 0 || chat.isBlank()) return
            val old = card(chat)
            if (id in old.ids) {
                applyCard(old.update(input, true))
                return
            }
            if (!old.accepts(input, now)) return
            cache.notificationTransaction {
                val guard = marker(scope, chat, id, now)
                if (guard != null && guard.edit == null) return@notificationTransaction
                val edit = guard?.edit?.let { JSONObject(it).input(scope, chat).merge(input, true) } ?: input
                saveIds(listOf(marker(chat, id, now, edit.json().toString())))
            }
            pending[chat]?.inputs?.let { waiting ->
                waiting[id]?.let { waiting[id] = it.merge(input, true) }
            }
        }

        suspend fun remove(chat: String, exact: Set<Long>) {
            if (chat.isBlank()) return
            val old = card(chat)
            val next = old.remove(exact, System.currentTimeMillis())
            applyCard(next, extraMarkers = exact - old.ids.keys)
            // Timer delivery is serialized behind this command. Keep pending IDs
            // available for a retry if the transaction fails.
            cancelPending(chat) { it.messageId in exact }
        }

        suspend fun hide(chat: String, hiddenAt: Long) {
            if (chat.isBlank() || hiddenAt <= 0) return
            val old = card(chat)
            val next = old.hideThrough(hiddenAt, System.currentTimeMillis())
            if (next === old) return
            // persist revokes media only when the selected attachment actually changes.
            if (old.visible && old.ids.size == next.ids.size && old.history.size == next.history.size) {
                persist(old, next)
            } else {
                applyCard(next)
            }
            cancelPending(chat) { it.timestampMillis <= hiddenAt }
        }

        suspend fun dismiss(chat: String?, generation: Long, cutoff: Long) {
            val now = System.currentTimeMillis()
            val targets = if (chat == null) (cards.values + orphans.values).filter { it.incomingCount > 0 }
                else listOf(orphans[chat] ?: card(chat))
            val before = NotificationGroup.from(cards.values)
            for (old in targets) {
                val next = old.dismiss(generation, cutoff, now)
                if (old != next || old.chatId in orphans) persist(old, next)
                orphans.remove(old.chatId)
            }
            publish()
            redraw(before, targets.mapTo(hashSetOf()) { it.chatId }, summaryDismissed = chat == null)
        }

        suspend fun applyCard(
            next: NotificationCard, alert: Boolean = false, force: Boolean = false, extraMarkers: Set<Long> = emptySet(),
        ) {
            if (next.chatId in orphans) retireMissing(next.chatId)
            val old = card(next.chatId)
            if (old == next && !force && extraMarkers.isEmpty()) return
            val before = NotificationGroup.from(cards.values)
            if (old != next || extraMarkers.isNotEmpty()) persist(old, next, extraMarkers)
            if (!old.visible && !next.visible) return
            if (old == next && !force) return
            publish()
            redraw(before, setOf(next.chatId), if (alert) next.chatId else null)
        }

        private suspend fun persist(old: NotificationCard, next: NotificationCard, extra: Set<Long> = emptySet()) {
            val now = System.currentTimeMillis()
            val removed = (old.ids.keys - next.ids.keys) + extra
            val added = next.ids.values.filter { it.messageId !in old.ids }
            cache.notificationTransaction {
                if (now >= nextCleanup) {
                    pruneIds(now)
                    pruneCards(now)
                }
                if (old != next) save(next.entity())
                if (removed.isNotEmpty() || added.isNotEmpty()) {
                    saveIds(added + removed.map { marker(next.chatId, it, now) })
                }
            }
            if (now >= nextCleanup) {
                cards.values.removeAll { !it.visible && it.expiresAt <= now }
                nextCleanup = now + CLEANUP_INTERVAL
            }
            if (old != next || next.visible) cards[next.chatId] = next
            val previous = old.attachment
            if (previous != null && next.attachment?.sameAttachment(previous) != true) revoke(next.chatId)
        }

        private fun redraw(
            before: NotificationGroup, changed: Set<String>, alert: String? = null, summaryDismissed: Boolean = false,
        ) {
            if (!current()) return
            val group = NotificationGroup.from(cards.values)
            val regroup = before.grouped != group.grouped
            changed.filterNot { card(it).visible }.forEach { chat ->
                revoke(chat)
                NotificationHelper.cancelRegular(app, scope, chat)
            }
            cards.values.filter { it.visible && (it.chatId in changed || regroup) }
                .forEach { render(it, it.chatId == alert) }
            if (summaryDismissed || before != group) updateSummary()
        }

        private fun updateSummary() = NotificationHelper.summary(app, scope, NotificationGroup.from(cards.values))

        fun render(card: NotificationCard, alert: Boolean = false, error: Int? = null) {
            if (!current()) return
            val chat = card.chatId
            val icons = visuals.getOrPut(chat, ::Visuals)
            val latest = card.history.lastOrNull { it.operation.isEmpty() }
            val grouped = card.incomingCount > 0 && NotificationGroup.from(cards.values).grouped
            val locked = AppLockGate.isContentLocked(app)
            NotificationHelper.render(app, card, grouped, alert,
                icons.sender.takeIf { icons.senderId == latest?.input?.senderId }, icons.chat,
                if (locked) null else icons.preview, error)
            if (locked || icons.job != null) return
            val line = card.attachment ?: return
            icons.job = worker.launch {
                val media = NotificationMedia.load(app, line.input) ?: return@launch
                submit {
                    if (session !== this@Session || visuals[chat] !== icons || !allowed(chat) ||
                        AppLockGate.isContentLocked(app)) return@submit
                    val current = card(chat)
                    if (current.attachment?.sameAttachment(line) != true) return@submit
                    icons.preview = media
                    render(current)
                }
            }
        }

        private fun NotificationLine.sameAttachment(other: NotificationLine) =
            generation == other.generation && input.messageId == other.input.messageId &&
                input.historyRevision == other.input.historyRevision && input.editedAtMillis == other.input.editedAtMillis &&
                input.fileId == other.input.fileId && input.previewFileId == other.input.previewFileId &&
                input.originServer == other.input.originServer && input.attachmentKind == other.input.attachmentKind

        private fun revoke(chat: String) {
            visuals.remove(chat)?.cancel()
            NotificationMedia.revoke(app, scope, chat)
        }

        fun refreshLock(locked: Boolean) {
            if (locked) {
                visuals.values.forEach { it.cancel() }
                visuals.clear()
                NotificationMedia.revoke(app, scope)
                if (AppLockGate.shouldHideMessageText(app)) NotificationHelper.removeShortcuts(app, scope, cards.keys)
            }
            cards.values.filter { it.visible }.forEach { render(it) }
            updateSummary()
        }

        fun stop() {
            probing?.cancel()
            pending.values.forEach { it.timer.cancel() }
            visuals.values.forEach { it.cancel() }
            NotificationMedia.revoke(app, scope)
            cards.values.filter { it.visible }.forEach { NotificationHelper.cancelRegular(app, scope, it.chatId) }
            NotificationHelper.summary(app, scope, NotificationGroup.from(emptyList()))
            NotificationHelper.removeShortcuts(app, scope, cards.keys)
        }
    }

    private const val CLEANUP_INTERVAL = 60 * 60 * 1000L
}

internal suspend fun waitForRealtime(received: Long, now: () -> Long, activity: suspend () -> Boolean) {
    val active = withTimeoutOrNull(300) { runCatching { activity() }.getOrDefault(false) } == true
    delay((if (active) 3000L else 1000L) - (now() - received))
}
