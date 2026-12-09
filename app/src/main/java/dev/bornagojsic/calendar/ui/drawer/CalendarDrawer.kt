package dev.bornagojsic.calendar.ui.drawer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.bornagojsic.calendar.ViewMode
import dev.bornagojsic.calendar.data.CalendarInfo
import dev.bornagojsic.calendar.domain.TaskList
import dev.bornagojsic.calendar.ui.taskAccentColor

@Composable
fun CalendarDrawer(
    mode: ViewMode?,
    onMode: (ViewMode) -> Unit,
    calendars: List<CalendarInfo>?,
    onToggleCalendar: (CalendarInfo) -> Unit,
    taskLists: List<TaskList>?,
    onToggleTaskList: (TaskList) -> Unit,
    onSettings: () -> Unit,
) {
    val calsByAccount = calendars.orEmpty().groupBy { it.account }
    val listsByAccount = taskLists.orEmpty().groupBy { it.account }
    val accounts = (calsByAccount.keys + listsByAccount.keys).sorted()

    ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        // One list for everything, so the calendars stay reachable when the drawer is short (landscape).
        LazyColumn {
            item {
                Text(
                    "Calendar",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                )
                HorizontalDivider()
            }
            items(ViewMode.entries) {
                NavigationDrawerItem(
                    label = { Text(it.label) },
                    selected = it == mode,
                    onClick = { onMode(it) },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )
            }
            item { HorizontalDivider(Modifier.padding(top = 8.dp)) }
            when {
                calendars == null && taskLists == null -> Unit
                accounts.isEmpty() -> item {
                    Text(
                        "No calendars on this device",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp),
                    )
                }
                else -> accounts.forEach { account ->
                    val acctCals = calsByAccount[account].orEmpty()
                    val acctLists = listsByAccount[account].orEmpty()
                    item(key = "account:$account") {
                        Text(
                            account,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 4.dp),
                        )
                    }
                    if (acctCals.isNotEmpty()) {
                        if (acctLists.isNotEmpty()) {
                            item(key = "hdr:cals:$account") { DrawerSubheader("CALENDARS") }
                        }
                        items(acctCals, key = { "cal:${it.id}" }) { cal ->
                            ToggleRow(cal.name, Color(cal.color), cal.visible) { onToggleCalendar(cal) }
                        }
                    }
                    if (acctLists.isNotEmpty()) {
                        item(key = "hdr:tasks:$account") { DrawerSubheader("TASK LISTS") }
                        items(acctLists, key = { "list:${it.id}" }) { list ->
                            ToggleRow(list.name, taskAccentColor(list.color), list.visible) { onToggleTaskList(list) }
                        }
                    }
                }
            }
            item {
                HorizontalDivider(Modifier.padding(top = 8.dp))
                NavigationDrawerItem(
                    label = { Text("Settings") },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    selected = false,
                    onClick = onSettings,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun DrawerSubheader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 2.dp),
    )
}

@Composable
private fun ToggleRow(name: String, color: Color, visible: Boolean, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = visible, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = 12.dp),
    ) {
        Checkbox(
            checked = visible,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = color, uncheckedColor = color),
            modifier = Modifier.padding(12.dp),
        )
        Column { Text(name, style = MaterialTheme.typography.bodyLarge) }
    }
}
