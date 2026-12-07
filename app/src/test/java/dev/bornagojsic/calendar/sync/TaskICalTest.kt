package dev.bornagojsic.calendar.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class TaskICalTest {
    private val zagreb = ZoneId.of("Europe/Zagreb")

    @Test
    fun parsesAndRoundTripsTimedTaskPreservingUnknownProperties() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:rent-1@example.com
            DTSTAMP:20261201T000000Z
            DUE;TZID=Europe/Zagreb:20261207T140000
            SUMMARY:Pay rent
            DESCRIPTION:IBAN in Bitwarden
            STATUS:NEEDS-ACTION
            PRIORITY:1
            CATEGORIES:Finance
            RELATED-TO:parent-1@example.com
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Pay rent
            TRIGGER;RELATED=END:-PT15M
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(ics, zagreb)!!
        assertEquals("rent-1@example.com", parsed.uid)
        assertEquals("Pay rent", parsed.title)
        assertEquals("IBAN in Bitwarden", parsed.notes)
        assertEquals(ZonedDateTime.of(2026, 12, 7, 14, 0, 0, 0, zagreb).toInstant(), parsed.due)
        assertFalse(parsed.dueAllDay)
        assertEquals("Europe/Zagreb", parsed.zone)
        assertFalse(parsed.completed)
        assertNull(parsed.completedAt)
        assertEquals(15, parsed.reminderMinutes)

        val completedAt = Instant.parse("2026-12-07T12:30:00Z")
        val out = toTaskICal(parsed.copy(completed = true, completedAt = completedAt, reminderMinutes = 0), ics)
        assertTrue(out, "PRIORITY:1" in out)
        assertTrue(out, "CATEGORIES:Finance" in out)
        assertTrue(out, "RELATED-TO:parent-1@example.com" in out)
        assertTrue(out, "STATUS:COMPLETED" in out)
        assertTrue(out, "PERCENT-COMPLETE:100" in out)
        assertTrue(out, "BEGIN:VTIMEZONE" in out)

        val reparsed = parseTask(out, zagreb)!!
        assertTrue(reparsed.completed)
        assertEquals(completedAt, reparsed.completedAt)
        assertEquals(0, reparsed.reminderMinutes)
        assertEquals(parsed.due, reparsed.due)
    }

    @Test
    fun parsesAndWritesDateOnlyTaskAsUtcMidnight() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:milk-1@example.com
            DTSTAMP:20261201T000000Z
            DUE;VALUE=DATE:20261207
            SUMMARY:Buy milk
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(ics, zagreb)!!
        assertTrue(parsed.dueAllDay)
        assertEquals("UTC", parsed.zone)
        assertEquals(LocalDate.of(2026, 12, 7).atStartOfDay(ZoneOffset.UTC).toInstant(), parsed.due)

        val out = toTaskICal(parsed, null)
        assertTrue(out, "DUE;VALUE=DATE:20261207" in out)
        val reparsed = parseTask(out, zagreb)!!
        assertTrue(reparsed.dueAllDay)
        assertEquals(parsed.due, reparsed.due)
    }

    @Test
    fun uncompletingRemovesCompletedAndPercentComplete() {
        val completedIcs = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:done-1@example.com
            DTSTAMP:20261201T000000Z
            SUMMARY:Done task
            STATUS:COMPLETED
            COMPLETED:20261206T100000Z
            PERCENT-COMPLETE:100
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(completedIcs, zagreb)!!
        assertTrue(parsed.completed)
        assertNotNull(parsed.completedAt)

        val reopened = toTaskICal(parsed.copy(completed = false, completedAt = null), completedIcs)
        assertTrue(reopened, "STATUS:NEEDS-ACTION" in reopened)
        assertFalse(reopened, "COMPLETED:" in reopened)
        assertFalse(reopened, "PERCENT-COMPLETE" in reopened)

        val reparsed = parseTask(reopened, zagreb)!!
        assertFalse(reparsed.completed)
        assertNull(reparsed.completedAt)
    }

    @Test
    fun undatedTaskRoundTripsWithoutDue() {
        val row = TaskRow(
            uid = "bike-1",
            title = "Replace bike chain",
            notes = "",
            due = null,
            dueAllDay = false,
            zone = "UTC",
            completed = false,
            completedAt = null,
            reminderMinutes = null,
        )
        val out = toTaskICal(row, null)
        assertFalse(out, "DUE" in out)
        val parsed = parseTask(out, zagreb)!!
        assertEquals("Replace bike chain", parsed.title)
        assertNull(parsed.due)
        assertNull(parsed.reminderMinutes)
    }
}
