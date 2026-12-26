package com.barkfluff.client.data

data class NotificationDismissal(val ids: Set<Long>, val reconcile: Boolean)

/** A legacy watermark can only confirm its endpoint. Never infer a contiguous range. */
fun notificationDismissal(data: Map<String, String>): NotificationDismissal {
    val exact = data["message_ids"]
    if (exact == null) {
        val id = data["message_id"]?.toLongOrNull()?.takeIf { it > 0 }
        return NotificationDismissal(setOfNotNull(id), reconcile = true)
    }
    val ids = mutableSetOf<Long>()
    var invalid = false
    for (item in exact.split(',')) {
        val id = item.trim().toLongOrNull()
        if (id != null && id > 0) ids += id else invalid = true
    }
    return NotificationDismissal(ids, reconcile = invalid)
}
