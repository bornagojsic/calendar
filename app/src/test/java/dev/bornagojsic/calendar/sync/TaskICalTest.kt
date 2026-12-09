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

    @Test
    fun dropsDurationWhenAddingDueDate() {
        val stored = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:dur-1
            DTSTAMP:20261201T000000Z
            DTSTART:20261207T090000Z
            DURATION:PT2H
            SUMMARY:Timed duration task
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(stored, zagreb)!!
        val out = toTaskICal(parsed.copy(due = Instant.parse("2026-12-07T15:00:00Z"), dueAllDay = false, zone = "UTC"), stored, zagreb)
        assertTrue(out, "DUE:20261207T150000Z" in out)
        assertFalse(out, "DURATION:" in out)
    }

    @Test
    fun retainsVTimeZoneForCopiedDtStartOnUndatedTask() {
        val stored = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTIMEZONE
            TZID:Europe/Zagreb
            BEGIN:STANDARD
            DTSTART:19701025T030000
            TZOFFSETFROM:+0200
            TZOFFSETTO:+0100
            END:STANDARD
            END:VTIMEZONE
            BEGIN:VTODO
            UID:tz-1
            DTSTAMP:20261201T000000Z
            DTSTART;TZID=Europe/Zagreb:20261207T090000
            SUMMARY:Start only
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(stored, zagreb)!!
        val out = toTaskICal(parsed.copy(title = "Start only edited"), stored, zagreb)
        assertTrue(out, "DTSTART;TZID=Europe/Zagreb:20261207T090000" in out)
        assertTrue(out, "BEGIN:VTIMEZONE" in out)
        assertTrue(out, "TZID:Europe/Zagreb" in out)
    }

    @Test
    fun preservesRecurrenceOverridesOnUpload() {
        val stored = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:rec-1
            DTSTAMP:20261201T000000Z
            DUE:20261207T100000Z
            RRULE:FREQ=WEEKLY
            SUMMARY:Weekly report
            END:VTODO
            BEGIN:VTODO
            UID:rec-1
            DTSTAMP:20261201T000000Z
            RECURRENCE-ID:20261214T100000Z
            DUE:20261215T100000Z
            SUMMARY:Weekly report (moved)
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(stored, zagreb)!!
        assertEquals("Weekly report", parsed.title)
        val out = toTaskICal(parsed.copy(uid = "moved-uid-2", title = "Weekly report v2"), stored, zagreb)
        assertTrue(out, "RECURRENCE-ID:20261214T100000Z" in out)
        assertTrue(out, "Weekly report (moved)" in out)
        assertFalse(out, "UID:rec-1" in out)
        assertEquals(2, Regex("UID:moved-uid-2").findAll(out).count())
    }

    @Test
    fun readsStartRelativeAlarmAgainstDtStart() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:start-alarm
            DTSTAMP:20261201T000000Z
            DTSTART:20261207T090000Z
            DUE:20261207T170000Z
            SUMMARY:Work block
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Work block
            TRIGGER:-PT10M
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(ics, zagreb)!!
        // 08:50Z is 490 minutes before 17:00Z due time.
        assertEquals(490, parsed.reminderMinutes)
    }

    @Test
    fun dateOnlyReminderIsZoneIndependentAcrossDevices() {
        val row = TaskRow(
            uid = "date-rem",
            title = "Buy milk",
            notes = "",
            due = LocalDate.of(2026, 12, 7).atStartOfDay(ZoneOffset.UTC).toInstant(),
            dueAllDay = true,
            zone = "UTC",
            completed = false,
            completedAt = null,
            reminderMinutes = 0,
        )
        val out = toTaskICal(row, null, zagreb)
        assertTrue(out, "TRIGGER;RELATED=END:PT9H" in out)
        // Parses identically on both Zagreb (UTC+1) and Tokyo (UTC+9) devices.
        assertEquals(0, parseTask(out, zagreb)!!.reminderMinutes)
        assertEquals(0, parseTask(out, ZoneId.of("Asia/Tokyo"))!!.reminderMinutes)

        // Spring-forward (2027-03-28, 02:00 -> 03:00 in Europe/Zagreb): local 09:00 is 8h after midnight.
        val spring = row.copy(due = LocalDate.of(2027, 3, 28).atStartOfDay(ZoneOffset.UTC).toInstant())
        val springOut = toTaskICal(spring, null, zagreb)
        assertTrue(springOut, "TRIGGER;RELATED=END:PT8H" in springOut)
        assertEquals(0, parseTask(springOut, zagreb)!!.reminderMinutes)

        // Fall-back (2027-10-31, 03:00 -> 02:00 in Europe/Zagreb): local 09:00 is 10h after midnight.
        val autumn = row.copy(due = LocalDate.of(2027, 10, 31).atStartOfDay(ZoneOffset.UTC).toInstant())
        val autumnOut = toTaskICal(autumn, null, zagreb)
        assertTrue(autumnOut, "TRIGGER;RELATED=END:PT10H" in autumnOut)
        assertEquals(0, parseTask(autumnOut, zagreb)!!.reminderMinutes)
    }

    @Test
    fun dropsOrphanedRelativeAlarmsWhenAnchorRemoved() {
        val startOnly = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:orphan-start
            DTSTAMP:20261201T000000Z
            DTSTART:20261210T120000Z
            SUMMARY:Start only
            BEGIN:VALARM
            ACTION:DISPLAY
            DESCRIPTION:Start only
            TRIGGER:-PT10M
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsedStart = parseTask(startOnly, zagreb)!!
        // New due before DTSTART drops DTSTART, so the start-relative alarm must also be dropped.
        val outStart = toTaskICal(
            parsedStart.copy(due = Instant.parse("2026-12-08T09:00:00Z"), dueAllDay = false, zone = "UTC"),
            startOnly,
            zagreb,
        )
        assertFalse(outStart, "DTSTART:" in outStart)
        assertFalse(outStart, "BEGIN:VALARM" in outStart)

        val endEmail = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:orphan-end
            DTSTAMP:20261201T000000Z
            DUE:20261210T120000Z
            SUMMARY:Email alarm
            BEGIN:VALARM
            ACTION:EMAIL
            DESCRIPTION:Email alarm
            SUMMARY:Email alarm
            TRIGGER;RELATED=END:-PT15M
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsedEnd = parseTask(endEmail, zagreb)!!
        // Clearing DUE removes the end anchor, so the END-relative EMAIL alarm must be dropped.
        val outEnd = toTaskICal(parsedEnd.copy(due = null, dueAllDay = false), endEmail, zagreb)
        assertFalse(outEnd, "BEGIN:VALARM" in outEnd)
    }

    @Test
    fun preservesUnmappedEmailAlarmOnEdit() {
        val stored = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//test//EN
            BEGIN:VTODO
            UID:email-alarm
            DTSTAMP:20261201T000000Z
            DUE:20261207T140000Z
            SUMMARY:Submit paper
            BEGIN:VALARM
            ACTION:EMAIL
            DESCRIPTION:Reminder
            SUMMARY:Submit paper
            TRIGGER;RELATED=END:-PT30M
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = parseTask(stored, zagreb)!!
        assertNull(parsed.reminderMinutes)
        val out = toTaskICal(parsed.copy(title = "Submit final paper", reminderMinutes = 10), stored, zagreb)
        assertTrue(out, "ACTION:EMAIL" in out)
        assertTrue(out, "ACTION:DISPLAY" in out)
    }
}
