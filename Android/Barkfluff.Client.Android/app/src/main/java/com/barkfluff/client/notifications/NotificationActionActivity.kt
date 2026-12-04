package com.barkfluff.client.notifications

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import kotlinx.coroutines.flow.collect

class NotificationActionActivity : AppCompatActivity() {
    private val directActionViewModel: NotificationActionViewModel by viewModels()
    private var pendingActionId: String? = null
    private var confirmationDialog: AlertDialog? = null
    private var actionExecutionJob: Job? = null
    private var isResumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(View(this).apply { setBackgroundResource(R.color.profile_settings_background) })

        pendingActionId = savedInstanceState?.getString(STATE_PENDING_ID)
            ?: intent.getStringExtra(EXTRA_PENDING_ACTION_ID)
            ?: directActionViewModel.execution.value.actionIdOrNull()
        if (pendingActionId == null) handleNotificationAction()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                directActionViewModel.execution.collect(::onDirectActionExecutionChanged)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        pendingActionId?.let(::showOrResumePendingAction)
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
            pendingActionId?.let(::showOrResumePendingAction)
        } else {
            lifecycleScope.launch {
                runningJob.join()
                if (!isFinishing && !isDestroyed && !AppLockGate.isContentLocked(this@NotificationActionActivity)) {
                    pendingActionId?.let(::showOrResumePendingAction)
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
            NotificationActionRoute.EXECUTE -> startDirectAction(target!!, action!!, replyText)
        }
    }

    private fun startDirectAction(
        target: MessageNotificationTarget,
        action: String,
        replyText: String?,
    ) {
        val id = PendingNotificationActionStore.save(this, target, action, replyText) ?: run {
            finish()
            return
        }
        pendingActionId = id
        intent.putExtra(EXTRA_PENDING_ACTION_ID, id)
        setIntent(intent)
        directActionViewModel.startDirectAction(id) {
            PendingNotificationActionStore.executeOnce(id) {
                val pending = PendingNotificationActionStore.read(applicationContext, id) ?: return@executeOnce false
                val actionIntent = PendingNotificationActionStore.actionIntent(applicationContext, pending)
                if (NotificationHelper.currentTarget(applicationContext, actionIntent) != pending.target) {
                    false
                } else {
                    execute(applicationContext, actionIntent)
                }
            } ?: false
        }
    }

    private fun showOrResumePendingAction(id: String) {
        when (val execution = directActionViewModel.execution.value) {
            is NotificationActionExecution.Running -> if (execution.actionId != id) showPendingConfirmation()
            is NotificationActionExecution.Finished -> if (execution.actionId == id) {
                handleDirectActionFinished(execution)
            } else {
                showPendingConfirmation()
            }
            is NotificationActionExecution.Uncertain -> showPendingConfirmation()
            NotificationActionExecution.Idle -> showPendingConfirmation()
        }
    }

    private fun onDirectActionExecutionChanged(execution: NotificationActionExecution) {
        val id = pendingActionId ?: return
        when (execution) {
            is NotificationActionExecution.Running -> if (execution.actionId == id) dismissConfirmation()
            is NotificationActionExecution.Finished -> if (execution.actionId == id && isResumed) {
                handleDirectActionFinished(execution)
            }
            is NotificationActionExecution.Uncertain -> if (execution.actionId == id && isResumed) {
                showOrResumePendingAction(id)
            }
            NotificationActionExecution.Idle -> Unit
        }
    }

    private fun handleDirectActionFinished(execution: NotificationActionExecution.Finished) {
        if (execution.succeeded) {
            PendingNotificationActionStore.remove(applicationContext, execution.actionId)
            NotificationHelper.cancelPendingUnlockAction(this, execution.actionId)
            pendingActionId = null
            directActionViewModel.clear(execution.actionId)
            dismissConfirmation()
            finish()
        } else if (AppLockGate.isContentLocked(this)) {
            AppLockGate.showLockScreen(this)
        } else {
            showPendingConfirmation()
        }
    }

    private fun showPendingConfirmation() {
        if (!isResumed) return
        if (confirmationDialog?.isShowing == true || actionExecutionJob?.isCompleted == false) return
        val id = pendingActionId ?: return
        val pending = PendingNotificationActionStore.read(this, id)
        if (pending == null) {
            NotificationHelper.cancelPendingUnlockAction(this, id)
            directActionViewModel.clear(id)
            pendingActionId = null
            finish()
            return
        }
        val actionIntent = PendingNotificationActionStore.actionIntent(this, pending)
        if (NotificationHelper.currentTarget(this, actionIntent) != pending.target) {
            PendingNotificationActionStore.remove(this, id)
            NotificationHelper.cancelPendingUnlockAction(this, id)
            directActionViewModel.clear(id)
            pendingActionId = null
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
                            execute(this@NotificationActionActivity, currentIntent)
                        }
                    }
                }
                when (result) {
                    true -> {
                        PendingNotificationActionStore.remove(this@NotificationActionActivity, id)
                        NotificationHelper.cancelPendingUnlockAction(this@NotificationActionActivity, id)
                        pendingActionId = null
                        directActionViewModel.clear(id)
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
        directActionViewModel.clear(id)
        dismissConfirmation()
        finish()
    }

    private fun dismissConfirmation() {
        confirmationDialog?.dismiss()
        confirmationDialog = null
    }

    private suspend fun execute(
        context: android.content.Context,
        actionIntent: Intent,
        deferIfLocked: Boolean = false,
    ): Boolean = when (actionIntent.action) {
        NotificationHelper.ACTION_REPLY -> NotificationActionReceiver().acceptReply(context, actionIntent, deferIfLocked)
        NotificationHelper.ACTION_MARK_AS_READ -> MarkAsReadReceiver().acceptMarkAsRead(context, actionIntent, deferIfLocked)
        else -> false
    }

    private fun NotificationActionExecution.actionIdOrNull(): String? = when (this) {
        NotificationActionExecution.Idle -> null
        is NotificationActionExecution.Running -> actionId
        is NotificationActionExecution.Finished -> actionId
        is NotificationActionExecution.Uncertain -> actionId
    }

    companion object {
        const val EXTRA_PENDING_ACTION_ID = "notification_action_pending_id"
        const val EXTRA_REPLY_TEXT = "notification_action_reply_text"
        private const val STATE_PENDING_ID = "notification_action_pending_state"
    }
}
