package com.barkfluff.client.notifications

import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.R
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockEntryPoint
import com.barkfluff.client.security.NotificationActionRoute
import com.barkfluff.client.security.NotificationActionRoutingPolicy
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class NotificationActionActivity : AppCompatActivity() {
    private var pendingActionId: String? = null
    private var confirmationShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(View(this).apply { setBackgroundResource(R.color.profile_settings_background) })
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)

        pendingActionId = savedInstanceState?.getString(STATE_PENDING_ID)
            ?: intent.getStringExtra(EXTRA_PENDING_ACTION_ID)
        if (pendingActionId == null) handleNotificationAction()
    }

    override fun onResume() {
        super.onResume()
        if (pendingActionId != null) {
            if (AppLockGate.isContentLocked(this)) AppLockGate.showLockScreen(this)
            else showPendingConfirmation()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PENDING_ID, pendingActionId)
        super.onSaveInstanceState(outState)
    }

    private fun handleNotificationAction() {
        val target = NotificationHelper.currentTarget(this, intent)
        val action = intent.action
        val replyText = NotificationActionReceiver().replyText(intent)
        val valid = target != null && action in setOf(
            NotificationHelper.ACTION_REPLY,
            NotificationHelper.ACTION_MARK_AS_READ,
        ) && (action != NotificationHelper.ACTION_REPLY || !replyText.isNullOrBlank())
        val route = NotificationActionRoutingPolicy.route(
            locked = AppLockGate.blocksSensitiveAction(
                this,
                if (action == NotificationHelper.ACTION_REPLY) AppLockEntryPoint.NOTIFICATION_REPLY
                else AppLockEntryPoint.NOTIFICATION_MARK_AS_READ,
            ),
            validTarget = valid,
        )
        when (route) {
            NotificationActionRoute.REJECT -> finish()
            NotificationActionRoute.STORE_FOR_UNLOCK_CONFIRMATION -> {
                val pendingId = PendingNotificationActionStore.save(this, target!!, action!!, replyText)
                if (pendingId != null) NotificationHelper.showPendingUnlockAction(this, pendingId)
                finish()
            }
            NotificationActionRoute.EXECUTE -> lifecycleScope.launch {
                execute(intent, deferIfLocked = true)
                finish()
            }
        }
    }

    private fun showPendingConfirmation() {
        if (confirmationShown) return
        val id = pendingActionId ?: return
        val pending = PendingNotificationActionStore.read(this, id)
        if (pending == null) {
            NotificationHelper.cancelPendingUnlockAction(this, id)
            finish()
            return
        }
        val actionIntent = PendingNotificationActionStore.actionIntent(this, pending)
        if (NotificationHelper.currentTarget(this, actionIntent) != pending.target) {
            PendingNotificationActionStore.remove(this, id)
            NotificationHelper.cancelPendingUnlockAction(this, id)
            finish()
            return
        }

        confirmationShown = true
        val title = if (pending.action == NotificationHelper.ACTION_REPLY) {
            getString(R.string.notification_reply_confirm_title)
        } else {
            getString(R.string.notification_read_confirm_title)
        }
        val message = if (pending.action == NotificationHelper.ACTION_REPLY) {
            getString(R.string.notification_reply_confirm_message, pending.replyText.orEmpty())
        } else {
            getString(R.string.notification_read_confirm_message)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> discardPendingAction(id) }
            .setPositiveButton(R.string.notification_action_confirm) { _, _ -> confirmPendingAction(pending) }
            .setOnCancelListener { discardPendingAction(id) }
            .show()
    }

    private fun confirmPendingAction(pending: PendingNotificationAction) {
        val gate = if (pending.action == NotificationHelper.ACTION_REPLY) {
            AppLockEntryPoint.NOTIFICATION_REPLY
        } else {
            AppLockEntryPoint.NOTIFICATION_MARK_AS_READ
        }
        if (AppLockGate.blocksSensitiveAction(this, gate)) {
            confirmationShown = false
            AppLockGate.showLockScreen(this)
            return
        }
        val actionIntent = PendingNotificationActionStore.actionIntent(this, pending)
        lifecycleScope.launch {
            val accepted = execute(actionIntent)
            if (accepted) {
                PendingNotificationActionStore.remove(this@NotificationActionActivity, pending.id)
                NotificationHelper.cancelPendingUnlockAction(this@NotificationActionActivity, pending.id)
                finish()
            } else {
                confirmationShown = false
            }
        }
    }

    private fun discardPendingAction(id: String) {
        PendingNotificationActionStore.remove(this, id)
        NotificationHelper.cancelPendingUnlockAction(this, id)
        finish()
    }

    private suspend fun execute(actionIntent: android.content.Intent, deferIfLocked: Boolean = false): Boolean = when (actionIntent.action) {
        NotificationHelper.ACTION_REPLY -> NotificationActionReceiver().acceptReply(this, actionIntent, deferIfLocked)
        NotificationHelper.ACTION_MARK_AS_READ -> MarkAsReadReceiver().acceptMarkAsRead(this, actionIntent, deferIfLocked)
        else -> false
    }

    companion object {
        const val EXTRA_PENDING_ACTION_ID = "notification_action_pending_id"
        const val EXTRA_REPLY_TEXT = "notification_action_reply_text"
        private const val STATE_PENDING_ID = "notification_action_pending_state"
    }
}
