package com.goaltracker.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import java.lang.ref.WeakReference
import org.json.JSONObject
import java.util.Locale

/**
 * سرویس Foreground برای اجرای تایمرها در پس‌زمینه اندروید.
 *
 * محاسبه زمان بر اساس Timestamp (میلی‌ثانیه مطلق پایان) انجام می‌شود، نه شمارنده داخلی،
 * بنابراین تأخیر خواب سیستم روی دقت تأثیری ندارد و پس از بازگشت، زمان درست محاسبه می‌شود.
 *
 * دکمه‌های اعلان: Pause / Play / X
 */
class TimerService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val running = LinkedHashMap<String, Long>()   // id -> endAt (epoch ms)
    private val paused = HashMap<String, Long>()          // id -> باقی‌مانده (ms)
    private val names = HashMap<String, String>()         // id -> نام/نوع فعالیت
    private val sounding = LinkedHashMap<String, Long>() // timer id -> elapsed-realtime deadline
    private var tone: ToneGenerator? = null
    private var soundLock: PowerManager.WakeLock? = null
    private val soundTicker = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            sounding.entries.removeAll { it.value <= now }
            if (sounding.isEmpty()) {
                endSound()
                updateNotification()
                if (running.isEmpty() && paused.isEmpty()) stopSelf()
                return
            }
            try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 220) } catch (_: Exception) { }
            handler.postDelayed(this, minOf(700L, (sounding.values.minOrNull() ?: now) - now))
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val ended = running.filterValues { it <= now }.keys.toList()
            ended.forEach { id ->
                finishTimer(id, running[id] ?: return@forEach)
            }
            updateNotification()
            if (running.isEmpty() && paused.isEmpty() && sounding.isEmpty()) {
                stopSelf()
                return
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        val saved = Persist.all(this)
        for (id in saved.keys()) {
            val entry = saved.getJSONObject(id)
            names[id] = entry.optString("name", "تایمر")
            if (entry.optBoolean("running") && entry.optLong("endAt") > System.currentTimeMillis()) {
                running[id] = entry.optLong("endAt")
            } else if (!entry.optBoolean("running") && entry.optLong("left") > 0) {
                paused[id] = entry.optLong("left")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("id") ?: ""
        when (intent?.action) {
            ACTION_START -> {
                val endAt = intent.getLongExtra("endAt", 0L)
                val name = intent.getStringExtra("name") ?: "تایمر"
                if (endAt > System.currentTimeMillis()) {
                    if (Persist.isUnfinished(this, id, endAt)) {
                        stopSoundFor(id)
                        paused.remove(id)
                        running[id] = endAt
                        names[id] = name
                    }
                }
            }
            ACTION_PAUSE -> {
                val remaining = intent.getLongExtra("remaining", 0L)
                if (running.remove(id) != null && remaining > 0) {
                    paused[id] = remaining
                    if (intent.getBooleanExtra("fromNotification", false)) {
                        TimerEndScheduler.cancel(this, id)
                        Persist.put(this, id, names[id] ?: "تایمر", false, 0, remaining)
                        notifyWeb("window.MasirNativeAction && MasirNativeAction(${JSONObject.quote(id)},'pause',$remaining)")
                    }
                }
            }
            ACTION_RESUME -> {
                val remaining = intent.getLongExtra("remaining", 0L)
                if (paused.remove(id) != null && remaining > 0) {
                    val endAt = System.currentTimeMillis() + remaining
                    running[id] = endAt
                    if (TimerEndScheduler.schedule(this, id, endAt)) {
                        Persist.put(this, id, names[id] ?: "تایمر", true, endAt, 0)
                        if (intent.getBooleanExtra("fromNotification", false)) notifyWeb("window.MasirNativeAction && MasirNativeAction(${JSONObject.quote(id)},'play',$endAt)")
                    } else {
                        running.remove(id); paused[id] = remaining
                        Persist.put(this, id, names[id] ?: "تایمر", false, 0, remaining)
                        notifyWeb("window.MasirTimerScheduleError && MasirTimerScheduleError()")
                    }
                }
            }
            ACTION_STOP -> {
                stopSoundFor(id)
                running.remove(id); paused.remove(id); names.remove(id)
                if (intent.getBooleanExtra("fromNotification", false)) {
                    TimerEndScheduler.cancel(this, id)
                    Persist.remove(this, id)
                    notifyWeb("window.MasirNativeAction && MasirNativeAction(${JSONObject.quote(id)},'stop',0)")
                }
            }
            ACTION_FINISH -> finishTimer(id, intent.getLongExtra("endAt", 0L))
            ACTION_MUTE -> { sounding.clear(); endSound() }
        }

        // شروع سرویس پس‌زمینه با اعلان دائمی
        startForeground(NOTIF_ID, buildNotification())

        handler.removeCallbacks(ticker)
        if (running.isNotEmpty() || paused.isNotEmpty()) handler.postDelayed(ticker, 200)
        else if (sounding.isEmpty()) stopSelf()

        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        sounding.clear()
        endSound()
        // اگر سرویس توسط سیستم کشته شد، وضعیت در SharedPreferences باقی می‌ماند
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun finishTimer(id: String, endAt: Long) {
        if (!Persist.claimFinished(this, id, endAt)) return
        TimerEndScheduler.cancel(this, id)
        running.remove(id); paused.remove(id); names.remove(id)
        sounding[id] = SystemClock.elapsedRealtime() + SOUND_DURATION_MS
        soundLock?.let { if (it.isHeld) it.release() }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        soundLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GoalTracker:timer-sound")
        soundLock?.acquire(SOUND_DURATION_MS + 2_000L)
        if (tone == null) try { tone = ToneGenerator(AudioManager.STREAM_ALARM, 80) } catch (_: Exception) { }
        isSounding = true
        handler.removeCallbacks(soundTicker)
        handler.post(soundTicker)
        notifyWeb("window.MasirNativeAction && MasirNativeAction(${JSONObject.quote(id)},'ended',0)")
        notifyWeb("window.MasirTimerSoundState && MasirTimerSoundState(true)")
    }

    private fun stopSoundFor(id: String) {
        if (sounding.remove(id) != null && sounding.isEmpty()) endSound()
    }

    private fun endSound() {
        handler.removeCallbacks(soundTicker)
        try { tone?.stopTone(); tone?.release() } catch (_: Exception) { }
        tone = null
        soundLock?.let { if (it.isHeld) it.release() }
        soundLock = null
        if (isSounding) {
            isSounding = false
            notifyWeb("window.MasirTimerSoundState && MasirTimerSoundState(false)")
        }
    }

    /* ---------- اعلان دائمی ---------- */

    private fun buildNotification(): Notification {
        if (sounding.isNotEmpty()) {
            val mute = PendingIntent.getService(this, 77002,
                Intent(this, TimerService::class.java).setAction(ACTION_MUTE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(this, CHANNEL_TIMER)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle("زمان به پایان رسید")
                .setContentText("هشدار صوتی تایمر")
                .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
                .setContentIntent(open)
                .addAction(R.drawable.ic_action_close, "قطع صدا", mute)
                .build()
        }
        val firstId = running.keys.firstOrNull() ?: paused.keys.firstOrNull() ?: "تایمر"
        val name = names[firstId] ?: Persist.nameOf(this, firstId) ?: "تایمر"
        val remaining = remainingOf(firstId)
        val isRunning = running.containsKey(firstId)

        val timeText = formatMs(remaining)
        val content = if (isRunning) {
            String.format(Locale.US, "باقی‌مانده: %s", timeText)
        } else {
            String.format(Locale.US, "متوقف — باقی‌مانده: %s", timeText)
        }

        val base = Intent(this, MainActivity::class.java)
        val contentPi = PendingIntent.getActivity(this, 0, base, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        // دکمه Pause / Play
        val toggleAction = if (isRunning) ACTION_PAUSE else ACTION_RESUME
        val toggleIcon = if (isRunning) R.drawable.ic_action_pause else R.drawable.ic_action_play
        val togglePi = PendingIntent.getService(
            this, (firstId + toggleAction).hashCode(),
            Intent(this, TimerService::class.java).apply {
                action = toggleAction; putExtra("id", firstId); putExtra("remaining", remaining); putExtra("fromNotification", true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // دکمه X (توقف کامل + پایان سرویس + حذف اعلان)
        val stopPi = PendingIntent.getService(
            this, (firstId + "stop").hashCode(),
            Intent(this, TimerService::class.java).apply { action = ACTION_STOP; putExtra("id", firstId); putExtra("fromNotification", true) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (running.size + paused.size > 1) "چند تایمر فعال" else name

        return NotificationCompat.Builder(this, CHANNEL_TIMER)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setContentTitle(title)
            .setContentText(content)
            .setSubText("مسیر — مدیریت اهداف")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(contentPi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(R.drawable.ic_action_pause, if (isRunning) "Pause" else "Play", togglePi)
            .addAction(R.drawable.ic_action_close, "X", stopPi)
            .build()
    }

    private fun updateNotification() {
        if (running.isEmpty() && paused.isEmpty() && sounding.isEmpty()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { nm.notify(NOTIF_ID, buildNotification()) } catch (_: Exception) { }
    }

    private fun remainingOf(id: String): Long {
        running[id]?.let { return (it - System.currentTimeMillis()).coerceAtLeast(0) }
        return paused[id] ?: 0L
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000).toInt()
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun notifyWeb(js: String) {
        try { webViewRef?.get()?.evaluateJavascript(js, null) } catch (_: Exception) { }
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_TIMER, "تایمر", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, "اعلان‌ها", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    companion object {
        const val ACTION_START = "com.goaltracker.timer.START"
        const val ACTION_PAUSE = "com.goaltracker.timer.PAUSE"
        const val ACTION_RESUME = "com.goaltracker.timer.RESUME"
        const val ACTION_STOP = "com.goaltracker.timer.STOP"
        const val ACTION_FINISH = "com.goaltracker.timer.FINISH"
        const val ACTION_MUTE = "com.goaltracker.timer.MUTE"
        const val SOUND_DURATION_MS = 15_000L
        @Volatile var isSounding = false
        const val CHANNEL_TIMER = "masir_timer"
        const val CHANNEL_ALERTS = "masir_alerts"
        const val NOTIF_ID = 77001

        var webViewRef: WeakReference<WebView>? = null

        fun start(ctx: Context, id: String, name: String, endAt: Long): Boolean {
            if (endAt <= System.currentTimeMillis()) return false
            Persist.put(ctx, id, name, true, endAt, 0)
            if (!TimerEndScheduler.schedule(ctx, id, endAt)) {
                Persist.remove(ctx, id)
                return false
            }
            val i = Intent(ctx, TimerService::class.java).apply {
                action = ACTION_START; putExtra("id", id); putExtra("name", name); putExtra("endAt", endAt)
            }
            if (!startSvc(ctx, i)) { TimerEndScheduler.cancel(ctx, id); Persist.remove(ctx, id); return false }
            return true
        }

        fun finishFromAlarm(ctx: Context, id: String, endAt: Long) {
            val intent = Intent(ctx, TimerService::class.java).apply {
                action = ACTION_FINISH; putExtra("id", id); putExtra("endAt", endAt)
            }
            if (!startSvc(ctx, intent)) throw IllegalStateException("Timer service could not start")
        }

        fun mute(ctx: Context) {
            if (isSounding) ctx.startService(Intent(ctx, TimerService::class.java).setAction(ACTION_MUTE))
        }

        fun pause(ctx: Context, id: String, remaining: Long) {
            TimerEndScheduler.cancel(ctx, id)
            if (remaining > 0) Persist.put(ctx, id, Persist.nameOf(ctx, id) ?: "تایمر", false, 0, remaining)
            val i = Intent(ctx, TimerService::class.java).apply {
                action = ACTION_PAUSE; putExtra("id", id); putExtra("remaining", remaining)
            }
            startSvc(ctx, i)
        }

        fun stop(ctx: Context, id: String) {
            TimerEndScheduler.cancel(ctx, id)
            Persist.remove(ctx, id)
            val i = Intent(ctx, TimerService::class.java).apply {
                action = ACTION_STOP; putExtra("id", id)
            }
            startSvc(ctx, i)
        }

        private fun startSvc(ctx: Context, i: Intent): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
                true
            } catch (e: Exception) {
                e.printStackTrace(); false
            }
        }

        /** وضعیت آینه‌شده تایمرها برای همگام‌سازی با رابط وب */
        fun statesJson(ctx: Context): String {
            val all = Persist.all(ctx)
            val out = JSONObject()
            val now = System.currentTimeMillis()
            for (id in all.keys()) {
                val o = all.getJSONObject(id)
                val runningFlag = o.optBoolean("running", false)
                val endAt = o.optLong("endAt", 0L)
                val left = o.optLong("left", 0L)
                val rec = JSONObject()
                if (runningFlag && endAt > now) {
                    rec.put("running", true); rec.put("endAt", endAt); rec.put("left", endAt - now)
                } else if (runningFlag && endAt <= now) {
                    rec.put("running", false); rec.put("ended", true); rec.put("left", 0)
                } else {
                    rec.put("running", false); rec.put("left", left)
                }
                out.put(id, rec)
            }
            return out.toString()
        }
    }

    /** آینه وضعیت تایمرها در SharedPreferences تا پس از کشته‌شدن برنامه هم قابل بازیابی باشد */
    object Persist {
        private const val FILE = "masir_timers"

        @Synchronized
        fun isUnfinished(ctx: Context, id: String, endAt: Long): Boolean {
            val text = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(id, null) ?: return false
            return try {
                val record = JSONObject(text)
                record.optBoolean("running") && record.optLong("endAt") == endAt && !record.optBoolean("finishedHandled")
            } catch (_: Exception) { false }
        }

        @Synchronized
        fun claimFinished(ctx: Context, id: String, endAt: Long): Boolean {
            if (endAt > System.currentTimeMillis() || !isUnfinished(ctx, id, endAt)) return false
            val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val record = JSONObject(prefs.getString(id, null) ?: return false).put("finishedHandled", true)
            return prefs.edit().putString(id, record.toString()).commit()
        }

        @Synchronized
        fun put(ctx: Context, id: String, name: String, running: Boolean, endAt: Long, left: Long) {
            val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val o = JSONObject()
                .put("name", name).put("running", running).put("endAt", endAt).put("left", left)
                .put("updatedAt", System.currentTimeMillis())
            p.edit().putString(id, o.toString()).apply()
        }

        @Synchronized
        fun remove(ctx: Context, id: String) {
            ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().remove(id).apply()
        }

        fun all(ctx: Context): JSONObject {
            val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val out = JSONObject()
            for ((k, v) in p.all) {
                try { out.put(k, JSONObject(v.toString())) } catch (_: Exception) { }
            }
            return out
        }

        fun nameOf(ctx: Context, id: String): String? {
            return try {
                val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                p.getString(id, null)?.let { JSONObject(it).optString("name") }
            } catch (_: Exception) { null }
        }
    }
}
