package com.barkfluff.client.notifications

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.R
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockEntryPoint
import com.barkfluff.client.security.NotificationActionRoute
import com.barkfluff.client.security.NotificationActionRoutingPolicy
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class NotificationActionActivity : AppCompatActivity() {
    private var pendingActionId: String? = null
    private var confirmationDialog: AlertDialog? = null
    private var actionExecutionJob: Job? = null
    private var isResumed = false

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
        isResumed = true
        if (pendingActionId != null) {
            if (AppLockGate.isContentLocked(this)) AppLockGate.showLockScreen(this)
            else showPendingConfirmation()
        }
    }

    override fun onPause() {
        isResumed = false
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        dismissConfirmation()
        outState.putString(STATE_PENDING_ID, pendingActionId)
        super.onSaveInstanceState(outState)
    }

    internal fun onAppLockWindowCovered(covered: Boolean) {
        if (covered) {
            dismissConfirmation()
            actionExecutionJob?.cancel()
            return
        }
        if (!isResumed || isFinishing || isDestroyed || AppLockGate.isContentLocked(this)) return
        val runningJob = actionExecutionJob?.takeIf { !it.isCompleted }
        if (runningJob == null) {
            showPendingConfirmation()
        } else {
            lifecycleScope.launch {
                runningJob.join()
                if (!isFinishing && !isDestroyed && !AppLockGate.isContentLocked(this@NotificationActionActivity)) {
                    showPendingConfirmation()
                }
            }
        }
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
        if (!isResumed) return
        if (confirmationDialog?.isShowing == true || actionExecutionJob?.isCompleted == false) return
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
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.notification_action_confirm, null)
            .setOnCancelListener { discardPendingAction(id) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                discardPendingAction(id)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                confirmPendingAction(id)
            }
        }
        confirmationDialog = dialog
        dialog.show()
    }

    private fun confirmPendingAction(id: String) {
        if (actionExecutionJob?.isCompleted == false) return
        val pending = PendingNotificationActionStore.read(this, id) ?: run {
            discardPendingAction(id)
            return
        }
        val gate = if (pending.action == NotificationHelper.ACTION_REPLY) {
            AppLockEntryPoint.NOTIFICATION_REPLY
        } else {
            AppLockEntryPoint.NOTIFICATION_MARK_AS_READ
        }
        if (AppLockGate.blocksSensitiveAction(this, gate)) {
            dismissConfirmation()
            AppLockGate.showLockScreen(this)
            return
        }
        confirmationDialog?.let { dialog ->
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        }
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = PendingNotificationActionStore.executeOnce(id) {
                    val current = PendingNotificationActionStore.read(this@NotificationActionActivity, id)
                    if (current != pending || AppLockGate.blocksSensitiveAction(this@NotificationActionActivity, gate)) {
                        false
                    } else {
                        val currentIntent = PendingNotificationActionStore.actionIntent(this@NotificationActionActivity, current)
                        if (NotificationHelper.currentTarget(this@NotificationActionActivity, currentIntent) != current.target) {
                            false
                        } else {
                            execute(currentIntent)
                        }
                    }
                }
                when (result) {
                    true -> {
                        PendingNotificationActionStore.remove(this@NotificationActionActivity, id)
                        NotificationHelper.cancelPendingUnlockAction(this@NotificationActionActivity, id)
                        pendingActionId = null
                        dismissConfirmation()
                        finish()
                    }
                    null -> {
                        dismissConfirmation()
                        finish()
                    }
                    false -> {
                        if (AppLockGate.isContentLocked(this@NotificationActionActivity)) {
                            dismissConfirmation()
                            AppLockGate.showLockScreen(this@NotificationActionActivity)
                        } else if (PendingNotificationActionStore.read(this@NotificationActionActivity, id) == null) {
                            NotificationHelper.cancelPendingUnlockAction(this@NotificationActionActivity, id)
                            finish()
                        } else {
                            confirmationDialog?.let { dialog ->
                                dialog.setCancelable(true)
                                dialog.setCanceledOnTouchOutside(true)
                                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = true
                                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                confirmationDialog?.let { dialog ->
                    dialog.setCancelable(true)
                    dialog.setCanceledOnTouchOutside(true)
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = true
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                }
            } finally {
                actionExecutionJob = null
            }
        }
        actionExecutionJob = job
        job.start()
    }

    private fun discardPendingAction(id: String) {
        if (actionExecutionJob?.isCompleted == false) return
        PendingNotificationActionStore.remove(this, id)
        NotificationHelper.cancelPendingUnlockAction(this, id)
        pendingActionId = null
        dismissConfirmation()
        finish()
    }

    private fun dismissConfirmation() {
        confirmationDialog?.dismiss()
        confirmationDialog = null
    }

    private suspend fun execute(actionIntent: Intent, deferIfLocked: Boolean = false): Boolean = when (actionIntent.action) {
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
