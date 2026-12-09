package dev.bornagojsic.calendar.ui

import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import dev.bornagojsic.calendar.domain.Event
import dev.bornagojsic.calendar.domain.Prefs
import dev.bornagojsic.calendar.domain.Task
import java.time.DayOfWeek
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Loads events for a day range; the ViewModel's `events`. */
typealias EventLoader = (first: LocalDate, last: LocalDate) -> Flow<List<Event>>

/** Loads dated tasks for a day range; the ViewModel's `tasks`. */
typealias TaskLoader = (first: LocalDate, last: LocalDate) -> Flow<List<Task>>

/** Calendar colors toned to one lightness so white text stays legible on the dark canvas. */
fun eventColor(argb: Int): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(argb, hsl)
    hsl[1] = hsl[1].coerceAtMost(0.65f)
    hsl[2] = 0.38f
    return Color(ColorUtils.HSLToColor(hsl))
}

/** Brighter accent tone derived from a task list color for outlines, checkboxes, and time labels on dark surfaces. */
fun taskAccentColor(argb: Int): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(argb, hsl)
    hsl[1] = hsl[1].coerceIn(0.45f, 0.85f)
    hsl[2] = 0.64f
    return Color(ColorUtils.HSLToColor(hsl))
}

fun taskFillColor(argb: Int): Color = taskAccentColor(argb).copy(alpha = 0.16f)

fun taskBorderColor(argb: Int): Color = taskAccentColor(argb).copy(alpha = 0.72f)

val Event.label get() = title.ifBlank { "(No title)" }

/** The user's Settings, provided once at the root. */
val LocalPrefs = staticCompositionLocalOf { Prefs() }

/** The week's first day: the Settings override, else the phone locale's. */
@Composable
fun firstDayOfWeek(): DayOfWeek = LocalPrefs.current.firstDayOfWeek(LocalConfiguration.current.locales[0])

/** The Settings override, else the phone's 12h/24h setting. */
@Composable
fun is24Hour(): Boolean = LocalPrefs.current.clock24 ?: DateFormat.is24HourFormat(LocalContext.current)

/** Follows [is24Hour]. */
@Composable
fun rememberTimeFormat(): DateTimeFormatter = rememberClockFormat("HH:mm", "h:mm a")

/** Hour-only labels for the time grid gutter ("13" or "1 PM"). */
@Composable
fun rememberHourFormat(): DateTimeFormatter = rememberClockFormat("H", "h a")

@Composable
private fun rememberClockFormat(pattern24: String, pattern12: String): DateTimeFormatter {
    val h24 = is24Hour()
    return remember(h24) { DateTimeFormatter.ofPattern(if (h24) pattern24 else pattern12) }
}

/** Vertical step between stacked chips, in sp so it grows with the chip text under large font scales. */
@Composable
fun chipPitch(): Dp = with(LocalDensity.current) { 20.sp.toDp() }

@Composable
fun EventChip(event: Event, modifier: Modifier = Modifier) {
    Text(
        event.label,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .background(eventColor(event.color), MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}

/** Circular task completion checkbox rendered in the list's accent color. */
@Composable
fun TaskCheckbox(
    completed: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    label: String? = null,
    onToggle: (() -> Unit)? = null,
) {
    val semMod = if (label != null) modifier.semantics { contentDescription = label } else modifier
    val boxMod = if (onToggle != null) {
        semMod.clip(CircleShape).toggleable(value = completed, role = Role.Checkbox, onValueChange = { onToggle() })
    } else semMod
    Box(boxMod, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val strokePx = (size.toPx() * 0.12f).coerceAtLeast(1.3.dp.toPx())
            if (completed) {
                drawCircle(color = color)
                val w = this.size.width
                val h = this.size.height
                drawLine(
                    color = Color(0xFF0A0A0B),
                    start = Offset(w * 0.28f, h * 0.52f),
                    end = Offset(w * 0.44f, h * 0.68f),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = Color(0xFF0A0A0B),
                    start = Offset(w * 0.44f, h * 0.68f),
                    end = Offset(w * 0.74f, h * 0.34f),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            } else {
                drawCircle(
                    color = color,
                    radius = (this.size.minDimension - strokePx) / 2f,
                    style = Stroke(width = strokePx, join = StrokeJoin.Round),
                )
            }
        }
    }
}

/** Tinted-fill, colored-border task chip for the all-day strip and month grid. */
@Composable
fun TaskChip(
    task: Task,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onToggle: (() -> Unit)? = null,
) {
    val accent = taskAccentColor(task.color)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (task.completed) 0.5f else 1f)
            .clip(MaterialTheme.shapes.extraSmall)
            .background(taskFillColor(task.color))
            .border(if (compact) 0.75.dp else 1.dp, taskBorderColor(task.color), MaterialTheme.shapes.extraSmall)
            .padding(horizontal = if (compact) 3.dp else 4.dp, vertical = 1.dp),
    ) {
        TaskCheckbox(
            completed = task.completed,
            color = accent,
            size = if (compact) 9.dp else 11.dp,
            label = task.label,
            onToggle = onToggle,
        )
        Spacer(Modifier.width(if (compact) 3.dp else 4.dp))
        Text(
            task.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (task.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val CENTER = Int.MAX_VALUE / 2

/**
 * Endless horizontal pager over date ranges. Page `CENTER + k` shows `rangeOf(k)`.
 * Keeps the pager and [date] in sync both ways: swiping moves [date] into the new page,
 * and an outside change (today, month picker) jumps to the page holding it.
 */
@Composable
fun DatePager(
    date: LocalDate,
    onDate: (LocalDate) -> Unit,
    offsetOf: (LocalDate) -> Int,
    rangeOf: (Int) -> ClosedRange<LocalDate>,
    modifier: Modifier = Modifier,
    page: @Composable (ClosedRange<LocalDate>) -> Unit,
) {
    val state = rememberPagerState(CENTER + offsetOf(date)) { Int.MAX_VALUE }
    val currentDate by rememberUpdatedState(date)
    LaunchedEffect(date) {
        val target = CENTER + offsetOf(date)
        if (target != state.currentPage) state.scrollToPage(target)
    }
    LaunchedEffect(state) {
        snapshotFlow { state.settledPage }.collect {
            val range = rangeOf(it - CENTER)
            if (currentDate !in range) onDate(range.start)
        }
    }
    HorizontalPager(state, modifier, beyondViewportPageCount = 1) { page(rangeOf(it - CENTER)) }
}

/** M3 date picker in a dialog. The picker works in UTC-midnight millis. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateDialog(date: LocalDate, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val state = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
                onDismiss()
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) { DatePicker(state) }
}
