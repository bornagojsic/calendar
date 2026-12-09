package dev.bornagojsic.calendar.reminders

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.bornagojsic.calendar.MainActivity
import dev.bornagojsic.calendar.R
import dev.bornagojsic.calendar.SNOOZE_MINUTES
import dev.bornagojsic.calendar.data.TaskStore
import dev.bornagojsic.calendar.domain.Prefs
import dev.bornagojsic.calendar.domain.Task
import dev.bornagojsic.calendar.settings
import dev.bornagojsic.calendar.sync.CalDavAccounts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

const val EXTRA_TASK_ID = "task_id"
private const val TASK_CHANNEL = "reminders"
private const val ACTION_TASK_ALARM = "dev.bornagojsic.calendar.TASK_ALARM"
private const val ACTION_TASK_COMPLETE = "dev.bornagojsic.calendar.TASK_COMPLETE"
private const val ACTION_TASK_SNOOZE = "dev.bornagojsic.calendar.TASK_SNOOZE"
private const val EXTRA_TASK_SNOOZE = "task_snooze_minutes"
private const val PREFS_NAME = "task_reminders"
private const val KEY_WATERMARK = "watermark"

/** Schedules the next due or snoozed task reminder via [AlarmManager] and clears stale notifications. */
object TaskReminderScheduler {
    fun scheduleNext(context: Context) {
        val app = context.applicationContext
        val store = TaskStore.get(app)
        clearStaleNotifications(app, store)
        val am = app.getSystemService(AlarmManager::class.java)
        val pending = alarmPendingIntent(app)
        val now = System.currentTimeMillis()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedWatermark = if (prefs.contains(KEY_WATERMARK)) prefs.getLong(KEY_WATERMARK, now) else now
        // Clamp watermark if the system clock jumped backward so future reminders aren't skipped.
        val watermark = minOf(storedWatermark, now)
        if (!prefs.contains(KEY_WATERMARK) || watermark != storedWatermark) {
            prefs.edit().putLong(KEY_WATERMARK, watermark).apply()
        }
        val zone = ZoneId.systemDefault()
        val nextScheduled = store.tasksWithReminders()
            .mapNotNull { it.reminderAt(zone)?.toEpochMilli() }
            .filter { it > watermark }
            .minOrNull()
        val nextSnoozed = store.snoozedTasks()
            .map { it.second }
            .minOrNull()
        val nextAt = listOfNotNull(nextScheduled, nextSnoozed).minOrNull()
        if (nextAt == null) {
            am.cancel(pending)
            return
        }
        val triggerAt = maxOf(nextAt, now + 1_000L)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }
    }

    fun cancelNotification(context: Context, taskId: Long) {
        context.getSystemService(NotificationManager::class.java).cancel(taskTag(taskId), 0)
    }

    /** Dismisses active task notifications whose tasks were completed, deleted, or removed with their account. */
    private fun clearStaleNotifications(context: Context, store: TaskStore) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.activeNotifications.forEach { sbn ->
            val tag = sbn.tag ?: return@forEach
            if (!tag.startsWith("task-")) return@forEach
            val id = tag.removePrefix("task-").toLongOrNull() ?: return@forEach
            val task = store.getTask(id)
            if (task == null || task.completed) nm.cancel(tag, sbn.id)
        }
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(ACTION_TASK_ALARM).setClass(context, TaskReminderReceiver::class.java)
        return PendingIntent.getBroadcast(context, 1001, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

/** Handles scheduled/snoozed task reminder alarms, Complete, and Snooze notification actions. */
class TaskReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                when (intent.action) {
                    ACTION_TASK_ALARM -> fireDue(app)
                    ACTION_TASK_COMPLETE -> {
                        val id = intent.getLongExtra(EXTRA_TASK_ID, -1)
                        if (id >= 0 && TaskStore.get(app).setCompletedSync(id, true)) {
                            TaskReminderScheduler.cancelNotification(app, id)
                            CalDavAccounts(app).syncNow()
                            TaskReminderScheduler.scheduleNext(app)
                        }
                    }
                    ACTION_TASK_SNOOZE -> {
                        val id = intent.getLongExtra(EXTRA_TASK_ID, -1)
                        if (id >= 0) {
                            TaskReminderScheduler.cancelNotification(app, id)
                            val minutes = intent.getIntExtra(EXTRA_TASK_SNOOZE, Prefs().snoozeMinutes)
                            val at = System.currentTimeMillis() + minutes * 60_000L
                            TaskStore.get(app).setSnoozedUntil(id, at)
                            TaskReminderScheduler.scheduleNext(app)
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun fireDue(context: Context) {
        val store = TaskStore.get(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val watermark = minOf(prefs.getLong(KEY_WATERMARK, now - 60_000L), now)
        val zone = ZoneId.systemDefault()
        val firedIds = mutableSetOf<Long>()

        store.tasksWithReminders().forEach { task ->
            val at = task.reminderAt(zone)?.toEpochMilli() ?: return@forEach
            if (at in (watermark + 1)..now) {
                firedIds += task.id
                notifyTask(context, task)
            }
        }
        store.snoozedTasks().forEach { (task, untilMillis) ->
            if (untilMillis <= now) {
                store.setSnoozedUntil(task.id, null)
                if (task.id !in firedIds) notifyTask(context, task)
            }
        }
        prefs.edit().putLong(KEY_WATERMARK, now).apply()
        TaskReminderScheduler.scheduleNext(context)
    }
}

/** Reschedules task reminders after device reboot, timezone change, or system clock change. */
class TaskBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            -> Unit
            else -> return
        }
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                TaskReminderScheduler.scheduleNext(app)
            } finally {
                pending.finish()
            }
        }
    }
}

private fun taskTag(taskId: Long) = "task-$taskId"

private fun taskBroadcast(context: Context, action: String, taskId: Long, snoozeMinutes: Int = 0): PendingIntent {
    val intent = Intent(action)
        .setClass(context, TaskReminderReceiver::class.java)
        .putExtra(EXTRA_TASK_ID, taskId)
        .putExtra(EXTRA_TASK_SNOOZE, snoozeMinutes)
    return PendingIntent.getBroadcast(
        context,
        (taskTag(taskId) + action).hashCode(),
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

private fun notifyTask(context: Context, task: Task) {
    val nm = context.getSystemService(NotificationManager::class.java)
    if (!nm.areNotificationsEnabled()) return
    nm.createNotificationChannel(NotificationChannel(TASK_CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
    val open = Intent(context, MainActivity::class.java)
        .putExtra(EXTRA_TASK_ID, task.id)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val tap = PendingIntent.getActivity(context, taskTag(task.id).hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val dueDate = task.dueDate(zone)
    val dateLabel = when (dueDate) {
        null -> ""
        today -> "Today"
        today.plusDays(1) -> "Tomorrow"
        else -> dueDate.format(DateTimeFormatter.ofPattern("EEE, d MMM"))
    }
    val timeLabel = task.dueTime(zone)?.format(DateTimeFormatter.ofPattern("HH:mm"))
    val text = listOfNotNull(
        dateLabel.takeIf { it.isNotEmpty() },
        timeLabel,
        task.listName.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    val snooze = try {
        runBlocking { context.settings.data.first()[SNOOZE_MINUTES] }
    } catch (_: IOException) {
        null
    } ?: Prefs().snoozeMinutes
    val builder = Notification.Builder(context, TASK_CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(task.label)
        .setContentText(text)
        .setCategory(Notification.CATEGORY_REMINDER)
        .setContentIntent(tap)
        .setAutoCancel(true)
    if (task.writable) {
        builder.addAction(Notification.Action.Builder(null, "Complete", taskBroadcast(context, ACTION_TASK_COMPLETE, task.id)).build())
    }
    builder.addAction(Notification.Action.Builder(null, snoozeLabel(snooze), taskBroadcast(context, ACTION_TASK_SNOOZE, task.id, snooze)).build())
    nm.notify(taskTag(task.id), 0, builder.build())
}
