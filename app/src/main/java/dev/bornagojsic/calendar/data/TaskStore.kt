package dev.bornagojsic.calendar.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.bornagojsic.calendar.domain.Task
import dev.bornagojsic.calendar.domain.TaskDraft
import dev.bornagojsic.calendar.domain.TaskList
import dev.bornagojsic.calendar.sync.TaskRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** DIRTY state while a sync upload is in flight; local edits set DIRTY to 1. */
private const val DIRTY_CLEAN = 0
private const val DIRTY_LOCAL = 1
private const val DIRTY_UPLOADING = 2

/** Sync metadata for a locally stored task list. */
data class SyncedTaskList(val id: Long, val ctag: String?)

/** Full row read by CalDAV sync when pushing a task. */
data class SyncTaskRecord(
    val id: Long,
    val listId: Long,
    val uid: String,
    val title: String,
    val notes: String,
    val due: Instant?,
    val dueAllDay: Boolean,
    val zone: String,
    val completed: Boolean,
    val completedAt: Instant?,
    val reminderMinutes: Int?,
    val syncId: String?,
    val etag: String?,
    val rawIcs: String?,
    val dirty: Int,
    val deleted: Boolean,
    val uploaded: Boolean,
    val deleteAfterTaskId: Long?,
    val snoozedUntil: Long?,
) {
    fun toRow(uidOverride: String = uid) = TaskRow(
        uid = uidOverride,
        title = title,
        notes = notes,
        due = due,
        dueAllDay = dueAllDay,
        zone = zone,
        completed = completed,
        completedAt = completedAt,
        reminderMinutes = reminderMinutes,
    )
}

/**
 * Process-wide SQLite store for CalDAV task lists and VTODOs.
 * Shared between the UI ViewModel, reminder receivers, and [dev.bornagojsic.calendar.sync.SyncAdapter].
 */
class TaskStore private constructor(context: Context) {
    private val dbHelper = TaskDbHelper(context.applicationContext)
    private val version = MutableStateFlow(0L)

    private fun notifyChanged() {
        version.value = version.value + 1L
    }

    /** Every synced task list, updated on any change. */
    fun taskLists(): Flow<List<TaskList>> =
        version.map { queryLists() }.flowOn(Dispatchers.IO)

    /** All non-deleted tasks in visible lists outside [hiddenAccounts]. */
    fun allTasks(hiddenAccounts: Set<String> = emptySet(), onlyVisible: Boolean = true): Flow<List<Task>> =
        version.map { queryTasks(hiddenAccounts = hiddenAccounts, onlyVisible = onlyVisible) }.flowOn(Dispatchers.IO)

    /** Dated, non-deleted tasks whose `due` falls in [begin, end), in visible lists outside [hiddenAccounts]. */
    fun tasksInRange(begin: Instant, end: Instant, hiddenAccounts: Set<String> = emptySet()): Flow<List<Task>> =
        version.map {
            queryTasks(begin = begin, end = end, hiddenAccounts = hiddenAccounts, onlyVisible = true)
        }.flowOn(Dispatchers.IO)

    /** Non-deleted tasks matching [query] in title or notes, in visible lists outside [hiddenAccounts]. */
    fun search(query: String, hiddenAccounts: Set<String> = emptySet()): Flow<List<Task>> =
        version.map {
            queryTasks(search = query, hiddenAccounts = hiddenAccounts, onlyVisible = true)
        }.flowOn(Dispatchers.IO)

    /** Single task flow for the detail sheet; emits null when deleted. */
    fun taskFlow(id: Long): Flow<Task?> =
        version.map { queryTask(id) }.flowOn(Dispatchers.IO)

    /** One-shot task lookup (used by reminder receivers and notification tap). */
    fun getTask(id: Long): Task? = queryTask(id)

    /** All open, non-deleted tasks that have both a due instant and a reminder. */
    fun tasksWithReminders(): List<Task> = queryTasks(onlyOpenWithReminder = true, onlyVisible = false)

    /** Open, non-deleted tasks with a pending snooze timestamp. */
    fun snoozedTasks(): List<Pair<Task, Long>> {
        val db = dbHelper.readableDatabase
        val sql = """
            SELECT t._id, t.list_id, l.name, l.color, l.writable, t.uid, t.title, t.notes,
                   t.due, t.due_all_day, t.timezone, t.completed, t.completed_at, t.reminder_minutes,
                   t.snoozed_until
            FROM tasks t
            JOIN task_lists l ON l._id = t.list_id
            WHERE t.deleted = 0 AND t.completed = 0 AND t.snoozed_until IS NOT NULL
        """.trimIndent()
        return db.rawQuery(sql, null).use { c ->
            buildList { while (c.moveToNext()) add(c.toTask() to c.getLong(14)) }
        }
    }

    /** Persists or clears a local snooze time without marking the task dirty for CalDAV sync. */
    fun setSnoozedUntil(id: Long, untilMillis: Long?) {
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            if (untilMillis == null) putNull("snoozed_until") else put("snoozed_until", untilMillis)
        }
        db.update("tasks", values, "_id = ?", arrayOf("$id"))
    }

    suspend fun setListVisible(id: Long, visible: Boolean) = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        db.update(
            "task_lists",
            ContentValues().apply { put("visible", if (visible) 1 else 0) },
            "_id = ?",
            arrayOf("$id"),
        )
        notifyChanged()
    }

    /**
     * Creates or updates a task. Moving across lists copies `raw_ics` to preserve unmapped CalDAV properties
     * while keeping `uploaded = 0`, and defers deleting the source until the destination upload succeeds.
     * Throws if an edited task was already deleted by sync.
     */
    suspend fun save(draft: TaskDraft): Long = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        val dueMillis = draft.dueInstant()?.toEpochMilli()
        val dueAllDay = if (draft.dueAllDay) 1 else 0
        val zoneId = if (draft.dueDate == null || draft.dueAllDay) "UTC" else draft.effectiveZone().id
        val reminder = if (draft.dueDate == null) null else draft.reminderMinutes

        val id = draft.id
        val savedId = if (id == null) {
            val values = ContentValues().apply {
                put("list_id", draft.listId)
                put("uid", UUID.randomUUID().toString())
                put("title", draft.title.trim())
                put("notes", draft.notes)
                if (dueMillis == null) putNull("due") else put("due", dueMillis)
                put("due_all_day", dueAllDay)
                put("timezone", zoneId)
                put("completed", 0)
                putNull("completed_at")
                if (reminder == null) putNull("reminder_minutes") else put("reminder_minutes", reminder)
                put("dirty", DIRTY_LOCAL)
                put("deleted", 0)
                put("uploaded", 0)
            }
            db.insertOrThrow("tasks", null, values)
        } else {
            val existing = querySyncRecord(id)?.takeIf { !it.deleted }
                ?: throw IllegalStateException("Task no longer exists")
            if (existing.listId != draft.listId) {
                db.beginTransaction()
                try {
                    val values = ContentValues().apply {
                        put("list_id", draft.listId)
                        put("uid", UUID.randomUUID().toString())
                        put("title", draft.title.trim())
                        put("notes", draft.notes)
                        if (dueMillis == null) putNull("due") else put("due", dueMillis)
                        put("due_all_day", dueAllDay)
                        put("timezone", zoneId)
                        put("completed", if (existing.completed) 1 else 0)
                        if (existing.completedAt == null) putNull("completed_at") else put("completed_at", existing.completedAt.toEpochMilli())
                        if (reminder == null) putNull("reminder_minutes") else put("reminder_minutes", reminder)
                        if (existing.rawIcs == null) putNull("raw_ics") else put("raw_ics", existing.rawIcs)
                        put("dirty", DIRTY_LOCAL)
                        put("deleted", 0)
                        put("uploaded", 0)
                        if (existing.snoozedUntil == null) putNull("snoozed_until") else put("snoozed_until", existing.snoozedUntil)
                    }
                    val newId = db.insertOrThrow("tasks", null, values)
                    // Retarget any earlier move tombstones waiting on this row so chained moves (A -> B -> C) wait for C.
                    db.update(
                        "tasks",
                        ContentValues().apply { put("delete_after_task_id", newId) },
                        "delete_after_task_id = ?",
                        arrayOf("$id"),
                    )
                    if (existing.mayExistOnServer) {
                        val updated = db.update(
                            "tasks",
                            ContentValues().apply {
                                put("deleted", 1)
                                put("dirty", DIRTY_LOCAL)
                                put("delete_after_task_id", newId)
                                putNull("snoozed_until")
                            },
                            "_id = ? AND deleted = 0",
                            arrayOf("$id"),
                        )
                        if (updated == 0) throw IllegalStateException("Task no longer exists")
                    } else {
                        val removed = db.delete("tasks", "_id = ? AND deleted = 0", arrayOf("$id"))
                        if (removed == 0) throw IllegalStateException("Task no longer exists")
                    }
                    db.setTransactionSuccessful()
                    newId
                } finally {
                    db.endTransaction()
                }
            } else {
                val scheduleChanged = existing.due?.toEpochMilli() != dueMillis ||
                    existing.dueAllDay != draft.dueAllDay ||
                    existing.reminderMinutes != reminder
                val values = ContentValues().apply {
                    put("title", draft.title.trim())
                    put("notes", draft.notes)
                    if (dueMillis == null) putNull("due") else put("due", dueMillis)
                    put("due_all_day", dueAllDay)
                    put("timezone", zoneId)
                    if (reminder == null) putNull("reminder_minutes") else put("reminder_minutes", reminder)
                    put("dirty", DIRTY_LOCAL)
                    if (scheduleChanged) putNull("snoozed_until")
                }
                val updated = db.update("tasks", values, "_id = ? AND deleted = 0", arrayOf("$id"))
                if (updated == 0) throw IllegalStateException("Task no longer exists")
                id
            }
        }
        notifyChanged()
        savedId
    }

    /** Marks a task completed or incomplete; rejects read-only lists without marking dirty. */
    fun setCompletedSync(id: Long, completed: Boolean): Boolean {
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("completed", if (completed) 1 else 0)
            if (completed) {
                put("completed_at", System.currentTimeMillis())
                putNull("snoozed_until")
            } else {
                putNull("completed_at")
            }
            put("dirty", DIRTY_LOCAL)
        }
        val updated = db.update(
            "tasks",
            values,
            "_id = ? AND deleted = 0 AND list_id IN (SELECT _id FROM task_lists WHERE writable = 1)",
            arrayOf("$id"),
        ) > 0
        if (updated) notifyChanged()
        return updated
    }

    suspend fun setCompleted(id: Long, completed: Boolean): Boolean = withContext(Dispatchers.IO) {
        setCompletedSync(id, completed)
    }

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        val existing = querySyncRecord(id) ?: return@withContext
        if (!existing.mayExistOnServer) {
            db.delete("tasks", "_id = ?", arrayOf("$id"))
        } else {
            db.update(
                "tasks",
                ContentValues().apply {
                    put("deleted", 1)
                    put("dirty", DIRTY_LOCAL)
                    putNull("snoozed_until")
                },
                "_id = ?",
                arrayOf("$id"),
            )
        }
        notifyChanged()
    }

    // ---- CalDAV sync helpers ----

    fun listsForAccount(accountName: String, accountType: String): Map<String, SyncedTaskList> {
        val db = dbHelper.readableDatabase
        return db.query(
            "task_lists",
            arrayOf("_id", "url", "ctag"),
            "account_name = ? AND account_type = ?",
            arrayOf(accountName, accountType),
            null,
            null,
            null,
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    put(c.getString(1), SyncedTaskList(c.getLong(0), c.getStringOrNull(2)))
                }
            }
        }
    }

    fun upsertList(accountName: String, accountType: String, url: String, name: String, color: Int, writable: Boolean): Long {
        val db = dbHelper.writableDatabase
        val existing = db.query(
            "task_lists",
            arrayOf("_id"),
            "account_name = ? AND account_type = ? AND url = ?",
            arrayOf(accountName, accountType, url),
            null,
            null,
            null,
        ).use { if (it.moveToFirst()) it.getLong(0) else null }
        val values = ContentValues().apply {
            put("name", name)
            put("color", color)
            put("writable", if (writable) 1 else 0)
        }
        val id = if (existing != null) {
            db.update("task_lists", values, "_id = ?", arrayOf("$existing"))
            existing
        } else {
            values.apply {
                put("account_name", accountName)
                put("account_type", accountType)
                put("url", url)
                put("visible", 1)
            }
            db.insertOrThrow("task_lists", null, values)
        }
        notifyChanged()
        return id
    }

    fun deleteList(id: Long) {
        val db = dbHelper.writableDatabase
        db.delete("task_lists", "_id = ?", arrayOf("$id"))
        notifyChanged()
    }

    fun updateListCtag(id: Long, ctag: String?) {
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            if (ctag == null) putNull("ctag") else put("ctag", ctag)
        }
        db.update("task_lists", values, "_id = ?", arrayOf("$id"))
    }

    fun removeAccount(accountName: String, accountType: String) {
        val db = dbHelper.writableDatabase
        db.delete("task_lists", "account_name = ? AND account_type = ?", arrayOf(accountName, accountType))
        notifyChanged()
    }

    /**
     * Dirty/deleted tasks eligible for upload in [listId].
     * Source deletions from a cross-list move stay ineligible while their destination task is not yet uploaded.
     */
    fun dirtyTasks(listId: Long, includeDeletes: Boolean = true, includeNonDeletes: Boolean = true): List<SyncTaskRecord> {
        val db = dbHelper.readableDatabase
        val filter = when {
            includeDeletes && includeNonDeletes -> "(dirty != 0 OR deleted = 1)"
            includeNonDeletes -> "dirty != 0 AND deleted = 0"
            includeDeletes -> "deleted = 1"
            else -> return emptyList()
        }
        val ready = "(delete_after_task_id IS NULL OR NOT EXISTS (SELECT 1 FROM tasks d WHERE d._id = tasks.delete_after_task_id AND d.uploaded = 0))"
        return db.query(
            "tasks",
            SYNC_COLUMNS,
            "list_id = ? AND $filter AND $ready",
            arrayOf("$listId"),
            null,
            null,
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(c.toSyncRecord()) } }
    }

    fun markUploading(taskId: Long) {
        val db = dbHelper.writableDatabase
        db.update(
            "tasks",
            ContentValues().apply { put("dirty", DIRTY_UPLOADING) },
            "_id = ? AND dirty = $DIRTY_LOCAL",
            arrayOf("$taskId"),
        )
    }

    fun getSyncRecord(taskId: Long): SyncTaskRecord? = querySyncRecord(taskId)

    fun setPendingCreate(taskId: Long, syncId: String, uid: String, attemptedIcs: String) {
        val db = dbHelper.writableDatabase
        db.update(
            "tasks",
            ContentValues().apply {
                put("sync_id", syncId)
                put("uid", uid)
                put("raw_ics", attemptedIcs)
            },
            "_id = ?",
            arrayOf("$taskId"),
        )
    }

    /** True if [taskId] has no move dependency whose destination task is still un-uploaded. */
    fun isTaskDeleteReady(taskId: Long): Boolean {
        val db = dbHelper.readableDatabase
        val sql = """
            SELECT 1 FROM tasks t
            JOIN tasks d ON d._id = t.delete_after_task_id
            WHERE t._id = ? AND d.uploaded = 0
            LIMIT 1
        """.trimIndent()
        return db.rawQuery(sql, arrayOf("$taskId")).use { !it.moveToFirst() }
    }

    fun markUploaded(taskId: Long, syncId: String, uid: String, etag: String?, rawIcs: String) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.update(
                "tasks",
                ContentValues().apply {
                    put("sync_id", syncId)
                    put("uid", uid)
                    if (etag == null) putNull("etag") else put("etag", etag)
                    put("raw_ics", rawIcs)
                    put("uploaded", 1)
                },
                "_id = ?",
                arrayOf("$taskId"),
            )
            // Clear dirty only if no local edit landed while the upload was in flight.
            db.update(
                "tasks",
                ContentValues().apply { put("dirty", DIRTY_CLEAN) },
                "_id = ? AND dirty = $DIRTY_UPLOADING",
                arrayOf("$taskId"),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        notifyChanged()
    }

    /** Map of sync_id to (row id, etag) for tasks already uploaded to the server. */
    fun syncedTasks(listId: Long): Map<String, Pair<Long, String?>> {
        val db = dbHelper.readableDatabase
        return db.query(
            "tasks",
            arrayOf("_id", "sync_id", "etag"),
            "list_id = ? AND sync_id IS NOT NULL AND uploaded = 1",
            arrayOf("$listId"),
            null,
            null,
            null,
        ).use { c ->
            buildMap {
                while (c.moveToNext()) put(c.getString(1), c.getLong(0) to c.getStringOrNull(2))
            }
        }
    }

    /**
     * Applies a downloaded server copy. Unless [force], the update is guarded atomically by `dirty = 0 AND deleted = 0`
     * so concurrent UI edits, completions, or deletes are never overwritten.
     */
    fun upsertSyncedTask(listId: Long, syncId: String, etag: String?, rawIcs: String, row: TaskRow, force: Boolean = false) {
        val db = dbHelper.writableDatabase
        val existingId = db.query(
            "tasks",
            arrayOf("_id"),
            "list_id = ? AND sync_id = ?",
            arrayOf("$listId", syncId),
            null,
            null,
            null,
        ).use { if (it.moveToFirst()) it.getLong(0) else null }

        val values = ContentValues().apply {
            put("list_id", listId)
            put("uid", row.uid)
            put("title", row.title)
            put("notes", row.notes)
            if (row.due == null) putNull("due") else put("due", row.due.toEpochMilli())
            put("due_all_day", if (row.dueAllDay) 1 else 0)
            put("timezone", row.zone)
            put("completed", if (row.completed) 1 else 0)
            if (row.completedAt == null) putNull("completed_at") else put("completed_at", row.completedAt.toEpochMilli())
            if (row.reminderMinutes == null) putNull("reminder_minutes") else put("reminder_minutes", row.reminderMinutes)
            put("sync_id", syncId)
            if (etag == null) putNull("etag") else put("etag", etag)
            put("raw_ics", rawIcs)
            put("dirty", DIRTY_CLEAN)
            put("deleted", 0)
            put("uploaded", 1)
            putNull("delete_after_task_id")
            if (row.completed) putNull("snoozed_until")
        }
        val changed = if (existingId != null) {
            val where = if (force) "_id = ?" else "_id = ? AND dirty = $DIRTY_CLEAN AND deleted = 0"
            db.update("tasks", values, where, arrayOf("$existingId")) > 0
        } else {
            db.insertOrThrow("tasks", null, values)
            true
        }
        if (changed) notifyChanged()
    }

    fun hardDeleteTask(id: Long) {
        val db = dbHelper.writableDatabase
        db.delete("tasks", "_id = ?", arrayOf("$id"))
        notifyChanged()
    }

    // ---- Internal queries ----

    private val SyncTaskRecord.mayExistOnServer get() = uploaded || syncId != null || dirty == DIRTY_UPLOADING

    private fun queryLists(): List<TaskList> {
        val db = dbHelper.readableDatabase
        return db.query(
            "task_lists",
            arrayOf("_id", "name", "account_name", "account_type", "url", "color", "visible", "writable"),
            null,
            null,
            null,
            null,
            "account_name, name",
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TaskList(
                            id = c.getLong(0),
                            name = c.getString(1),
                            account = c.getString(2),
                            accountType = c.getString(3),
                            url = c.getString(4),
                            color = c.getInt(5),
                            visible = c.getInt(6) != 0,
                            writable = c.getInt(7) != 0,
                        )
                    )
                }
            }
        }
    }

    private fun queryTask(id: Long): Task? {
        val db = dbHelper.readableDatabase
        val sql = """
            SELECT t._id, t.list_id, l.name, l.color, l.writable, t.uid, t.title, t.notes,
                   t.due, t.due_all_day, t.timezone, t.completed, t.completed_at, t.reminder_minutes
            FROM tasks t
            JOIN task_lists l ON l._id = t.list_id
            WHERE t._id = ? AND t.deleted = 0
        """.trimIndent()
        return db.rawQuery(sql, arrayOf("$id")).use { c ->
            if (c.moveToFirst()) c.toTask() else null
        }
    }

    private fun queryTasks(
        begin: Instant? = null,
        end: Instant? = null,
        search: String? = null,
        hiddenAccounts: Set<String> = emptySet(),
        onlyVisible: Boolean = true,
        onlyOpenWithReminder: Boolean = false,
    ): List<Task> {
        val db = dbHelper.readableDatabase
        val where = mutableListOf("t.deleted = 0")
        val args = mutableListOf<String>()
        if (onlyVisible) where += "l.visible = 1"
        if (begin != null && end != null) {
            where += "t.due IS NOT NULL AND t.due >= ? AND t.due < ?"
            args += "${begin.toEpochMilli()}"
            args += "${end.toEpochMilli()}"
        }
        if (search != null) {
            val pattern = "%$search%"
            where += "(t.title LIKE ? COLLATE NOCASE OR t.notes LIKE ? COLLATE NOCASE)"
            args += pattern
            args += pattern
        }
        if (onlyOpenWithReminder) {
            where += "t.completed = 0 AND t.due IS NOT NULL AND t.reminder_minutes IS NOT NULL"
        }
        val sql = """
            SELECT t._id, t.list_id, l.name, l.color, l.writable, t.uid, t.title, t.notes,
                   t.due, t.due_all_day, t.timezone, t.completed, t.completed_at, t.reminder_minutes,
                   l.account_type, l.account_name
            FROM tasks t
            JOIN task_lists l ON l._id = t.list_id
            WHERE ${where.joinToString(" AND ")}
            ORDER BY t.completed ASC, CASE WHEN t.due IS NULL THEN 1 ELSE 0 END, t.due ASC, t._id ASC
        """.trimIndent()
        return db.rawQuery(sql, args.toTypedArray()).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val accountKey = "${c.getString(14)}/${c.getString(15)}"
                    if (accountKey !in hiddenAccounts) add(c.toTask())
                }
            }
        }
    }

    private fun querySyncRecord(id: Long): SyncTaskRecord? {
        val db = dbHelper.readableDatabase
        return db.query("tasks", SYNC_COLUMNS, "_id = ?", arrayOf("$id"), null, null, null).use { c ->
            if (c.moveToFirst()) c.toSyncRecord() else null
        }
    }

    private fun Cursor.toTask(): Task = Task(
        id = getLong(0),
        listId = getLong(1),
        listName = getString(2),
        color = getInt(3),
        writable = getInt(4) != 0,
        uid = getString(5),
        title = getString(6),
        notes = getString(7),
        due = getLongOrNull(8)?.let(Instant::ofEpochMilli),
        dueAllDay = getInt(9) != 0,
        zone = runCatching { ZoneId.of(getString(10)) }.getOrElse { ZoneId.systemDefault() },
        completed = getInt(11) != 0,
        completedAt = getLongOrNull(12)?.let(Instant::ofEpochMilli),
        reminderMinutes = getIntOrNull(13),
    )

    private fun Cursor.toSyncRecord(): SyncTaskRecord = SyncTaskRecord(
        id = getLong(0),
        listId = getLong(1),
        uid = getString(2),
        title = getString(3),
        notes = getString(4),
        due = getLongOrNull(5)?.let(Instant::ofEpochMilli),
        dueAllDay = getInt(6) != 0,
        zone = getString(7),
        completed = getInt(8) != 0,
        completedAt = getLongOrNull(9)?.let(Instant::ofEpochMilli),
        reminderMinutes = getIntOrNull(10),
        syncId = getStringOrNull(11),
        etag = getStringOrNull(12),
        rawIcs = getStringOrNull(13),
        dirty = getInt(14),
        deleted = getInt(15) != 0,
        uploaded = getInt(16) != 0,
        deleteAfterTaskId = getLongOrNull(17),
        snoozedUntil = getLongOrNull(18),
    )

    companion object {
        private val SYNC_COLUMNS = arrayOf(
            "_id", "list_id", "uid", "title", "notes", "due", "due_all_day", "timezone",
            "completed", "completed_at", "reminder_minutes", "sync_id", "etag", "raw_ics",
            "dirty", "deleted", "uploaded", "delete_after_task_id", "snoozed_until",
        )

        @Volatile
        private var instance: TaskStore? = null

        fun get(context: Context): TaskStore = instance ?: synchronized(this) {
            instance ?: TaskStore(context).also { instance = it }
        }
    }
}

private class TaskDbHelper(context: Context) : SQLiteOpenHelper(context, "tasks.db", null, 2) {
    // Enable foreign keys in onOpen (not onConfigure) so onUpgrade can rebuild task_lists without cascading deletes.
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE task_lists (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                account_name TEXT NOT NULL,
                account_type TEXT NOT NULL,
                url TEXT NOT NULL,
                name TEXT NOT NULL,
                color INTEGER NOT NULL,
                writable INTEGER NOT NULL DEFAULT 1,
                visible INTEGER NOT NULL DEFAULT 1,
                ctag TEXT,
                UNIQUE(account_name, account_type, url)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE tasks (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                list_id INTEGER NOT NULL REFERENCES task_lists(_id) ON DELETE CASCADE,
                uid TEXT NOT NULL,
                title TEXT NOT NULL DEFAULT '',
                notes TEXT NOT NULL DEFAULT '',
                due INTEGER,
                due_all_day INTEGER NOT NULL DEFAULT 0,
                timezone TEXT NOT NULL DEFAULT 'UTC',
                completed INTEGER NOT NULL DEFAULT 0,
                completed_at INTEGER,
                reminder_minutes INTEGER,
                sync_id TEXT,
                etag TEXT,
                raw_ics TEXT,
                dirty INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                uploaded INTEGER NOT NULL DEFAULT 0,
                delete_after_task_id INTEGER,
                snoozed_until INTEGER,
                UNIQUE(list_id, sync_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_tasks_list ON tasks(list_id)")
        db.execSQL("CREATE INDEX idx_tasks_due ON tasks(due)")
        db.execSQL("CREATE INDEX idx_tasks_dirty ON tasks(dirty, deleted)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Rebuild task_lists to scope uniqueness to (account_name, account_type, url) while preserving _id values.
            db.execSQL(
                """
                CREATE TABLE task_lists_v2 (
                    _id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_name TEXT NOT NULL,
                    account_type TEXT NOT NULL,
                    url TEXT NOT NULL,
                    name TEXT NOT NULL,
                    color INTEGER NOT NULL,
                    writable INTEGER NOT NULL DEFAULT 1,
                    visible INTEGER NOT NULL DEFAULT 1,
                    ctag TEXT,
                    UNIQUE(account_name, account_type, url)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO task_lists_v2 (_id, account_name, account_type, url, name, color, writable, visible, ctag)
                SELECT _id, account_name, account_type, url, name, color, writable, visible, ctag FROM task_lists
                """.trimIndent()
            )
            db.execSQL("DROP TABLE task_lists")
            db.execSQL("ALTER TABLE task_lists_v2 RENAME TO task_lists")

            db.execSQL("ALTER TABLE tasks ADD COLUMN uploaded INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE tasks ADD COLUMN delete_after_task_id INTEGER")
            db.execSQL("ALTER TABLE tasks ADD COLUMN snoozed_until INTEGER")
            db.execSQL("UPDATE tasks SET uploaded = 1 WHERE raw_ics IS NOT NULL")
        }
    }
}

private fun Cursor.getLongOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)
private fun Cursor.getIntOrNull(index: Int): Int? = if (isNull(index)) null else getInt(index)
private fun Cursor.getStringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)
