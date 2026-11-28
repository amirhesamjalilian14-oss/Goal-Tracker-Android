package com.goaltracker.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager

/** A separate exact, wakeup alarm for each running timer, not for user reminders. */
object TimerEndScheduler {
    private fun intent(context: Context, id: String, endAt: Long): Intent =
        Intent(context, TimerEndReceiver::class.java).apply {
            action = "com.goaltracker.timer.FINISH"
            data = Uri.Builder().scheme("masir-timer").authority("end").appendPath(id).build()
            putExtra("id", id)
            putExtra("endAt", endAt)
        }

    fun schedule(context: Context, id: String, endAt: Long): Boolean {
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) return false
        val pending = PendingIntent.getBroadcast(context, 0, intent(context, id, endAt),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endAt, pending)
            true
        } catch (_: SecurityException) { pending.cancel(); false }
    }

    fun cancel(context: Context, id: String) {
        val pending = PendingIntent.getBroadcast(context, 0, intent(context, id, 0),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending)
        pending.cancel()
    }
}

class TimerEndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val endAt = intent.getLongExtra("endAt", 0L)
        if (!TimerService.Persist.isUnfinished(context, id, endAt)) return
        // Keep the CPU awake between delivery of the exact alarm and service startup.
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GoalTracker:timer-delivery")
        lock.acquire(20_000L)
        try {
            TimerService.finishFromAlarm(context, id, endAt)
        } catch (_: Exception) {
            if (lock.isHeld) lock.release()
        }
        // The bounded delivery lock expires on its own; the service uses its own sound lock.
    }
}
