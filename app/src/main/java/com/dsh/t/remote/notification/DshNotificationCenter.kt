package com.dsh.t.remote.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.runtime.PendingInteraction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.connectbot.R
import org.connectbot.ui.MainActivity
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

data class DshNotificationRoute(
    val token: Long,
    val session: DshSessionRef,
)

enum class DshSessionStage { APPROVAL, QUESTION, FINAL, FAILED }

/** File-browser transfer notifications reuse the existing interaction/task channels and session route. */
enum class DshFileTransferNotificationStage { WAITING_CONFLICT, COMPLETED, FAILED }

/** One-shot navigation handoff from a notification PendingIntent to the native DSH screen. */
@Singleton
class DshNotificationRouter @Inject constructor() {
    private val sequence = AtomicLong()
    private val _route = MutableStateFlow<DshNotificationRoute?>(null)
    val route: StateFlow<DshNotificationRoute?> = _route.asStateFlow()

    fun open(session: DshSessionRef) {
        _route.value = DshNotificationRoute(sequence.incrementAndGet(), session)
    }

    fun consume(token: Long) {
        _route.update { current -> current?.takeUnless { it.token == token } }
    }
}

/** Posts privacy-preserving DSH interaction and background completion notifications. */
@Singleton
class DshNotificationCenter @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val manager = NotificationManagerCompat.from(context)
    private val interactionIds = mutableMapOf<String, Int>()
    private val sessionStages = mutableMapOf<String, DshSessionStage>()

    @Volatile
    private var appInForeground = false

    init {
        createChannels()
    }

    fun setAppInForeground(value: Boolean) {
        appInForeground = value
    }

    /** Interaction notifications are deliberately posted even while the activity is visible. */
    fun showInteraction(hostName: String, sessionTitle: String, pending: PendingInteraction) {
        showSessionStage(
            hostName,
            sessionTitle,
            pending.session,
            if (pending.kind == com.dsh.t.remote.runtime.PendingInteractionKind.APPROVAL) {
                DshSessionStage.APPROVAL
            } else {
                DshSessionStage.QUESTION
            },
        )
    }

    fun reconcileInteractions(current: Collection<PendingInteraction>) {
        val active = current.mapTo(mutableSetOf(), ::pendingKey)
        interactionIds.keys.filterNot(active::contains).toList().forEach { key ->
            interactionIds.remove(key)?.let(manager::cancel)
        }
    }

    /** Completion/failure notifications are useful only after the user leaves the app. */
    fun showTaskFinished(hostName: String, sessionTitle: String, session: DshSessionRef, failed: Boolean) {
        showSessionStage(hostName, sessionTitle, session, if (failed) DshSessionStage.FAILED else DshSessionStage.FINAL)
    }

    /** One stable notification identity per Host-scoped session, including the visible session. */
    fun showSessionStage(hostName: String, sessionTitle: String, session: DshSessionRef, stage: DshSessionStage) {
        if (!canPostNotifications()) return
        val interaction = stage == DshSessionStage.APPROVAL || stage == DshSessionStage.QUESTION
        val title = when (stage) {
            DshSessionStage.APPROVAL, DshSessionStage.QUESTION -> R.string.dsh_notification_attention_title
            DshSessionStage.FINAL -> R.string.dsh_notification_finished_title
            DshSessionStage.FAILED -> R.string.dsh_notification_failed_title
        }
        val channel = if (interaction) INTERACTION_CHANNEL else TASK_CHANNEL
        val key = sessionKey(session)
        sessionStages[key] = stage
        notifySafely(
            stableId("session-stage:$key"),
            baseBuilder(channel, session)
                .setContentTitle(context.getString(title))
                .setContentText(
                    if (interaction) {
                        context.getString(R.string.dsh_notification_attention_text, hostName, sessionTitle)
                    } else {
                        context.getString(R.string.dsh_notification_task_text, hostName, sessionTitle)
                    },
                )
                .setCategory(if (interaction) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_STATUS)
                .setPriority(if (interaction) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
                .setOngoing(interaction)
                .setAutoCancel(!interaction)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification())
                .build(),
        )
    }

    /**
     * Posts a privacy-preserving status for one Host/session/transfer triple. No path, filename,
     * or remote command is exposed in the notification; opening it routes to the exact session.
     */
    fun showFileTransferStatus(
        session: DshSessionRef,
        transferId: String,
        stage: DshFileTransferNotificationStage,
    ) {
        if (appInForeground && stage != DshFileTransferNotificationStage.WAITING_CONFLICT) return
        if (!canPostNotifications()) return
        val waiting = stage == DshFileTransferNotificationStage.WAITING_CONFLICT
        val title = when (stage) {
            DshFileTransferNotificationStage.WAITING_CONFLICT -> R.string.dsh_notification_file_transfer_attention_title
            DshFileTransferNotificationStage.COMPLETED -> R.string.dsh_notification_file_transfer_completed_title
            DshFileTransferNotificationStage.FAILED -> R.string.dsh_notification_file_transfer_failed_title
        }
        notifySafely(
            stableId("file-transfer:${sessionKey(session)}:$transferId"),
            baseBuilder(if (waiting) INTERACTION_CHANNEL else TASK_CHANNEL, session)
                .setContentTitle(context.getString(title))
                .setContentText(context.getString(R.string.dsh_notification_file_transfer_text))
                .setCategory(if (waiting) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_STATUS)
                .setPriority(if (waiting) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
                .setOngoing(waiting)
                .setAutoCancel(!waiting)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification())
                .build(),
        )
    }

    fun clearFileTransferStatus(session: DshSessionRef, transferId: String) {
        manager.cancel(stableId("file-transfer:${sessionKey(session)}:$transferId"))
    }

    fun reconcileSessionInteractions(current: Collection<DshSessionRef>) {
        val active = current.mapTo(mutableSetOf(), ::sessionKey)
        sessionStages.filterValues { it == DshSessionStage.APPROVAL || it == DshSessionStage.QUESTION }
            .keys.filterNot(active::contains).toList().forEach { key ->
                sessionStages.remove(key)
                manager.cancel(stableId("session-stage:$key"))
            }
    }

    fun clearHostInteractions(hostId: HostId) {
        sessionStages.filter { (key, stage) ->
            key.startsWith("${hostId.value}:") && (stage == DshSessionStage.APPROVAL || stage == DshSessionStage.QUESTION)
        }.keys.toList().forEach { key ->
            sessionStages.remove(key)
            manager.cancel(stableId("session-stage:$key"))
        }
    }

    private fun baseBuilder(channel: String, session: DshSessionRef): NotificationCompat.Builder = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.dsh_notification_icon)
        .setContentIntent(openSessionIntent(session))

    private fun publicNotification() = NotificationCompat.Builder(context, INTERACTION_CHANNEL)
        .setSmallIcon(R.drawable.dsh_notification_icon)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(context.getString(R.string.dsh_notification_private_text))
        .build()

    private fun openSessionIntent(session: DshSessionRef): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_DSH_SESSION
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_HOST_ID, session.hostId.value)
            putExtra(EXTRA_SESSION_ID, session.sessionId)
        }
        return PendingIntent.getActivity(
            context,
            stableId("route:${session.hostId.value}:${session.sessionId}"),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val system = context.getSystemService(NotificationManager::class.java)
        system.createNotificationChannels(
            listOf(
                NotificationChannel(
                    INTERACTION_CHANNEL,
                    context.getString(R.string.dsh_notification_interaction_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.dsh_notification_interaction_channel_detail)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                },
                NotificationChannel(
                    TASK_CHANNEL,
                    context.getString(R.string.dsh_notification_task_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.dsh_notification_task_channel_detail)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                },
            ),
        )
    }

    private fun canPostNotifications(): Boolean = manager.areNotificationsEnabled() &&
        (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            )

    @SuppressLint("MissingPermission")
    private fun notifySafely(id: Int, notification: Notification) {
        if (!canPostNotifications()) return
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // Permission can be revoked between the explicit check and the notify call.
        }
    }

    private fun pendingKey(value: PendingInteraction): String = "${value.ref.hostId.value}:${value.ref.rpcId}"

    private fun sessionKey(value: DshSessionRef): String = "${value.hostId.value}:${value.sessionId}"

    private fun stableId(value: String): Int = value.hashCode() and Int.MAX_VALUE

    companion object {
        const val ACTION_OPEN_DSH_SESSION = "com.dsh.t.remote.action.OPEN_SESSION"
        const val EXTRA_HOST_ID = "com.dsh.t.remote.extra.HOST_ID"
        const val EXTRA_SESSION_ID = "com.dsh.t.remote.extra.SESSION_ID"
        private const val INTERACTION_CHANNEL = "dsh_interactions"
        private const val TASK_CHANNEL = "dsh_tasks"
    }
}
