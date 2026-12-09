package dev.bornagojsic.calendar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class TaskDomainTest {
    private val zone = ZoneId.of("Europe/Zagreb")

    private fun task(
        id: Long = 1,
        due: Instant? = null,
        allDay: Boolean = false,
        completed: Boolean = false,
        reminderMinutes: Int? = null,
    ) = Task(
        id = id,
        listId = 1,
        listName = "Personal",
        color = 0xFF346BF1.toInt(),
        writable = true,
        uid = "uid-$id",
        title = "Task $id",
        notes = "",
        due = due,
        dueAllDay = allDay,
        zone = if (allDay) ZoneOffset.UTC else zone,
        completed = completed,
        completedAt = if (completed) Instant.EPOCH else null,
        reminderMinutes = reminderMinutes,
    )

    @Test
    fun dateOnlyTaskStaysOnItsCalendarDayAcrossTimeZones() {
        val due = LocalDate.of(2026, 12, 7).atStartOfDay(ZoneOffset.UTC).toInstant()
        val t = task(due = due, allDay = true)
        assertEquals(LocalDate.of(2026, 12, 7), t.dueDate(ZoneId.of("America/Los_Angeles")))
        assertEquals(LocalDate.of(2026, 12, 7), t.dueDate(zone))
        assertEquals(null, t.dueTime(zone))
    }

    @Test
    fun overdueChecksDateOnlyAndTimedTasks() {
        val now = ZonedDateTime.of(2026, 12, 7, 12, 0, 0, 0, zone).toInstant()
        val yesterday = task(due = LocalDate.of(2026, 12, 6).atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true)
        val todayAllDay = task(due = LocalDate.of(2026, 12, 7).atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true)
        val earlierToday = task(due = ZonedDateTime.of(2026, 12, 7, 10, 0, 0, 0, zone).toInstant(), allDay = false)
        val laterToday = task(due = ZonedDateTime.of(2026, 12, 7, 14, 0, 0, 0, zone).toInstant(), allDay = false)
        val completedPast = yesterday.copy(completed = true)

        assertTrue(yesterday.isOverdue(now, zone))
        assertFalse(todayAllDay.isOverdue(now, zone))
        assertTrue(earlierToday.isOverdue(now, zone))
        assertFalse(laterToday.isOverdue(now, zone))
        assertFalse(completedPast.isOverdue(now, zone))
    }

    @Test
    fun reminderAtAnchorsDateOnlyAtNineAm() {
        val d = LocalDate.of(2026, 12, 7)
        val allDay = task(due = d.atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true, reminderMinutes = 0)
        assertEquals(ZonedDateTime.of(d, LocalTime.of(9, 0), zone).toInstant(), allDay.reminderAt(zone))

        val timed = task(due = ZonedDateTime.of(d, LocalTime.of(14, 0), zone).toInstant(), allDay = false, reminderMinutes = 15)
        assertEquals(ZonedDateTime.of(d, LocalTime.of(13, 45), zone).toInstant(), timed.reminderAt(zone))
    }

    @Test
    fun layoutDayWithTasksSplitsOverlappingEventAndTimedTask() {
        val day = LocalDate.of(2026, 12, 7)
        val ev = Event(
            id = 10,
            eventId = 10,
            title = "Design review",
            begin = ZonedDateTime.of(day, LocalTime.of(14, 0), zone).toInstant(),
            end = ZonedDateTime.of(day, LocalTime.of(15, 0), zone).toInstant(),
            allDay = false,
            color = 0xFF346BF1.toInt(),
        )
        val timedTask = task(id = 1, due = ZonedDateTime.of(day, LocalTime.of(14, 0), zone).toInstant(), allDay = false)
        val standaloneTask = task(id = 2, due = ZonedDateTime.of(day, LocalTime.of(10, 0), zone).toInstant(), allDay = false)
        val dateOnlyTask = task(id = 3, due = day.atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true)

        val placed = layoutDayWithTasks(listOf(ev), listOf(timedTask, standaloneTask, dateOnlyTask), day, zone)
        assertEquals(3, placed.size)

        val morning = placed.single { it.item == GridItem.TaskItem(standaloneTask) }
        assertEquals(600, morning.startMin)
        assertEquals(630, morning.endMin)
        assertEquals(1, morning.cols)

        val afternoonEvent = placed.single { it.item == GridItem.EventItem(ev) }
        val afternoonTask = placed.single { it.item == GridItem.TaskItem(timedTask) }
        assertEquals(2, afternoonEvent.cols)
        assertEquals(2, afternoonTask.cols)
        assertTrue(afternoonEvent.col != afternoonTask.col)
    }

    @Test
    fun layoutBarsWithTasksStacksOpenBeforeCompleted() {
        val days = (0L..2L).map { LocalDate.of(2026, 12, 7).plusDays(it) }
        val ev = Event(
            id = 1,
            eventId = 1,
            title = "Offsite",
            begin = days[0].atStartOfDay(ZoneOffset.UTC).toInstant(),
            end = days[1].atStartOfDay(ZoneOffset.UTC).toInstant(),
            allDay = true,
            color = 0xFF346BF1.toInt(),
        )
        val openTask = task(id = 1, due = days[0].atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true, completed = false)
        val doneTask = task(id = 2, due = days[0].atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true, completed = true)

        val bars = layoutBarsWithTasks(listOf(ev), listOf(doneTask, openTask), days, zone)
        assertEquals(3, bars.size)
        assertEquals(0, bars.single { it.item == BarItem.EventBar(ev) }.slot)
        assertEquals(1, bars.single { it.item == BarItem.TaskBar(openTask) }.slot)
        assertEquals(2, bars.single { it.item == BarItem.TaskBar(doneTask) }.slot)
    }

    @Test
    fun taskDraftPreservesDueInstantAcrossTimeZones() {
        val utcDue = Instant.parse("2026-12-07T14:00:00Z")
        val utcTask = task(id = 7, due = utcDue, allDay = false).copy(zone = ZoneOffset.UTC)

        val draft = TaskDraft.of(utcTask, displayZone = zone)
        assertEquals(LocalDate.of(2026, 12, 7), draft.dueDate)
        assertEquals(LocalTime.of(15, 0), draft.dueTime)

        // Title-only edit must keep the exact UTC instant and zone.
        val titleEdited = draft.copy(title = "Renamed")
        assertEquals(utcDue, titleEdited.dueInstant())
        assertEquals(ZoneOffset.UTC, titleEdited.effectiveZone())

        // Changing due time converts in displayZone (Europe/Zagreb, UTC+1).
        val timeEdited = draft.copy(dueTime = LocalTime.of(16, 0))
        assertEquals(Instant.parse("2026-12-07T15:00:00Z"), timeEdited.dueInstant())
        assertEquals(zone, timeEdited.effectiveZone())
    }
}
