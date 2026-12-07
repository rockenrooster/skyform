package dev.skyform.weather

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import dev.skyform.weather.widget.Widget
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The app's one background task: about every 30 minutes, when the phone is online and Android allows (it batches
 * jobs, and in Doze runs them in its maintenance windows), it refreshes the first place. That redraws the widgets and
 * the notifications. It is scheduled only while a widget is placed or a notification is on; nothing else ever wakes
 * the phone (the widgets' own update period is 0). A widget also runs it once, at once ([now]).
 */
class RefreshJob : JobService() {
    /** The runs under way, by job id: the periodic run and a widget's may overlap. */
    private val runs = HashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext.app
        val force = params.extras.getBoolean(FORCE)
        runs[params.jobId] = app.scope.launch {
            try {
                val repo = app.repo
                val first = repo.places.value.firstOrNull()
                if (first != null) {
                    if (first.gps) repo.locate(quick = true, if (force) 0 else 15 * 60_000L)
                    else repo.refresh(first, if (force) 0 else 20 * 60_000L)
                    Notify.daily(app)   // also when the forecast was fresh enough not to fetch
                }
            } catch (_: Exception) {
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runs.remove(params.jobId)?.cancel()
        return false   // periodic: it simply runs again next time; a widget's: the next tap asks again
    }

    companion object {
        private const val ID = 1
        private const val NOW = 2
        private const val FORCE = "force"
        private const val PERIOD = 30 * 60_000L

        /** Schedules the job while there is something for it to do, and cancels it otherwise. */
        fun sync(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java) ?: return
            val repo = c.app.repo
            val needed = Widget.placed(c) || repo.notifyNow.value || repo.notifyAlerts.value || repo.notifyRain.value || repo.notifyDaily.value
            if (!needed) { js.cancel(ID); return }
            if (js.getPendingJob(ID)?.intervalMillis == PERIOD) return   // scheduling it again would restart its clock
            runCatching {   // a refusal (a phone's own limits) must never take the app down: it refreshes when opened
                js.schedule(JobInfo.Builder(ID, ComponentName(c, RefreshJob::class.java))
                    .setPeriodic(PERIOD, 10 * 60_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build())
            }
        }

        /**
         * A widget's refresh, as soon as the phone is online; [force]: fetch even a fresh forecast (its refresh button).
         * A job, not the widget's broadcast receiver: Android ends a receiver within seconds, then freezes the app or
         * cuts its network, and a fetch from the NWS often takes longer. A job keeps both until it is done.
         */
        fun now(c: Context, force: Boolean) {
            val js = c.getSystemService(JobScheduler::class.java) ?: return
            // one already coming that does as much: a second tap leaves it be rather than starting it over
            val queued = js.getPendingJob(NOW)
            if (queued != null && (queued.extras.getBoolean(FORCE) || !force)) return
            runCatching {
                js.schedule(JobInfo.Builder(NOW, ComponentName(c, RefreshJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setExtras(PersistableBundle().apply { putBoolean(FORCE, force) })
                    .apply { if (Build.VERSION.SDK_INT >= 31) setExpedited(true) }   // at once, also in Doze and battery saver
                    .build())
            }
        }
    }
}
