package dev.bornagojsic.calendar

import android.Manifest
import androidx.compose.runtime.produceState
import dev.bornagojsic.calendar.data.EventColor
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import dev.bornagojsic.calendar.ui.LocalPrefs
import dev.bornagojsic.calendar.domain.Prefs
import dev.bornagojsic.calendar.ui.schedule.SearchResults
import dev.bornagojsic.calendar.ui.settings.SettingsScreen
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.key
import dev.bornagojsic.calendar.data.TaskStore
import dev.bornagojsic.calendar.domain.Task
import dev.bornagojsic.calendar.reminders.EXTRA_TASK_ID
import dev.bornagojsic.calendar.reminders.TaskReminderScheduler
import dev.bornagojsic.calendar.ui.tasks.TaskComposerSheet
import dev.bornagojsic.calendar.ui.tasks.TaskDetailSheet
import dev.bornagojsic.calendar.ui.tasks.TasksView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.datastore.preferences.preferencesDataStore
import dev.bornagojsic.calendar.ui.DateDialog
import dev.bornagojsic.calendar.ui.day.TimeGridView
import dev.bornagojsic.calendar.ui.month.MonthView
import dev.bornagojsic.calendar.ui.schedule.ScheduleView
import android.content.Intent
import android.widget.Toast
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.FloatingActionButton
import dev.bornagojsic.calendar.ui.event.EventEditor
import dev.bornagojsic.calendar.ui.event.EventSheet
import java.time.LocalDateTime
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.bornagojsic.calendar.data.CalendarRepository
import dev.bornagojsic.calendar.sync.CalDavAccounts
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import dev.bornagojsic.calendar.ui.drawer.CalendarDrawer
import dev.bornagojsic.calendar.ui.theme.CalendarTheme
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import android.os.Build
import androidx.compose.runtime.LaunchedEffect
import dev.bornagojsic.calendar.reminders.EXTRA_BEGIN
import dev.bornagojsic.calendar.reminders.EXTRA_EVENT_ID
import java.time.format.DateTimeFormatter

private val PERMISSIONS = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

class MainActivity : ComponentActivity() {
    /** The occurrence a tapped reminder points at, until the screen shows it. */
    private var opening by mutableStateOf<Pair<Long, Instant>?>(null)

    /** The task a tapped task reminder points at, until the screen shows it. */
    private var openingTask by mutableStateOf<Long?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only on a fresh start: after rotation the sheet is already open, or the user closed it.
        if (savedInstanceState == null) {
            opening = intent.reminder()
            openingTask = intent.taskReminder()
        }
        // Dark-only app: force light system bar icons even when the phone is in light mode.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            CalendarTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    var granted by remember { mutableStateOf(hasPermissions()) }
                    // Re-check on resume: the user may have granted access in system settings.
                    LifecycleResumeEffect(Unit) {
                        granted = hasPermissions()
                        onPauseOrDispose {}
                    }
                    if (granted) CalendarScreen(
                        opening = opening,
                        onOpened = { opening = null },
                        openingTask = openingTask,
                        onOpenedTask = { openingTask = null },
                    ) else PermissionScreen(onResult = { granted = hasPermissions() })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.reminder()?.let { opening = it }
        intent.taskReminder()?.let { openingTask = it }
    }

    private fun Intent.reminder() = getLongExtra(EXTRA_EVENT_ID, -1).takeIf { it >= 0 }
        ?.let { it to Instant.ofEpochMilli(getLongExtra(EXTRA_BEGIN, 0)) }

    private fun Intent.taskReminder() = getLongExtra(EXTRA_TASK_ID, -1).takeIf { it >= 0 }

    private fun hasPermissions() = PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
private fun PermissionScreen(onResult: () -> Unit) {
    val activity = LocalActivity.current ?: return
    // After a denial with no rationale allowed, the system dialog won't show again: send the user to settings.
    // Held in state and set on every result, since repeated denials change nothing else that would recompose.
    var blocked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        blocked = PERMISSIONS.none { activity.shouldShowRequestPermissionRationale(it) }
        onResult()
    }
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Calendar access needed", style = MaterialTheme.typography.titleLarge)
        Button(onClick = {
            if (blocked) {
                activity.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
                )
            } else {
                launcher.launch(PERMISSIONS)
            }
        }) { Text(if (blocked) "Open settings" else "Grant access") }
    }
}

/** One instance per process: the reminder receivers read it too. */
internal val Context.settings by preferencesDataStore("settings")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CalendarScreen(
    opening: Pair<Long, Instant>?,
    onOpened: () -> Unit,
    openingTask: Long?,
    onOpenedTask: () -> Unit,
) {
    // Application context: the ViewModel outlives the Activity.
    val app = LocalContext.current.applicationContext
    val vm: CalendarViewModel = viewModel(factory = viewModelFactory {
        initializer {
            CalendarViewModel(
                repo = CalendarRepository(app.contentResolver),
                taskStore = TaskStore.get(app),
                settings = app.settings,
                caldav = CalDavAccounts(app),
                onTaskRemindersChanged = { TaskReminderScheduler.scheduleNext(app) },
                onCancelTaskNotification = { TaskReminderScheduler.cancelNotification(app, it) },
            )
        }
    })
    val calendars by vm.calendars.collectAsStateWithLifecycle()
    val allCalendars by vm.allCalendars.collectAsStateWithLifecycle()
    val taskLists by vm.taskLists.collectAsStateWithLifecycle()
    val allTaskLists by vm.allTaskLists.collectAsStateWithLifecycle()
    val allTasks by vm.allTasks.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val date by vm.date.collectAsStateWithLifecycle()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val titleFormat = remember { DateTimeFormatter.ofPattern("LLLL yyyy") }
    var picking by rememberSaveable { mutableStateOf(false) }
    var fabExpanded by rememberSaveable { mutableStateOf(false) }
    var selectedTaskListId by rememberSaveable { mutableStateOf<Long?>(null) }
    val selected by vm.selected.collectAsStateWithLifecycle()
    val details by vm.details.collectAsStateWithLifecycle()
    val selectedTask by vm.selectedTask.collectAsStateWithLifecycle()
    val prefs by vm.prefs.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val results by vm.results.collectAsStateWithLifecycle()
    val taskResults by vm.taskResults.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val onError: (Throwable) -> Unit = { Toast.makeText(context, "Couldn't save: ${it.message}", Toast.LENGTH_LONG).show() }
    fun createEvent(start: LocalDateTime?) {
        val ok = if (start == null) vm.create() else vm.create(start)
        if (!ok) Toast.makeText(context, "No writable calendar", Toast.LENGTH_SHORT).show()
    }
    fun createTask(dueDate: LocalDate? = null, preferredListId: Long? = null) {
        if (!vm.createTask(dueDate, preferredListId)) {
            Toast.makeText(context, "No writable task list", Toast.LENGTH_SHORT).show()
        }
    }
    fun toggleTask(task: Task) {
        val next = !task.completed
        vm.setTaskCompleted(task, next, onError)
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val res = snackbarHostState.showSnackbar(
                message = if (next) "Task completed" else "Marked incomplete",
                actionLabel = "Undo",
                duration = SnackbarDuration.Short,
            )
            if (res == SnackbarResult.ActionPerformed) {
                vm.setTaskCompleted(task, !next, onError)
            }
        }
    }
    LaunchedEffect(opening) {
        opening?.let { (id, begin) -> vm.open(id, begin) }
        onOpened()
    }
    LaunchedEffect(openingTask) {
        openingTask?.let { vm.openTask(it) }
        onOpenedTask()
    }
    LaunchedEffect(mode, query) { fabExpanded = false }
    // Not part of the gate above: the calendar works without reminders. The system stops asking after two denials.
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    BackHandler(enabled = fabExpanded) { fabExpanded = false }
    BackHandler(enabled = drawerState.isOpen) { scope.launch { drawerState.close() } }
    BackHandler(enabled = query != null) { vm.search(null) }

    // Settings reach every view, sheet and dialog below.
    CompositionLocalProvider(LocalPrefs provides (prefs ?: Prefs())) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                CalendarDrawer(
                    mode = mode,
                    onMode = {
                        vm.setMode(it)
                        scope.launch { drawerState.close() }
                    },
                    // All accounts hidden: show no list rather than the "no calendars on this device" hint.
                    calendars = calendars.takeUnless { it.isNullOrEmpty() && !allCalendars.isNullOrEmpty() },
                    onToggleCalendar = { vm.setVisible(it.id, !it.visible) },
                    taskLists = taskLists.takeUnless { it.isNullOrEmpty() && !allTaskLists.isNullOrEmpty() },
                    onToggleTaskList = { vm.setTaskListVisible(it.id, !it.visible) },
                    onSettings = {
                        settingsOpen = true
                        scope.launch { drawerState.close() }
                    },
                )
            },
        ) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    if (query != null) SearchBar(query.orEmpty(), vm::search) else TopAppBar(
                        title = {
                            if (mode == ViewMode.TASKS) {
                                Text("Tasks")
                            } else {
                                Text(
                                    date.format(titleFormat),
                                    modifier = Modifier.clickable(onClickLabel = "Pick a date") { picking = true },
                                )
                            }
                        },
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(Icons.Default.Menu, contentDescription = "Open menu")
                            }
                        },
                        actions = {
                            IconButton(onClick = { vm.search("") }) { Icon(Icons.Default.Search, contentDescription = "Search") }
                            if (mode != ViewMode.TASKS) TodayButton(onClick = { vm.setDate(LocalDate.now()) })
                            var overflow by remember { mutableStateOf(false) }
                            IconButton(onClick = { overflow = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More options") }
                            DropdownMenu(overflow, onDismissRequest = { overflow = false }) {
                                DropdownMenuItem(text = { Text("Refresh") }, onClick = {
                                    overflow = false
                                    vm.refresh()
                                })
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                },
                floatingActionButton = {
                    if (query == null) {
                        if (mode == ViewMode.TASKS) {
                            FloatingActionButton(onClick = { createTask(dueDate = null, preferredListId = selectedTaskListId) }) {
                                Icon(Icons.Default.Add, contentDescription = "New task")
                            }
                        } else {
                            SpeedDialFab(
                                expanded = fabExpanded,
                                onToggle = { fabExpanded = !fabExpanded },
                                onTask = {
                                    fabExpanded = false
                                    createTask(dueDate = date)
                                },
                                onEvent = {
                                    fabExpanded = false
                                    createEvent(null)
                                },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    PullToRefreshBox(vm.refreshing, vm::refresh, Modifier.fillMaxSize()) {
                        // key: each view keeps its own pager/list state; switching views (or the week start) starts fresh at `date`.
                        if (query != null) {
                            if (results != null || taskResults != null) {
                                SearchResults(
                                    events = results.orEmpty(),
                                    tasks = taskResults.orEmpty(),
                                    onEvent = vm::select,
                                    onTask = vm::selectTask,
                                    onToggleTask = ::toggleTask,
                                )
                            }
                        } else key(mode, prefs?.weekStart) {
                            when (val m = mode.takeIf { prefs != null }) {
                                null -> Unit
                                ViewMode.SCHEDULE -> ScheduleView(date, vm::setDate, vm::events, vm::tasks, vm::select, vm::selectTask, ::toggleTask)
                                ViewMode.MONTH -> MonthView(date, vm::setDate, onDay = {
                                    vm.setDate(it)
                                    vm.setMode(ViewMode.DAY)
                                }, vm::events, vm::tasks)
                                ViewMode.TASKS -> TasksView(
                                    lists = taskLists.orEmpty(),
                                    tasks = allTasks,
                                    selectedListId = selectedTaskListId,
                                    onSelectList = { selectedTaskListId = it },
                                    onTask = vm::selectTask,
                                    onToggle = ::toggleTask,
                                )
                                else -> TimeGridView(m.days, date, vm::setDate, vm::events, vm::tasks, vm::select, vm::selectTask, ::toggleTask, onSlot = { createEvent(it) })
                            }
                        }
                    }
                    if (fabExpanded) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { fabExpanded = false },
                        )
                    }
                }
            }
        }
        if (settingsOpen) prefs?.let {
            val deviceAccountKeys = (allCalendars.orEmpty().map { c -> c.accountKey } + allTaskLists.orEmpty().map { l -> l.accountKey }).distinct()
            SettingsScreen(
                it, vm::setWeekStart, vm::setClock24,
                vm::setDefaultReminders, vm::setEventMinutes, vm::setSnoozeMinutes, vm::setFullWindow, vm::setFullHours,
                deviceAccountKeys, vm::setAccountHidden,
                vm::setSyncMinutes, accounts, vm::addAccount, vm::removeAccount,
                onClose = { settingsOpen = false },
            )
        }
        if (picking) DateDialog(date, onPick = { vm.setDate(it) }, onDismiss = { picking = false })
        selected?.let { event ->
            EventSheet(
                event = event,
                details = details?.takeIf { it.eventId == event.eventId },
                onDismiss = { vm.select(null) },
                onEdit = vm::edit,
                onDelete = { src, s -> vm.delete(src, s, onError) },
            )
        }
        selectedTask?.let { task ->
            TaskDetailSheet(
                task = task,
                onDismiss = { vm.selectTask(null) },
                onToggleCompleted = ::toggleTask,
                onEdit = vm::editTask,
                onDelete = { vm.deleteTask(it, onError) },
            )
        }
        vm.taskEditor?.let { draft ->
            val currentList = allTaskLists?.find { l -> l.id == draft.listId }
            val availableLists = taskLists.orEmpty() + listOfNotNull(currentList?.takeIf { l -> l !in taskLists.orEmpty() })
            TaskComposerSheet(
                draft = draft,
                lists = availableLists,
                writing = vm.writing,
                onChange = vm::updateTaskDraft,
                onSave = { vm.saveTask(onError) },
                onDismiss = vm::closeTaskEditor,
            )
        }
        vm.editor?.let {
            // All calendars: a reminder can open an event of a hidden account.
            val cal = allCalendars?.find { c -> c.id == it.draft.calendarId }
            val palette by produceState(emptyList<EventColor>(), cal?.account, cal?.accountType) {
                // Clear first: the old account's colors mustn't stay pickable while the new ones load.
                value = emptyList()
                value = cal?.let { c -> vm.palette(c) }.orEmpty()
            }
            EventEditor(it, calendars.orEmpty() + listOfNotNull(cal?.takeIf { c -> c !in calendars.orEmpty() }), palette, vm.writing, vm::update, onSave = { s -> vm.save(s, onError) }, onClose = vm::closeEditor)
        }
    }
}

@Composable
private fun SpeedDialFab(
    expanded: Boolean,
    onToggle: () -> Unit,
    onTask: () -> Unit,
    onEvent: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (expanded) {
            SpeedDialAction("Task", Icons.Default.CheckCircle, onTask)
            SpeedDialAction("Event", Icons.Default.DateRange, onEvent)
        }
        FloatingActionButton(onClick = onToggle) {
            Icon(
                if (expanded) Icons.Default.Close else Icons.Default.Add,
                contentDescription = if (expanded) "Close" else "New",
            )
        }
    }
}

@Composable
private fun SpeedDialAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.clickable(onClick = onClick),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        // 56.dp matches the main FAB width so the 40.dp icon button sits dead-center directly above the FAB.
        Box(Modifier.width(56.dp), contentAlignment = Alignment.Center) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.size(40.dp).clickable(onClick = onClick),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchBar(query: String, onQuery: (String?) -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    TopAppBar(
        title = {
            TextField(
                query,
                onQuery,
                placeholder = { Text("Search") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        navigationIcon = {
            IconButton(onClick = { onQuery(null) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close search") }
        },
        actions = {
            if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Close, contentDescription = "Clear") }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
private fun TodayButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Box(
            Modifier.size(24.dp).border(1.5.dp, MaterialTheme.colorScheme.onSurface, MaterialTheme.shapes.extraSmall),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                LocalDate.now().dayOfMonth.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.semantics { contentDescription = "Today" },
            )
        }
    }
}
