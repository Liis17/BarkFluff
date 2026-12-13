package com.barkfluff.client

import barkfluff.shared.Shared

/**
 * Заменяет превью ответов окна свежим результатом целиком: ключи вне результата уходят, остальные обновляются.
 * Старый текст превью не остаётся рядом с новым. Возвращает true, если карта изменилась.
 */
internal fun MutableMap<Long, Shared.ReplyInfo>.replaceChunkReplyPreviews(fresh: Map<Long, Shared.ReplyInfo>): Boolean {
    val changed = keys != fresh.keys || fresh.any { (id, info) -> this[id] != info }
    if (!changed) return false
    keys.retainAll(fresh.keys)
    putAll(fresh)
    return true
}
