package dev.bornagojsic.calendar.ui.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.bornagojsic.calendar.SEARCH_YEARS
import dev.bornagojsic.calendar.domain.Event
import dev.bornagojsic.calendar.domain.Task
import dev.bornagojsic.calendar.ui.EventLoader
import dev.bornagojsic.calendar.ui.TaskCheckbox
import dev.bornagojsic.calendar.ui.TaskLoader
import dev.bornagojsic.calendar.ui.eventColor
import dev.bornagojsic.calendar.ui.label
import dev.bornagojsic.calendar.ui.rememberTimeFormat
import dev.bornagojsic.calendar.ui.taskAccentColor
import dev.bornagojsic.calendar.ui.taskBorderColor
import dev.bornagojsic.calendar.ui.taskFillColor
import dev.bornagojsic.calendar.ui.tasks.formatTaskDue
import kotlinx.coroutines.flow.combine
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

private const val PAST_DAYS = 90L
private const val FUTURE_DAYS = 365L
private const val MAX_YEARS = 10L

private data class DayContent(val day: LocalDate, val tasks: List<Task>, val events: List<Event>)

/** Endless list of days that have events or tasks, plus today and the date it opened on. The window grows by a year when you scroll near either end. */
@Composable
fun ScheduleView(
    date: LocalDate,
    onDate: (LocalDate) -> Unit,
    load: EventLoader,
    loadTasks: TaskLoader,
    onEvent: (Event) -> Unit,
    onTask: (Task) -> Unit,
    onToggleTask: (Task) -> Unit,
) {
    var from by rememberSaveable { mutableLongStateOf(date.minusDays(PAST_DAYS).toEpochDay()) }
    var to by rememberSaveable { mutableLongStateOf(date.plusDays(FUTURE_DAYS).toEpochDay()) }
    // The date the window was centered on; always gets a row, like today, so the list has something to land on.
    var anchor by rememberSaveable { mutableLongStateOf(date.toEpochDay()) }
    // The last loaded window and its items. Kept across window changes so the list doesn't blank out while a wider range loads.
    var loaded by remember { mutableStateOf<Triple<LongRange, List<Event>, List<Task>>?>(null) }
    LaunchedEffect(from, to) {
        val f = LocalDate.ofEpochDay(from)
        val t = LocalDate.ofEpochDay(to)
        combine(load(f, t), loadTasks(f, t), ::Pair).collect { (e, tk) ->
            loaded = Triple(from..to, e, tk)
        }
    }
    // A date outside the window (month picker) recenters it.
    LaunchedEffect(date) {
        if (date.toEpochDay() !in from..to) {
            from = date.minusDays(PAST_DAYS).toEpochDay()
            to = date.plusDays(FUTURE_DAYS).toEpochDay()
            anchor = date.toEpochDay()
        }
    }
    val (window, events, tasks) = loaded ?: return
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now()
    val days = remember(window, events, tasks, anchor, today) {
        groupByDay(events, tasks, zone, LocalDate.ofEpochDay(window.first), LocalDate.ofEpochDay(window.last), listOf(today, LocalDate.ofEpochDay(anchor)))
    }

    // Row i stands for every date in (days[i-1], days[i]], so empty dates map to the next day with items.
    fun indexOf(d: LocalDate) = days.indexOfFirst { it.day >= d }.let { if (it < 0) days.lastIndex else it }
    fun covers(i: Int, d: LocalDate) = d <= days[i].day && (i == 0 || d > days[i - 1].day)

    val list = rememberLazyListState(indexOf(date))
    // Top row by key, not index: indices shift when the window grows into the past.
    fun topIndex() = (list.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? Long)
        ?.let { key -> days.indexOfFirst { it.day.toEpochDay() == key } }?.takeIf { it >= 0 }
    val currentDate by rememberUpdatedState(date)
    LaunchedEffect(date, days) {
        if (date.toEpochDay() !in window) return@LaunchedEffect
        val i = topIndex() ?: return@LaunchedEffect
        if (!covers(i, date)) list.scrollToItem(indexOf(date))
    }
    LaunchedEffect(list, days, window) {
        var grown = false
        snapshotFlow { list.layoutInfo.visibleItemsInfo.map { it.key } }.collect {
            val i = topIndex() ?: return@collect
            if (currentDate.toEpochDay() in window && !covers(i, currentDate)) onDate(days[i].day)
            if (grown) return@collect
            if (it.size >= days.size - i - 5 && to < today.plusYears(MAX_YEARS).toEpochDay()) {
                to += FUTURE_DAYS
                grown = true
            }
            if (i < 5 && from > today.minusYears(MAX_YEARS).toEpochDay()) {
                from -= FUTURE_DAYS
                grown = true
            }
        }
    }

    // A screen of bottom padding, so even the last row (today, a picked date) can sit at the top.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        DayList(days, zone, onEvent, onTask, onToggleTask, list, PaddingValues(bottom = maxHeight))
    }
}

/** Search results: matching Tasks section above Events grouped by day. */
@Composable
fun SearchResults(
    events: List<Event>,
    tasks: List<Task>,
    onEvent: (Event) -> Unit,
    onTask: (Task) -> Unit,
    onToggleTask: (Task) -> Unit,
) {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val now = Instant.now()
    val timeFormat = rememberTimeFormat()
    val days = remember(events) {
        if (events.isEmpty()) emptyList()
        else LocalDate.now().let { t ->
            groupByDay(
                events, emptyList(), zone,
                maxOf(events.minOf { it.days(zone).start }, t.minusYears(SEARCH_YEARS)),
                minOf(events.maxOf { it.days(zone).endInclusive }, t.plusYears(SEARCH_YEARS)),
                emptyList(),
            )
        }
    }
    if (days.isEmpty() && tasks.isEmpty()) {
        Text("No results", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val listState = remember(events, tasks) { LazyListState() }
    val monthFormat = remember { DateTimeFormatter.ofPattern("LLLL yyyy") }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (tasks.isNotEmpty()) {
            item(key = "hdr:tasks") {
                Text(
                    "TASKS",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp),
                )
            }
            items(tasks, key = { "task:${it.id}" }) { task ->
                Box(Modifier.padding(horizontal = 12.dp, vertical = 3.dp)) {
                    ScheduleTask(
                        task = task,
                        meta = formatTaskDue(task, today, zone, timeFormat),
                        overdue = task.isOverdue(now, zone),
                        onTask = onTask,
                        onToggle = onToggleTask,
                    )
                }
            }
        }
        if (days.isNotEmpty()) {
            if (tasks.isNotEmpty()) {
                item(key = "hdr:events") {
                    Text(
                        "EVENTS",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
            }
            itemsIndexed(days, key = { _, d -> d.day.toEpochDay() }) { i, content ->
                Column {
                    if (i == 0 || days[i - 1].day.month != content.day.month || days[i - 1].day.year != content.day.year) {
                        Text(
                            content.day.format(monthFormat),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                        )
                    }
                    DayRow(content, content.day == today, zone, now, onEvent, onTask, onToggleTask)
                }
            }
        }
    }
}

@Composable
private fun DayList(
    days: List<DayContent>,
    zone: ZoneId,
    onEvent: (Event) -> Unit,
    onTask: (Task) -> Unit,
    onToggleTask: (Task) -> Unit,
    list: LazyListState,
    padding: PaddingValues,
) {
    val today = LocalDate.now()
    val now = Instant.now()
    val monthFormat = remember { DateTimeFormatter.ofPattern("LLLL yyyy") }
    LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = padding) {
        itemsIndexed(days, key = { _, content -> content.day.toEpochDay() }) { i, content ->
            Column {
                if (i == 0 || days[i - 1].day.month != content.day.month || days[i - 1].day.year != content.day.year) {
                    Text(
                        content.day.format(monthFormat),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
                    )
                }
                DayRow(content, content.day == today, zone, now, onEvent, onTask, onToggleTask)
            }
        }
    }
}

/** Days in [first, last] with their events and dated tasks (each task stays on its original due date). */
private fun groupByDay(
    events: List<Event>,
    tasks: List<Task>,
    zone: ZoneId,
    first: LocalDate,
    last: LocalDate,
    always: List<LocalDate>,
): List<DayContent> {
    val evMap = sortedMapOf<LocalDate, MutableList<Event>>()
    val taskMap = sortedMapOf<LocalDate, MutableList<Task>>()
    val dates = sortedSetOf<LocalDate>()
    always.filter { it in first..last }.forEach { dates += it }
    for (e in events) {
        val r = e.days(zone)
        var d = maxOf(r.start, first)
        while (d <= minOf(r.endInclusive, last)) {
            dates += d
            evMap.getOrPut(d) { mutableListOf() }.add(e)
            d = d.plusDays(1)
        }
    }
    for (t in tasks) {
        val d = t.dueDate(zone) ?: continue
        if (d in first..last) {
            dates += d
            taskMap.getOrPut(d) { mutableListOf() }.add(t)
        }
    }
    return dates.map { d ->
        DayContent(
            day = d,
            tasks = taskMap[d].orEmpty().sortedWith(compareBy({ it.completed }, { !it.dueAllDay }, { it.due })),
            events = evMap[d].orEmpty().sortedWith(compareBy({ !it.allDay }, { it.begin })),
        )
    }
}

@Composable
private fun DayRow(
    content: DayContent,
    isToday: Boolean,
    zone: ZoneId,
    now: Instant,
    onEvent: (Event) -> Unit,
    onTask: (Task) -> Unit,
    onToggleTask: (Task) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    val timeFormat = rememberTimeFormat()
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.width(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                content.day.dayOfWeek.getDisplayName(TextStyle.SHORT, LocalConfiguration.current.locales[0]),
                style = MaterialTheme.typography.labelSmall,
                color = if (isToday) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(
                Modifier.size(32.dp).background(if (isToday) accent else Color.Transparent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    content.day.dayOfMonth.toString(),
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (isToday) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = 8.dp, top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (content.tasks.isEmpty() && content.events.isEmpty()) {
                Text("No events", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content.tasks.forEach { task ->
                val overdue = task.isOverdue(now, zone)
                val meta = when {
                    overdue -> "Overdue"
                    else -> task.dueTime(zone)?.format(timeFormat)
                }
                ScheduleTask(task, meta, overdue, onTask, onToggleTask)
            }
            content.events.forEach { ScheduleEvent(it, zone, onEvent) }
        }
    }
}

@Composable
private fun ScheduleTask(
    task: Task,
    meta: String?,
    overdue: Boolean,
    onTask: (Task) -> Unit,
    onToggle: (Task) -> Unit,
) {
    val accent = taskAccentColor(task.color)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (task.completed) 0.5f else 1f)
            .clip(MaterialTheme.shapes.small)
            .background(taskFillColor(task.color))
            .border(1.dp, taskBorderColor(task.color), MaterialTheme.shapes.small)
            .clickable { onTask(task) }
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        TaskCheckbox(
            completed = task.completed,
            color = accent,
            size = 18.dp,
            label = task.label,
            modifier = Modifier.size(24.dp),
            onToggle = if (task.writable) ({ onToggle(task) }) else null,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            task.label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (task.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (meta != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                meta,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = if (overdue) MaterialTheme.colorScheme.error else accent,
            )
        }
    }
}

@Composable
private fun ScheduleEvent(event: Event, zone: ZoneId, onEvent: (Event) -> Unit) {
    val format = rememberTimeFormat()
    Column(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(eventColor(event.color))
            .clickable { onEvent(event) }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(event.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = Color.White)
        Text(
            if (event.allDay) "All day" else "${event.begin.atZone(zone).format(format)} – ${event.end.atZone(zone).format(format)}",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = Color.White.copy(alpha = 0.8f),
        )
    }
}
