package com.barkfluff.client.utils

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.stickers.StickerPackSection
import com.barkfluff.client.stickers.StickerPanelLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Локальный кэш панели стикеров: последний ответ ListMyStickerPacks и «Недавние» по пользователю.
 * Кэш показывается сразу при открытии панели, а затем заменяется ответом сервера.
 */
object StickerCache {

    private const val TAG = "StickerCache"
    private const val PREFS_NAME = "sticker_cache"
    private const val KEY_PACKS = "my_packs"
    private const val KEY_RECENT_PREFIX = "recent_stickers_"

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** JSON кэша кодируется на IO, не на главном потоке. */
    suspend fun savePacks(packs: List<StickerPackSection>) = withContext(Dispatchers.IO) { storePacks(packs) }

    private fun storePacks(packs: List<StickerPackSection>) {
        if (!::prefs.isInitialized) return
        try {
            prefs.edit().putString(KEY_PACKS, encodePacks(packs)).apply()
            Log.d(TAG, "Saved ${packs.size} packs to cache")
        } catch (e: Exception) {
            Log.e(TAG, "Error saving sticker cache", e)
        }
    }

    /** Разбор JSON кэша выполняется на IO, не на главном потоке. */
    suspend fun loadPacks(): List<StickerPackSection>? = withContext(Dispatchers.IO) { readPacks() }

    private fun readPacks(): List<StickerPackSection>? {
        if (!::prefs.isInitialized) return null
        try {
            val json = prefs.getString(KEY_PACKS, null) ?: return null
            return decodePacks(json).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading sticker cache", e)
            return null
        }
    }

    /** Формат кэша наборов; internal, чтобы round-trip проверялся тестом без Android-контекста. */
    internal fun encodePacks(packs: List<StickerPackSection>): String {
        val arr = JSONArray()
        for (pack in packs) {
            arr.put(JSONObject().apply {
                put("packId", pack.packId)
                put("name", pack.name)
                put("coverStickerId", pack.coverStickerId)
                put("stickers", JSONArray().apply {
                    pack.stickers.forEach { put(stickerToJson(it)) }
                })
            })
        }
        return arr.toString()
    }

    internal fun decodePacks(json: String): List<StickerPackSection> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            val stickersArr = obj.getJSONArray("stickers")
            StickerPackSection(
                packId = obj.getString("packId"),
                name = obj.getString("name"),
                coverStickerId = obj.optString("coverStickerId", ""),
                stickers = (0 until stickersArr.length()).map { jsonToSticker(stickersArr.getJSONObject(it)) },
            )
        }
    }

    /** Удаляет кэш наборов; «Недавние» сохраняются, как и в веб-клиенте. */
    fun clearPacks() {
        if (!::prefs.isInitialized) return
        prefs.edit().remove(KEY_PACKS).apply()
    }

    fun recentStickerIds(userId: Long): List<String> {
        if (!::prefs.isInitialized) return emptyList()
        return try {
            val json = prefs.getString(KEY_RECENT_PREFIX + userId, null) ?: return emptyList()
            val arr = JSONArray(json)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading recent stickers", e)
            emptyList()
        }
    }

    /** Стикер попадает в начало «Недавних»; список ограничен [StickerPanelLayout.RECENT_LIMIT]. */
    fun addRecentSticker(userId: Long, stickerId: String) {
        if (!::prefs.isInitialized || stickerId.isBlank()) return
        val updated = (listOf(stickerId) + recentStickerIds(userId).filterNot { it == stickerId })
            .take(StickerPanelLayout.RECENT_LIMIT)
        try {
            prefs.edit().putString(KEY_RECENT_PREFIX + userId, JSONArray(updated).toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error saving recent stickers", e)
        }
    }

    fun clear() {
        if (!::prefs.isInitialized) return
        prefs.edit().clear().apply()
    }

    private fun stickerToJson(sticker: StickerInfo): JSONObject = JSONObject().apply {
        put("id", sticker.id)
        put("stickerPackId", sticker.stickerPackId)
        put("fileId", sticker.fileId)
        put("previewFileId", sticker.previewFileId)
        put("fileUrl", sticker.fileUrl)
        put("previewUrl", sticker.previewUrl)
        put("emoji", sticker.emoji)
    }

    private fun jsonToSticker(obj: JSONObject): StickerInfo = StickerInfo.newBuilder()
        .setId(obj.getString("id"))
        .setStickerPackId(obj.optString("stickerPackId", ""))
        .setFileId(obj.optString("fileId", ""))
        .setPreviewFileId(obj.optString("previewFileId", ""))
        .setFileUrl(obj.optString("fileUrl", ""))
        .setPreviewUrl(obj.optString("previewUrl", ""))
        .setEmoji(obj.optString("emoji", ""))
        .build()
}
