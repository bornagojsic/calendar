package dev.bornagojsic.calendar.sync

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.OperationApplicationException
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import android.database.Cursor
import dev.bornagojsic.calendar.data.TaskStore
import kotlinx.coroutines.CancellationException
import at.bitfire.dav4jvm.QuotedStringUtils
import at.bitfire.dav4jvm.ktor.DavCalendar
import at.bitfire.dav4jvm.ktor.DavResource
import at.bitfire.dav4jvm.ktor.PreemptiveBasicDigestAuthProvider
import at.bitfire.dav4jvm.ktor.exception.DavException
import at.bitfire.dav4jvm.ktor.exception.NotFoundException
import at.bitfire.dav4jvm.ktor.exception.PreconditionFailedException
import at.bitfire.dav4jvm.ktor.exception.UnauthorizedException
import at.bitfire.dav4jvm.ktor.responses
import at.bitfire.dav4jvm.ktor.resolve
import at.bitfire.dav4jvm.ktor.withTrailingSlash
import at.bitfire.dav4jvm.property.caldav.CalDAV
import at.bitfire.dav4jvm.property.caldav.CalendarColor
import at.bitfire.dav4jvm.property.caldav.CalendarData
import at.bitfire.dav4jvm.property.caldav.CalendarHomeSet
import at.bitfire.dav4jvm.property.caldav.GetCTag
import at.bitfire.dav4jvm.property.caldav.SupportedCalendarComponentSet
import at.bitfire.dav4jvm.property.webdav.CurrentUserPrincipal
import at.bitfire.dav4jvm.property.webdav.CurrentUserPrivilegeSet
import at.bitfire.dav4jvm.property.webdav.DisplayName
import at.bitfire.dav4jvm.property.webdav.GetETag
import at.bitfire.dav4jvm.property.webdav.ResourceType
import at.bitfire.dav4jvm.property.webdav.WebDAV
import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.statement.bodyAsText
import io.ktor.content.TextContent
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.ktor.http.hostWithPort
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import java.io.IOException
import java.util.UUID

/** A CalDAV collection on the server (events, tasks, or both). */
data class RemoteCalendar(
    val url: Url,
    val name: String,
    val color: Int?,
    val writable: Boolean,
    val supportsEvents: Boolean = true,
    val supportsTasks: Boolean = false,
)

/** A request to a host other than the account's server, refused so the login isn't sent there. */
class OriginRefusedException(message: String) : DavException(message)

/** True if [a] and [b] have the same scheme, host and port. */
fun sameOrigin(a: Url, b: Url) = a.protocol == b.protocol && a.host.equals(b.host, ignoreCase = true) && a.port == b.port

/**
 * dav4jvm follows redirects itself, so the client must not. It also follows them to any host, and the auth provider
 * sends the password with every request, so requests outside [origin] are refused before they go out.
 */
fun davClient(user: String, password: String, origin: Url) = HttpClient(OkHttp) {
    followRedirects = false
    install(Auth) { providers += PreemptiveBasicDigestAuthProvider(user, password) }
    install(createClientPlugin("SameOrigin") {
        onRequest { request, _ ->
            val url = request.url.build()
            if (!sameOrigin(url, origin)) throw OriginRefusedException("Refused to send the login to ${url.protocol.name}://${url.hostWithPort}")
        }
    })
}

/** The calendar home: .well-known/caldav (RFC 6764), else [base] itself → current-user-principal → calendar-home-set. */
suspend fun findHome(client: HttpClient, base: Url): Url {
    val wellKnown = URLBuilder(base).apply { encodedPath = "/.well-known/caldav" }.build()
    for (url in listOf(wellKnown, base)) {
        val r = try {
            DavResource(client, url).propfind(0, CalDAV.CalendarHomeSet, WebDAV.CurrentUserPrincipal).responses().firstOrNull()
        } catch (e: UnauthorizedException) {
            throw e
        } catch (_: DavException) {
            null
        } ?: continue
        r[CalendarHomeSet::class.java]?.hrefs?.firstOrNull()?.let { return r.href.resolve(it)!!.withTrailingSlash() }
        val principal = r[CurrentUserPrincipal::class.java]?.href?.let { r.href.resolve(it) } ?: continue
        DavResource(client, principal).propfind(0, CalDAV.CalendarHomeSet).responses().firstOrNull()
            ?.get(CalendarHomeSet::class.java)?.hrefs?.firstOrNull()
            ?.let { return principal.resolve(it)!!.withTrailingSlash() }
    }
    throw IOException("No CalDAV server found at $base")
}

/** Collections in [home] that hold events or tasks, and whether the listing is complete (no failed or truncated responses). */
suspend fun remoteCalendars(client: HttpClient, home: Url): Pair<List<RemoteCalendar>, Boolean> {
    var complete = true
    val calendars = DavResource(client, home).propfind(
        1, WebDAV.ResourceType, WebDAV.DisplayName, CalDAV.CalendarColor, CalDAV.SupportedCalendarComponentSet, WebDAV.CurrentUserPrivilegeSet,
    ).responses()
        .filter { r ->
            if (!r.isSuccess() || !r.error.isNullOrEmpty()) complete = false
            val comps = r[SupportedCalendarComponentSet::class.java]
            val supportsEvents = comps?.supportsEvents != false
            val supportsTasks = comps?.supportsTasks != false
            sameOrigin(r.href, home) &&
                r[ResourceType::class.java]?.types?.contains(CalDAV.Calendar) == true &&
                (supportsEvents || supportsTasks)
        }
        .map { r ->
            val comps = r[SupportedCalendarComponentSet::class.java]
            RemoteCalendar(
                url = r.href.withTrailingSlash(),
                name = r[DisplayName::class.java]?.displayName?.takeIf { it.isNotBlank() } ?: r.hrefName(),
                color = r[CalendarColor::class.java]?.color,
                writable = r[CurrentUserPrivilegeSet::class.java]?.mayWriteContent ?: true,
                // No component set means the collection accepts every component type.
                supportsEvents = comps?.supportsEvents != false,
                supportsTasks = comps?.supportsTasks != false,
            )
        }
        .toList()
    return calendars to complete
}

/**
 * The PUT precondition for a series: create-only if never [uploaded], else If-Match its [etag]. Null if the etag is
 * unknown, so the upload must wait until the server's current etag and copy are fetched.
 */
fun putPrecondition(uploaded: Boolean, etag: String?): Headers? = when {
    !uploaded -> headersOf(HttpHeaders.IfNoneMatch, "*")
    etag != null -> headersOf(HttpHeaders.IfMatch, QuotedStringUtils.asQuotedString(etag))
    else -> null
}

/** DIRTY value for rows being uploaded; app writes set DIRTY to 1. */
private const val UPLOADING = 2

/** Accent blue, for calendars the server gives no color. */
private const val DEFAULT_COLOR = 0xFF346BF1.toInt()

/** Event columns read for upload; the iCal mapping uses the same names. */
private val EVENT_COLUMNS = arrayOf(
    Events._ID, Events.UID_2445, Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.DTSTART, Events.DTEND,
    Events.DURATION, Events.ALL_DAY, Events.EVENT_TIMEZONE, Events.RRULE, Events.EXRULE, Events.RDATE, Events.EXDATE, Events.STATUS,
    Events.ORIGINAL_INSTANCE_TIME, Events.DELETED, Events._SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2,
)

/**
 * Two-way sync of one account's calendars with the provider. Calendars keep the collection URL in `_SYNC_ID` and the
 * ctag in `CAL_SYNC1`; series masters keep the resource name in `_SYNC_ID`, its etag in `SYNC_DATA1` and the iCalendar
 * last seen in `SYNC_DATA2`. Local changes are pushed first; on conflict the server wins.
 */
class CalDavSync(
    private val account: Account,
    private val provider: ContentProviderClient,
    private val client: HttpClient,
    private val taskStore: TaskStore? = null,
    private val onTasksSynced: () -> Unit = {},
) {

    /** Series uploads and whole calendars that failed in this run; they are retried on the next sync. */
    var failedUploads = 0
        private set

    private fun Uri.asSyncAdapter(): Uri = buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, account.name)
        .appendQueryParameter(Calendars.ACCOUNT_TYPE, account.type)
        .build()

    private val calendarsUri = Calendars.CONTENT_URI.asSyncAdapter()
    private val eventsUri = Events.CONTENT_URI.asSyncAdapter()
    private val remindersUri = Reminders.CONTENT_URI.asSyncAdapter()
    private val attendeesUri = Attendees.CONTENT_URI.asSyncAdapter()

    suspend fun run(home: Url) {
        val (remote, complete) = remoteCalendars(client, home)
        val eventCalendars = remote.filter { it.supportsEvents }
        val local = provider.query(
            calendarsUri, arrayOf(Calendars._ID, Calendars._SYNC_ID, Calendars.CAL_SYNC1),
            "${Calendars.ACCOUNT_NAME} = ? AND ${Calendars.ACCOUNT_TYPE} = ?", arrayOf(account.name, account.type), null,
        )?.use { c -> buildMap { while (c.moveToNext()) put(c.getString(1), c.getLong(0) to c.getString(2)) } }.orEmpty()
        // Calendars deleted on the server go, with their events, unless the listing may have left some out.
        if (complete) local.filterKeys { url -> eventCalendars.none { it.url.toString() == url } }
            .forEach { (_, v) -> provider.delete(ContentUris.withAppendedId(calendarsUri, v.first), null, null) }
        for (cal in eventCalendars) {
            val values = ContentValues().apply {
                put(Calendars.CALENDAR_DISPLAY_NAME, cal.name)
                put(Calendars.CALENDAR_COLOR, cal.color ?: DEFAULT_COLOR)
                put(Calendars.CALENDAR_ACCESS_LEVEL, if (cal.writable) Calendars.CAL_ACCESS_OWNER else Calendars.CAL_ACCESS_READ)
            }
            val known = local[cal.url.toString()]
            val id = if (known != null) {
                provider.update(ContentUris.withAppendedId(calendarsUri, known.first), values, null, null)
                known.first
            } else {
                values.apply {
                    put(Calendars.ACCOUNT_NAME, account.name)
                    put(Calendars.ACCOUNT_TYPE, account.type)
                    put(Calendars.OWNER_ACCOUNT, account.name)
                    put(Calendars.NAME, cal.url.toString())
                    put(Calendars._SYNC_ID, cal.url.toString())
                    put(Calendars.SYNC_EVENTS, 1)
                    put(Calendars.VISIBLE, 1)
                    put(Calendars.ALLOWED_REMINDERS, "${Reminders.METHOD_DEFAULT},${Reminders.METHOD_ALERT}")
                }
                ContentUris.parseId(provider.insert(calendarsUri, values)!!)
            }
            try {
                syncEvents(id, cal.url, known?.second)
            } catch (e: Exception) {
                if (e is UnauthorizedException || e is OriginRefusedException || e is CancellationException) throw e
                // One bad calendar shouldn't hold back the others; Android retries the sync.
                android.util.Log.w("CalDavSync", "Sync of calendar ${cal.url} failed", e)
                failedUploads++
            }
        }
        val store = taskStore ?: return
        syncTaskLists(store, remote.filter { it.supportsTasks }, complete)
        onTasksSynced()
    }

    private suspend fun syncTaskLists(store: TaskStore, remote: List<RemoteCalendar>, complete: Boolean) {
        val local = store.listsForAccount(account.name, account.type)
        if (complete) local.filterKeys { url -> remote.none { it.url.toString() == url } }
            .forEach { (_, list) -> store.deleteList(list.id) }
        val entries = remote.map { cal ->
            val known = local[cal.url.toString()]
            val id = store.upsertList(account.name, account.type, cal.url.toString(), cal.name, cal.color ?: DEFAULT_COLOR, cal.writable)
            Triple(cal, id, known?.ctag)
        }
        // Pass 1: push creates/updates across all lists first so cross-list move destinations upload before source deletes run.
        val pushedAny = HashMap<Long, Boolean>()
        for ((cal, id, _) in entries) {
            try {
                pushedAny[id] = pushTasks(store, id, cal.url, includeDeletes = false, includeNonDeletes = true)
            } catch (e: Exception) {
                if (e is UnauthorizedException || e is OriginRefusedException || e is CancellationException) throw e
                android.util.Log.w("CalDavSync", "Upload pass for task list ${cal.url} failed", e)
                failedUploads++
            }
        }
        // Pass 2: push eligible deletes (unblocked once destination upload succeeds) and pull remote changes.
        for ((cal, id, ctag) in entries) {
            try {
                val pushedDeletes = pushTasks(store, id, cal.url, includeDeletes = true, includeNonDeletes = false)
                pullTasks(store, id, cal.url, ctag, pushed = (pushedAny[id] == true) || pushedDeletes)
            } catch (e: Exception) {
                if (e is UnauthorizedException || e is OriginRefusedException || e is CancellationException) throw e
                android.util.Log.w("CalDavSync", "Sync of task list ${cal.url} failed", e)
                failedUploads++
            }
        }
    }

    private suspend fun pullTasks(store: TaskStore, listId: Long, url: Url, ctag: String?, pushed: Boolean) {
        val dav = DavCalendar(client, url)
        val newCtag = dav.propfind(0, CalDAV.GetCTag).responses().firstOrNull()?.get(GetCTag::class.java)?.cTag
        if (!pushed && newCtag != null && newCtag == ctag) return

        val remote = HashMap<String, String?>()
        var complete = true
        dav.calendarQuery("VTODO", null, null).responses().collect { r ->
            if (!r.isSuccess() || !r.error.isNullOrEmpty()) complete = false
            else if (r.href != url) remote[r.hrefName()] = r[GetETag::class.java]?.eTag
        }
        val local = store.syncedTasks(listId)
        if (complete) local.filterKeys { it !in remote }.values.forEach { store.hardDeleteTask(it.first) }
        val missing = remote.filter { (name, etag) -> etag == null || local[name]?.second != etag }.keys.toMutableSet()
        missing.toList().chunked(50).forEach { names ->
            dav.multiget(names.map { member(url, it) }).responses().collect { r ->
                val ics = r[CalendarData::class.java]?.iCalendar
                if (r.isSuccess() && ics != null) try {
                    val row = parseTask(ics)
                    if (row != null) store.upsertSyncedTask(listId, r.hrefName(), r[GetETag::class.java]?.eTag, ics, row)
                    missing -= r.hrefName()
                } catch (e: Exception) {
                    android.util.Log.w("CalDavSync", "Couldn't store task ${r.hrefName()}", e)
                    failedUploads++
                } else android.util.Log.w("CalDavSync", "No task data for ${r.hrefName()}: ${r.status}")
            }
        }
        if (complete && missing.isEmpty()) store.updateListCtag(listId, newCtag)
    }

    private suspend fun pushTasks(
        store: TaskStore,
        listId: Long,
        url: Url,
        includeDeletes: Boolean,
        includeNonDeletes: Boolean,
    ): Boolean {
        val dirty = store.dirtyTasks(listId, includeDeletes = includeDeletes, includeNonDeletes = includeNonDeletes)
        dirty.forEach { rec ->
            try {
                pushTask(store, listId, url, rec.id)
            } catch (e: UnauthorizedException) {
                throw e
            } catch (e: OriginRefusedException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("CalDavSync", "Upload of task ${rec.id} failed", e)
                failedUploads++
            }
        }
        return dirty.isNotEmpty()
    }

    private suspend fun pushTask(store: TaskStore, listId: Long, url: Url, taskId: Long) {
        store.markUploading(taskId)
        val rec = store.getSyncRecord(taskId) ?: return
        val name = rec.syncId
        val uploaded = rec.uploaded
        var etag = rec.etag
        if (uploaded && name != null && etag == null) {
            val got = fetch(url, name) ?: return store.hardDeleteTask(taskId)
            if (got.second != rec.rawIcs) {
                if (rec.deleted) parseTask(got.second)?.let { store.upsertSyncedTask(listId, name, got.first, got.second, it, force = true) }
                    ?: store.hardDeleteTask(taskId)
                else parseTask(got.second)?.let { store.upsertSyncedTask(listId, name, got.first, got.second, it, force = true) }
                return
            }
            etag = got.first ?: throw IOException("No ETag for $name")
        }
        if (rec.deleted) {
            // Re-check move dependency at dispatch time in case a concurrent move turned a snapshotted row into a tombstone.
            if (rec.deleteAfterTaskId != null && !store.isDeleteReady(rec.deleteAfterTaskId)) return
            if (name != null) {
                val deleteEtag = if (uploaded) {
                    etag
                } else {
                    // Deleted before first PUT was acknowledged: verify server copy still matches our attempted create.
                    val got = fetch(url, name)
                    if (got == null) {
                        store.hardDeleteTask(taskId)
                        return
                    }
                    if (!matchesAttemptedCreate(got.second, rec.rawIcs) || got.first == null) {
                        parseTask(got.second)?.let { store.upsertSyncedTask(listId, name, got.first, got.second, it, force = true) }
                        return
                    }
                    got.first
                }
                val ifMatch = deleteEtag?.let { headersOf(HttpHeaders.IfMatch, QuotedStringUtils.asQuotedString(it)) }
                try {
                    DavResource(client, member(url, name)).delete(ifMatch) {}
                } catch (_: NotFoundException) {
                } catch (_: PreconditionFailedException) {
                    // Changed on the server since: server wins; restore the server's copy immediately.
                    val got = fetch(url, name)
                    if (got == null) store.hardDeleteTask(taskId)
                    else parseTask(got.second)?.let { store.upsertSyncedTask(listId, name, got.first, got.second, it, force = true) }
                    return
                }
            }
            store.hardDeleteTask(taskId)
            return
        }
        val uid = rec.uid.ifBlank { UUID.randomUUID().toString() }
        val file = name ?: "$uid.ics"
        val ics = toTaskICal(rec.toRow(uid), rec.rawIcs)
        // Persist sync_id, uid and attempted iCal before the first PUT so lost responses can verify or retry safely.
        if (!uploaded) store.setPendingCreate(taskId, file, uid, ics)
        val (newEtag, newIcs) = try {
            val putEtag = DavResource(client, member(url, file)).put(
                TextContent(ics, DavCalendar.MIME_ICALENDAR_UTF8), putPrecondition(uploaded, etag),
            ) { GetETag.fromHttpResponse(it)?.eTag }
            if (putEtag != null) putEtag to ics
            else try {
                fetch(url, file)?.takeIf { it.first != null } ?: (null to ics)
            } catch (_: IOException) {
                null to ics
            } catch (_: DavException) {
                null to ics
            }
        } catch (_: PreconditionFailedException) {
            val got = fetch(url, file)
            if (got == null) store.hardDeleteTask(taskId)
            else parseTask(got.second)?.let { store.upsertSyncedTask(listId, file, got.first, got.second, it, force = true) }
            return
        }
        store.markUploaded(taskId, file, uid, newEtag, newIcs)
        if (newIcs != ics) parseTask(newIcs)?.let { store.upsertSyncedTask(listId, file, newEtag, newIcs, it) }
    }

    private suspend fun syncEvents(calendarId: Long, url: Url, ctag: String?) {
        val dav = DavCalendar(client, url)
        val pushed = push(calendarId, url)
        val newCtag = dav.propfind(0, CalDAV.GetCTag).responses().firstOrNull()?.get(GetCTag::class.java)?.cTag
        if (!pushed && newCtag != null && newCtag == ctag) return

        val remote = HashMap<String, String?>()
        // A failed or truncated listing (e.g. 507 on the collection) may leave out live events, so it deletes nothing.
        var complete = true
        dav.calendarQuery("VEVENT", null, null).responses().collect { r ->
            if (!r.isSuccess() || !r.error.isNullOrEmpty()) complete = false
            else if (r.href != url) remote[r.hrefName()] = r[GetETag::class.java]?.eTag
        }
        // A new series gets its name before its first upload; until one succeeds (SYNC_DATA2 set) it isn't the server's to delete.
        val local = provider.query(
            eventsUri, arrayOf(Events._ID, Events._SYNC_ID, Events.SYNC_DATA1),
            "${Events.CALENDAR_ID} = ? AND ${Events.ORIGINAL_ID} IS NULL AND ${Events._SYNC_ID} IS NOT NULL AND ${Events.SYNC_DATA2} IS NOT NULL",
            arrayOf("$calendarId"), null,
        )?.use { c -> buildMap { while (c.moveToNext()) put(c.getString(1), c.getLong(0) to c.getString(2)) } }.orEmpty()
        if (complete) local.filterKeys { it !in remote }.values.forEach { deleteSeries(it.first) }
        // Names not downloaded yet; any left over, or an incomplete listing, keep the old ctag, so the next sync fetches them again.
        val missing = remote.filter { (name, etag) -> etag == null || local[name]?.second != etag }.keys.toMutableSet()
        missing.toList().chunked(50).forEach { names ->
            dav.multiget(names.map { member(url, it) }).responses().collect { r ->
                val ics = r[CalendarData::class.java]?.iCalendar
                if (r.isSuccess() && ics != null) try {
                    store(calendarId, r.hrefName(), r[GetETag::class.java]?.eTag, ics)
                    missing -= r.hrefName()
                } catch (e: Exception) {
                    // One event the provider rejects mustn't stop the rest of the calendar; it's retried next sync.
                    android.util.Log.w("CalDavSync", "Couldn't store ${r.hrefName()}", e)
                    failedUploads++
                } else android.util.Log.w("CalDavSync", "No data for ${r.hrefName()}: ${r.status}")
            }
        }
        if (complete && missing.isEmpty()) provider.update(
            ContentUris.withAppendedId(calendarsUri, calendarId), ContentValues().apply { put(Calendars.CAL_SYNC1, newCtag) }, null, null,
        )
    }

    /** Uploads changed and deleted series. True if there were any. */
    private suspend fun push(calendarId: Long, url: Url): Boolean {
        val series = provider.query(
            eventsUri, arrayOf(Events._ID, Events.ORIGINAL_ID),
            "${Events.CALENDAR_ID} = ? AND (${Events.DIRTY} != 0 OR ${Events.DELETED} = 1)", arrayOf("$calendarId"), null,
        )?.use { c -> buildSet { while (c.moveToNext()) add(if (c.isNull(1)) c.getLong(0) else c.getLong(1)) } }.orEmpty()
        series.forEach {
            try {
                pushSeries(calendarId, url, it)
            } catch (e: UnauthorizedException) {
                throw e
            } catch (e: OriginRefusedException) {
                throw e
            } catch (e: Exception) {
                // One bad series shouldn't hold back the others or the pull; it stays dirty for the next sync.
                android.util.Log.w("CalDavSync", "Upload of event $it failed", e)
                failedUploads++
            }
        }
        return series.isNotEmpty()
    }

    private suspend fun pushSeries(calendarId: Long, url: Url, id: Long) {
        // Mark the series as uploading before reading it. An app edit during the upload sets DIRTY back to 1, which the
        // guarded clear below leaves alone, so the edit goes up on the next sync.
        provider.update(
            eventsUri, ContentValues().apply { put(Events.DIRTY, UPLOADING) },
            "(${Events._ID} = ? OR ${Events.ORIGINAL_ID} = ?) AND ${Events.DIRTY} = 1", arrayOf("$id", "$id"),
        )
        val master = rows("${Events._ID} = ?", id).firstOrNull() ?: return
        val name = master.string(Events._SYNC_ID)
        val uploaded = master.string(Events.SYNC_DATA2) != null
        var etag = master.string(Events.SYNC_DATA1)
        if (uploaded && name != null && etag == null) {
            // Etag unknown (an earlier PUT returned none and the follow-up GET failed): nothing goes out unconditionally.
            // Fetch the server's copy; if it isn't the one last seen, the server wins, as on a 412.
            val got = fetch(url, name) ?: return deleteSeries(id)
            if (got.second != master.string(Events.SYNC_DATA2)) {
                // A deleted series is dropped locally; the pull then brings the server's copy back.
                if (master.long(Events.DELETED) == 1L) deleteSeries(id) else store(calendarId, name, got.first, got.second, force = true)
                return
            }
            etag = got.first ?: throw IOException("No ETag for $name")
        }
        val ifMatch = etag?.let { headersOf(HttpHeaders.IfMatch, QuotedStringUtils.asQuotedString(it)) }
        if (master.long(Events.DELETED) == 1L) {
            if (name != null) try {
                DavResource(client, member(url, name)).delete(ifMatch) {}
            } catch (_: NotFoundException) {
            } catch (_: PreconditionFailedException) {
                // Changed on the server since: the next pull brings the server's copy back.
            }
            deleteSeries(id)
            return
        }
        val exceptions = rows("${Events.ORIGINAL_ID} = ?", id)
        exceptions.filter { it.long(Events.DELETED) == 1L }.forEach { provider.delete(ContentUris.withAppendedId(eventsUri, it.long(Events._ID)!!), null, null) }
        val live = exceptions.filter { it.long(Events.DELETED) != 1L }
        val uid = master.string(Events.UID_2445) ?: UUID.randomUUID().toString()
        val file = name ?: "$uid.ics"
        // Saved before the PUT, so a retry after a lost response reuses them and gets a 412 instead of making a duplicate.
        if (name == null) provider.update(
            ContentUris.withAppendedId(eventsUri, id), ContentValues().apply {
                put(Events._SYNC_ID, file)
                put(Events.UID_2445, uid)
            }, null, null,
        )
        val ics = toICal(master.copy(values = master.values + (Events.UID_2445 to uid)), live, master.string(Events.SYNC_DATA2))
        val (newEtag, newIcs) = try {
            val putEtag = DavResource(client, member(url, file)).put(
                TextContent(ics, DavCalendar.MIME_ICALENDAR_UTF8), putPrecondition(uploaded, etag),
            ) { GetETag.fromHttpResponse(it)?.eTag }
            // A server may omit the ETag (e.g. after rewriting the event); fetch it, with the stored copy, right away.
            // If that fails too, SYNC_DATA1 stays null and the next push fetches it before uploading.
            if (putEtag != null) putEtag to ics
            else try {
                fetch(url, file)?.takeIf { it.first != null } ?: (null to ics)
            } catch (_: IOException) {
                null to ics
            } catch (_: DavException) {
                null to ics
            }
        } catch (_: PreconditionFailedException) {
            // Server wins: replace the local change with the server's copy, or drop it if the server deleted it.
            // The row already has _SYNC_ID = file, so store() overwrites it in place, even if it has no etag yet.
            download(calendarId, url, file, id)
            return
        }
        val ops = arrayListOf(
            ContentProviderOperation.newUpdate(ContentUris.withAppendedId(eventsUri, id))
                .withValue(Events._SYNC_ID, file)
                .withValue(Events.UID_2445, uid)
                .withValue(Events.SYNC_DATA1, newEtag)
                .withValue(Events.SYNC_DATA2, newIcs)
                .build(),
        )
        live.forEach {
            ops += ContentProviderOperation.newUpdate(ContentUris.withAppendedId(eventsUri, it.long(Events._ID)!!))
                .withValue(Events.ORIGINAL_SYNC_ID, file)
                .build()
        }
        // Only rows still marked UPLOADING are clean. The provider rejects a selection on an id URI, hence _ID in it.
        ops += ContentProviderOperation.newUpdate(eventsUri)
            .withValue(Events.DIRTY, 0)
            .withSelection("(${Events._ID} = ? OR ${Events.ORIGINAL_ID} = ?) AND ${Events.DIRTY} = $UPLOADING", arrayOf("$id", "$id"))
            .build()
        provider.applyBatch(ops)
        // The server rewrote the event (seen via the follow-up GET): apply its copy locally too, unless edited meanwhile.
        if (newIcs != ics) store(calendarId, file, newEtag, newIcs)
    }

    /** The server's etag and copy of resource [file], or null if it's gone. */
    private suspend fun fetch(url: Url, file: String): Pair<String?, String>? = try {
        DavResource(client, member(url, file)).get(headersOf(HttpHeaders.Accept, "text/calendar")) { r ->
            GetETag.fromHttpResponse(r)?.eTag to r.bodyAsText()
        }
    } catch (_: NotFoundException) {
        null
    }

    private suspend fun download(calendarId: Long, url: Url, file: String, id: Long) {
        val got = fetch(url, file)
        // store() overwrites the master in place (clearing DIRTY) and replaces its exceptions.
        if (got == null) deleteSeries(id) else store(calendarId, file, got.first, got.second, force = true)
    }

    /** Provider rows matching [selection] (with [id] as its argument), with their alert reminders. */
    private fun rows(selection: String, id: Long): List<EventRow> =
        provider.query(eventsUri, EVENT_COLUMNS, selection, arrayOf("$id"), null)?.use { c ->
            buildList { while (c.moveToNext()) add(EventRow(c.toMap(), reminders(c.getLong(0)))) }
        }.orEmpty()

    private fun reminders(eventId: Long): List<Int> = provider.query(
        remindersUri, arrayOf(Reminders.MINUTES),
        "${Reminders.EVENT_ID} = ? AND ${Reminders.METHOD} IN (${Reminders.METHOD_DEFAULT}, ${Reminders.METHOD_ALERT})", arrayOf("$eventId"), null,
    )?.use { c -> buildList { while (c.moveToNext()) add(c.getInt(0)) } }.orEmpty().distinct().sorted()

    /**
     * Replaces the local copy of resource [name] with [ics]; the master row is updated in place to keep its id. Unless
     * [force], a series with local changes is left alone: the next push uploads them, or gets a 412 and forces this.
     */
    private fun store(calendarId: Long, name: String, etag: String?, ics: String, force: Boolean = false) {
        // Throws on a resource ical4j can't parse; the caller logs it and leaves it missing so it's retried.
        val rows = parseEvents(ics)
        if (rows.isEmpty()) return
        val existing = provider.query(
            eventsUri, arrayOf(Events._ID),
            "${Events.CALENDAR_ID} = ? AND ${Events._SYNC_ID} = ? AND ${Events.ORIGINAL_ID} IS NULL", arrayOf("$calendarId", name), null,
        )?.use { if (it.moveToFirst()) it.getLong(0) else null }
        val ops = ArrayList<ContentProviderOperation>()
        val master = rows.first()
        val values = (master.values + mapOf(
            Events.CALENDAR_ID to calendarId, Events._SYNC_ID to name, Events.SYNC_DATA1 to etag, Events.SYNC_DATA2 to ics, Events.DIRTY to 0,
        )).toValues()
        fun reminders(row: EventRow, ref: (ContentProviderOperation.Builder) -> ContentProviderOperation.Builder) {
            row.reminders.forEach {
                ops += ref(ContentProviderOperation.newInsert(remindersUri))
                    .withValue(Reminders.MINUTES, it)
                    .withValue(Reminders.METHOD, Reminders.METHOD_ALERT)
                    .build()
            }
            row.attendees.forEach { ops += ref(ContentProviderOperation.newInsert(attendeesUri)).withValues(it.toValues()).build() }
        }
        val masterRef: (ContentProviderOperation.Builder, String) -> ContentProviderOperation.Builder
        if (existing != null) {
            if (!force) ops += ContentProviderOperation.newAssertQuery(eventsUri)
                .withSelection("(${Events._ID} = ? OR ${Events.ORIGINAL_ID} = ?) AND ${Events.DIRTY} != 0", arrayOf("$existing", "$existing"))
                .withExpectedCount(0)
                .build()
            // The provider unboxes STATUS on update and throws on null (seen on API 36); a non-cancelled value
            // replaces a CANCELLED one left from before.
            if (master[Events.STATUS] == null) values.put(Events.STATUS, Events.STATUS_CONFIRMED)
            ops += ContentProviderOperation.newUpdate(ContentUris.withAppendedId(eventsUri, existing)).withValues(values).build()
            ops += ContentProviderOperation.newDelete(remindersUri).withSelection("${Reminders.EVENT_ID} = ?", arrayOf("$existing")).build()
            ops += ContentProviderOperation.newDelete(attendeesUri).withSelection("${Attendees.EVENT_ID} = ?", arrayOf("$existing")).build()
            ops += ContentProviderOperation.newDelete(eventsUri).withSelection("${Events.ORIGINAL_ID} = ?", arrayOf("$existing")).build()
            masterRef = { b, column -> b.withValue(column, existing) }
        } else {
            val at = ops.size
            ops += ContentProviderOperation.newInsert(eventsUri).withValues(values).build()
            masterRef = { b, column -> b.withValueBackReference(column, at) }
        }
        reminders(master) { masterRef(it, Reminders.EVENT_ID) } // Attendees.EVENT_ID is the same "event_id" column
        rows.drop(1).forEach { row ->
            val at = ops.size
            ops += masterRef(ContentProviderOperation.newInsert(eventsUri), Events.ORIGINAL_ID)
                .withValues((row.values + mapOf(Events.CALENDAR_ID to calendarId, Events.ORIGINAL_SYNC_ID to name, Events.DIRTY to 0)).toValues())
                .build()
            reminders(row) { it.withValueBackReference(Reminders.EVENT_ID, at) }
        }
        try {
            provider.applyBatch(ops)
        } catch (e: OperationApplicationException) {
            // The assert failed: edited locally since the push, so keep the edit.
            if (existing == null || force) throw e
        }
    }

    /** Removes a series' rows for good (sync adapter deletes skip the DELETED flag). */
    private fun deleteSeries(id: Long) {
        provider.delete(eventsUri, "${Events._ID} = ? OR ${Events.ORIGINAL_ID} = ?", arrayOf("$id", "$id"))
    }
}

private fun matchesAttemptedCreate(serverIcs: String, attemptedIcs: String?): Boolean {
    if (attemptedIcs == null) return false
    if (serverIcs == attemptedIcs) return true
    val server = runCatching { parseTask(serverIcs) }.getOrNull() ?: return false
    val attempted = runCatching { parseTask(attemptedIcs) }.getOrNull() ?: return false
    return server.uid == attempted.uid &&
        server.title == attempted.title &&
        server.notes == attempted.notes &&
        server.due == attempted.due &&
        server.dueAllDay == attempted.dueAllDay &&
        server.completed == attempted.completed &&
        server.reminderMinutes == attempted.reminderMinutes
}

private fun member(collection: Url, name: String) = URLBuilder(collection).appendPathSegments(name).build()

private fun Cursor.toMap(): Map<String, Any?> = columnNames.withIndex().associate { (i, name) ->
    name to when (getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> getLong(i)
        else -> getString(i)
    }
}

private fun Map<String, Any?>.toValues() = ContentValues().apply {
    forEach { (k, v) ->
        when (v) {
            null -> putNull(k)
            is Int -> put(k, v)
            is Long -> put(k, v)
            else -> put(k, v.toString())
        }
    }
}
