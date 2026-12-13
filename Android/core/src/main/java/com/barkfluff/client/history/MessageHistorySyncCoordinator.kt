package com.barkfluff.client.history

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min
import kotlin.math.pow

/** Чат недоступен или не входит в каталог: ожидание завершается отказом, а не зависает. */
class HistoryChatUnavailableException(val chat: HistoryChatKey) : IllegalStateException("History chat unavailable: ${chat.chatId}")

/** Ошибки, которые повторный запрос того же чата не исправит. Сетевые и прочие временные ошибки сюда не входят. */
private fun Exception.isPersistentChatError(): Boolean = when (this) {
    is MessageHistoryProtocolException -> true
    is StatusException, is StatusRuntimeException -> Status.fromThrowable(this).code in PERSISTENT_CHAT_CODES
    else -> false
}

private val PERSISTENT_CHAT_CODES = setOf(
    Status.Code.DATA_LOSS,
    Status.Code.RESOURCE_EXHAUSTED,
    Status.Code.INTERNAL,
    Status.Code.INVALID_ARGUMENT,
    Status.Code.FAILED_PRECONDITION,
    Status.Code.OUT_OF_RANGE,
)

/** Координатор истории одного аккаунта. Владеет единственным history stream и очередью пересверки. */
class MessageHistorySyncCoordinator(
    private val engine: MessageHistorySyncEngine,
    private val store: MessageHistoryStore,
    private val catalog: suspend () -> List<HistoryChatKey>,
    private val scope: CoroutineScope,
    private val random: () -> Double = { Math.random() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val catalogRefreshMs: Long = DEFAULT_CATALOG_REFRESH_MS,
    private val followWindowMs: Long = DEFAULT_FOLLOW_WINDOW_MS,
    private val followReopenMs: Long = DEFAULT_FOLLOW_REOPEN_MS,
    /** Период ротационных пакетов при чатах сверх [HistoryLimits.MAX_BATCH_CHATS]; каталог этим периодом не управляется. */
    private val rotationMs: Long = DEFAULT_ROTATION_MS,
) : HistorySyncPort {
    private val engineLock = Mutex()
    private val stateLock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val pending = LinkedHashSet<HistoryChatKey>()
    /** Чаты текущего пакета: ожидание не ставит их повторно в очередь, их завершит пакет. */
    private val inFlight = mutableSetOf<HistoryChatKey>()
    /** Чаты, синхронизированные после последнего события: ожидание сразу успешно, пока не пришла инвалидация. */
    private val settled = mutableSetOf<HistoryChatKey>()
    private val waiters = mutableMapOf<HistoryChatKey, MutableList<CompletableDeferred<Result<Unit>>>>()
    private var catalogKeys: Set<HistoryChatKey> = emptySet()
    private var catalogLoaded = false
    private var catalogStale = false
    private var lastCatalogAt = 0L
    private var visible: HistoryChatKey? = null
    private var rotation = 0
    private var failures = 0
    /** Подряд неудачи многочатовых пакетов: после [ISOLATE_AFTER_BATCH_FAILURES] очередь идёт по одному чату. */
    private var batchFailures = 0
    private var isolating = false
    /** Устойчивые неудачи чата в режиме по одному: после [MAX_CHAT_FAILURES] его ожидания отклоняются. */
    private val chatFailures = mutableMapOf<HistoryChatKey, Int>()
    /** Изолированные чаты: устойчивые ошибки исчерпаны. Они не входят в окно follow и ротацию до снятия изоляции. */
    private val isolated = mutableSetOf<HistoryChatKey>()
    /**
     * Чаты, которые сервер уже признал недоступными и которые ещё в каталоге. Повторный UNAVAILABLE для такого чата
     * не перечитывает каталог: каталог не изменился бы от этого. Снимается успешной синхронизацией и исчезновением из каталога.
     */
    private val unavailable = mutableSetOf<HistoryChatKey>()
    private var job: Job? = null
    private var unsupported: MessageHistoryUnsupportedException? = null

    /**
     * Чат, чьё содержимое в кеше изменилось или стало недоступным (коммит пакета, ревалидация, очистка).
     * Окно истории перечитывает кеш по этому сигналу. Переполнение теряет старые ключи, но не новые.
     */
    private val committedEvents = MutableSharedFlow<HistoryChatKey>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val committed: SharedFlow<HistoryChatKey> = committedEvents.asSharedFlow()

    /** Запускает цикл: сначала пересверка каталога, затем чаты из очереди, потом follow по окну каталога. */
    fun start() {
        synchronized(stateLock) {
            if (job?.isActive == true) return
            unsupported = null
            catalogStale = true
        }
        job = scope.launch { run() }
    }

    /** Останавливает цикл и отказывает ожиданиям. Данные не трогает: см. [stopAndPurge]. */
    fun stop() {
        job?.cancel()
        job = null
        failAllWaiters()
    }

    /** Выход из аккаунта: останавливает stream, затем очищает только данные этого аккаунта. */
    suspend fun stopAndPurge() {
        stop()
        engineLock.withLock {
            synchronized(stateLock) {
                pending.clear()
                isolated.clear()
                unavailable.clear()
                catalogKeys = emptySet()
                catalogLoaded = false
                visible = null
            }
            store.purgeAll()
        }
    }

    /** Чат, который сейчас открыт: отправляется в первом батче. */
    fun prioritize(chat: HistoryChatKey?) {
        synchronized(stateLock) { visible = chat }
        wake.trySend(Unit)
    }

    /** Ждёт, пока чат будет синхронизирован или признан недоступным. Уже синхронизированный чат отвечает сразу. */
    override suspend fun await(chat: HistoryChatKey): Result<Unit> {
        val waiter = CompletableDeferred<Result<Unit>>()
        val immediate = synchronized(stateLock) {
            val stopped = unsupported
            when {
                stopped != null -> Result.failure(stopped)
                catalogLoaded && chat !in catalogKeys -> {
                    // Неизвестный чат мог появиться на сервере: каталог перечитывается на следующем шаге цикла.
                    catalogStale = true
                    wake.trySend(Unit)
                    Result.failure(HistoryChatUnavailableException(chat))
                }
                chat in settled -> Result.success(Unit)
                else -> {
                    // Явное ожидание снимает изоляцию: чат получает новые попытки.
                    isolated -= chat
                    waiters.getOrPut(chat) { mutableListOf() } += waiter
                    // Чат из текущего пакета завершит именно этот пакет; повторная постановка не нужна.
                    if (chat !in inFlight) pending += chat
                    null
                }
            }
        }
        if (immediate != null) return immediate
        wake.trySend(Unit)
        return waiter.await()
    }

    /** Событие списка чатов (чат скрыт, приватный чат принят): каталог перечитывается на следующем шаге цикла. */
    fun catalogChanged() {
        synchronized(stateLock) { catalogStale = true }
        wake.trySend(Unit)
    }

    /**
     * Событие Updates: изменение чата требует пересверки от сохранённого anchor. Ключ вне каталога не
     * попадает в очередь и не трогает follow; вместо этого каталог перечитывается (новый чат мог появиться).
     */
    fun invalidate(chat: HistoryChatKey) {
        synchronized(stateLock) {
            if (catalogLoaded && chat !in catalogKeys) {
                catalogStale = true
                failWaitersLocked(chat, HistoryChatUnavailableException(chat))
            } else {
                // Инвалидация снимает изоляцию: чат снова синхронизируется и входит в окно follow.
                isolated -= chat
                settled -= chat
                pending += chat
            }
        }
        wake.trySend(Unit)
    }

    /**
     * Realtime-событие с ревизией контента. Если наблюдаемая ревизия кеша уже не меньше, событие отражено
     * в кеше и повторный sync не нужен; иначе чат ставится в очередь как обычная инвалидация.
     */
    suspend fun invalidateRevision(chat: HistoryChatKey, revision: Long) {
        if (!historyEventNeedsSync(store.anchor(chat)?.observedRevision, revision)) return
        invalidate(chat)
    }

    /** Одиночная ревалидация чанка для ленивой проверки видимого окна. Использует тот же engine lock. */
    override suspend fun validateChunk(chat: HistoryChatKey, chunkId: Long): HistoryValidationOutcome =
        engineLock.withLock {
            engine.validate(chat, chunkId).also { outcome ->
                if (outcome == HistoryValidationOutcome.REPLACED || outcome == HistoryValidationOutcome.UNAVAILABLE) {
                    committedEvents.tryEmit(chat)
                }
            }
        }

    private suspend fun run() {
        // Unsupported останавливает цикл сам: job может быть ещё не присвоен, если отказ пришёл сразу после start().
        while (currentCoroutineContext().isActive && synchronized(stateLock) { unsupported == null }) {
            if (catalogDue() && !refreshCatalog()) {
                synchronized(stateLock) { failures++ }
                backoff()
                continue
            }
            val batch = takeBatch()
            if (batch.isNotEmpty()) {
                syncBatch(batch)
                continue
            }
            val window = idleWindow()
            if (window.isEmpty()) {
                waitForWake(catalogRefreshMs)
                continue
            }
            if (catalogKeys.size > HistoryLimits.MAX_BATCH_CHATS) {
                syncBatch(window)
                waitForWake(rotationMs)
            } else {
                followWindow(window)
            }
        }
    }

    private suspend fun syncBatch(batch: List<HistoryChatKey>) {
        try {
            val outcomes = engineLock.withLock { engine.sync(batch) }
            // Выход из inFlight и итог чата меняются одним блоком: await между ними снова поставил бы чат в очередь.
            val results = synchronized(stateLock) {
                failures = 0
                batchFailures = 0
                batch.forEach { chatFailures.remove(it) }
                inFlight.removeAll(batch.toSet())
                batch.associateWith { chat ->
                    if (outcomes[chat] == HistoryChatOutcome.COMMITTED) {
                        settled += chat
                        unavailable -= chat
                        Result.success(Unit)
                    } else {
                        // Чат признан недоступным впервые: возможно, он исчез из каталога, поэтому каталог перечитывается.
                        settled -= chat
                        if (unavailable.add(chat)) catalogStale = true
                        Result.failure<Unit>(HistoryChatUnavailableException(chat))
                    }
                }
            }
            batch.forEach { chat ->
                val result = results.getValue(chat)
                committedEvents.tryEmit(chat)
                completeWaiters(chat, result)
            }
        } catch (cancelled: CancellationException) {
            requeue(batch)
            throw cancelled
        } catch (unsupportedError: MessageHistoryUnsupportedException) {
            synchronized(stateLock) { unsupported = unsupportedError }
            requeue(batch)
            failAllWaiters(unsupportedError)
        } catch (error: Exception) {
            requeue(batch)
            synchronized(stateLock) {
                failures++
                recordFailureLocked(batch, error)
            }
            backoff()
        }
    }

    /**
     * Устойчивая ошибка (протокол, DATA_LOSS, RESOURCE_EXHAUSTED и др.) учитывается по чатам; временная — нет.
     * Подряд неудачи пакета переводят очередь в режим по одному чату, чтобы испорченный чат не держал остальных.
     * Чат, упавший по одному [MAX_CHAT_FAILURES] раз подряд, отклоняет свои ожидания и покидает очередь.
     */
    private fun recordFailureLocked(batch: List<HistoryChatKey>, error: Exception) {
        if (!error.isPersistentChatError()) return
        if (batch.size > 1) {
            batchFailures++
            if (batchFailures >= ISOLATE_AFTER_BATCH_FAILURES) isolating = true
            return
        }
        val chat = batch.single()
        val attempts = (chatFailures[chat] ?: 0) + 1
        if (attempts < MAX_CHAT_FAILURES) {
            chatFailures[chat] = attempts
            return
        }
        chatFailures.remove(chat)
        pending -= chat
        isolated += chat
        failWaitersLocked(chat, error)
    }

    private suspend fun followWindow(window: List<HistoryChatKey>) {
        // Сигнал, пришедший во время пакета, уже учтён очередью и флагами: он не должен прервать follow сразу.
        wake.tryReceive()
        // Работа в очереди или пересверка каталога важнее follow: поток откроется, когда она будет выполнена.
        if (synchronized(stateLock) { pending.isNotEmpty() || catalogStale }) return
        try {
            // Прерванный follow не ждёт паузы переподключения: очередь берётся на следующем шаге цикла.
            val changed = followUntilWake(window) ?: return
            changed.forEach { invalidate(it) }
            synchronized(stateLock) { failures = 0 }
            // Поток закрылся без изменений: переподключаемся с паузой, а не в плотном цикле.
            if (changed.isEmpty()) waitForWake(followReopenMs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unsupportedError: MessageHistoryUnsupportedException) {
            synchronized(stateLock) { unsupported = unsupportedError }
            failAllWaiters(unsupportedError)
        } catch (error: Exception) {
            synchronized(stateLock) { failures++ }
            backoff()
        }
    }

    /**
     * Follow без engineLock: ревалидация и синхронизация не ждут окно. Появление работы (wake) прерывает follow.
     * Возвращает изменившиеся чаты либо null, если follow прерван. Результат уже закрытого follow не теряется.
     */
    private suspend fun followUntilWake(window: List<HistoryChatKey>): Set<HistoryChatKey>? = coroutineScope {
        val follow = async { engine.follow(window, followWindowMs) }
        val interrupted = select {
            follow.onAwait { false }
            wake.onReceive { true }
        }
        if (!interrupted) return@coroutineScope follow.await()
        follow.cancelAndJoin()
        if (follow.isCancelled) null else follow.getCompleted()
    }

    private fun catalogDue(): Boolean = synchronized(stateLock) {
        !catalogLoaded || catalogStale || clock() - lastCatalogAt >= catalogRefreshMs
    }

    /** Обновляет каталог страницами. Возвращает false при ошибке: цикл повторит её с backoff. */
    private suspend fun refreshCatalog(): Boolean {
        val latest = try {
            catalog().toSet()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return false
        }
        val removed = synchronized(stateLock) {
            val previous = catalogKeys
            catalogKeys = latest
            catalogLoaded = true
            catalogStale = false
            lastCatalogAt = clock()
            val gone = previous - latest
            gone.forEach { chat ->
                pending -= chat
                unavailable -= chat
                failWaitersLocked(chat, HistoryChatUnavailableException(chat))
            }
            // Обновление каталога снимает изоляцию оставшихся чатов: испорченный чат получает новую попытку.
            pending += isolated.filter { it in latest }
            isolated.clear()
            // Новые чаты, включая все чаты после старта, попадают в очередь первичной сверки.
            pending += latest - previous
            gone
        }
        removed.forEach { chat -> engineLock.withLock { store.purgeChat(chat) } }
        return true
    }

    private fun takeBatch(): List<HistoryChatKey> = synchronized(stateLock) {
        val known = mutableListOf<HistoryChatKey>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val chat = iterator.next()
            if (catalogLoaded && chat !in catalogKeys) {
                iterator.remove()
                failWaitersLocked(chat, HistoryChatUnavailableException(chat))
            } else {
                known += chat
            }
        }
        val current = visible
        if (known.isEmpty()) isolating = false
        val limit = if (isolating) 1 else HistoryLimits.MAX_BATCH_CHATS
        val ordered = known.sortedByDescending { it == current }.take(limit)
        pending.removeAll(ordered.toSet())
        inFlight.addAll(ordered)
        ordered
    }

    private fun idleWindow(): List<HistoryChatKey> = synchronized(stateLock) {
        // Изолированные чаты в окно не входят: иначе их устойчивая ошибка роняет follow всех остальных.
        val keys = catalogKeys.filter { it !in isolated }.sortedWith(compareBy({ it.chatId }, { it.chatType.number }))
        if (keys.size <= HistoryLimits.MAX_BATCH_CHATS) {
            keys
        } else {
            val start = (rotation * HistoryLimits.MAX_BATCH_CHATS) % keys.size
            rotation++
            (keys.drop(start) + keys).take(HistoryLimits.MAX_BATCH_CHATS).distinct()
        }
    }

    private fun requeue(batch: List<HistoryChatKey>) {
        synchronized(stateLock) {
            inFlight.removeAll(batch.toSet())
            batch.filter { it in catalogKeys || !catalogLoaded }.forEach { pending += it }
        }
    }

    private suspend fun waitForWake(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { wake.receive() }
    }

    private suspend fun backoff() {
        val attempt = synchronized(stateLock) { failures.coerceAtLeast(1) }
        val base = min(MAX_BACKOFF_MS.toDouble(), BASE_BACKOFF_MS * 2.0.pow(attempt - 1))
        // Пауза прерывается событием (wake): чужая ошибка не задерживает чат, по которому пришла инвалидация.
        waitForWake((base * (0.5 + random() / 2)).toLong())
    }

    private fun completeWaiters(chat: HistoryChatKey, result: Result<Unit>) {
        val list = synchronized(stateLock) { waiters.remove(chat) }.orEmpty()
        list.forEach { it.complete(result) }
    }

    private fun failWaitersLocked(chat: HistoryChatKey, error: Throwable) {
        waiters.remove(chat)?.forEach { it.complete(Result.failure(error)) }
    }

    private fun failAllWaiters(error: Throwable? = null) {
        val all = synchronized(stateLock) {
            val copy = waiters.values.flatten()
            waiters.clear()
            copy
        }
        all.forEach { it.complete(Result.failure(error ?: CancellationException("history stopped"))) }
    }

    companion object {
        const val ISOLATE_AFTER_BATCH_FAILURES = 2
        const val MAX_CHAT_FAILURES = 3
        const val DEFAULT_CATALOG_REFRESH_MS = 300_000L
        const val DEFAULT_ROTATION_MS = 15_000L
        const val DEFAULT_FOLLOW_WINDOW_MS = 180_000L
        const val DEFAULT_FOLLOW_REOPEN_MS = 1_000L
        private const val BASE_BACKOFF_MS = 1_000.0
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
