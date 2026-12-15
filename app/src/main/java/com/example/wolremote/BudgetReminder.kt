package com.example.wolremote

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

// Rappel hebdomadaire (lundi, vers 9 h) : « importe tes relevés », seulement si le dernier import date de plus de 5 jours.
class BudgetReminder : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent?) {
        when (i?.action) {
            Intent.ACTION_BOOT_COMPLETED -> schedule(ctx)
            ACTION -> {
                val st = Settings(ctx)
                if (st.get("kBudRem") == "0") return
                val last = st.get("budLast").toLongOrNull() ?: 0L
                if (System.currentTimeMillis() - last < 5L * 86400000) return
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("budget", "Rappel budget", NotificationManager.IMPORTANCE_DEFAULT))
                val open = PendingIntent.getActivity(ctx, 7, Intent(ctx, MainActivity::class.java).setAction("com.example.wolremote.BUDGET").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, "budget") else android.app.Notification.Builder(ctx)
                nm.notify(3000, b.setSmallIcon(android.R.drawable.ic_menu_agenda).setContentTitle("Budget")
                    .setContentText("Pense à importer tes relevés (Société Générale, Boursorama).").setContentIntent(open).setAutoCancel(true).build())
            }
        }
    }

    companion object {
        const val ACTION = "com.example.wolremote.BUDGET_REMINDER"

        fun schedule(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(ctx, 8, Intent(ctx, BudgetReminder::class.java).setAction(ACTION), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (Settings(ctx).get("kBudRem") == "0") { am.cancel(pi); return }
            val c = Calendar.getInstance()
            c.set(Calendar.HOUR_OF_DAY, 9); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            c.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            if (c.timeInMillis <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 7)
            am.setInexactRepeating(AlarmManager.RTC, c.timeInMillis, 7L * AlarmManager.INTERVAL_DAY, pi)
        }
    }
}
