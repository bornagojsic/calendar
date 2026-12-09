package dev.bornagojsic.calendar.sync

import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.Parameter
import net.fortuna.ical4j.model.ParameterList
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.TimeZoneRegistryFactory
import net.fortuna.ical4j.model.component.VAlarm
import net.fortuna.ical4j.model.component.VTimeZone
import net.fortuna.ical4j.model.component.VToDo
import net.fortuna.ical4j.model.parameter.Related
import net.fortuna.ical4j.model.parameter.TzId
import net.fortuna.ical4j.model.property.Action
import net.fortuna.ical4j.model.property.Completed
import net.fortuna.ical4j.model.property.Description
import net.fortuna.ical4j.model.property.DtStamp
import net.fortuna.ical4j.model.property.DtStart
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

/** Parses the master VTODO (without RECURRENCE-ID, falling back to the first VTODO) from an iCalendar string. */
fun parseTask(ics: String, floating: ZoneId = ZoneId.systemDefault()): TaskRow? {
    val todos = CalendarBuilder().build(StringReader(ics)).getComponents<VToDo>(Component.VTODO)
    val todo = todos.firstOrNull { it.getProperty<Property>(Property.RECURRENCE_ID).isEmpty }
        ?: todos.firstOrNull()
        ?: return null
    val uid = todo.text(Property.UID) ?: return null
    val dueProp = todo.getProperty<Due<Temporal>>(Property.DUE).getOrNull()
    val dueDate = dueProp?.date
    val dueAllDay = dueDate is LocalDate
    val due = dueDate?.let { taskInstant(it, floating) }
    val zone = when {
        dueProp == null || dueAllDay -> "UTC"
        else -> dueZone(dueProp, floating)
    }
    val startProp = todo.getProperty<DtStart<Temporal>>(Property.DTSTART).getOrNull()
    val startDate = startProp?.date
    val startAllDay = startDate is LocalDate
    val start = startDate?.let { taskInstant(it, floating) }
    val status = todo.text(Property.STATUS)
    val completedProp = todo.getProperty<Completed>(Property.COMPLETED).getOrNull()
    val completed = status.equals("COMPLETED", ignoreCase = true) || completedProp != null
    val completedAt = completedProp?.date
    val reminder = todo.alarms
        .mapNotNull { taskReminderMinutes(it, due, dueAllDay, start, startAllDay, floating) }
        .minOrNull()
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
 * subtasks, recurrence, recurrence overrides, unmapped alarms, VTIMEZONEs) are carried over from [stored].
 */
fun toTaskICal(row: TaskRow, stored: String?, floating: ZoneId = ZoneId.systemDefault()): String {
    val storedCal = stored?.let { runCatching { CalendarBuilder().build(StringReader(it)) }.getOrNull() }
    val storedTodos = storedCal?.getComponents<VToDo>(Component.VTODO).orEmpty()
    val previous = storedTodos.firstOrNull { it.getProperty<Property>(Property.RECURRENCE_ID).isEmpty }
        ?: storedTodos.firstOrNull()
    val overrides = storedTodos.filter { it !== previous }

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
            else -> dueInstant.atZone(z)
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
        // RFC 5545 §3.6.2 forbids DUE and DURATION in the same VTODO.
        if (prop.name == Property.DURATION && row.due != null) return@forEach
        // Avoid writing a DTSTART after DUE, which strict CalDAV servers reject.
        if (prop.name == Property.DTSTART && row.due != null) {
            val start = (prop as? DtStart<*>)?.date
            if (start != null && taskInstant(start, floating).isAfter(row.due)) return@forEach
        }
        todo.add<VToDo>(prop)
    }

    // Preserve unmapped alarms (e.g. EMAIL or undated start-relative alarms), and keep original display alarm when unchanged.
    val prevDueProp = previous?.getProperty<Due<Temporal>>(Property.DUE)?.getOrNull()
    val prevDueDate = prevDueProp?.date
    val prevDueAllDay = prevDueDate is LocalDate
    val prevDue = prevDueDate?.let { taskInstant(it, floating) }
    val prevStartProp = previous?.getProperty<DtStart<Temporal>>(Property.DTSTART)?.getOrNull()
    val prevStartDate = prevStartProp?.date
    val prevStartAllDay = prevStartDate is LocalDate
    val prevStart = prevStartDate?.let { taskInstant(it, floating) }
    val prevParsedReminder = previous?.alarms
        ?.mapNotNull { taskReminderMinutes(it, prevDue, prevDueAllDay, prevStart, prevStartAllDay, floating) }
        ?.minOrNull()
    val dueAndReminderUnchanged = previous != null &&
        prevDue == row.due &&
        prevDueAllDay == row.dueAllDay &&
        prevParsedReminder == row.reminderMinutes

    val hasStart = todo.getProperty<Property>(Property.DTSTART).isPresent
    val hasEnd = todo.getProperty<Property>(Property.DUE).isPresent ||
        (hasStart && todo.getProperty<Property>(Property.DURATION).isPresent)

    if (dueAndReminderUnchanged) {
        previous.alarms.filter { hasValidAnchor(it, hasStart, hasEnd) }.forEach { todo.add<VToDo>(it) }
    } else {
        previous?.alarms?.forEach { alarm ->
            val mapped = taskReminderMinutes(alarm, prevDue, prevDueAllDay, prevStart, prevStartAllDay, floating) != null
            if (!mapped && hasValidAnchor(alarm, hasStart, hasEnd)) todo.add<VToDo>(alarm)
        }
        if (row.due != null && row.reminderMinutes != null) {
            val trigger = if (row.dueAllDay) {
                // Date-only tasks anchor reminders at 09:00 local time; compute the exact offset from local midnight
                // so DST transitions (8h spring-forward, 10h fall-back) still fire at local 09:00.
                val date = row.due.atZone(ZoneOffset.UTC).toLocalDate()
                val midnight = date.atStartOfDay(floating).toInstant()
                val fireAt = date.atTime(9, 0).atZone(floating).toInstant().minusSeconds(row.reminderMinutes.toLong() * 60L)
                Trigger(ParameterList(listOf(Related.END)), Duration.between(midnight, fireAt))
            } else {
                Trigger(ParameterList(listOf(Related.END)), Duration.ofMinutes(-row.reminderMinutes.toLong()))
            }
            val alarm = VAlarm().apply {
                add<VAlarm>(trigger)
                add<VAlarm>(Action(Action.VALUE_DISPLAY))
                add<VAlarm>(Description(row.title.ifEmpty { "Reminder" }))
            }
            todo.add<VToDo>(alarm)
        }
    }

    cal.add<Calendar>(todo)
    // Rewrite UID on every carried recurrence override so cross-list moves produce a single valid series.
    overrides.forEach { override ->
        override.replace<VToDo>(Uid(row.uid))
        cal.add<Calendar>(override)
    }

    // Retain VTIMEZONE definitions for every TZID referenced in the emitted calendar; generate only missing ones.
    val referencedTzIds = buildSet {
        fun collect(props: List<Property>) {
            props.forEach { p -> p.getParameter<TzId>(Parameter.TZID).getOrNull()?.value?.let(::add) }
        }
        collect(todo.propertyList.all)
        overrides.forEach { collect(it.propertyList.all) }
    }
    val storedZones = storedCal?.getComponents<VTimeZone>(Component.VTIMEZONE)
        ?.associateBy { it.getProperty<Property>(Property.TZID).getOrNull()?.value }
        .orEmpty()
    val registry = if (referencedTzIds.any { it !in storedZones }) {
        TimeZoneRegistryFactory.getInstance().createRegistry()
    } else null
    referencedTzIds.forEach { id ->
        val existingTz = storedZones[id]
        if (existingTz != null) cal.add<Calendar>(existingTz)
        else registry?.getTimeZone(id)?.vTimeZone?.let { cal.add<Calendar>(it) }
    }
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

private fun hasValidAnchor(alarm: VAlarm, hasStart: Boolean, hasEnd: Boolean): Boolean {
    val trigger = alarm.getProperty<Trigger>(Property.TRIGGER).getOrNull() ?: return false
    if (trigger.isAbsolute) return true
    val related = trigger.getParameter<Related>(Parameter.RELATED).getOrNull()
    return if (related == Related.END) hasEnd else hasStart
}

private fun taskReminderMinutes(
    alarm: VAlarm,
    due: Instant?,
    dueAllDay: Boolean,
    start: Instant?,
    startAllDay: Boolean,
    floating: ZoneId,
): Int? {
    val action = alarm.getProperty<Action>(Property.ACTION).getOrNull()?.value
    if (action != null && !action.equals(Action.VALUE_DISPLAY, ignoreCase = true)) return null
    val dueAnchor = due?.let {
        if (dueAllDay) it.atZone(ZoneOffset.UTC).toLocalDate().atTime(9, 0).atZone(floating).toInstant() else it
    } ?: return null

    val trigger = alarm.getProperty<Trigger>(Property.TRIGGER).getOrNull() ?: return null
    if (trigger.isAbsolute) {
        val at = trigger.date
        return Duration.between(at, dueAnchor).toMinutes().toInt().takeIf { it >= 0 }
    }
    val amount = trigger.duration ?: return null
    val offset = if (amount is Period) Duration.ofDays(amount.days.toLong()) else Duration.from(amount)
    val related = trigger.getParameter<Related>(Parameter.RELATED).getOrNull()
    val useStart = related == Related.START || (related == null && start != null)
    val triggerAt = if (useStart) {
        val s = start ?: return null
        val startBase = if (startAllDay) s.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(floating).toInstant() else s
        startBase.plus(offset)
    } else {
        val endBase = if (dueAllDay) due.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(floating).toInstant() else due
        endBase.plus(offset)
    }
    return Duration.between(triggerAt, dueAnchor).toMinutes().toInt().takeIf { it >= 0 }
}
