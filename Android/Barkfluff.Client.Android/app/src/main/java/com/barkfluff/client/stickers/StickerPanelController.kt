package com.barkfluff.client.stickers

import com.barkfluff.client.adapter.StickerPanelItem
import com.barkfluff.client.domain.gateway.StickerGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * Панель стикеров: показывает кэш добавленных наборов сразу, затем заменяет его ответом ListMyStickerPacks.
 * Неуспешный запрос оставляет последний успешный снимок и показывает ошибку с повтором.
 * Пустой успешный ответ очищает кэш наборов.
 */
class StickerPanelController(
    private val scope: CoroutineScope,
    private val gateway: StickerGateway,
    private val loadCache: suspend () -> List<StickerPackSection>?,
    private val saveCache: suspend (List<StickerPackSection>) -> Unit,
    private val clearCache: () -> Unit,
    private val recentStickerIds: () -> List<String>,
    private val recentTitle: String,
    private val render: (List<StickerPanelItem>) -> Unit,
) {
    private enum class Status { Loading, Error }

    private var packs: List<StickerPackSection> = emptyList()
    private var status: Status? = null
    private var query: String = ""
    private var requestActive = false
    private var reloadRequested = false
    private var opening = false

    /** Последний ответ сервера получен в этом процессе. */
    var loaded: Boolean = false
        private set

    /**
     * Открытие панели: показывает кэш и перечитывает наборы с сервера.
     * Повторный вызов, пока идёт загрузка кэша или запрос, ничего не меняет.
     */
    fun open() {
        if (requestActive || opening) return
        opening = true
        scope.launch {
            val cached = try {
                loadCache().orEmpty()
            } finally {
                opening = false
            }
            if (!loaded && packs.isEmpty() && cached.isNotEmpty()) {
                packs = cached
            }
            status = if (packs.isEmpty()) Status.Loading else null
            renderCurrent(currentCoroutineContext())
            requestOrQueue()
        }
    }

    /** Наборы изменились (добавлен или удалён): перечитать после текущего запроса, если он идёт. */
    fun onPacksChanged() {
        requestOrQueue()
    }

    private fun requestOrQueue() {
        if (requestActive) reloadRequested = true else startRequest()
    }

    fun retry() {
        if (requestActive || status != Status.Error) return

        val context = scope.coroutineContext
        context.ensureActive()
        status = Status.Loading
        renderCurrent(context)
        startRequest()
    }

    /** Поиск по emoji: перестраивает ленту без нового запроса. */
    fun setQuery(text: String) {
        if (query == text) return
        query = text
        renderCurrent(scope.coroutineContext)
    }

    private fun startRequest() {
        requestActive = true
        scope.launch {
            try {
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val context = currentCoroutineContext()
                context.ensureActive()
                status = Status.Error
                renderCurrent(context)
            } finally {
                requestActive = false
                if (reloadRequested) {
                    reloadRequested = false
                    startRequest()
                }
            }
        }
    }

    private suspend fun refresh() {
        val context = currentCoroutineContext()
        val response = gateway.myPacks()
        context.ensureActive()
        val contents = response.getOrThrow()

        val updated = contents.map {
            StickerPackSection(
                packId = it.pack.id,
                name = it.pack.name,
                coverStickerId = it.pack.coverStickerId,
                stickers = it.stickersList,
            )
        }
        context.ensureActive()
        if (updated.isEmpty()) {
            clearCache()
        } else {
            saveCache(updated)
        }
        context.ensureActive()
        packs = updated
        loaded = true
        status = null
        renderCurrent(context)
    }

    private fun renderCurrent(context: CoroutineContext) {
        context.ensureActive()
        val content = StickerPanelLayout.build(packs, recentStickerIds(), query, recentTitle)
        val items = when (status) {
            Status.Loading -> content + StickerPanelItem.Loading
            Status.Error -> if (content.isEmpty()) listOf(StickerPanelItem.Error) else content + StickerPanelItem.Error
            null -> content.ifEmpty {
                listOf(if (packs.isEmpty() || query.isBlank()) StickerPanelItem.Empty else StickerPanelItem.NoMatches)
            }
        }
        render(items)
    }
}
