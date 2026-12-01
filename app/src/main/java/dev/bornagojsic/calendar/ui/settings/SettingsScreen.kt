package dev.bornagojsic.calendar.ui.settings

import android.accounts.Account
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.bornagojsic.calendar.domain.Prefs
import dev.bornagojsic.calendar.ui.event.CUSTOM_REMINDER
import dev.bornagojsic.calendar.ui.event.ChoiceDialog
import dev.bornagojsic.calendar.ui.event.REMINDER_CHOICES
import dev.bornagojsic.calendar.ui.event.ReminderDialog
import dev.bornagojsic.calendar.ui.event.reminderLabel
import java.time.DayOfWeek
import java.time.format.TextStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    prefs: Prefs,
    onWeekStart: (DayOfWeek?) -> Unit,
    onClock24: (Boolean?) -> Unit,
    onDefaultReminders: (allDay: Boolean, List<Int>) -> Unit,
    onEventMinutes: (Int) -> Unit,
    onSnoozeMinutes: (Int) -> Unit,
    onFullWindow: (Boolean) -> Unit,
    onFullHours: (IntRange) -> Unit,
    /** Keys of every account with calendars on the device; see `CalendarInfo.accountKey`. */
    deviceAccounts: List<String>,
    onAccountHidden: (key: String, hidden: Boolean) -> Unit,
    onSyncMinutes: (Int) -> Unit,
    accounts: List<Account>,
    onAddAccount: (url: String, user: String, password: String, onResult: (String?) -> Unit) -> Unit,
    onRemoveAccount: (Account, (String?) -> Unit) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val locale = LocalConfiguration.current.locales[0]
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        // imePadding: edge-to-edge, so the Full window hour boxes need room to scroll above the keyboard.
        Column(Modifier.fillMaxSize().imePadding()) {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
            Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
                Choice(
                    "Week starts on",
                    listOf(null, DayOfWeek.MONDAY, DayOfWeek.SUNDAY, DayOfWeek.SATURDAY),
                    prefs.weekStart,
                    { it?.getDisplayName(TextStyle.FULL, locale) ?: "Phone default" },
                    onWeekStart,
                )
                HorizontalDivider()
                Choice(
                    "Time format",
                    listOf(null, false, true),
                    prefs.clock24,
                    { when (it) { null -> "Phone default"; false -> "12-hour"; true -> "24-hour" } },
                    onClock24,
                )
                HorizontalDivider()
                FullWindow(prefs.fullWindow, prefs.fullHours, onFullWindow, onFullHours)
                HorizontalDivider()
                Choice("Default event length", listOf(15, 30, 60, 120), prefs.eventMinutes, ::duration, onEventMinutes)
                HorizontalDivider()
                DefaultReminders("Default notifications", prefs.timedReminders) { onDefaultReminders(false, it) }
                HorizontalDivider()
                DefaultReminders("Default all-day notifications", prefs.allDayReminders) { onDefaultReminders(true, it) }
                HorizontalDivider()
                Choice("Snooze for", listOf(5, 10, 15, 30, 60), prefs.snoozeMinutes, ::duration, onSnoozeMinutes)
                HorizontalDivider()
                DeviceAccounts(deviceAccounts, prefs.hiddenAccounts, onAccountHidden)
                Accounts(accounts, onAddAccount, onRemoveAccount)
                if (accounts.isNotEmpty()) {
                    HorizontalDivider()
                    Choice(
                        "Sync every",
                        listOf(15, 30, 60, 240),
                        prefs.syncMinutes,
                        ::duration,
                        onSyncMinutes,
                    )
                }
            }
        }
    }
}

private fun duration(minutes: Int) = if (minutes < 60) "$minutes minutes" else if (minutes == 60) "1 hour" else "${minutes / 60} hours"

@Composable
private fun Title(text: String) = Text(
    text,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    // top: matches the gap a section's last row leaves above the divider.
    modifier = Modifier.padding(start = 24.dp, top = 12.dp, bottom = 4.dp),
)

/** Accounts with calendars on the device; a switched-off account leaves the drawer, views and search but still notifies. */
@Composable
private fun DeviceAccounts(accounts: List<String>, hidden: Set<String>, onHidden: (String, Boolean) -> Unit) {
    Title("Accounts")
    accounts.forEach { key ->
        val shown = key !in hidden
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(shown, role = Role.Switch) { onHidden(key, !it) }
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 8.dp),
        ) {
            // Keys are `type/name`; account types don't contain a slash.
            val name = key.substringAfter('/')
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyLarge)
                // Same name under two account types (e.g. Google and DAVx5): show the type to tell them apart.
                if (accounts.count { it.substringAfter('/') == name } > 1) {
                    Text(key.substringBefore('/'), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Switch(shown, onCheckedChange = null)
        }
    }
}

/** Switch, then From and To hour boxes (disabled while off); a valid pair is saved as soon as it's typed. */
@Composable
private fun FullWindow(on: Boolean, hours: IntRange, onSwitch: (Boolean) -> Unit, onChange: (IntRange) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(on, role = Role.Switch, onValueChange = onSwitch)
            .padding(start = 24.dp, end = 24.dp, top = 6.dp),
    ) {
        Text("Full window", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
        Switch(on, onCheckedChange = null)
    }
    var from by rememberSaveable { mutableStateOf(hours.first.toString()) }
    var to by rememberSaveable { mutableStateOf((hours.last + 1).toString()) }
    val start = from.toIntOrNull()
    val end = to.toIntOrNull()
    val error = if (!on) null else when {
        start == null || start !in 0..23 -> "From must be 0 to 23"
        end == null || end !in 1..24 -> "To must be 1 to 24"
        start >= end -> "From must be before To"
        else -> null
    }
    fun save(f: String, t: String) {
        val a = f.toIntOrNull() ?: return
        val b = t.toIntOrNull() ?: return
        if (a in 0..23 && b in 1..24 && a < b) onChange(a until b)
    }
    val number = KeyboardOptions(keyboardType = KeyboardType.Number)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = if (error == null) 16.dp else 4.dp)) {
        OutlinedTextField(
            from, { from = it.filter(Char::isDigit).take(2); save(from, to) },
            label = { Text("From") }, enabled = on, singleLine = true, isError = error != null, keyboardOptions = number, modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            to, { to = it.filter(Char::isDigit).take(2); save(from, to) },
            label = { Text("To") }, enabled = on, singleLine = true, isError = error != null, keyboardOptions = number, modifier = Modifier.weight(1f),
        )
    }
    error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp))
    }
}

@Composable
private fun DefaultReminders(title: String, reminders: List<Int>, onChange: (List<Int>) -> Unit) {
    // null: closed; false: the presets; true: the custom dialog.
    var custom by remember { mutableStateOf<Boolean?>(null) }
    fun add(minutes: Int) {
        if (minutes !in reminders) onChange((reminders + minutes).sorted())
    }
    Title(title)
    reminders.forEach { m ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp)) {
            Text(reminderLabel(m), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            IconButton(onClick = { onChange(reminders - m) }) { Icon(Icons.Default.Close, "Remove ${reminderLabel(m)}") }
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { custom = false }.padding(horizontal = 12.dp),
    ) {
        Icon(Icons.Default.Add, null, Modifier.padding(12.dp))
        Text("Add notification", style = MaterialTheme.typography.bodyLarge)
    }
    when (custom) {
        false -> ChoiceDialog(
            REMINDER_CHOICES - reminders.toSet() + CUSTOM_REMINDER, null,
            { if (it == CUSTOM_REMINDER) "Custom…" else reminderLabel(it) },
            // ChoiceDialog dismisses before picking, so "Custom…" can open the next dialog.
            { if (it == CUSTOM_REMINDER) custom = true else add(it) },
            { custom = null },
        )
        true -> ReminderDialog(::add) { custom = null }
        null -> Unit
    }
}

/** The app's own CalDAV accounts. */
@Composable
private fun Accounts(
    accounts: List<Account>,
    onAdd: (String, String, String, (String?) -> Unit) -> Unit,
    onRemove: (Account, (String?) -> Unit) -> Unit,
) {
    var adding by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Account?>(null) }
    accounts.forEach { account ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp)) {
            Text(account.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            IconButton(onClick = { removing = account }) { Icon(Icons.Default.Delete, "Remove ${account.name}") }
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { adding = true }.padding(horizontal = 12.dp),
    ) {
        Icon(Icons.Default.Add, null, Modifier.padding(12.dp))
        Text("Add CalDAV account", style = MaterialTheme.typography.bodyLarge)
    }
    if (adding) AddAccountDialog(onAdd, onDismiss = { adding = false })
    removing?.let { account ->
        var busy by remember(account) { mutableStateOf(false) }
        var error by remember(account) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { if (!busy) removing = null },
            title = { Text("Remove ${account.name}?") },
            text = error?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    error = null
                    onRemove(account) { e ->
                        busy = false
                        if (e == null) removing = null else error = e
                    }
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removing = null }, enabled = !busy) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AddAccountDialog(onAdd: (String, String, String, (String?) -> Unit) -> Unit, onDismiss: () -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    var user by rememberSaveable { mutableStateOf("") }
    // Not saveable: the password stays out of saved instance state.
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Add CalDAV account") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val next = KeyboardOptions(imeAction = ImeAction.Next)
                OutlinedTextField(url, { url = it }, label = { Text("Server URL") }, singleLine = true,
                    keyboardOptions = next.copy(keyboardType = KeyboardType.Uri))
                OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, keyboardOptions = next)
                OutlinedTextField(password, { password = it }, label = { Text("App password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && url.isNotBlank() && user.isNotBlank() && password.isNotEmpty(),
                onClick = {
                    busy = true
                    error = null
                    onAdd(url, user.trim(), password) { e ->
                        busy = false
                        if (e == null) onDismiss() else error = e
                    }
                },
            ) { Text(if (busy) "Adding…" else "Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

@Composable
private fun <T> Choice(title: String, options: List<T>, selected: T, label: (T) -> String, onPick: (T) -> Unit) {
    Title(title)
    Column(Modifier.selectableGroup()) {
        options.forEach { option ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(option == selected, role = Role.RadioButton) { onPick(option) }
                    .padding(horizontal = 12.dp),
            ) {
                RadioButton(option == selected, onClick = null, modifier = Modifier.padding(12.dp))
                Text(label(option), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
