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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

const val EXTRA_TASK_ID = "task_id"
private const val TASK_CHANNEL = "reminders"
private const val ACTION_TASK_ALARM = "dev.bornagojsic.calendar.TASK_ALARM"
private const val ACTION_TASK_COMPLETE = "dev.bornagojsic.calendar.TASK_COMPLETE"
private const val ACTION_TASK_SNOOZE = "dev.bornagojsic.calendar.TASK_SNOOZE"
private const val ACTION_TASK_SNOOZED = "dev.bornagojsic.calendar.TASK_SNOOZED"
private const val EXTRA_TASK_SNOOZE = "task_snooze_minutes"
private const val PREFS_NAME = "task_reminders"
private const val KEY_WATERMARK = "watermark"

/** Schedules the next due task reminder via [AlarmManager]. */
object TaskReminderScheduler {
    fun scheduleNext(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java)
        val pending = alarmPendingIntent(app)
        val now = System.currentTimeMillis()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_WATERMARK)) prefs.edit().putLong(KEY_WATERMARK, now).apply()
        val watermark = prefs.getLong(KEY_WATERMARK, now)
        val zone = ZoneId.systemDefault()
        val nextAt = TaskStore.get(app).tasksWithReminders()
            .mapNotNull { it.reminderAt(zone)?.toEpochMilli() }
            .filter { it > watermark }
            .minOrNull()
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

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(ACTION_TASK_ALARM).setClass(context, TaskReminderReceiver::class.java)
        return PendingIntent.getBroadcast(context, 1001, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

/** Handles scheduled task reminder alarms, Complete, and Snooze notification actions. */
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
                        if (id >= 0) {
                            TaskStore.get(app).setCompletedSync(id, true)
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
                            val am = app.getSystemService(AlarmManager::class.java)
                            val at = System.currentTimeMillis() + minutes * 60_000L
                            val fire = taskBroadcast(app, ACTION_TASK_SNOOZED, id)
                            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire)
                            } else {
                                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire)
                            }
                        }
                    }
                    ACTION_TASK_SNOOZED -> {
                        val id = intent.getLongExtra(EXTRA_TASK_ID, -1)
                        val task = if (id >= 0) TaskStore.get(app).getTask(id) else null
                        if (task != null && !task.completed) notifyTask(app, task)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun fireDue(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val watermark = prefs.getLong(KEY_WATERMARK, now - 60_000L)
        val zone = ZoneId.systemDefault()
        val due = TaskStore.get(context).tasksWithReminders().filter { task ->
            val at = task.reminderAt(zone)?.toEpochMilli() ?: return@filter false
            at in (watermark + 1)..now
        }
        prefs.edit().putLong(KEY_WATERMARK, now).apply()
        due.forEach { notifyTask(context, it) }
        TaskReminderScheduler.scheduleNext(context)
    }
}

/** Reschedules task reminders after device reboot. */
class TaskBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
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
    val n = Notification.Builder(context, TASK_CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(task.label)
        .setContentText(text)
        .setCategory(Notification.CATEGORY_REMINDER)
        .setContentIntent(tap)
        .setAutoCancel(true)
        .addAction(Notification.Action.Builder(null, "Complete", taskBroadcast(context, ACTION_TASK_COMPLETE, task.id)).build())
        .addAction(Notification.Action.Builder(null, snoozeLabel(snooze), taskBroadcast(context, ACTION_TASK_SNOOZE, task.id, snooze)).build())
        .build()
    nm.notify(taskTag(task.id), 0, n)
}
