package dev.bornagojsic.calendar.sync

import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.Parameter
import net.fortuna.ical4j.model.ParameterList
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.TimeZoneRegistryFactory
import net.fortuna.ical4j.model.component.VAlarm
import net.fortuna.ical4j.model.component.VToDo
import net.fortuna.ical4j.model.parameter.Related
import net.fortuna.ical4j.model.parameter.TzId
import net.fortuna.ical4j.model.property.Action
import net.fortuna.ical4j.model.property.Completed
import net.fortuna.ical4j.model.property.Description
import net.fortuna.ical4j.model.property.DtStamp
import net.fortuna.ical4j.model.property.Due
import net.fortuna.ical4j.model.property.PercentComplete
import net.fortuna.ical4j.model.property.ProdId
import net.fortuna.ical4j.model.property.Status
import net.fortuna.ical4j.model.property.Summary
import net.fortuna.ical4j.model.property.Trigger
import net.fortuna.ical4j.model.property.Uid
import net.fortuna.ical4j.model.property.immutable.ImmutableVersion
import java.io.StringReader
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.Temporal
import java.time.temporal.TemporalAmount
import kotlin.jvm.optionals.getOrNull

/** Parsed/serializable fields of a single CalDAV VTODO. */
data class TaskRow(
    val uid: String,
    val title: String,
    val notes: String,
    val due: Instant?,
    val dueAllDay: Boolean,
    val zone: String,
    val completed: Boolean,
    val completedAt: Instant?,
    val reminderMinutes: Int?,
)

/** Properties rewritten from [TaskRow]; everything else in a stored VTODO is kept as is on upload. */
private val TASK_MAPPED = setOf(
    Property.UID, Property.DTSTAMP, Property.SUMMARY, Property.DESCRIPTION,
    Property.DUE, Property.STATUS, Property.COMPLETED, Property.PERCENT_COMPLETE,
)

/** Parses the first VTODO from an iCalendar string, or null if none is present. */
fun parseTask(ics: String, floating: ZoneId = ZoneId.systemDefault()): TaskRow? {
    val todo = CalendarBuilder().build(StringReader(ics)).getComponents<VToDo>(Component.VTODO).firstOrNull() ?: return null
    val uid = todo.text(Property.UID) ?: return null
    val dueProp = todo.getProperty<Due<Temporal>>(Property.DUE).getOrNull()
    val dueDate = dueProp?.date
    val dueAllDay = dueDate is LocalDate
    val due = dueDate?.let { taskInstant(it, floating) }
    val zone = when {
        dueProp == null || dueAllDay -> "UTC"
        else -> dueZone(dueProp, floating)
    }
    val status = todo.text(Property.STATUS)
    val completedProp = todo.getProperty<Completed>(Property.COMPLETED).getOrNull()
    val completed = status.equals("COMPLETED", ignoreCase = true) || completedProp != null
    val completedAt = completedProp?.date
    val reminder = todo.alarms.mapNotNull { taskReminderMinutes(it, due, dueAllDay, floating) }.minOrNull()
    return TaskRow(
        uid = uid,
        title = todo.text(Property.SUMMARY).orEmpty(),
        notes = todo.text(Property.DESCRIPTION).orEmpty(),
        due = due,
        dueAllDay = dueAllDay,
        zone = zone,
        completed = completed,
        completedAt = completedAt,
        reminderMinutes = reminder,
    )
}

/**
 * Serializes [row] as an iCalendar VTODO resource. Properties not managed by the app (priority, categories,
 * subtasks, recurrence, etc.) are carried over from [stored], the resource last downloaded or uploaded.
 */
fun toTaskICal(row: TaskRow, stored: String?): String {
    val previous = stored?.let {
        runCatching { CalendarBuilder().build(StringReader(it)).getComponents<VToDo>(Component.VTODO).firstOrNull() }.getOrNull()
    }
    val zones = mutableSetOf<String>()
    val cal = Calendar()
    cal.add<Calendar>(ProdId("-//bornagojsic//Calendar//EN"))
    cal.add<Calendar>(ImmutableVersion.VERSION_2_0)

    val todo = VToDo(false)
    todo.add<VToDo>(Uid(row.uid))
    todo.add<VToDo>(DtStamp(Instant.now()))
    if (row.title.isNotEmpty()) todo.add<VToDo>(Summary(row.title))
    if (row.notes.isNotEmpty()) todo.add<VToDo>(Description(row.notes))

    row.due?.let { dueInstant ->
        val z = runCatching { ZoneId.of(row.zone) }.getOrNull() ?: ZoneOffset.UTC
        val temporal: Temporal = when {
            row.dueAllDay -> dueInstant.atZone(ZoneOffset.UTC).toLocalDate()
            z.normalized() == ZoneOffset.UTC -> dueInstant
            else -> dueInstant.atZone(z).also { zones += z.id }
        }
        todo.add<VToDo>(Due(temporal))
    }

    if (row.completed) {
        todo.add<VToDo>(Status(Status.VALUE_COMPLETED))
        todo.add<VToDo>(Completed(row.completedAt ?: Instant.now()))
        todo.add<VToDo>(PercentComplete(100))
    } else {
        todo.add<VToDo>(Status(Status.VALUE_NEEDS_ACTION))
    }

    previous?.propertyList?.all?.filter { it.name !in TASK_MAPPED }?.forEach { prop ->
        // Avoid writing a DTSTART after DUE, which strict CalDAV servers reject.
        if (prop.name == Property.DTSTART && row.due != null) {
            val start = (prop as? net.fortuna.ical4j.model.property.DtStart<*>)?.date
            if (start != null && taskInstant(start, ZoneId.systemDefault()).isAfter(row.due)) return@forEach
        }
        todo.add<VToDo>(prop)
    }

    if (row.due != null && row.reminderMinutes != null) {
        val trigger = Trigger(ParameterList(listOf(Related.END)), Duration.ofMinutes(-row.reminderMinutes.toLong()))
        val alarm = VAlarm().apply {
            add<VAlarm>(trigger)
            add<VAlarm>(Action(Action.VALUE_DISPLAY))
            add<VAlarm>(Description(row.title.ifEmpty { "Reminder" }))
        }
        todo.add<VToDo>(alarm)
    }

    cal.add<Calendar>(todo)
    val registry = TimeZoneRegistryFactory.getInstance().createRegistry()
    zones.forEach { id -> registry.getTimeZone(id)?.vTimeZone?.let { cal.add<Calendar>(it) } }
    return cal.toString()
}

private fun VToDo.text(name: String) = getProperty<Property>(name).getOrNull()?.value

private fun taskInstant(t: Temporal, floating: ZoneId): Instant = when (t) {
    is LocalDate -> t.atStartOfDay(ZoneOffset.UTC).toInstant()
    is LocalDateTime -> t.atZone(floating).toInstant()
    else -> Instant.from(t)
}

private fun dueZone(due: Due<Temporal>, floating: ZoneId): String = when (val t = due.date) {
    is ZonedDateTime -> listOfNotNull(due.getParameter<TzId>(Parameter.TZID).getOrNull()?.value, t.zone.id)
        .firstOrNull { runCatching { ZoneId.of(it) }.isSuccess } ?: "UTC"
    is LocalDateTime -> floating.id
    else -> "UTC"
}

private fun taskReminderMinutes(alarm: VAlarm, due: Instant?, dueAllDay: Boolean, floating: ZoneId): Int? {
    val trigger = alarm.getProperty<Trigger>(Property.TRIGGER).getOrNull() ?: return null
    if (trigger.isAbsolute) {
        val at = trigger.date
        val anchor = due ?: return null
        val base = if (dueAllDay) anchor.atZone(ZoneOffset.UTC).toLocalDate().atTime(9, 0).atZone(floating).toInstant() else anchor
        return Duration.between(at, base).toMinutes().toInt().takeIf { it >= 0 }
    }
    val amount = trigger.duration ?: return null
    val duration = if (amount is Period) Duration.ofDays(amount.days.toLong()) else Duration.from(amount)
    return (-duration.toMinutes()).toInt().takeIf { it >= 0 }
}
