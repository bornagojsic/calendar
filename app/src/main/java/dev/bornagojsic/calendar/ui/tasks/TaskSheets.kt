package dev.bornagojsic.calendar.ui.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.bornagojsic.calendar.domain.Task
import dev.bornagojsic.calendar.domain.TaskDraft
import dev.bornagojsic.calendar.domain.TaskList
import dev.bornagojsic.calendar.ui.DateDialog
import dev.bornagojsic.calendar.ui.TaskCheckbox
import dev.bornagojsic.calendar.ui.event.CUSTOM_REMINDER
import dev.bornagojsic.calendar.ui.event.ChoiceDialog
import dev.bornagojsic.calendar.ui.event.REMINDER_CHOICES
import dev.bornagojsic.calendar.ui.event.ReminderDialog
import dev.bornagojsic.calendar.ui.event.reminderLabel
import dev.bornagojsic.calendar.ui.is24Hour
import dev.bornagojsic.calendar.ui.rememberTimeFormat
import dev.bornagojsic.calendar.ui.taskAccentColor
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class TaskDialog { DATE, TIME, LIST, REMINDER, CUSTOM_REMINDER }

/** Compact bottom sheet for creating or editing a task. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskComposerSheet(
    draft: TaskDraft,
    lists: List<TaskList>,
    writing: Boolean,
    onChange: (TaskDraft) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val writable = remember(lists) { lists.filter { it.writable } }
    val selectedList = lists.find { it.id == draft.listId }
    val dateFormat = remember { DateTimeFormatter.ofPattern("EEE, d MMM") }
    val timeFormat = rememberTimeFormat()
    var dialog by remember { mutableStateOf<TaskDialog?>(null) }
    val titleFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (draft.id == null) titleFocus.requestFocus() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = draft.title,
                onValueChange = { onChange(draft.copy(title = it)) },
                placeholder = { Text("Task title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(titleFocus),
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ComposerPill(
                    label = draft.dueDate?.format(dateFormat) ?: "Add date",
                    active = draft.dueDate != null,
                    mono = draft.dueDate != null,
                    onClick = { dialog = TaskDialog.DATE },
                    onClear = if (draft.dueDate != null) ({ onChange(draft.copy(dueDate = null, dueTime = null, reminderMinutes = null)) }) else null,
                )
                if (draft.dueDate != null) {
                    ComposerPill(
                        label = draft.dueTime?.format(timeFormat) ?: "Add time",
                        active = draft.dueTime != null,
                        mono = draft.dueTime != null,
                        onClick = { dialog = TaskDialog.TIME },
                        onClear = if (draft.dueTime != null) ({ onChange(draft.copy(dueTime = null)) }) else null,
                    )
                }
                if (selectedList != null) {
                    ComposerPill(
                        label = selectedList.name,
                        active = false,
                        dotColor = taskAccentColor(selectedList.color),
                        onClick = { if (writable.size > 1) dialog = TaskDialog.LIST },
                    )
                }
            }

            if (draft.dueDate != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable { dialog = TaskDialog.REMINDER }
                        .padding(vertical = 8.dp),
                ) {
                    Icon(
                        Icons.Default.Notifications,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        draft.reminderMinutes?.let(::taskReminderLabel) ?: "Add reminder",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (draft.reminderMinutes != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (draft.reminderMinutes != null) {
                        IconButton(
                            onClick = { onChange(draft.copy(reminderMinutes = null)) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(Icons.Default.Close, "Remove reminder", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            OutlinedTextField(
                value = draft.notes,
                onValueChange = { onChange(draft.copy(notes = it)) },
                placeholder = { Text("Notes") },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = onSave,
                enabled = draft.valid && !writing,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Text("Save")
            }
        }
    }

    when (dialog) {
        TaskDialog.DATE -> DateDialog(
            date = draft.dueDate ?: LocalDate.now(),
            onPick = { onChange(draft.copy(dueDate = it)) },
            onDismiss = { dialog = null },
        )
        TaskDialog.TIME -> TaskTimeDialog(
            initial = draft.dueTime ?: LocalTime.of(9, 0),
            onPick = { onChange(draft.copy(dueTime = it)) },
            onDismiss = { dialog = null },
        )
        TaskDialog.LIST -> ChoiceDialog(
            items = writable,
            selected = selectedList,
            label = { it.name },
            onPick = { onChange(draft.copy(listId = it.id)) },
            onDismiss = { dialog = null },
        )
        TaskDialog.REMINDER -> ChoiceDialog(
            items = REMINDER_CHOICES + CUSTOM_REMINDER,
            selected = draft.reminderMinutes,
            label = { if (it == CUSTOM_REMINDER) "Custom…" else taskReminderLabel(it) },
            onPick = {
                if (it == CUSTOM_REMINDER) dialog = TaskDialog.CUSTOM_REMINDER
                else onChange(draft.copy(reminderMinutes = it))
            },
            onDismiss = { dialog = null },
        )
        TaskDialog.CUSTOM_REMINDER -> ReminderDialog(
            onDone = { onChange(draft.copy(reminderMinutes = it)) },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}

/** Detail bottom sheet for viewing, completing, editing, or deleting a task. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskDetailSheet(
    task: Task,
    onDismiss: () -> Unit,
    onToggleCompleted: (Task) -> Unit,
    onEdit: (Task) -> Unit,
    onDelete: (Task) -> Unit,
) {
    var deleting by remember { mutableStateOf(false) }
    val timeFormat = rememberTimeFormat()
    val zone = ZoneId.systemDefault()
    val accent = taskAccentColor(task.color)
    val overdue = task.isOverdue(Instant.now(), zone)
    val dueLine = task.dueDate(zone)?.let { d ->
        val dateText = d.format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy"))
        val timeText = task.dueTime(zone)?.format(timeFormat)
        if (timeText == null) dateText else "$dateText · $timeText"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.End) {
                if (task.writable) {
                    IconButton(onClick = { onEdit(task) }) { Icon(Icons.Default.Edit, "Edit") }
                    IconButton(onClick = { deleting = true }) { Icon(Icons.Default.Delete, "Delete") }
                }
            }

            Row(verticalAlignment = Alignment.Top) {
                TaskCheckbox(
                    completed = task.completed,
                    color = accent,
                    size = 22.dp,
                    label = task.label,
                    modifier = Modifier.padding(top = 4.dp, end = 14.dp).size(28.dp),
                    onToggle = if (task.writable) ({ onToggleCompleted(task) }) else null,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        task.label,
                        style = MaterialTheme.typography.headlineSmall,
                        color = if (task.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None,
                        modifier = Modifier.alpha(if (task.completed) 0.7f else 1f),
                    )
                    if (dueLine != null) {
                        Text(
                            dueLine,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (task.notes.isNotBlank()) {
                    Text(
                        task.notes,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 42.dp),
                    )
                }
                task.reminderMinutes?.let { mins ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(32.dp), contentAlignment = Alignment.CenterStart) {
                            Icon(Icons.Default.Notifications, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(taskReminderLabel(mins), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(32.dp), contentAlignment = Alignment.CenterStart) {
                        Box(Modifier.size(12.dp).background(accent, CircleShape))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(task.listName, style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (task.writable) {
                Button(
                    onClick = { onToggleCompleted(task) },
                    modifier = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 16.dp),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Text(if (task.completed) "Mark incomplete" else "Mark completed")
                }
            } else {
                Spacer(Modifier.size(16.dp))
            }
        }
    }

    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete this task?") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    onDelete(task)
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ComposerPill(
    label: String,
    active: Boolean,
    mono: Boolean = false,
    dotColor: Color? = null,
    onClick: () -> Unit,
    onClear: (() -> Unit)? = null,
) {
    val bg = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface
    val border = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .background(bg)
            .border(1.dp, border, MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(start = 10.dp, end = if (onClear != null) 4.dp else 10.dp, top = 6.dp, bottom = 6.dp),
    ) {
        if (dotColor != null) {
            Box(Modifier.size(8.dp).background(dotColor, CircleShape))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (onClear != null) {
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Default.Close,
                contentDescription = "Clear",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp).clickable(onClick = onClear),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskTimeDialog(initial: LocalTime, onPick: (LocalTime) -> Unit, onDismiss: () -> Unit) {
    val state = rememberTimePickerState(initial.hour, initial.minute, is24Hour())
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { TimePicker(state) },
        confirmButton = {
            TextButton(onClick = {
                onPick(LocalTime.of(state.hour, state.minute))
                onDismiss()
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

internal fun taskReminderLabel(minutes: Int): String = if (minutes == 0) "At due time" else reminderLabel(minutes)
