package com.example.wolremote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

class QueueTab(private val a: Activity, private val st: Settings, private val qb: QbClient) {
    val view = ScrollView(a)
    private val col = LinearLayout(a)
    private val info = a.tv("", 14f, Pal.MUTED)
    private val head = a.title("En cours")
    private val list = LinearLayout(a)
    private var busy = false

    private class Item(val who: String, val title: String, var pct: Int, var extra: String, val hash: String) {
        var qid = 0
        var port = 0
        var keyName = ""
        var n = 1
        var state = ""
        var ver = "v3"
    }

    // « 00:08:29 » ou « 1.02:00:00 » -> « 8 min »
    private fun fmtLeft(t: String): String {
        val m = Regex("^(?:(\\d+)\\.)?(\\d+):(\\d+):(\\d+)").find(t) ?: return t
        val d = m.groupValues[1].toIntOrNull() ?: 0
        val h = m.groupValues[2].toInt() + d * 24
        val mi = m.groupValues[3].toInt()
        return if (h > 0) "$h h ${mi} min" else if (mi > 0) "$mi min" else m.groupValues[4].toInt().toString() + " s"
    }

    private fun statusFr(s: String): String = when (s) {
        "downloading" -> "Téléchargement"
        "queued" -> "En file d'attente"
        "paused" -> "En pause"
        "completed" -> "Terminé"
        "delay" -> "En attente"
        "warning" -> "Attention"
        "failed" -> "Échec"
        "importPending", "importing" -> "Import"
        else -> s
    }

    init {
        view.isFillViewport = true
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(20), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(head)
        info.setPadding(0, a.dp(6), 0, 0)
        col.addView(info)
        list.orientation = LinearLayout.VERTICAL
        col.addView(list)
        col.addView(a.btn2("Ouvrir qBittorrent") {
            try {
                a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(st.base(st.qbPort()))))
            } catch (e: Exception) {
                info.text = "Impossible d'ouvrir le navigateur."
            }
        })
    }

    private fun fetch(who: String, port: Int, keyName: String, items: MutableList<Item>, errs: MutableList<String>, ver: String = "v3") {
        val key = st.get(keyName)
        if (key.isEmpty()) { errs.add("$who : clé API manquante (Réglages)"); return }
        try {
            val r = Net.call("GET", st.base(port) + "/api/$ver/queue?pageSize=100", key, timeout = 8000)
            if (!r.ok) { errs.add("$who : erreur " + r.code); return }
            val t = r.body.trim()
            val arr: JSONArray = if (t.startsWith("[")) JSONArray(t) else (JSONObject(t).optJSONArray("records") ?: JSONArray())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val size = o.optDouble("size", 0.0)
                val left = o.optDouble("sizeleft", 0.0)
                val pct = if (size > 0) ((size - left) / size * 100).toInt() else 0
                val tl = o.str("timeleft")
                val status = o.str("status")
                val did = o.str("downloadId").uppercase()
                // Un pack de saison apparaît une fois par épisode dans Sonarr : on le regroupe
                val dup = if (did.isNotEmpty()) items.firstOrNull { x -> x.hash == did && x.who == who } else null
                if (dup != null) { dup.n++; continue }
                val it2 = Item(who, o.str("title"), pct, statusFr(status) + (if (tl.isNotEmpty()) " · reste " + fmtLeft(tl) else ""), did)
                it2.qid = o.optInt("id")
                it2.port = port
                it2.keyName = keyName
                it2.ver = ver
                items.add(it2)
            }
        } catch (e: Exception) {
            errs.add("$who : injoignable")
        }
    }

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            val items = ArrayList<Item>()
            val errs = ArrayList<String>()
            try {
                if (!st.probe()) {
                    errs.add("PC injoignable")
                } else {
                    fetch("Radarr", 7878, "kRadarr", items, errs)
                    fetch("Sonarr", 8989, "kSonarr", items, errs)
                    if (st.get("kLidarr").isNotEmpty()) fetch("Lidarr", 8686, "kLidarr", items, errs, "v1")
                    // Progression en direct depuis qBittorrent (Radarr/Sonarr ne se rafraîchissent que toutes les ~minutes)
                    if (items.isNotEmpty() && st.get("kQbUser").isNotEmpty()) {
                        val t = qb.torrents()
                        for (i in 0 until t.data.length()) {
                            val o = t.data.optJSONObject(i) ?: continue
                            val h = o.str("hash").uppercase()
                            val item = items.firstOrNull { x -> x.hash.isNotEmpty() && x.hash == h } ?: continue
                            item.pct = (o.optDouble("progress", 0.0) * 100).toInt()
                            item.state = when (o.str("state")) {
                                "metaDL", "forcedMetaDL" -> "Récupération des métadonnées (aucun pair ?)"
                                "stalledDL" -> "Aucun pair ne partage pour l'instant"
                                "pausedDL", "stoppedDL" -> "En pause dans qBittorrent"
                                "queuedDL" -> "En file d'attente qBittorrent"
                                "checkingDL", "checkingResumeData" -> "Vérification des fichiers"
                                "error", "missingFiles" -> "Erreur qBittorrent"
                                else -> ""
                            }
                            val sp = o.optLong("dlspeed", 0L)
                            val eta = o.optLong("eta", 8640000L)
                            item.extra = (if (sp >= 1000000L) String.format(java.util.Locale.FRANCE, "%.1f Mo/s", sp / 1e6) else String.format(java.util.Locale.FRANCE, "%.0f Ko/s", sp / 1e3)) +
                                (if (eta < 8640000L) " · reste " + (if (eta >= 3600L) (eta / 3600).toString() + " h " + ((eta % 3600) / 60) + " min" else if (eta >= 60L) (eta / 60).toString() + " min" else "$eta s") else "")
                        }
                    }
                }
            } catch (e: Exception) {
                errs.add("Erreur : " + e.message)
            }
            a.runOnUiThread {
                busy = false
                list.removeAllViews()
                head.text = if (items.isEmpty()) "En cours" else "En cours (" + items.size + ")"
                info.text = if (errs.isEmpty()) (if (items.isEmpty()) "Rien en téléchargement pour le moment.\nLes films, séries et albums envoyés apparaîtront ici." else "") else errs.joinToString("\n")
                for (item in items) {
                    val c = a.card()
                    val tt = a.tv(if (item.title.contains(' ')) item.title else item.title.replace('.', ' '), 15f, Pal.FG)
                    tt.typeface = android.graphics.Typeface.DEFAULT_BOLD
                    tt.maxLines = 2; tt.ellipsize = android.text.TextUtils.TruncateAt.END
                    c.addView(tt)
                    c.addView(a.progress(item.pct))
                    val fl = FlowRow(a, a.dp(6), a.dp(6))
                    fl.addView(a.badge(item.pct.toString() + " %", Pal.GREEN))
                    fl.addView(a.badge(item.who, if (item.who == "Radarr") Pal.AMBER else if (item.who == "Lidarr") Pal.GREEN else Pal.BLUE))
                    if (item.n > 1) fl.addView(a.badge(item.n.toString() + " épisodes", Pal.PURPLE))
                    if (item.extra.isNotEmpty()) fl.addView(a.badge(item.extra, Pal.MUTED))
                    if (item.state.isNotEmpty()) fl.addView(a.badge(item.state, Pal.AMBER))
                    c.addView(fl)
                    if (item.hash.isNotEmpty() && qb.stalled.contains(item.hash)) {
                        c.addView(a.tv("Bloqué depuis plus de 30 min", 13f, Pal.RED))
                        c.addView(a.btn2("Retirer et chercher autre chose", Pal.FG, 44) {
                            a.dialogBuilder().setMessage("Retirer ce téléchargement, l'ajouter à la liste noire et relancer une recherche ?")
                                .setPositiveButton("Confirmer") { _, _ ->
                                    thread {
                                        val ok = try {
                                            Net.call("DELETE", st.base(item.port) + "/api/" + item.ver + "/queue/" + item.qid + "?removeFromClient=true&blocklist=true", st.get(item.keyName), timeout = 15000).ok
                                        } catch (e: Exception) { false }
                                        a.runOnUiThread { info.text = if (ok) "Retiré : une nouvelle recherche est lancée." else "Échec du retrait." }
                                    }
                                }.setNegativeButton("Annuler", null).show()
                        })
                    }
                    list.addView(c)
                }
            }
        }
    }
}
