package ua.vitaliylobko.raduvalka.call

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

private const val RELEASE = "https://api.github.com/repos/VitaliyLobko/hobby-planner/releases/tags/zvonilka"
private const val APK = "https://github.com/VitaliyLobko/hobby-planner/releases/download/zvonilka/zvonilka.apk"

/** Звонилка оновлює себе сама: кілька разів на день, по Wi-Fi. Android 12+ ставить мовчки, старіший — питає сповіщенням. */
class Update : JobService() {
    private var job: Job? = null

    override fun onStartJob(p: JobParameters): Boolean {
        Api.init(this)
        job = work.launch {
            runCatching {
                // «Звонилка 0.1.12»: останнє число — номер збірки
                val code = withContext(Dispatchers.IO) { Api.download(RELEASE).use { JSONObject(it.string()).getString("name") } }.substringAfterLast('.').toInt()
                if (code > BuildConfig.VERSION_CODE) install(applicationContext, APK)
            }.onFailure { Log.w(TAG, "update", it) }
            jobFinished(p, false)
        }
        return true
    }
    override fun onStopJob(p: JobParameters): Boolean { job?.cancel(); return true }

    companion object {
        fun plan(ctx: Context) {
            val s = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (s.getPendingJob(1) == null) s.schedule(JobInfo.Builder(1, ComponentName(ctx, Update::class.java))
                .setPeriodic(6 * 3600_000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPersisted(true).build())
        }

        suspend fun install(ctx: Context, url: String) = withContext(Dispatchers.IO) {
            val pi = ctx.packageManager.packageInstaller
            val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(ctx.packageName)
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            })
            try {
                pi.openSession(id).use { s ->
                    Api.download(url).use { b -> s.openWrite("apk", 0, b.contentLength()).use { b.byteStream().copyTo(it); s.fsync(it) } }
                    // Встановлення закриває застосунок — посеред розмови й поки ділимось місцем не можна
                    if (MainActivity.shown || CallSession.current != null || PlaceService.running != 0L) throw IOException("зараз не час")
                    s.commit(PendingIntent.getBroadcast(ctx, 3, Intent(ctx, UpdateResult::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0).intentSender)
                }
            } catch (e: Throwable) { runCatching { pi.abandonSession(id) }; throw e }
        }
    }
}

class UpdateResult : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        Log.i(TAG, "update status $status ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) return
        @Suppress("DEPRECATION")
        val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
        ctx.notes.notify("update", 0, Push.builder(ctx, "quiet").setSmallIcon(R.drawable.phone).setContentTitle("Новая «Звонилка»")
            .setContentText("Нажми, чтобы обновить").setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(ctx, 4, ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
    }
}
