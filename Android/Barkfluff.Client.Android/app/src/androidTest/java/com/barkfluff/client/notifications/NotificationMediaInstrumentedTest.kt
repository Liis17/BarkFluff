package com.barkfluff.client.notifications

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationMediaInstrumentedTest {
    @Test
    fun cachedImageIsReadableOnlyForTheActiveScopeUntilRevoked() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val global = GlobalParam(app)
        val previousBeacon = global.socketBeacon
        val previousUser = global.userId
        val previousEnabled = global.notificationsEnabled
        val fileId = UUID.randomUUID().toString()
        val beacon = "notification-media-$fileId.invalid"
        val scope = "$beacon|101"
        // Keep the synthetic activation out of the application's persisted media session.
        val sessionContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(beacon, mode)
        }
        try {
            global.socketBeacon = beacon
            global.userId = 101L
            global.notificationsEnabled = true
            assertEquals(scope, CacheScope.from(global)?.id)
            MediaSessionGate.initialize(sessionContext, FileCache::currentScopeId)
            checkNotNull(MediaSessionGate.activate(scope, MediaSessionGate.captureActivationAttempt()))
            FileCache.saveFile(fileId, greenPng(), scope)
            // No preview ID or size is provided, so a cache miss cannot trigger auto-download.
            val input = RegularNotificationInput(
                scope, "chat-$fileId", 1, 2, "Ada", "Chat", false, 1000, "",
                attachmentKind = "image", fileId = fileId,
            )
            assertNull(NotificationMedia.load(app, input.copy(scopeId = "$beacon|102")))
            val preview = requireNotNull(NotificationMedia.load(app, input))
            val uri = requireNotNull(preview.uri)
            assertEquals("content", uri.scheme)
            assertEquals("${app.packageName}.notification-media", uri.authority)
            assertEquals("image/webp", preview.mimeType)
            val resolver = app.contentResolver
            val image = requireNotNull(resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) })
            try {
                assertEquals(24, image.width)
                assertEquals(16, image.height)
                assertTrue(Color.green(image.getPixel(12, 8)) > 200)
            } finally {
                image.recycle()
            }

            NotificationMedia.revoke(app, scope, input.chatId)
            assertThrows(FileNotFoundException::class.java) { resolver.openInputStream(uri)?.close() }
            assertTrue(FileCache.hasFile(fileId, scope))
        } finally {
            NotificationMedia.revoke(app, scope)
            FileCache.clearAll(scope)
            global.socketBeacon = previousBeacon
            global.userId = previousUser
            global.notificationsEnabled = previousEnabled
            MediaSessionGate.initialize(app, FileCache::currentScopeId)
            app.deleteSharedPreferences(beacon)
        }
    }

    private fun greenPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.GREEN)
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
