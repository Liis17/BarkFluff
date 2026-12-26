package com.barkfluff.client

import android.content.Context
import com.barkfluff.client.data.FolderTabStyle
import com.barkfluff.client.data.GlobalParam

enum class AvatarShape(val fraction: Float) { CIRCLE(.5f), ROUNDED(.25f), SQUARE(0f) }
enum class ChatPalette { DEFAULT, OCEAN, FOREST, BERRY }

data class ChatAppearance(
    val avatar: AvatarShape = AvatarShape.CIRCLE,
    val tails: Boolean = true,
    val coloredReplies: Boolean = false,
    val groupAvatars: Boolean = true,
    val compact: Boolean = false,
    val seconds: Boolean = false,
    val menuOrder: String = "012",
    val alternateIcons: Boolean = false,
    val palette: ChatPalette = ChatPalette.DEFAULT,
) {
    val timePattern get() = if (seconds) "HH:mm:ss" else "HH:mm"
    fun visibleTabs(calls: Boolean) = menuOrder.filter { calls || it != '1' }.map { it.digitToInt() }

    internal fun sameChatListStyle(other: ChatAppearance): Boolean =
        avatar == other.avatar && compact == other.compact && seconds == other.seconds

    internal fun sameMessageStyle(other: ChatAppearance): Boolean =
        sameChatListStyle(other) && tails == other.tails && coloredReplies == other.coloredReplies &&
            groupAvatars == other.groupAvatars && palette == other.palette

    fun corners(radius: Float, density: Float, first: Boolean, last: Boolean, sent: Boolean): FloatArray {
        val big = radius * density
        val mid = big / 2f
        val top = if (first) big else mid
        val bottom = when {
            !last -> mid
            tails -> minOf(8f * density, mid)
            else -> big
        }
        return if (sent) floatArrayOf(big, top, bottom, big) else floatArrayOf(top, big, big, bottom)
    }

    companion object {
        val orders = listOf("012", "021", "102", "120", "201", "210")
    }
}

// Fixed schema. Never serialize preferences, chat identifiers, files or account data.
internal data class AppearancePreset(
    val style: ChatAppearance = ChatAppearance(),
    val radius: Int = 28,
    val sticker: Int = GlobalParam.DEFAULT_STICKER_SIZE_DP,
    val folders: FolderTabStyle = FolderTabStyle.DEFAULT,
    val calls: Boolean = false,
) {
    fun encode(): String = with(style) {
        val bits = listOf(tails, coloredReplies, groupAvatars, compact, seconds, alternateIcons, calls)
            .joinToString("") { if (it) "1" else "0" }
        "BF1-${avatar.name}-$bits-$menuOrder-$radius-$sticker-${folders.storageValue}"
    }

    companion object {
        fun decode(code: String): AppearancePreset? {
            if (code.length > 64) return null
            val parts = code.split('-')
            if (parts.size != 7 || parts[0] != "BF1") return null
            val avatar = AvatarShape.entries.find { it.name == parts[1] } ?: return null
            val bits = parts[2]
            if (bits.length != 7 || bits.any { it != '0' && it != '1' }) return null
            val order = parts[3].takeIf { it in ChatAppearance.orders } ?: return null
            val radius = parts[4].toIntOrNull()?.takeIf { it in 0..30 } ?: return null
            val sticker = parts[5].toIntOrNull()?.takeIf {
                it in GlobalParam.MIN_STICKER_SIZE_DP..GlobalParam.MAX_STICKER_SIZE_DP
            } ?: return null
            val folders = FolderTabStyle.entries.find { it.storageValue == parts[6] } ?: return null
            fun flag(i: Int) = bits[i] == '1'
            return AppearancePreset(
                ChatAppearance(avatar, flag(0), flag(1), flag(2), flag(3), flag(4), order, flag(5)),
                radius, sticker, folders, flag(6)
            )
        }
    }
}

internal class AppearanceStore(context: Context) {
    private val prefs = context.getSharedPreferences("chat_appearance", Context.MODE_PRIVATE)

    var style: ChatAppearance
        get() = AppearancePreset.decode(prefs.getString("style", null).orEmpty())?.style ?: ChatAppearance()
        set(value) = prefs.edit().putString("style", AppearancePreset(value).encode()).apply()

    fun forChat(scope: String?, id: String): ChatAppearance {
        if (scope == null || id.isBlank()) return style
        val name = prefs.getString("palette:$scope:$id", null)
        return style.copy(palette = ChatPalette.entries.find { it.name == name } ?: ChatPalette.DEFAULT)
    }

    fun setPalette(scope: String, id: String, palette: ChatPalette) {
        prefs.edit().putString("palette:$scope:$id", palette.takeUnless { it == ChatPalette.DEFAULT }?.name).apply()
    }
}
