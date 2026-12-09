package dev.bornagojsic.calendar.ui.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.bornagojsic.calendar.domain.Task
import dev.bornagojsic.calendar.domain.TaskList
import dev.bornagojsic.calendar.ui.TaskCheckbox
import dev.bornagojsic.calendar.ui.rememberTimeFormat
import dev.bornagojsic.calendar.ui.taskAccentColor
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Dedicated Tasks view opened from the drawer: list filter chips + Overdue / Upcoming / No date / Completed sections. */
@Composable
fun TasksView(
    lists: List<TaskList>,
    tasks: List<Task>,
    selectedListId: Long?,
    onSelectList: (Long?) -> Unit,
    onTask: (Task) -> Unit,
    onToggle: (Task) -> Unit,
) {
    val visibleLists = remember(lists) { lists.filter { it.visible } }
    // Clear stale list filter if that list was hidden or removed.
    val activeListId = selectedListId?.takeIf { id -> visibleLists.any { it.id == id } }
    val filtered = remember(tasks, activeListId) {
        if (activeListId == null) tasks else tasks.filter { it.listId == activeListId }
    }
    var completedExpanded by rememberSaveable { mutableStateOf(true) }
    val zone = ZoneId.systemDefault()
    val now by produceState(Instant.now()) {
        while (true) {
            delay(60_000)
            value = Instant.now()
        }
    }
    val today = now.atZone(zone).toLocalDate()

    val overdue = remember(filtered, now) { filtered.filter { !it.completed && it.isOverdue(now, zone) } }
    val upcoming = remember(filtered, now) { filtered.filter { !it.completed && it.due != null && !it.isOverdue(now, zone) } }
    val undated = remember(filtered) { filtered.filter { !it.completed && it.due == null } }
    val completed = remember(filtered) { filtered.filter { it.completed } }

    Column(Modifier.fillMaxSize()) {
        if (visibleLists.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "all") {
                    ListFilterChip("All", null, activeListId == null) { onSelectList(null) }
                }
                items(visibleLists, key = { it.id }) { list ->
                    ListFilterChip(list.name, taskAccentColor(list.color), activeListId == list.id) {
                        onSelectList(if (activeListId == list.id) null else list.id)
                    }
                }
            }
            HorizontalDivider()
        }

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.TopStart) {
                Text(
                    if (lists.isEmpty()) "No task lists" else "No tasks",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 88.dp),
            ) {
                if (overdue.isNotEmpty()) {
                    item(key = "hdr:overdue") { SectionHeader("OVERDUE", MaterialTheme.colorScheme.error) }
                    items(overdue, key = { it.id }) { task ->
                        TaskListRow(task, today, zone, overdue = true, onTask = onTask, onToggle = onToggle)
                    }
                }
                if (upcoming.isNotEmpty()) {
                    item(key = "hdr:upcoming") { SectionHeader("UPCOMING", MaterialTheme.colorScheme.onSurfaceVariant) }
                    items(upcoming, key = { it.id }) { task ->
                        TaskListRow(task, today, zone, overdue = false, onTask = onTask, onToggle = onToggle)
                    }
                }
                if (undated.isNotEmpty()) {
                    item(key = "hdr:nodate") { SectionHeader("NO DATE", MaterialTheme.colorScheme.onSurfaceVariant) }
                    items(undated, key = { it.id }) { task ->
                        TaskListRow(task, today, zone, overdue = false, onTask = onTask, onToggle = onToggle)
                    }
                }
                if (completed.isNotEmpty()) {
                    item(key = "hdr:completed") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { completedExpanded = !completedExpanded }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        ) {
                            Text(
                                "COMPLETED (${completed.size})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                if (completedExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = if (completedExpanded) "Collapse completed" else "Expand completed",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (completedExpanded) {
                        items(completed, key = { it.id }) { task ->
                            TaskListRow(task, today, zone, overdue = false, onTask = onTask, onToggle = onToggle)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ListFilterChip(label: String, dotColor: Color?, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surface
    val border = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .background(bg)
            .border(1.dp, border, MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        if (dotColor != null) {
            Box(Modifier.size(8.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionHeader(title: String, color: Color) {
    Text(
        title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = color,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
    )
}

@Composable
private fun TaskListRow(
    task: Task,
    today: LocalDate,
    zone: ZoneId,
    overdue: Boolean,
    onTask: (Task) -> Unit,
    onToggle: (Task) -> Unit,
) {
    val timeFormat = rememberTimeFormat()
    val accent = taskAccentColor(task.color)
    val dueText = formatTaskDue(task, today, zone, timeFormat)
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (task.completed) 0.5f else 1f)
                .clickable { onTask(task) }
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            TaskCheckbox(
                completed = task.completed,
                color = accent,
                size = 20.dp,
                label = task.label,
                modifier = Modifier.size(32.dp),
                onToggle = if (task.writable) ({ onToggle(task) }) else null,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                task.label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (task.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (dueText != null) {
                Spacer(Modifier.width(12.dp))
                Text(
                    dueText,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider()
    }
}

internal fun formatTaskDue(task: Task, today: LocalDate, zone: ZoneId, timeFormat: DateTimeFormatter): String? {
    val d = task.dueDate(zone) ?: return null
    val dayText = when (d) {
        today -> "Today"
        today.plusDays(1) -> "Tomorrow"
        today.minusDays(1) -> "Yesterday"
        else -> {
            val pattern = if (d.year == today.year) "d MMM" else "d MMM yyyy"
            d.format(DateTimeFormatter.ofPattern(pattern))
        }
    }
    val time = task.dueTime(zone)?.format(timeFormat)
    return if (time == null) dayText else "$dayText $time"
}
