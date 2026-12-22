package io.github.phoffmann12.releasediscovery

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Notifications without a push service (ADR-0012): a periodic background job asks the
 * service what it has announced since the last time and posts a notification for each.
 * The cursor is the service's own `notified_at`, so nothing is lost while the phone is
 * away from the home network — it is simply reported on the next successful poll.
 */
object Push {
    private const val PERIODIC = "poll"
    private const val ONCE = "poll-now"
    private const val RELEASES = "releases"
    private const val CONCERTS = "concerts"
    private const val PROBLEMS = "problems"
    const val ENABLED = "push_enabled"
    const val CURSOR = "push_cursor"
    private const val LAST_PROBLEM = "push_last_problem"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("connection", Context.MODE_PRIVATE)

    fun permitted(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** 15 minutes is the shortest period Android allows; it may stretch it to save battery. */
    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<PollWorker>(15, TimeUnit.MINUTES).setConstraints(online).build())
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        WorkManager.getInstance(context).cancelUniqueWork(ONCE)
    }

    fun pollNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONCE, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<PollWorker>().setConstraints(online).build())
    }

    private fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(RELEASES, "Releases", NotificationManager.IMPORTANCE_DEFAULT))
        manager.createNotificationChannel(NotificationChannel(CONCERTS, "Konzerte", NotificationManager.IMPORTANCE_DEFAULT))
        manager.createNotificationChannel(NotificationChannel(PROBLEMS, "Probleme mit dem Service", NotificationManager.IMPORTANCE_LOW))
    }

    private fun post(context: Context, id: Int, channel: String, title: String, text: String, tap: Intent) {
        if (!permitted(context)) return
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(
                context, id, tap, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (e: SecurityException) {
            // permission revoked between the check and the call
        }
    }

    /** From this many new matches in one poll on, a single notification lists them. */
    const val BUNDLE_MIN = 4

    private fun postBundle(context: Context, channel: String, title: String, lines: List<String>, tap: Intent) {
        if (!permitted(context)) return
        val style = NotificationCompat.InboxStyle()
        lines.take(6).forEach { style.addLine(it) }
        if (lines.size > 6) style.setSummaryText("und ${lines.size - 6} weitere")
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(lines.take(3).joinToString(", "))
            .setStyle(style)
            .setContentIntent(PendingIntent.getActivity(
                context, 2, tap, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(title.hashCode(), notification)
        } catch (e: SecurityException) {
            // permission revoked between the check and the call
        }
    }

    private fun describe(item: MatchItem): String {
        val detail = if (item.isConcert) listOf(item.venue, germanDate(item.date))
        else listOf(item.type, item.genre, germanDate(item.date))
        val similar = if (item.sources.isEmpty()) "" else "\nÄhnlich zu " + item.sources.take(4).joinToString(", ")
        return detail.filter { it.isNotBlank() }.joinToString(" · ") + similar
    }

    /** One poll. Returns false only when the service could not be reached. */
    fun poll(context: Context): Boolean {
        val p = prefs(context)
        val url = p.getString("url", "") ?: ""
        val token = p.getString("token", "") ?: ""
        if (url.isBlank() || token.isBlank() || !p.getBoolean(ENABLED, false)) return true
        channels(context)
        val api = Api(url, token)
        val app = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            val status = api.status()
            // No cursor yet (switched on before the service was reachable): start from now
            // rather than replaying everything the service ever announced.
            val cursor = p.getString(CURSOR, "").orEmpty().ifEmpty { status.now }
            val fresh = api.matchesSince(cursor)
            if (fresh.size >= BUNDLE_MIN) {
                // One scan, many finds (a Friday on Spotify): one notification, as on ntfy (ADR-0019)
                val channel = if (fresh.all { it.isConcert }) CONCERTS else RELEASES
                postBundle(context, channel, bundleTitle(fresh), fresh.map { it.title }, app)
            } else for (item in fresh) {
                val tap = if (item.url.isBlank()) app else Intent(Intent.ACTION_VIEW, Uri.parse(item.url))
                post(context, item.id.hashCode(), if (item.isConcert) CONCERTS else RELEASES, item.title, describe(item), tap)
            }
            p.edit().putString(CURSOR, fresh.lastOrNull()?.notifiedAt ?: cursor).apply()

            // What ntfy used to carry besides matches: a failing scan, an expired Spotify login.
            val problem = when {
                status.spotifyReauthNeeded -> "Spotify-Anmeldung abgelaufen – im Container `python main.py auth` ausführen."
                status.lastError.isNotEmpty() -> "Scan fehlgeschlagen: ${status.lastError}"
                status.concertLastError.isNotEmpty() -> "Konzert-Scan fehlgeschlagen: ${status.concertLastError}"
                else -> ""
            }
            if (problem.isNotEmpty() && problem != p.getString(LAST_PROBLEM, "")) {
                post(context, 1, PROBLEMS, "Release Discovery", problem, app)
            }
            p.edit().putString(LAST_PROBLEM, problem).apply()
            return true
        } catch (e: IOException) {
            return false       // not at home / service down: quiet, the next run catches up
        } catch (e: ApiException) {
            if (e.status == 401 && p.getString(LAST_PROBLEM, "") != "401") {
                post(context, 1, PROBLEMS, "Release Discovery", "Der Service lehnt das Token ab – bitte in der App neu verbinden.", app)
                p.edit().putString(LAST_PROBLEM, "401").apply()
            }
            return true
        }
    }
}

/** The title of the one notification for many new matches (ADR-0019). */
fun bundleTitle(items: List<MatchItem>): String {
    val concerts = items.count { it.isConcert }
    val releases = items.size - concerts
    val r = if (releases == 1) "1 neues Release" else "$releases neue Releases"
    val c = if (concerts == 1) "1 neues Konzert" else "$concerts neue Konzerte"
    return when {
        concerts == 0 -> r
        releases == 0 -> c
        else -> "$r, $c"
    }
}

class PollWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            Push.poll(applicationContext)
        } catch (e: Exception) {
            // a malformed answer must not put the periodic job into backoff forever
        }
        Result.success()
    }
}
