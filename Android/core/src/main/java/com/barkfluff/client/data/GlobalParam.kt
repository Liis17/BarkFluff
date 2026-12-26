package com.barkfluff.client.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.barkfluff.client.bft.BftServiceEndpoint
import com.barkfluff.client.utils.NetworkUtils
import com.barkfluff.client.domain.media.AutoDownloadMode
import com.barkfluff.client.domain.media.AutoDownloadSettings
import java.security.SecureRandom
import java.util.UUID

/**
 * Глобальные параметры приложения
 * Аналог GlobalParam из WPF клиента
 */
class GlobalParam(private val context: Context) {

    val sharedPreferences: SharedPreferences by lazy {
        context.getSharedPreferences("barkfluff_prefs", Context.MODE_PRIVATE)
    }

    private val securePreferences: SharedPreferences
        get() = securePreferences(context)

    /** Keystore-backed storage for local lock grants and notification snapshots. */
    val appLockSecurePreferences: SharedPreferences by lazy {
        appLockSecurePreferences(context)
    }

    // Приложение
    var autoDownloadSettings: AutoDownloadSettings
        get() = AutoDownloadSettings(
            modes = AutoDownloadSettings.TYPES.mapNotNull { type ->
                val name = sharedPreferences.getString("$KEY_AUTO_DOWNLOAD_PREFIX${type.name}", null)
                AutoDownloadMode.entries.find { it.name == name }?.let { type to it }
            }.toMap(),
            maxSizeMb = sharedPreferences.getInt(KEY_AUTO_DOWNLOAD_LIMIT, 2).coerceIn(1, 512),
        )
        set(value) {
            sharedPreferences.edit().apply {
                AutoDownloadSettings.TYPES.forEach { type ->
                    putString("$KEY_AUTO_DOWNLOAD_PREFIX${type.name}", value.mode(type).name)
                }
                putInt(KEY_AUTO_DOWNLOAD_LIMIT, value.maxSizeMb)
            }.apply()
        }

    var socketBeacon: String
        get() = sharedPreferences.getString(KEY_SOCKET_BEACON, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_BEACON, value).apply()

    var socketUsers: String
        get() = sharedPreferences.getString(KEY_SOCKET_USERS, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_USERS, value).apply()

    var socketIdentity: String
        get() = sharedPreferences.getString(KEY_SOCKET_IDENTITY, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_IDENTITY, value).apply()

    var socketFiles: String
        get() = sharedPreferences.getString(KEY_SOCKET_FILES, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_FILES, value).apply()

    /**
     * Отдельный публичный origin файлового HTTP ноды ('https://files2.example.com').
     * Пусто — нода такого адреса не объявила, файлы качаются по ссылкам как есть.
     */
    var socketFilesMedia: String
        get() = sharedPreferences.getString(KEY_SOCKET_FILES_MEDIA, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_FILES_MEDIA, value).apply()

    var socketMessages: String
        get() = sharedPreferences.getString(KEY_SOCKET_MESSAGES, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_MESSAGES, value).apply()

    var socketUpdates: String
        get() = sharedPreferences.getString(KEY_SOCKET_UPDATES, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_UPDATES, value).apply()

    var socketOnliner: String
        get() = sharedPreferences.getString(KEY_SOCKET_ONLINER, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_ONLINER, value).apply()

    var socketFastAuth: String
        get() = sharedPreferences.getString(KEY_SOCKET_FAST_AUTH, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_FAST_AUTH, value).apply()

    var socketCalls: String
        get() = sharedPreferences.getString(KEY_SOCKET_CALLS, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SOCKET_CALLS, value).apply()

    /** Logical BFT service mapping; proxy mode never rewrites these saved endpoint values. */
    val bftServiceEndpoints: List<BftServiceEndpoint>
        get() = listOf(
            BftServiceEndpoint(1, socketBeacon),
            BftServiceEndpoint(2, socketIdentity),
            BftServiceEndpoint(3, socketUsers),
            BftServiceEndpoint(4, socketMessages),
            BftServiceEndpoint(5, socketFiles),
            BftServiceEndpoint(6, socketFilesMedia),
            BftServiceEndpoint(7, socketUpdates),
            BftServiceEndpoint(8, socketOnliner),
            BftServiceEndpoint(9, socketFastAuth),
            BftServiceEndpoint(10, socketCalls)
        ).filter { it.address.isNotBlank() }

    var livekitUrl: String
        get() = sharedPreferences.getString(KEY_LIVEKIT_URL, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_LIVEKIT_URL, value).apply()

    var serverName: String
        get() = sharedPreferences.getString(KEY_SERVER_NAME, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SERVER_NAME, value).apply()

    var serverDescription: String
        get() = sharedPreferences.getString(KEY_SERVER_DESCRIPTION, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_SERVER_DESCRIPTION, value).apply()

    var deviceId: String
        get() {
            var id = sharedPreferences.getString(KEY_DEVICE_ID, null)
            if (id == null) {
                id = UUID.randomUUID().toString()
                sharedPreferences.edit().putString(KEY_DEVICE_ID, id).apply()
            }
            return id
        }
        set(value) = sharedPreferences.edit().putString(KEY_DEVICE_ID, value).apply()

    var machineName: String
        get() = sharedPreferences.getString(KEY_MACHINE_NAME, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_MACHINE_NAME, value).apply()

    var ipAddress: String
        get() = sharedPreferences.getString(KEY_IP_ADDRESS, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_IP_ADDRESS, value).apply()

    var colors: ClientColors
        get() {
            val lite = sharedPreferences.getString(KEY_COLOR_LITE, "") ?: ""
            val main = sharedPreferences.getString(KEY_COLOR_MAIN, "") ?: ""
            val hard = sharedPreferences.getString(KEY_COLOR_HARD, "") ?: ""
            return ClientColors(lite, main, hard)
        }
        set(value) {
            sharedPreferences.edit().apply {
                putString(KEY_COLOR_LITE, value.liteHex)
                putString(KEY_COLOR_MAIN, value.mainHex)
                putString(KEY_COLOR_HARD, value.hardHex)
            }.apply()
        }

    // Пользователь — токены хранятся в зашифрованном хранилище
    var refreshToken: String?
        get() = securePreferences.getString(KEY_REFRESH_TOKEN, null)
        set(value) = securePreferences.edit().putString(KEY_REFRESH_TOKEN, value).apply()

    var accessToken: String?
        get() = securePreferences.getString(KEY_ACCESS_TOKEN, null)
        set(value) = securePreferences.edit().putString(KEY_ACCESS_TOKEN, value).apply()

    var accessTokenExpiration: Long
        get() = securePreferences.getLong(KEY_ACCESS_TOKEN_EXPIRATION, 0L)
        set(value) = securePreferences.edit().putLong(KEY_ACCESS_TOKEN_EXPIRATION, value).apply()

    var refreshTokenExpiration: Long
        get() = securePreferences.getLong(KEY_REFRESH_TOKEN_EXPIRATION, 0L)
        set(value) = securePreferences.edit().putLong(KEY_REFRESH_TOKEN_EXPIRATION, value).apply()

    var userId: Long
        get() = sharedPreferences.getLong(KEY_USER_ID, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_USER_ID, value).apply()

    var userName: String
        get() = sharedPreferences.getString(KEY_USER_NAME, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_USER_NAME, value).apply()

    var firstName: String
        get() = sharedPreferences.getString(KEY_FIRST_NAME, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_FIRST_NAME, value).apply()

    var lastName: String
        get() = sharedPreferences.getString(KEY_LAST_NAME, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_LAST_NAME, value).apply()

    var description: String
        get() = sharedPreferences.getString(KEY_DESCRIPTION, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_DESCRIPTION, value).apply()

    var email: String
        get() = sharedPreferences.getString(KEY_EMAIL, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_EMAIL, value).apply()

    var pictureId: String
        get() = sharedPreferences.getString(KEY_PICTURE_ID, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_PICTURE_ID, value).apply()

    var pictureFileId: String
        get() = sharedPreferences.getString(KEY_PICTURE_FILE_ID, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_PICTURE_FILE_ID, value).apply()

    var picturePreviewFileId: String
        get() = sharedPreferences.getString(KEY_PICTURE_PREVIEW_FILE_ID, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_PICTURE_PREVIEW_FILE_ID, value).apply()

    var pictureUrl: String
        get() = sharedPreferences.getString(KEY_PICTURE_URL, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_PICTURE_URL, value).apply()

    var picturePreviewUrl: String
        get() = sharedPreferences.getString(KEY_PICTURE_PREVIEW_URL, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_PICTURE_PREVIEW_URL, value).apply()

    var profilePictureUrl: String
        get() = sharedPreferences.getString(KEY_PROFILE_PICTURE_URL, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_PROFILE_PICTURE_URL, value).apply()

    var registrationDate: Long
        get() = sharedPreferences.getLong(KEY_REGISTRATION_DATE, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_REGISTRATION_DATE, value).apply()

    var notificationsEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_NOTIFICATIONS_ENABLED, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_NOTIFICATIONS_ENABLED, value).apply()

    var firebaseToken: String
        get() = sharedPreferences.getString(KEY_FIREBASE_TOKEN, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_FIREBASE_TOKEN, value).apply()

    /** Локальный кэш chatId замьюченных чатов — guard для подавления локальных уведомлений. */
    var mutedChatIds: Set<String>
        get() = sharedPreferences.getStringSet(KEY_MUTED_CHAT_IDS, emptySet()) ?: emptySet()
        set(value) = sharedPreferences.edit().putStringSet(KEY_MUTED_CHAT_IDS, value).apply()

    /** Добавить/убрать один чат из локального кэша mute. */
    fun setChatMutedLocal(chatId: String, muted: Boolean) {
        val current = mutedChatIds.toMutableSet()
        if (muted) current.add(chatId) else current.remove(chatId)
        mutedChatIds = current
    }

    // --- Персонализация (локальные параметры) ---

    /** Закругление пузырей сообщений, 0..30 (dp). По умолчанию 28 (макет M3E). */
    var chatMessageCornerRadius: Int
        get() = sharedPreferences.getInt(KEY_CHAT_CORNER_RADIUS, 28)
        set(value) = sharedPreferences.edit().putInt(KEY_CHAT_CORNER_RADIUS, value).apply()

    /** Кэш синхронизируемого глобального фона чатов (пусто = нет фона). */
    var chatBackgroundFileId: String
        get() = sharedPreferences.getString(KEY_CHAT_BACKGROUND_FILE_ID, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_CHAT_BACKGROUND_FILE_ID, value).apply()

    /** Персональные переопределения фонов вида chatId|fileId, загруженные с сервера. */
    var chatBackgroundOverrides: Map<String, String>
        get() = sharedPreferences.getStringSet(KEY_CHAT_BACKGROUND_OVERRIDES, emptySet())
            ?.mapNotNull { item ->
                val delimiter = item.indexOf('|')
                if (delimiter > 0 && delimiter < item.lastIndex) {
                    canonicalChatId(item.substring(0, delimiter)) to item.substring(delimiter + 1)
                } else null
            }
            ?.toMap()
            ?: emptyMap()
        set(value) = sharedPreferences.edit()
            .putStringSet(
                KEY_CHAT_BACKGROUND_OVERRIDES,
                value.map { (chatId, fileId) -> "${canonicalChatId(chatId)}|$fileId" }.toSet()
            )
            .apply()

    fun chatBackgroundFileIdFor(chatId: String): String =
        chatBackgroundOverrides[canonicalChatId(chatId)] ?: chatBackgroundFileId

    fun setChatBackgroundOverride(chatId: String, fileId: String) {
        val updated = chatBackgroundOverrides.toMutableMap()
        val key = canonicalChatId(chatId)
        if (fileId.isBlank()) updated.remove(key) else updated[key] = fileId
        chatBackgroundOverrides = updated
    }

    fun applyChatBackgroundSettings(globalFileId: String, overrides: Map<String, String>) {
        chatBackgroundFileId = globalFileId
        chatBackgroundOverrides = overrides
    }

    private fun canonicalChatId(chatId: String): String =
        runCatching { UUID.fromString(chatId).toString() }.getOrDefault(chatId)

    /** Применять ли блюр к фону чата. */
    var chatBackgroundBlur: Boolean
        get() = sharedPreferences.getBoolean(KEY_CHAT_BACKGROUND_BLUR, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_CHAT_BACKGROUND_BLUR, value).apply()

    /** Сила размытия фона чата, 0..25 (в dp-единицах для RenderEffect). По умолчанию 10. */
    var chatBackgroundBlurRadius: Int
        get() = sharedPreferences.getInt(KEY_CHAT_BACKGROUND_BLUR_RADIUS, 10)
        set(value) = sharedPreferences.edit().putInt(KEY_CHAT_BACKGROUND_BLUR_RADIUS, value).apply()

    /** Локальное кадрирование картинки фона [fileId]; не синхронизируется между устройствами. */
    fun chatBackgroundCrop(fileId: String): ChatBackgroundCrop =
        if (fileId.isBlank()) ChatBackgroundCrop.DEFAULT
        else ChatBackgroundCrop.decode(sharedPreferences.getString(KEY_CHAT_BACKGROUND_CROP_PREFIX + fileId, null))

    /** Сохраняет кадрирование; кадрирование по умолчанию или null удаляет запись. */
    fun setChatBackgroundCrop(fileId: String, crop: ChatBackgroundCrop?) {
        if (fileId.isBlank()) return
        val key = KEY_CHAT_BACKGROUND_CROP_PREFIX + fileId
        if (crop == null || crop == ChatBackgroundCrop.DEFAULT) sharedPreferences.edit().remove(key).apply()
        else sharedPreferences.edit().putString(key, crop.encode()).apply()
    }

    /** Затемнение фона чата, 0..100 (%). 0 = прозрачно, 100 = чёрный. По умолчанию 0. */
    var chatBackgroundDim: Int
        get() = sharedPreferences.getInt(KEY_CHAT_BACKGROUND_DIM, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_CHAT_BACKGROUND_DIM, value).apply()

    /**
     * Стиль вкладок папок. При первом чтении без сохранённого значения переносит старый
     * переключатель компактных папок и удаляет оба legacy-ключа.
     */
    var folderTabStyle: FolderTabStyle
        get() {
            sharedPreferences.getString(KEY_FOLDER_TAB_STYLE, null)?.let { return FolderTabStyle.fromStorage(it) }
            val legacyCompact = if (sharedPreferences.contains(KEY_COMPACT_FOLDERS)) {
                sharedPreferences.getBoolean(KEY_COMPACT_FOLDERS, false)
            } else {
                null
            }
            val migrated = migrateFolderTabStyle(legacyCompact)
            sharedPreferences.edit()
                .putString(KEY_FOLDER_TAB_STYLE, migrated.storageValue)
                .remove(KEY_COMPACT_FOLDERS)
                .remove(KEY_FOLDER_TABS_NO_OUTLINE)
                .apply()
            return migrated
        }
        set(value) = sharedPreferences.edit().putString(KEY_FOLDER_TAB_STYLE, value.storageValue).apply()

    var showEmptyFolders: Boolean
        get() = sharedPreferences.getBoolean(KEY_SHOW_EMPTY_FOLDERS, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_SHOW_EMPTY_FOLDERS, value).apply()

    /** Убирать чаты, входящие хотя бы в одну папку, из вкладки «Все чаты». По умолчанию false. */
    var excludeFolderChatsFromAll: Boolean
        get() = sharedPreferences.getBoolean(KEY_EXCLUDE_FOLDER_CHATS_FROM_ALL, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_EXCLUDE_FOLDER_CHATS_FROM_ALL, value).apply()

    /** Legacy: вкладка «Чаты» обязательна и всегда показывается. */
    var mainTabChatsVisible: Boolean
        get() = sharedPreferences.getBoolean(KEY_MAIN_TAB_CHATS_VISIBLE, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_MAIN_TAB_CHATS_VISIBLE, value).apply()

    /** Показывать вкладку «Звонки» в главной нижней панели. По умолчанию скрыта. */
    var mainTabCallsVisible: Boolean
        get() = sharedPreferences.getBoolean(KEY_MAIN_TAB_CALLS_VISIBLE, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_MAIN_TAB_CALLS_VISIBLE, value).apply()

    /** Legacy: вкладка «Профиль» обязательна и всегда показывается. */
    var mainTabProfileVisible: Boolean
        get() = sharedPreferences.getBoolean(KEY_MAIN_TAB_PROFILE_VISIBLE, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_MAIN_TAB_PROFILE_VISIBLE, value).apply()

    /** Отображать last seen как относительное время, иначе как абсолютное время. */
    var relativeOnlineTime: Boolean
        get() = sharedPreferences.getBoolean(KEY_RELATIVE_ONLINE_TIME, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_RELATIVE_ONLINE_TIME, value).apply()

    /** Размер стикера в чате в dp. */
    var chatStickerSizeDp: Int
        get() = sharedPreferences.getInt(KEY_CHAT_STICKER_SIZE_DP, DEFAULT_STICKER_SIZE_DP)
        set(value) = sharedPreferences.edit()
            .putInt(KEY_CHAT_STICKER_SIZE_DP, value.coerceIn(MIN_STICKER_SIZE_DP, MAX_STICKER_SIZE_DP))
            .apply()

    /**
     * Вкладки наборов стикеров в панели: снизу (по умолчанию) или слева.
     * Прежний булев ключ [KEY_STICKER_TABS_SIDE] читается, пока новый ключ не записан.
     */
    var stickerTabsLayout: StickerTabsLayout
        get() {
            sharedPreferences.getString(KEY_STICKER_TABS_LAYOUT, null)?.let { stored ->
                return runCatching { StickerTabsLayout.valueOf(stored) }.getOrDefault(StickerTabsLayout.BOTTOM)
            }
            return if (sharedPreferences.getBoolean(KEY_STICKER_TABS_SIDE, false)) StickerTabsLayout.SIDE else StickerTabsLayout.BOTTOM
        }
        set(value) = sharedPreferences.edit().putString(KEY_STICKER_TABS_LAYOUT, value.name).apply()

    /** Язык приложения: "system" (по умолчанию) — использовать локаль устройства, "ru" / "en" / "de" / "es" / "zh-CN" — переопределение. */
    var appLanguage: String
        get() = sharedPreferences.getString(KEY_APP_LANGUAGE, LANGUAGE_SYSTEM) ?: LANGUAGE_SYSTEM
        set(value) = sharedPreferences.edit().putString(KEY_APP_LANGUAGE, value).apply()

    /**
     * Редакция юридических документов, принятая пользователем (дата из markdown-заголовка
     * «Последнее обновление»). Пустая строка — согласие ещё не давалось. Хранится именно
     * редакция, а не флаг: при обновлении соглашения согласие нужно запросить заново.
     */
    var acceptedLegalRevision: String
        get() = sharedPreferences.getString(KEY_ACCEPTED_LEGAL_REVISION, "") ?: ""
        set(value) = sharedPreferences.edit().putString(KEY_ACCEPTED_LEGAL_REVISION, value).apply()

    // --- Тестирование (dev/QA-флаги) ---

    /** Показывать UserId/ChatId в карточке профиля собеседника. */
    var showIdsInProfile: Boolean
        get() = sharedPreferences.getBoolean(KEY_TESTING_SHOW_IDS, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_TESTING_SHOW_IDS, value).apply()

    /** Показывать диагностические адреса микросервисов на экране «О приложении». */
    var showServerAddressesInAbout: Boolean
        get() = sharedPreferences.getBoolean(KEY_TESTING_SHOW_SERVER_ADDRESSES, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_TESTING_SHOW_SERVER_ADDRESSES, value).apply()

    var showTechnicalInfo: Boolean
        get() = sharedPreferences.getBoolean(KEY_TESTING_TECHNICAL_INFO, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_TESTING_TECHNICAL_INFO, value).apply()

    /** Флаг для отложенного secret-chat flow. Пункт UI пока намеренно не показывается. */
    var secretChatsEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_TESTING_SECRET_CHATS, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_TESTING_SECRET_CHATS, value).apply()

    /** Показывать экспериментальный пункт создания приватного чата. */
    var privateChatsEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_TESTING_PRIVATE_CHATS, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_TESTING_PRIVATE_CHATS, value).apply()

    // --- Отложенная очистка APK обновления ---

    /** Абсолютный путь к скачанному APK обновления, который нужно удалить после установки. */
    var pendingUpdateApkPath: String?
        get() = sharedPreferences.getString(KEY_PENDING_UPDATE_APK_PATH, null)
        set(value) = sharedPreferences.edit().putString(KEY_PENDING_UPDATE_APK_PATH, value).apply()

    /** DownloadManager ID последней загрузки обновления (для DownloadManager.remove). -1 = нет. */
    var pendingUpdateDownloadId: Long
        get() = sharedPreferences.getLong(KEY_PENDING_UPDATE_DOWNLOAD_ID, -1L)
        set(value) = sharedPreferences.edit().putLong(KEY_PENDING_UPDATE_DOWNLOAD_ID, value).apply()

    /** Сбрасывает оба параметра отложенной очистки APK. */
    fun clearPendingUpdate() {
        sharedPreferences.edit()
            .remove(KEY_PENDING_UPDATE_APK_PATH)
            .remove(KEY_PENDING_UPDATE_DOWNLOAD_ID)
            .apply()
    }

    /**
     * Очищает все данные аккаунта при разлогине.
     * Сохраняет только адреса сервера (socket_*, server_name, server_description).
     * device_id удаляется — пересоздаётся автоматически при следующем запросе deviceId.
     */
    fun clearUserData() {
        // Сохраняем адреса сервера
        val beacon = socketBeacon
        val users = socketUsers
        val identity = socketIdentity
        val files = socketFiles
        val filesMedia = socketFilesMedia
        val messages = socketMessages
        val updates = socketUpdates
        val onliner = socketOnliner
        val fastAuth = socketFastAuth
        val calls = socketCalls
        val livekit = livekitUrl
        val serverNameVal = serverName
        val serverDescVal = serverDescription
        val language = appLanguage

        // Полная очистка sharedPreferences
        // A queued legacy push may survive logout and arrive under a different account.
        sharedPreferences.edit().clear().putBoolean(PushRegistration.VERIFY_LEGACY, true).apply()

        // Восстанавливаем только адреса сервера и выбранный язык приложения
        sharedPreferences.edit().apply {
            if (beacon.isNotBlank()) putString(KEY_SOCKET_BEACON, beacon)
            if (users.isNotBlank()) putString(KEY_SOCKET_USERS, users)
            if (identity.isNotBlank()) putString(KEY_SOCKET_IDENTITY, identity)
            if (files.isNotBlank()) putString(KEY_SOCKET_FILES, files)
            if (filesMedia.isNotBlank()) putString(KEY_SOCKET_FILES_MEDIA, filesMedia)
            if (messages.isNotBlank()) putString(KEY_SOCKET_MESSAGES, messages)
            if (updates.isNotBlank()) putString(KEY_SOCKET_UPDATES, updates)
            if (onliner.isNotBlank()) putString(KEY_SOCKET_ONLINER, onliner)
            if (fastAuth.isNotBlank()) putString(KEY_SOCKET_FAST_AUTH, fastAuth)
            if (calls.isNotBlank()) putString(KEY_SOCKET_CALLS, calls)
            if (livekit.isNotBlank()) putString(KEY_LIVEKIT_URL, livekit)
            if (serverNameVal.isNotBlank()) putString(KEY_SERVER_NAME, serverNameVal)
            if (serverDescVal.isNotBlank()) putString(KEY_SERVER_DESCRIPTION, serverDescVal)
            putString(KEY_APP_LANGUAGE, language)
        }.apply()

        // Полная очистка зашифрованных настроек (токены)
        securePreferences.edit().clear().apply()
        // A logout revokes local access grants without deleting per-account lock preferences.
        runCatching { appLockSecurePreferences.edit().clear().commit() }
    }

    companion object {
        // EncryptedSharedPreferences.create decrypts its keyset through Android Keystore. GlobalParam is
        // created ad hoc in many places, so one instance per process avoids repeating that on every read.
        @Volatile
        private var sharedSecurePreferences: SharedPreferences? = null

        @Volatile
        private var sharedAppLockSecurePreferences: SharedPreferences? = null

        private fun securePreferences(context: Context): SharedPreferences =
            sharedSecurePreferences ?: synchronized(this) {
                sharedSecurePreferences ?: EncryptedSharedPreferences.create(
                    "barkfluff_secure_prefs",
                    MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                    context.applicationContext,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                ).also { sharedSecurePreferences = it }
            }

        private fun appLockSecurePreferences(context: Context): SharedPreferences =
            sharedAppLockSecurePreferences ?: synchronized(this) {
                sharedAppLockSecurePreferences ?: EncryptedSharedPreferences.create(
                    "barkfluff_app_lock_secure_prefs",
                    MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                    context.applicationContext,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                ).also { sharedAppLockSecurePreferences = it }
            }

        const val KEY_AUTO_DOWNLOAD_PREFIX = "auto_download_"
        private const val KEY_AUTO_DOWNLOAD_LIMIT = "auto_download_limit_mb"
        private const val KEY_SOCKET_BEACON = "socket_beacon"
        private const val KEY_SOCKET_USERS = "socket_users"
        private const val KEY_SOCKET_IDENTITY = "socket_identity"
        private const val KEY_SOCKET_FILES = "socket_files"
        private const val KEY_SOCKET_FILES_MEDIA = "socket_files_media"
        private const val KEY_SOCKET_MESSAGES = "socket_messages"
        private const val KEY_SOCKET_UPDATES = "socket_updates"
        private const val KEY_SOCKET_ONLINER = "socket_onliner"
        private const val KEY_SOCKET_FAST_AUTH = "socket_fast_auth"
        private const val KEY_SOCKET_CALLS = "socket_calls"
        private const val KEY_LIVEKIT_URL = "livekit_url"
        private const val KEY_SERVER_NAME = "server_name"
        private const val KEY_SERVER_DESCRIPTION = "server_description"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_MACHINE_NAME = "machine_name"
        private const val KEY_IP_ADDRESS = "ip_address"
        private const val KEY_COLOR_LITE = "color_lite"
        private const val KEY_COLOR_MAIN = "color_main"
        private const val KEY_COLOR_HARD = "color_hard"

        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_ACCESS_TOKEN_EXPIRATION = "access_token_expiration"
        private const val KEY_REFRESH_TOKEN_EXPIRATION = "refresh_token_expiration"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_FIRST_NAME = "first_name"
        private const val KEY_LAST_NAME = "last_name"
        private const val KEY_DESCRIPTION = "description"
        private const val KEY_EMAIL = "email"
        private const val KEY_PICTURE_ID = "picture_id"
        private const val KEY_PICTURE_FILE_ID = "picture_file_id"
        private const val KEY_PICTURE_PREVIEW_FILE_ID = "picture_preview_file_id"
        private const val KEY_PICTURE_URL = "picture_url"
        private const val KEY_PICTURE_PREVIEW_URL = "picture_preview_url"
        private const val KEY_PROFILE_PICTURE_URL = "profile_picture_url"
        private const val KEY_REGISTRATION_DATE = "registration_date"
        private const val KEY_NOTIFICATIONS_ENABLED = "notifications_enabled"
        private const val KEY_FIREBASE_TOKEN = "firebase_token"
        private const val KEY_MUTED_CHAT_IDS = "muted_chat_ids"

        // Персонализация
        private const val KEY_CHAT_CORNER_RADIUS = "chat_corner_radius"
        private const val KEY_CHAT_BACKGROUND_FILE_ID = "chat_background_file_id"
        private const val KEY_CHAT_BACKGROUND_OVERRIDES = "chat_background_overrides"
        private const val KEY_CHAT_BACKGROUND_BLUR = "chat_background_blur"
        private const val KEY_CHAT_BACKGROUND_BLUR_RADIUS = "chat_background_blur_radius"
        private const val KEY_CHAT_BACKGROUND_DIM = "chat_background_dim"
        private const val KEY_CHAT_BACKGROUND_CROP_PREFIX = "chat_background_crop_"
        private const val KEY_COMPACT_FOLDERS = "folders_compact"
        private const val KEY_FOLDER_TABS_NO_OUTLINE = "folders_no_outline"
        private const val KEY_FOLDER_TAB_STYLE = "folder_tab_style"
        private const val KEY_SHOW_EMPTY_FOLDERS = "show_empty_folders"
        private const val KEY_EXCLUDE_FOLDER_CHATS_FROM_ALL = "folders_exclude_from_all"
        private const val KEY_MAIN_TAB_CHATS_VISIBLE = "main_tab_chats_visible"
        private const val KEY_MAIN_TAB_CALLS_VISIBLE = "main_tab_calls_visible"
        private const val KEY_MAIN_TAB_PROFILE_VISIBLE = "main_tab_profile_visible"
        private const val KEY_RELATIVE_ONLINE_TIME = "relative_online_time"
        private const val KEY_CHAT_STICKER_SIZE_DP = "chat_sticker_size_dp"
        private const val KEY_STICKER_TABS_SIDE = "sticker_tabs_side"
        private const val KEY_STICKER_TABS_LAYOUT = "sticker_tabs_layout"

        const val MIN_STICKER_SIZE_DP = 96
        const val DEFAULT_STICKER_SIZE_DP = 160
        const val MAX_STICKER_SIZE_DP = 240

        // Тестирование
        private const val KEY_TESTING_SHOW_IDS = "testing_show_ids_in_profile"
        private const val KEY_TESTING_TECHNICAL_INFO = "testing_show_technical_info"
        private const val KEY_TESTING_SHOW_SERVER_ADDRESSES = "testing_show_server_addresses_in_about"
        private const val KEY_TESTING_SECRET_CHATS = "testing_secret_chats_enabled"
        private const val KEY_TESTING_PRIVATE_CHATS = "testing_private_chats_enabled"

        // Отложенная очистка APK обновления
        private const val KEY_PENDING_UPDATE_APK_PATH = "pending_update_apk_path"
        private const val KEY_PENDING_UPDATE_DOWNLOAD_ID = "pending_update_download_id"

        // Согласие с юридическими документами
        private const val KEY_ACCEPTED_LEGAL_REVISION = "accepted_legal_revision"

        // Язык приложения
        private const val KEY_APP_LANGUAGE = "app_language"
        const val LANGUAGE_SYSTEM = "system"
        const val LANGUAGE_RU = "ru"
        const val LANGUAGE_EN = "en"
        const val LANGUAGE_DE = "de"
        const val LANGUAGE_ES = "es"
        const val LANGUAGE_ZH = "zh-CN"

        /**
         * Генерирует уникальный ID устройства
         */
        fun generateDeviceId(): String {
            val random = SecureRandom()
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * Получает имя устройства
         * Возвращает производителя и модель устройства
         */
        fun getDeviceName(): String {
            val manufacturer = android.os.Build.MANUFACTURER
            val model = android.os.Build.MODEL
            return "$manufacturer $model"
        }

        /**
         * Получает версию ОС
         */
        fun getOsVersion(): String {
            return "Android ${android.os.Build.VERSION.RELEASE}"
        }

        /**
         * Получает имя приложения
         */
        fun getAppName(): String {
            return "Barkfluff Kotlin"
        }

        /**
         * Получает версию приложения
         */
        fun getAppVersion(context: Context): String {
            return try {
                val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                packageInfo.versionName ?: "1.0.0"
            } catch (e: Exception) {
                "1.0.0"
            }
        }

        /**
         * Загружает внешний IP-адрес и сохраняет в хранилище
         * Вызывается при старте приложения для обновления IP
         */
        suspend fun loadIpAddress(sharedPreferences: SharedPreferences) {
            val currentIp = sharedPreferences.getString(KEY_IP_ADDRESS, "") ?: ""
            if (currentIp.isBlank()) {
                // Если IP еще не сохранен, загружаем его
                val externalIp = NetworkUtils.getExternalIp()
                if (externalIp.isNotBlank()) {
                    sharedPreferences.edit().putString(KEY_IP_ADDRESS, externalIp).apply()
                }
            }
            // Если IP уже сохранен, используем его (не обновляем лишний раз)
        }
    }
}
