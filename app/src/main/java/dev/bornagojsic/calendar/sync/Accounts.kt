package dev.bornagojsic.calendar.sync

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.accounts.OnAccountsUpdateListener
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import at.bitfire.dav4jvm.ktor.exception.UnauthorizedException
import dev.bornagojsic.calendar.data.TaskStore
import dev.bornagojsic.calendar.reminders.TaskReminderScheduler
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val ACCOUNT_TYPE = "dev.bornagojsic.calendar"
private const val KEY_HOME = "home"
private const val KEY_USER = "user"

/** CalDAV accounts this app owns, registered with Android and synced through [SyncAdapter]. */
class CalDavAccounts(private val context: Context) {
    private val manager = AccountManager.get(context)

    /** The app's accounts now and after every change. */
    fun accounts(): Flow<List<Account>> = callbackFlow {
        val listener = OnAccountsUpdateListener { all -> trySend(all.filter { it.type == ACCOUNT_TYPE }) }
        manager.addOnAccountsUpdatedListener(listener, null, true, arrayOf(ACCOUNT_TYPE))
        awaitClose { manager.removeOnAccountsUpdatedListener(listener) }
    }

    /** Checks the login against the server, then adds the account and syncs it. Throws with a message for the user. */
    suspend fun add(url: String, user: String, password: String, syncMinutes: Int) = withContext(Dispatchers.IO) {
        val base = Url(if ("://" in url) url.trim() else "https://${url.trim()}")
        val home = davClient(user, password, base).use { client ->
            try {
                findHome(client, base).also { remoteCalendars(client, it) }
            } catch (_: UnauthorizedException) {
                throw IllegalArgumentException("Wrong username or password")
            }
        }
        // Port and path keep two servers on one host apart.
        val port = if (base.port != base.protocol.defaultPort) ":${base.port}" else ""
        val account = Account("$user@${base.host}$port${base.encodedPath.trimEnd('/')}", ACCOUNT_TYPE)
        val data = Bundle().apply {
            putString(KEY_HOME, home.toString())
            putString(KEY_USER, user)
        }
        require(manager.addAccountExplicitly(account, password, data)) { "${account.name} is already added" }
        ContentResolver.setIsSyncable(account, CalendarContract.AUTHORITY, 1)
        ContentResolver.setSyncAutomatically(account, CalendarContract.AUTHORITY, true)
        schedule(syncMinutes)
        sync(account)
    }

    /** Removes the account, then its calendars, from the phone; the server keeps everything. Throws if Android refuses. */
    suspend fun remove(account: Account) = withContext(Dispatchers.IO) {
        ContentResolver.cancelSync(account, CalendarContract.AUTHORITY)
        check(manager.removeAccountExplicitly(account)) { "Couldn't remove ${account.name}" }
        val uri = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, account.name)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, account.type)
            .build()
        context.contentResolver.delete(uri, "${Calendars.ACCOUNT_NAME} = ? AND ${Calendars.ACCOUNT_TYPE} = ?", arrayOf(account.name, account.type))
        TaskStore.get(context).removeAccount(account.name, account.type)
        TaskReminderScheduler.scheduleNext(context)
        if (mine().isEmpty()) jobs.cancel(SYNC_JOB)
    }

    /**
     * Syncs every [minutes] through [SyncJob] instead of Android's periodic sync, which never runs while the phone's
     * auto-sync switch is off. Leaves an identical job alone so opening the app doesn't restart its timer.
     */
    fun schedule(minutes: Int) {
        if (mine().isEmpty()) return
        val scheduled = jobs.getPendingJob(SYNC_JOB)?.intervalMillis == minutes * 60_000L || jobs.schedule(
            JobInfo.Builder(SYNC_JOB, ComponentName(context, SyncJob::class.java))
                .setPeriodic(minutes * 60_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build(),
        ) == JobScheduler.RESULT_SUCCESS
        // Accounts added before this job existed still have a framework periodic sync; it would sync twice.
        if (scheduled) mine().forEach { ContentResolver.removePeriodicSync(it, CalendarContract.AUTHORITY, Bundle.EMPTY) }
    }

    /** Syncs the app's accounts now; manual, so it skips backoff and runs with auto-sync off (MIUI). */
    fun syncNow() = mine().forEach { sync(it) }

    /** Syncs every calendar account on the phone (DAVx5 and Google too) and returns once it's done, or after a minute. */
    suspend fun refresh() {
        ContentResolver.requestSync(null, CalendarContract.AUTHORITY, extras(ContentResolver.SYNC_EXTRAS_MANUAL))
        val active = callbackFlow {
            fun check() = trySend(ContentResolver.getCurrentSyncs().any { it.authority == CalendarContract.AUTHORITY })
            val handle = ContentResolver.addStatusChangeListener(ContentResolver.SYNC_OBSERVER_TYPE_ACTIVE) { check() }
            check()
            awaitClose { ContentResolver.removeStatusChangeListener(handle) }
        }
        // The framework may take a moment to start the sync, or skip it (no accounts, auto-sync off).
        withTimeoutOrNull(60_000) {
            if (withTimeoutOrNull(5_000) { active.first { it } } != null) active.first { !it }
        }
    }

    private val jobs = context.getSystemService(JobScheduler::class.java)

    private fun mine() = manager.getAccountsByType(ACCOUNT_TYPE).toList()

    private fun sync(account: Account, flag: String = ContentResolver.SYNC_EXTRAS_MANUAL) =
        ContentResolver.requestSync(account, CalendarContract.AUTHORITY, extras(flag))

    private fun extras(flag: String) = Bundle().apply {
        putBoolean(flag, true)
        putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
    }
}

/** Runs [CalDavSync] for one of the app's accounts when Android schedules a calendar sync. */
class SyncAdapter(context: Context) : AbstractThreadedSyncAdapter(context, false) {
    override fun onPerformSync(account: Account, extras: Bundle, authority: String, provider: ContentProviderClient, result: SyncResult) {
        val manager = AccountManager.get(context)
        val home = manager.getUserData(account, KEY_HOME) ?: return
        try {
            davClient(manager.getUserData(account, KEY_USER), manager.getPassword(account), Url(home)).use { client ->
                val sync = CalDavSync(account, provider, client, TaskStore.get(context)) {
                    TaskReminderScheduler.scheduleNext(context)
                }
                runBlocking { sync.run(Url(home)) }
                result.stats.numIoExceptions += sync.failedUploads
            }
        } catch (_: UnauthorizedException) {
            result.stats.numAuthExceptions++
        } catch (e: Exception) {
            // Network, server and provider errors: Android retries with backoff.
            android.util.Log.w("CalDavSync", "Sync of ${account.name} failed", e)
            result.stats.numIoExceptions++
        }
    }
}

private const val SYNC_JOB = 1

/** The periodic sync [CalDavAccounts.schedule] sets up; it only asks Android to run [SyncAdapter]. */
class SyncJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        CalDavAccounts(this).syncNow()
        return false
    }
    override fun onStopJob(params: JobParameters?) = false
}

class SyncService : Service() {
    private val adapter by lazy { SyncAdapter(applicationContext) }
    override fun onBind(intent: Intent?) = adapter.syncAdapterBinder
}

/** Accounts are added and removed in the app's Settings; Android's own account screens only list them. */
private class Authenticator(private val context: Context) : AbstractAccountAuthenticator(context) {
    override fun addAccount(r: AccountAuthenticatorResponse?, type: String?, token: String?, features: Array<out String>?, options: Bundle?) =
        Bundle().apply { putParcelable(AccountManager.KEY_INTENT, Intent(context, dev.bornagojsic.calendar.MainActivity::class.java)) }
    override fun editProperties(r: AccountAuthenticatorResponse?, type: String?) = null
    override fun confirmCredentials(r: AccountAuthenticatorResponse?, account: Account?, options: Bundle?) = null
    override fun getAuthToken(r: AccountAuthenticatorResponse?, account: Account?, type: String?, options: Bundle?) = null
    override fun getAuthTokenLabel(type: String?) = null
    override fun updateCredentials(r: AccountAuthenticatorResponse?, account: Account?, type: String?, options: Bundle?) = null
    override fun hasFeatures(r: AccountAuthenticatorResponse?, account: Account?, features: Array<out String>?) = null
}

class AuthenticatorService : Service() {
    private val authenticator by lazy { Authenticator(this) }
    override fun onBind(intent: Intent?) = authenticator.iBinder
}
