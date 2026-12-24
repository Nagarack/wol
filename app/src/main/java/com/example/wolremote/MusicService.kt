package com.example.wolremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlin.concurrent.thread

// Traite une playlist Spotify en arrière-plan (lecture, recherche des albums, téléchargement), avec une notification de progression.
class MusicService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel)
        else @Suppress("DEPRECATION") Notification.Builder(this)

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val url = i?.getStringExtra("url").orEmpty()
        val titles = i?.getBooleanExtra("titles", true) ?: true
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("music", "Musique en cours", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel("done", "Téléchargements terminés", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun note(text: String): Notification = builder("music").setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Playlist Spotify").setContentText(text).setContentIntent(open).setOngoing(true).build()
        val n = note("Démarrage…")
        if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(2, n)
        if (url.isEmpty() || Music.autoRunning) { stopSelf(); return START_NOT_STICKY }
        Music.autoRunning = true
        thread {
            val st = Settings(this)
            val res = try {
                if (st.probe().not() && st.get("kLidarr").isEmpty()) "PC injoignable ou clé Lidarr manquante."
                else Music.runPlaylist(st, url, titles) { x -> Music.autoText = x; nm.notify(2, note(x)) }
            } catch (e: Exception) { "Erreur : " + (e.message ?: "inconnue") }
            Music.autoRunning = false; Music.autoText = ""
            val done = builder("done").setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Playlist Spotify").setContentText(res).setStyle(Notification.BigTextStyle().bigText(res))
                .setContentIntent(open).setAutoCancel(true).build()
            nm.notify(3, done)
            stopForeground(true)
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
