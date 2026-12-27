package dev.stefan.heckler.engine.modules

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import dev.stefan.heckler.R
import dev.stefan.heckler.service.AdbCommandReceiver
import java.util.concurrent.locks.LockSupport

/** No-op JobService used as a target for the scheduler churn of the system stress module. */
class HecklerJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean = false
    override fun onStopJob(params: JobParameters?): Boolean = true
}

/**
 * System stress: notification storms, JobScheduler churn, alarm churn (inexact), self-broadcasts,
 * Settings content queries, short-lived thread churn and light vibration. Everything is torn down
 * in stop().
 *
 * Optional extra: notifications from this module are only visible/delivered when the
 * POST_NOTIFICATIONS runtime permission is granted; otherwise the notification part is skipped
 * and the live detail says so.
 */
class SystemStressModule : StressModule {
    override val id: String = "system"

    private var ctx: Context? = null
    @Volatile private var level: Float = 0f
    @Volatile private var posted: Int = 0
    @Volatile private var statusText: String = "idle"
    @Volatile private var notifBlocked: Boolean = false
    @Volatile private var opsBreakdown: String = ""
    @Volatile private var workerRunning: Boolean = false
    private var thread: Thread? = null

    override val notifPosted: Int get() = posted

    private val stormChannel = "heckler_storm"

    override fun configure(ctx: Context, options: Map<String, String>, auto: dev.stefan.heckler.engine.AutoOptions, safety: dev.stefan.heckler.engine.SafetyLimits) {
        this.ctx = ctx.applicationContext
        posted = 0
        opsBreakdown = ""
        statusText = "idle"
        try {
            val nm = this.ctx!!.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(stormChannel) == null) {
                val ch = NotificationChannel(stormChannel, "heckler load storm", NotificationManager.IMPORTANCE_LOW)
                ch.setShowBadge(false)
                ch.setSound(null, null)
                ch.enableVibration(false)
                nm.createNotificationChannel(ch)
            }
            notifBlocked = !nm.areNotificationsEnabled()
        } catch (_: Exception) {
        }
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (this.level > 0.5f && thread == null) {
            workerRunning = true
            val t = Thread({
                try {
                    loop()
                } finally {
                    if (thread === Thread.currentThread()) thread = null
                    workerRunning = false
                }
            }, "heckler-system")
            t.isDaemon = true
            t.start()
            thread = t
        }
    }

    override fun detail(level: Float): String {
        val base = "$statusText · notifications $posted${if (notifBlocked) " (blocked: grant notification permission)" else ""}"
        return if (opsBreakdown.isEmpty()) base else "$base · $opsBreakdown"
    }

    override fun stop() {
        level = 0f
        workerRunning = false
        val t = thread
        thread = null
        if (t != null) runCatching { t.join(1200) }
        val c = ctx ?: return
        try {
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            for (i in 0 until 24) nm.cancel(7000 + i)
        } catch (_: Exception) {
        }
        try {
            val js = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            for (i in 0 until 8) js.cancel(700 + i)
        } catch (_: Exception) {
        }
        try {
            val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            for (i in 0 until 8) {
                val pi = alarmIntent(c, i)
                am.cancel(pi)
            }
        } catch (_: Exception) {
        }
    }

    private fun alarmIntent(c: Context, seq: Int): PendingIntent {
        val intent = Intent(c, AdbCommandReceiver::class.java).setAction(AdbCommandReceiver.ACTION_ALARM_PING)
        return PendingIntent.getBroadcast(c, 3000 + seq, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun loop() {
        val c = ctx ?: return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val js = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val vibrator = c.getSystemService(Vibrator::class.java)
        var seq = 0
        var jobSeq = 0
        var alarmSeq = 0
        var threadSeq = 0
        var errors = 0
        val component = ComponentName(c, HecklerJobService::class.java)
        try {
            while (workerRunning) {
                val lvl = level
                if (lvl <= 0.5f) {
                    statusText = "idle"
                    LockSupport.parkNanos(25_000_000L)
                    continue
                }
                statusText = "active"
                val ops = Math.round(lvl / 100f * 8f).coerceIn(1, 8)
                for (op in 0 until ops) {
                    seq++
                    if (!notifBlocked) {
                        try {
                            val id = 7000 + (seq % 24)
                            val n: Notification = Notification.Builder(c, stormChannel)
                                .setSmallIcon(R.drawable.ic_stat_heckler)
                                .setContentTitle("heckler load")
                                .setContentText("system stress notification #$seq")
                                .setOngoing(false)
                                .build()
                            nm.notify(id, n)
                            posted++
                        } catch (_: SecurityException) {
                            notifBlocked = true
                        } catch (_: Exception) {
                            errors++
                        }
                    }
                    if (op % 2 == 0) {
                        try {
                            val jid = 700 + (jobSeq % 8)
                            jobSeq++
                            val info = JobInfo.Builder(jid, component).setMinimumLatency(0).setOverrideDeadline(200).build()
                            js.schedule(info)
                            js.cancel(jid)
                        } catch (_: Exception) {
                            errors++
                        }
                    }
                    if (op % 3 == 0) {
                        try {
                            val slot = alarmSeq % 8
                            alarmSeq++
                            val pi = alarmIntent(c, slot)
                            am.set(AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + 40, pi)
                            am.cancel(pi)
                        } catch (_: Exception) {
                            errors++
                        }
                    }
                    if (op % 2 == 1) {
                        try {
                            c.sendBroadcast(Intent(AdbCommandReceiver.ACTION_SELF_PING).setPackage(c.packageName))
                        } catch (_: Exception) {
                        }
                    }
                    if (op % 4 == 0) {
                        try {
                            Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 0)
                            Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 0)
                        } catch (_: Exception) {
                        }
                    }
                    if (op % 5 == 0) {
                        try {
                            val t = Thread({
                                var a = 1L
                                val end = System.nanoTime() + 2_000_000L
                                while (System.nanoTime() < end) a = a * 31 + 7
                                if (a == 42L) println(a)
                            }, "heckler-churn-${threadSeq++}")
                            t.isDaemon = true
                            t.start()
                        } catch (_: Exception) {
                            errors++
                        }
                    }
                    if (op % 6 == 0 && lvl >= 20f) {
                        try {
                            vibrator?.vibrate(VibrationEffect.createOneShot(8, VibrationEffect.DEFAULT_AMPLITUDE))
                        } catch (_: Exception) {
                        }
                    }
                }
                opsBreakdown = "jobs/alarms/broadcasts/queries/threads${if (errors > 0) " · errors $errors" else ""}"
                LockSupport.parkNanos(25_000_000L)
            }
        } catch (_: Exception) {
            statusText = "system worker stopped"
        }
    }
}
