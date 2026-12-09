package dev.bornagojsic.calendar.domain

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** A CalDAV task list (collection supporting VTODO). */
data class TaskList(
    val id: Long,
    val name: String,
    val account: String,
    val accountType: String,
    val url: String,
    val color: Int,
    val visible: Boolean,
    val writable: Boolean,
) {
    /** Identifies the account in `Prefs.hiddenAccounts`. */
    val accountKey get() = "$accountType/$account"
}

/** One CalDAV VTODO item. */
data class Task(
    val id: Long,
    val listId: Long,
    val listName: String,
    val color: Int,
    val writable: Boolean,
    val uid: String,
    val title: String,
    val notes: String,
    /** Due instant: UTC midnight for date-only tasks, exact instant for timed tasks, null if undated. */
    val due: Instant?,
    val dueAllDay: Boolean,
    val zone: ZoneId,
    val completed: Boolean,
    val completedAt: Instant?,
    /** Minutes before due (0 = at due time), or null for no reminder. */
    val reminderMinutes: Int?,
) {
    val label get() = title.ifBlank { "(No title)" }

    /** Calendar day this task is due on, or null if undated. */
    fun dueDate(displayZone: ZoneId = ZoneId.systemDefault()): LocalDate? =
        due?.atZone(if (dueAllDay) ZoneOffset.UTC else displayZone)?.toLocalDate()

    /** Local time of a timed task in [displayZone], or null for undated/date-only tasks. */
    fun dueTime(displayZone: ZoneId = ZoneId.systemDefault()): LocalTime? =
        if (due == null || dueAllDay) null else due.atZone(displayZone).toLocalTime()

    /** True when open and past its due date/time. */
    fun isOverdue(now: Instant = Instant.now(), displayZone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (completed || due == null) return false
        return if (dueAllDay) dueDate(displayZone)!! < now.atZone(displayZone).toLocalDate() else due < now
    }

    /** Instant when the reminder should fire, or null if none. Date-only tasks anchor at 09:00 local time. */
    fun reminderAt(displayZone: ZoneId = ZoneId.systemDefault()): Instant? {
        val mins = reminderMinutes ?: return null
        val d = due ?: return null
        val anchor = if (dueAllDay) {
            d.atZone(ZoneOffset.UTC).toLocalDate().atTime(9, 0).atZone(displayZone).toInstant()
        } else {
            d
        }
        return anchor.minusSeconds(mins.toLong() * 60L)
    }
}

/** Composer/editor state for creating or editing a task. */
data class TaskDraft(
    val id: Long? = null,
    val listId: Long,
    val title: String = "",
    val notes: String = "",
    val dueDate: LocalDate? = null,
    val dueTime: LocalTime? = null,
    val zone: ZoneId = ZoneId.systemDefault(),
    /** Minutes before due (0 = at due time), or null. Ignored when [dueDate] is null. */
    val reminderMinutes: Int? = null,
    /** Snapshot of the opened task's due instant/zone/date/time so unrelated edits never shift its deadline. */
    val originalDue: Instant? = null,
    val originalZone: ZoneId? = null,
    val originalDueDate: LocalDate? = null,
    val originalDueTime: LocalTime? = null,
) {
    val dueAllDay get() = dueDate != null && dueTime == null

    private val dueUnchanged get() = originalDue != null && dueDate == originalDueDate && dueTime == originalDueTime

    fun dueInstant(): Instant? {
        if (dueUnchanged) return originalDue
        val d = dueDate ?: return null
        return if (dueTime == null) d.atStartOfDay(ZoneOffset.UTC).toInstant()
        else LocalDateTime.of(d, dueTime).atZone(zone).toInstant()
    }

    /** Zone to persist for a timed due instant; keeps the server's zone when the due date/time was not edited. */
    fun effectiveZone(): ZoneId = if (dueUnchanged && originalZone != null) originalZone else zone

    val valid get() = title.isNotBlank()

    companion object {
        fun of(task: Task, displayZone: ZoneId = ZoneId.systemDefault()): TaskDraft {
            val d = task.dueDate(displayZone)
            val t = task.dueTime(displayZone)
            return TaskDraft(
                id = task.id,
                listId = task.listId,
                title = task.title,
                notes = task.notes,
                dueDate = d,
                dueTime = t,
                zone = displayZone,
                reminderMinutes = task.reminderMinutes,
                originalDue = task.due,
                originalZone = if (task.dueAllDay) ZoneOffset.UTC else task.zone,
                originalDueDate = d,
                originalDueTime = t,
            )
        }
    }
}

/** An item placed on a day's 24h time grid (timed event or timed task). */
sealed interface GridItem {
    data class EventItem(val event: Event) : GridItem
    data class TaskItem(val task: Task) : GridItem
}

data class PlacedGridItem(val item: GridItem, val startMin: Int, val endMin: Int, val col: Int, val cols: Int)

/** Lays out one day's timed events and timed tasks into side-by-side columns where they overlap. */
fun layoutDayWithTasks(events: List<Event>, tasks: List<Task>, day: LocalDate, zone: ZoneId): List<PlacedGridItem> {
    val dayStart = day.atStartOfDay(zone).toInstant()
    val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant()
    fun minutes(t: Instant) = t.atZone(zone).toLocalTime().toSecondOfDay() / 60

    val eventEntries = events
        .filter { !it.isBar && it.begin < dayEnd && (it.end > dayStart || it.begin == dayStart) }
        .map {
            val start = if (it.begin <= dayStart) 0 else minutes(it.begin)
            val end = if (it.end >= dayEnd) 24 * 60 else minutes(it.end)
            Triple<GridItem, Int, Int>(GridItem.EventItem(it), start, maxOf(end, start + MIN_BLOCK_MINUTES).coerceAtMost(24 * 60))
        }

    val taskEntries = tasks
        .filter { it.due != null && !it.dueAllDay && it.due >= dayStart && it.due < dayEnd }
        .map {
            val start = minutes(it.due!!)
            val end = (start + MIN_BLOCK_MINUTES).coerceAtMost(24 * 60)
            Triple<GridItem, Int, Int>(GridItem.TaskItem(it), start, end)
        }

    val items = (eventEntries + taskEntries).sortedWith(compareBy({ it.second }, { -it.third }))

    val result = mutableListOf<PlacedGridItem>()
    val cluster = mutableListOf<PlacedGridItem>()
    val colEnds = mutableListOf<Int>()
    var clusterEnd = -1
    fun flush() {
        result += cluster.map { it.copy(cols = colEnds.size) }
        cluster.clear()
        colEnds.clear()
    }
    for ((item, start, end) in items) {
        if (start >= clusterEnd) flush()
        var col = colEnds.indexOfFirst { it <= start }
        if (col < 0) {
            col = colEnds.size
            colEnds += end
        } else {
            colEnds[col] = end
        }
        cluster += PlacedGridItem(item, start, end, col, 0)
        clusterEnd = maxOf(clusterEnd, end)
    }
    flush()
    return result
}

/** An event or task chip stacked in the all-day strip or a month row. */
sealed interface BarItem {
    data class EventBar(val event: Event) : BarItem
    data class TaskBar(val task: Task) : BarItem
}

data class PlacedBar(val item: BarItem, val slot: Int, val startCol: Int, val endCol: Int)

/**
 * Stacks [events] and dated [tasks] over consecutive [days].
 * Multi-day / all-day event bars come first, then tasks and single-day events.
 */
fun layoutBarsWithTasks(events: List<Event>, tasks: List<Task>, days: List<LocalDate>, zone: ZoneId): List<PlacedBar> {
    if (days.isEmpty()) return emptyList()
    fun col(d: LocalDate) = ChronoUnit.DAYS.between(days.first(), d).toInt()

    data class Piece(val item: BarItem, val cols: IntRange, val priority: Int, val sortInstant: Instant)

    val eventPieces = events.flatMap { e ->
        val r = e.days(zone)
        val cols = maxOf(col(r.start), 0)..minOf(col(r.endInclusive), days.size - 1)
        when {
            cols.isEmpty() -> emptyList()
            e.isBar -> listOf(Piece(BarItem.EventBar(e), cols, 0, e.begin))
            else -> cols.map { Piece(BarItem.EventBar(e), it..it, 2, e.begin) }
        }
    }
    val taskPieces = tasks.mapNotNull { t ->
        val d = t.dueDate(zone) ?: return@mapNotNull null
        val c = col(d)
        if (c !in days.indices) return@mapNotNull null
        val prio = if (t.completed) 3 else 1
        Piece(BarItem.TaskBar(t), c..c, prio, t.due ?: Instant.EPOCH)
    }

    val pieces = (eventPieces + taskPieces).sortedWith(
        compareBy({ it.priority }, { it.cols.first }, { -it.cols.last }, { it.sortInstant })
    )
    val taken = List(days.size) { mutableSetOf<Int>() }
    return pieces.map { p ->
        val slot = generateSequence(0) { it + 1 }.first { s -> p.cols.none { s in taken[it] } }
        p.cols.forEach { taken[it] += slot }
        PlacedBar(p.item, slot, p.cols.first, p.cols.last)
    }
}
