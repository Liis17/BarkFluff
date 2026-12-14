package com.barkfluff.client.adapter

import com.barkfluff.client.R
import com.barkfluff.client.domain.model.SessionData
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceIconTest {
    private fun session(name: String, os: String, app: String = "BarkFluff Android", custom: String = "") =
        SessionData(1, 0, 0, "device", name, custom, app, os, "")

    private fun assertIcon(expected: Int, session: SessionData) =
        assertEquals(session.toString(), expected, DeviceAdapter.getDeviceIcon(session))

    @Test
    fun androidModelsUseExactIcons() {
        assertIcon(R.drawable.icon_device_pixel_8, session("Google Pixel 8", "Android 15"))
        assertIcon(R.drawable.icon_device_pixel_9_pro_xl, session("Google Pixel 9 Pro XL", "Android 16"))
        assertIcon(R.drawable.icon_device_pixel_10, session("Google Pixel 10 Pro", "Android 16"))
        assertIcon(R.drawable.icon_device_galaxy_s25_ultra, session("samsung SM-S938B", "Android 15"))
        assertIcon(R.drawable.icon_device_galaxy_a56, session("samsung SM-A566B", "Android 15"))
        assertIcon(R.drawable.icon_device_galaxy_z_fold7, session("samsung SM-F966B", "Android 16"))
        assertIcon(R.drawable.icon_device_galaxy_z_flip7, session("samsung SM-F766B", "Android 16"))
        assertIcon(R.drawable.icon_device_galaxy_tab_s10_plus, session("samsung SM-X826B", "Android 15"))
        assertIcon(R.drawable.icon_device_oneplus_13, session("OnePlus CPH2653", "Android 15"))
        assertIcon(R.drawable.icon_device_nothing_phone_3a, session("Nothing A059", "Android 15"))
    }

    @Test
    fun unknownModelsFallBackToFamilyIcons() {
        assertIcon(R.drawable.icon_default_pixel, session("Google Pixel 7", "Android 14"))
        assertIcon(R.drawable.icon_default_samsung_ultra, session("samsung SM-S928B", "Android 14"))
        assertIcon(R.drawable.icon_default_iphone, session("iPhone", "iOS 26.2.0", "BarkFluff iOS"))
        assertIcon(R.drawable.icon_default_phone, session("Xiaomi 2201117TG", "Android 13"))
    }

    @Test
    fun customNameIdentifiesModel() {
        assertIcon(
            R.drawable.icon_device_iphone_15_pro,
            session("iPhone", "iOS 26.2.0", "BarkFluff iOS", custom = "iPhone 15 Pro"),
        )
    }

    @Test
    fun desktopsUseNameAndOs() {
        assertIcon(R.drawable.icon_device_macbook_pro, session("MacBook Pro", "macOS 26.0.0", "BarkFluff macOS"))
        assertIcon(R.drawable.icon_device_mac_mini, session("Mac mini", "macOS 26.0.0", "BarkFluff macOS"))
        assertIcon(R.drawable.icon_default_macbook, session("Mac", "macOS 26.0.0", "BarkFluff macOS"))
        assertIcon(R.drawable.icon_device_windows_laptop, session("LAPTOP-4F2K9", "Windows 11", "BarkFluff Desktop"))
        assertIcon(R.drawable.icon_device_desktop, session("DESKTOP-7QH1A", "Windows 11", "BarkFluff Desktop"))
        assertIcon(R.drawable.icon_device_steam_deck, session("steamdeck", "SteamOS 3.6", "BarkFluff Desktop"))
    }

    @Test
    fun webSessionsUseBrowserIcons() {
        assertIcon(R.drawable.icon_device_browser_chrome, session("Chrome", "Android", "BarkFluff Web"))
        assertIcon(R.drawable.icon_device_browser_edge, session("Microsoft Edge", "Windows 10/11", "BarkFluff Web"))
        assertIcon(R.drawable.icon_device_browser_firefox, session("Firefox", "Linux", "BarkFluff Web"))
        assertIcon(R.drawable.icon_device_browser_safari, session("Safari", "iOS", "BarkFluff Web"))
        assertIcon(R.drawable.icon_device_browser_generic, session("Yandex Browser", "Windows 10/11", "BarkFluff Web"))
    }
}
