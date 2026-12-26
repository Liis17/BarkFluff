package com.barkfluff.client

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.core.view.doOnPreDraw

private const val EXTRA_SETTING = "com.barkfluff.client.SETTING"

internal data class Setting(
    val key: String,
    val title: Int,
    val screen: Class<out Activity>,
    val section: Int,
    val anchor: Int = 0,
    val synonyms: Int = 0
) {
    fun open(context: Context) {
        context.startActivity(Intent(context, screen).putExtra(EXTRA_SETTING, key))
    }
}

internal object SettingsIndex {
    val entries = buildList<Setting> {
        fun screen(key: String, title: Int, activity: Class<out Activity>) {
            add(Setting(key, title, activity, title))
        }

        fun item(key: String, title: Int, anchor: Int, synonyms: Int = 0) {
            val parent = last()
            add(Setting(key, title, parent.screen, parent.section, anchor, synonyms))
        }

        screen("account", R.string.profile_item_account, AccountSettingsActivity::class.java)
        item("change_photo", R.string.account_change_photo, R.id.buttonChangePhoto, R.string.search_tags_avatar)
        item("first_name", R.string.account_first_name, R.id.textFirstName)
        item("last_name", R.string.account_last_name, R.id.textLastName)
        item("username", R.string.account_username, R.id.textUsername, R.string.search_tags_username)
        item("about_you", R.string.account_bio, R.id.textBio)
        item("sign_out", R.string.profile_btn_logout, R.id.buttonLogout)
        screen("badges", R.string.profile_item_badges, BadgesSettingsActivity::class.java)
        item("current", R.string.badges_section_current, R.id.currentBadgeCard)
        item("all_available", R.string.badges_section_available, R.id.badgeGrid)
        screen("security", R.string.profile_item_security, SecuritySettingsActivity::class.java)
        item("change_password", R.string.security_change_password, R.id.itemChangePassword)
        item("2fa_via_app", R.string.security_2fa_app, R.id.itemTwoFactorApp, R.string.search_tags_otp)
        item("2fa_via_email", R.string.security_2fa_email, R.id.itemTwoFactorEmail, R.string.search_tags_otp)
        item("link_telegram", R.string.security_link_telegram, R.id.itemTelegramBinding)
        item("2fa_via_telegram", R.string.security_2fa_telegram, R.id.itemTwoFactorTelegram, R.string.search_tags_otp)
        item("bind_email", R.string.security_bind_email, R.id.itemEmailBinding)
        item("sign_in_method", R.string.login_mode_title, R.id.itemLoginPolicy)
        item("recovery_codes", R.string.security_recovery_codes_title, R.id.itemRecoveryCodes)
        screen("privacy", R.string.profile_item_privacy, PrivacySettingsActivity::class.java)
        item("profile_on_the_website", R.string.privacy_profile_on_site, R.id.switchProfileOnSite)
        item("avatar_visibility", R.string.privacy_avatar_visibility, R.id.itemAvatarVisibility, R.string.search_tags_avatar)
        item("bio_visibility", R.string.privacy_description_visibility, R.id.itemBioVisibility)
        item("email_visibility", R.string.privacy_email_visibility, R.id.itemEmailVisibility)
        item("search_visibility", R.string.privacy_search_visibility, R.id.switchSearchVisible)
        item("online_visibility", R.string.privacy_online_visibility, R.id.itemOnlineVisibility)
        item("who_can_add_me_to_groups", R.string.privacy_group_invite_permission, R.id.itemGroupInvitePermission)
        item("who_can_start_a_private_chat_with_me", R.string.privacy_private_chat_permission, R.id.itemPrivateChatPermission)
        item("who_can_start_a_secret_chat_with_me", R.string.privacy_secret_chat_permission, R.id.itemSecretChatPermission)
        screen("app_lock", R.string.app_lock_settings_title, AppLockSettingsActivity::class.java)
        item("lock_app", R.string.app_lock_enable_title, R.id.itemAppLockEnabled)
        item("lock_after", R.string.app_lock_timeout_title, R.id.itemAppLockTimeout)
        item("hide_message_previews", R.string.app_lock_hide_text_title, R.id.itemAppLockHideText)
        screen("devices", R.string.profile_item_devices, DevicesActivity::class.java)
        item("connect_a_device", R.string.devices_connect, R.id.buttonConnectDevice)
        item("this_device", R.string.devices_this_device, R.id.cardCurrentDevice)
        item("terminate_all_other_sessions", R.string.devices_terminate_others, R.id.buttonTerminateAll)
        item("other_devices", R.string.devices_other_devices, R.id.textOtherDevicesTitle)
        add(Setting("app_icon", R.string.settings_app_icon, LauncherIconsActivity::class.java, R.string.profile_item_personalization, synonyms = R.string.search_tags_icon))
        screen("personalization", R.string.profile_item_personalization, PersonalizationSettingsActivity::class.java)
        item("profile_poster", R.string.personalization_profile_poster, R.id.posterConstraint, R.string.search_tags_avatar)
        item("display_settings", R.string.personalization_display_settings, R.id.cornerRadiusSlider)
        item("message_corner_radius", R.string.personalization_message_corner_radius, R.id.cornerRadiusSlider)
        item("blur_background", R.string.personalization_blur_background, R.id.blurControls, R.string.search_tags_wallpaper)
        item("blur_strength", R.string.personalization_blur_strength, R.id.blurControls, R.string.search_tags_wallpaper)
        item("background_dimming", R.string.personalization_dim_background, R.id.dimControls, R.string.search_tags_wallpaper)
        item("folder_tab_style", R.string.personalization_folder_tab_style, R.id.folderTabStyleOptions)
        item("show_empty_folders", R.string.show_empty_folders, R.id.switchShowEmptyFolders, R.string.personalization_folders)
        item("hide_chats_from_all_chats", R.string.personalization_exclude_from_all, R.id.switchExcludeFromAll)
        item("tab_bar", R.string.personalization_main_tabs, R.id.switchMainTabChats)
        item("chats", R.string.personalization_main_tab_chats, R.id.switchMainTabChats)
        item("calls", R.string.personalization_main_tab_calls, R.id.switchMainTabCalls)
        item("profile", R.string.personalization_main_tab_profile, R.id.switchMainTabProfile)
        item("relative_online_time", R.string.personalization_relative_online_time, R.id.switchRelativeOnlineTime)
        item("stickers", R.string.personalization_stickers, R.id.stickerSizePreviewImage)
        item("sticker_size", R.string.personalization_sticker_size, R.id.stickerSizeSlider, R.string.personalization_stickers)
        item("sticker_pack_tabs", R.string.sticker_tabs_title, R.id.stickerTabsToggle, R.string.personalization_stickers)
        item("chat_background", R.string.personalization_chat_background, R.id.backgroundsRecyclerView, R.string.search_tags_wallpaper)
        item("add_background", R.string.personalization_add_background, R.id.buttonAddBackground, R.string.search_tags_wallpaper)
        screen("message_gestures", R.string.message_gestures_title, MessageGesturesActivity::class.java)
        screen("widgets", R.string.widget_settings_title, WidgetsSettingsActivity::class.java)
        screen("chat_folders", R.string.profile_item_chat_folders, ChatFoldersSettingsActivity::class.java)
        item("new_folder", R.string.chat_folders_new_folder, R.id.createFolderFab)
        screen("notifications", R.string.profile_item_notifications, NotificationSettingsActivity::class.java)
        item("receive_push_notifications", R.string.notification_receive_push, R.id.switchNotifications)
        screen("language", R.string.language_settings_title, LanguageSettingsActivity::class.java)
        item("system_language", R.string.language_option_system, R.id.radioSystem)
        item("russian", R.string.language_option_ru, R.id.radioRussian)
        item("english", R.string.language_option_en, R.id.radioEnglish)
        item("german", R.string.language_option_de, R.id.radioGerman)
        item("spanish", R.string.language_option_es, R.id.radioSpanish)
        item("chinese", R.string.language_option_zh, R.id.radioChinese)
        screen("data_and_cache", R.string.profile_item_storage, StorageSettingsActivity::class.java)
        item("server_storage", R.string.storage_server_storage, R.id.storageBarLayout)
        item("storage_on_device", R.string.storage_local_storage, R.id.localCacheBarLayout)
        item("app_cache", R.string.storage_app_cache, R.id.localCacheBarLayout)
        item("image_cache", R.string.storage_image_cache, R.id.textImageCacheSize)
        item("chat_cache", R.string.storage_chat_cache, R.id.textChatCacheSize)
        item("saved_offline", R.string.offline_media_title, R.id.offlineMediaSettingsLayout)
        item("offline_storage_limit", R.string.offline_media_limit, R.id.offlineMediaSettingsLayout)
        item("auto_download", R.string.auto_download_title, R.id.autoDownloadSettingsLayout)
        item("still_photos", R.string.auto_download_photos, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("gif", R.string.auto_download_gifs, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("video", R.string.auto_download_videos, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("audio", R.string.auto_download_audio, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("voice_messages", R.string.auto_download_voice, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("documents", R.string.auto_download_documents, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("size_limit", R.string.auto_download_limit, R.id.autoDownloadSettingsLayout, R.string.auto_download_title)
        item("clear_cache", R.string.storage_clear_cache, R.id.buttonClearCache)
        screen("proxy", R.string.bft_proxy_title, ProxySettingsActivity::class.java)
        item("paste_link_from_clipboard", R.string.bft_proxy_paste_link, R.id.buttonPaste)
        screen("update", R.string.profile_item_update, UpdateActivity::class.java)
        item("current_version", R.string.update_current_version, R.id.textCurrentVersion)
        when (BuildConfig.UPDATE_CHANNEL) {
            "dev" -> item("dev", R.string.update_dev_channel, R.id.cardDev)
            "nightly" -> item("nightly", R.string.update_nightly_channel, R.id.cardNightly)
            else -> item("release", R.string.update_release_channel, R.id.cardRelease)
        }
        item("check_for_updates", R.string.update_check, R.id.buttonCheckUpdates)
        screen("about", R.string.profile_item_about, AboutActivity::class.java)
        item("device", R.string.about_device, R.id.textDeviceName)
        item("operating_system", R.string.about_os, R.id.textOsVersion)
        item("server_microservices", R.string.about_microservices, R.id.serverInfoCard)
        item("check_availability", R.string.about_ping_server, R.id.pingServerButton)
        screen("testing", R.string.profile_item_testing, TestingSettingsActivity::class.java)
        item("show_ids_in_profile", R.string.testing_show_ids, R.id.switchShowIds)
        item("hidden_chats", R.string.testing_secret_chats, R.id.switchSecretChats)
        item("private_chats", R.string.testing_private_chats, R.id.switchPrivateChats)
        item("more_technical_information", R.string.testing_technical_info, R.id.switchTechnicalInfo, R.string.search_tags_tech)
        item("show_microservice_addresses", R.string.testing_show_server_addresses, R.id.switchShowServerAddresses)
    }

    fun find(key: String?) = entries.firstOrNull { it.key == key }
}

internal fun String.searchTerms() = lowercase().replace('ё', 'е').replace('_', ' ')
    .split(Regex("\\s+")).filter { it.isNotEmpty() }

internal fun Setting.tags(context: Context): String {
    val group = when (section) {
        R.string.profile_item_account, R.string.profile_item_security, R.string.profile_item_privacy,
        R.string.profile_item_badges, R.string.profile_item_devices, R.string.app_lock_settings_title ->
            R.string.profile_section_account
        R.string.profile_item_personalization, R.string.profile_item_chat_folders, R.string.widget_settings_title,
        R.string.message_gestures_title ->
            R.string.profile_section_appearance
        R.string.profile_item_about, R.string.profile_item_testing -> R.string.profile_section_about
        else -> R.string.profile_section_application
    }
    val labels = listOfNotNull(context.getString(title), context.getString(section), context.getString(group),
        synonyms.takeIf { it != 0 }?.let { context.getString(it) }, key)
    return labels.joinToString(" ").searchTerms().joinToString(" ")
}

internal fun Activity.revealSetting(root: ViewGroup) {
    val key = intent.getStringExtra(EXTRA_SETTING) ?: return
    intent.removeExtra(EXTRA_SETTING)
    val entry = SettingsIndex.find(key) ?: return
    if (entry.screen != javaClass || entry.anchor == 0) return
    root.doOnPreDraw {
        val anchor = root.findViewById<View>(entry.anchor) ?: return@doOnPreDraw
        val target = if (anchor.id == R.id.autoDownloadSettingsLayout && anchor is ViewGroup) {
            anchor.descendants.filterIsInstance<TextView>().firstOrNull { it.text == getString(entry.title) } ?: anchor
        } else anchor
        val margin = root.height / 3
        target.requestRectangleOnScreen(Rect(0, -margin, target.width, target.height + margin), true)
        target.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
    }
}
