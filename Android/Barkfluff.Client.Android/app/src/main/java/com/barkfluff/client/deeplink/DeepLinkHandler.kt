package com.barkfluff.client.deeplink

import android.net.Uri
import com.barkfluff.client.stickers.StickerLink

sealed class DeepLinkCommand {
    data class OpenUserChat(val username: String) : DeepLinkCommand()

    /** bf://addstickers/<короткое имя> — окно набора стикеров. */
    data class OpenStickerPack(val shortName: String) : DeepLinkCommand()

    data class OpenSetting(val key: String) : DeepLinkCommand()

    object Unknown : DeepLinkCommand()
}

object DeepLinkHandler {

    /**
     * Парсит URI вида bf://user-username=li_is или bfdev://user-username=li_is
     * Формат: scheme://command=argument
     */
    fun parse(uri: Uri): DeepLinkCommand {
        if (uri.host.equals("addstickers", ignoreCase = true)) {
            return parseStickerPack(uri.pathSegments.firstOrNull())
        }

        // uri.schemeSpecificPart даёт "//user-username=li_is" для bf://user-username=li_is
        val raw = uri.schemeSpecificPart
            ?.removePrefix("//")
            ?.trimEnd('/')
            ?: return DeepLinkCommand.Unknown

        val separatorIndex = raw.indexOf('=')
        if (separatorIndex < 0) return DeepLinkCommand.Unknown

        val command = raw.substring(0, separatorIndex)
        val argument = raw.substring(separatorIndex + 1)

        if (argument.isBlank()) return DeepLinkCommand.Unknown

        return when (command) {
            "settings" -> parseSetting(argument)
            "user-username" -> DeepLinkCommand.OpenUserChat(argument)
            else -> DeepLinkCommand.Unknown
        }
    }

    internal fun parseSetting(key: String): DeepLinkCommand =
        com.barkfluff.client.SettingsIndex.find(key)?.let { DeepLinkCommand.OpenSetting(it.key) }
            ?: DeepLinkCommand.Unknown

    /** Первый сегмент пути bf://addstickers/<короткое имя>. Без android.net.Uri, поэтому проверяется на JVM. */
    internal fun parseStickerPack(firstSegment: String?): DeepLinkCommand {
        val shortName = firstSegment?.let(StickerLink::parseShortName)
        return shortName?.let { DeepLinkCommand.OpenStickerPack(it) } ?: DeepLinkCommand.Unknown
    }
}
