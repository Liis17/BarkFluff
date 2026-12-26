package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockDeferredIntentHost

import android.content.Intent
import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.deeplink.DeepLinkCommand
import com.barkfluff.client.deeplink.DeepLinkHandler
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.grpc.GrpcClientRegistry
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Прозрачная Activity — точка входа для deep link URI (bf:// и bfdev://).
 * Не имеет собственного UI.
 */
@AndroidEntryPoint
class DeepLinkActivity : AppCompatActivity(), AppLockDeferredIntentHost {

    @javax.inject.Inject lateinit var clientRegistry: GrpcClientRegistry
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway

    companion object {
        private const val TAG = "DeepLinkActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        handleDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        if (AppLockGate.deferNewIntent(this, intent)) return
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun dispatchDeferredAppLockIntent(intent: Intent) = onNewIntent(intent)

    private fun handleDeepLink(intent: Intent?) {
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }

        if (uri.scheme.equals("bft", ignoreCase = true)) {
            val link = uri.toString()
            clearBftLinkFromActivityIntent(intent)
            val shown = BftProxyLinkImporter.confirm(
                this,
                link,
                onImported = { activeSession ->
                    if (activeSession) finish() else BftProxyLinkImporter.restartAtNodeSelection(this)
                },
                onDeclined = { finish() }
            )
            if (!shown) finish()
            return
        }

        Log.d(TAG, "Deep link received: host=${uri.host}")

        val command = DeepLinkHandler.parse(uri)

        when (command) {
            is DeepLinkCommand.Unknown -> {
                Toast.makeText(this, R.string.deep_link_unknown_command, Toast.LENGTH_SHORT).show()
                finish()
            }
            is DeepLinkCommand.OpenSetting, is DeepLinkCommand.OpenStickerPack -> {
                // Настройки и наборы открывает MainActivity из pendingDeepLink, как и отложенные ссылки на чат.
                (applicationContext as BarkFluffApplication).pendingDeepLink = uri
                startActivity(Intent(this, SplashActivity::class.java))
                finish()
            }
            is DeepLinkCommand.OpenUserChat -> {
                val app = applicationContext as BarkFluffApplication
                val globalParam = GlobalParam(this)
                val hasToken = globalParam.refreshToken != null
                val grpcReady = clientRegistry.messagesClient != null && clientRegistry.usersClient != null
                val cameFromBackground = app.cameFromBackground

                if (hasToken && grpcReady && !cameFromBackground) {
                    resolveAndOpenChat(command.username)
                } else {
                    // gRPC не готов или не авторизован — сохраняем и идём через SplashActivity
                    app.pendingDeepLink = uri
                    startActivity(Intent(this, SplashActivity::class.java))
                    finish()
                }
            }
        }
    }

    private fun clearBftLinkFromActivityIntent(intent: Intent) {
        intent.data = null
        intent.clipData = null
        intent.replaceExtras(null)
        intent.action = Intent.ACTION_MAIN
        intent.categories?.toList()?.forEach(intent::removeCategory)
        intent.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        setIntent(intent)
        setTaskDescription(ActivityManager.TaskDescription(getString(R.string.app_name)))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }
    }

    private fun resolveAndOpenChat(username: String) {
        val scope = CacheScope.from(GlobalParam(this)) ?: return finish()
        lifecycleScope.launch {
            val searchResult = userDirectoryGateway.search(username, size = 20)
            if (CacheScope.from(GlobalParam(this@DeepLinkActivity)) != scope) return@launch finish()
            if (searchResult.isFailure) {
                Toast.makeText(this@DeepLinkActivity, R.string.deep_link_user_search_error, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            val users = searchResult.getOrNull() ?: emptyList()
            val user = users.find { it.username.equals(username, ignoreCase = true) }

            if (user == null) {
                Toast.makeText(
                    this@DeepLinkActivity,
                    getString(R.string.deep_link_user_not_found, username),
                    Toast.LENGTH_SHORT
                ).show()
                finish()
                return@launch
            }

            val chatResult = userDirectoryGateway.personChatId(user.userId)
            if (CacheScope.from(GlobalParam(this@DeepLinkActivity)) != scope) return@launch finish()
            if (chatResult.isFailure) {
                Toast.makeText(this@DeepLinkActivity, R.string.deep_link_chat_open_failed, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            val chatId = chatResult.getOrNull()!!
            val displayName = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
            val avatarFileId = user.profilePicturePreviewFileId.ifBlank { user.profilePictureFileId }.ifBlank { null }

            val chatIntent = Intent(this@DeepLinkActivity, ChatActivity::class.java).apply {
                putExtra("chat_id", chatId)
                putExtra(NotificationHelper.EXTRA_SCOPE_ID, scope.id)
                putExtra("chat_title", displayName)
                putExtra("chat_avatar_file_id", avatarFileId)
                putExtra("is_group_chat", false)
                putExtra("other_user_id", user.userId)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(chatIntent)
            finish()
        }
    }
}
