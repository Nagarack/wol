package com.example.wolremote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import kotlin.concurrent.thread

// Média : Jellyfin (lecture en cours, ajouts récents, actualisation) + raccourcis vers les autres services.
class MediaTab(private val a: Activity, private val st: Settings) {
    val view = ScrollView(a)
    private val info = a.tv("", 13f, Pal.MUTED)
    private val nowCard = a.card()
    private val recentBox = LinearLayout(a)
    private var busy = false
    private var lastRecent = 0L

    init {
        val col = LinearLayout(a)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(20), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(a.title("Média"))
        col.addView(a.section("En lecture"))
        col.addView(nowCard)
        col.addView(a.btn2("Actualiser la bibliothèque", Pal.FG, 52) {
            info.text = "…"
            thread {
                val t = Jellyfin.refresh(st)
                a.runOnUiThread { info.text = t }
            }
        })
        info.setPadding(0, a.dp(8), 0, 0)
        col.addView(info)
        val recents = a.foldable(col, "Ajouts récents", st, "recent", true)
        recentBox.orientation = LinearLayout.VERTICAL
        recents.addView(recentBox)
        col.addView(a.section("Explorer"))
        col.addView(a.rowItem("Bibliothèque", "Tes films et séries : touche un titre pour le lancer sur la télé") { Browse.open(a, st) })
        col.addView(a.rowItem("Découvrir", "Films et séries : populaires, nouveautés, à venir") { LibraryUi5.discover(a, st) })
        col.addView(a.rowItem("Continuer à regarder", "Reprendre un film ou un épisode commencé") { LibraryUi5.resume(a, st) })
        col.addView(a.rowItem("Télécommande", "Piloter la télévision ou un autre appareil Jellyfin") { RemoteUi.open(a, st) })
        val tools = a.foldable(col, "Outils de bibliothèque", st, "tools", false)
        tools.addView(a.rowItem("Que regarder ce soir", "Films non vus, tirés au hasard") { LibraryUi3.tonight(a, st) })
        tools.addView(a.rowItem("Suivi des séries", "Prochains épisodes, recherche des manquants") { LibraryUi2.follow(a, st) })
        tools.addView(a.rowItem("Compléter les sagas", "Films manquants des sagas que tu as") { LibraryUi5.sagas(a, st) })
        tools.addView(a.rowItem("Stockage", "Espace libre et plus gros contenus") { LibraryUi.storage(a, st) })
        tools.addView(a.rowItem("Nettoyage", "Films vus depuis plus de 3 mois") { LibraryUi3.cleanup(a, st) })
        tools.addView(a.rowItem("Qualité et doublons", "Films sous 720p, titres en double") { LibraryUi2.quality(a, st) })
        tools.addView(a.rowItem("Sous-titres français", "Éléments qui n'en ont pas") { LibraryUi.subtitles(a, st) })
        tools.addView(a.rowItem("Meilleure qualité", "Chercher une version supérieure d'un film que tu as") { BetterQuality.open(a, st) })
        tools.addView(a.rowItem("Chercher de la musique", "Albums, artistes ou un seul titre") { Music.search(a, st) })
        tools.addView(a.rowItem("Playlist Spotify", "Coller un lien : les albums sont cherchés et téléchargés") { Music.playlist(a, st) })
        tools.addView(a.rowItem("Synchroniser les sous-titres", "Recaler un sous-titre décalé (Bazarr)") {
            if (st.get("kBazarr").trim().isEmpty()) android.widget.Toast.makeText(a, "Ajoute d'abord la clé Bazarr dans Réglages", android.widget.Toast.LENGTH_LONG).show() else BazarrSync.open(a, st)
        })
        tools.addView(a.rowItem("Importer des sous-titres", "Envoyer un fichier .srt du téléphone vers Bazarr") {
            if (st.get("kBazarr").trim().isEmpty()) android.widget.Toast.makeText(a, "Ajoute d'abord la clé Bazarr dans Réglages", android.widget.Toast.LENGTH_LONG).show() else BazarrUpload.open(a, st)
        })
        val maint = a.foldable(col, "Maintenance", st, "maint", false)
        maint.addView(a.rowItem("Installer la musique", "Ajoute Navidrome (écoute) et Lidarr (téléchargement) à Docker") { installMusic() })
        maint.addView(a.rowItem("Mettre à jour les conteneurs", "Sauvegarde puis mise à jour de Docker") { LibraryUi4.docker(a, st) })
        val links = a.foldable(col, "Ouvrir dans le navigateur", st, "links", false)
        links.addView(link("Jellyfin", 8096, Pal.PURPLE))
        links.addView(link("Prowlarr", 9696, Pal.GRAY))
        links.addView(link("Radarr", 7878, Pal.AMBER))
        links.addView(link("Sonarr", 8989, Pal.BLUE))
        links.addView(link("Bazarr", 6767, Pal.PURPLE))
        links.addView(link("Navidrome (musique)", 4533, Pal.GREEN))
        links.addView(link("Lidarr", 8686, Pal.GREEN))
        links.addView(link("qBittorrent", st.qbPort(), Pal.GREEN))
    }

    private fun installMusic() {
        val b = a.dialogBuilder()
        b.setTitle("Installer la musique ?")
        b.setMessage("Sur le PC, crée le dossier D:\\Musique et ajoute Navidrome (port 4533) et Lidarr (port 8686) à ta pile Docker, via un fichier docker-compose.override.yml (rien d'existant n'est modifié). Le téléchargement des images prend quelques minutes.")
        b.setPositiveButton("Installer") { _, _ ->
            thread {
                val m = try {
                    val r = Net.call("POST", st.tablet() + "/music/install", json = org.json.JSONObject().put("pin", st.pin()).toString(), timeout = 25000)
                    if (r.ok) org.json.JSONObject(r.body).optString("message", "OK") else "Erreur " + r.code + (if (r.code == 404) " : mets à jour la tablette (v42)" else "")
                } catch (e: Exception) { "Tablette injoignable" }
                a.runOnUiThread { android.widget.Toast.makeText(a, m, android.widget.Toast.LENGTH_LONG).show() }
                if (!m.startsWith("Installation")) return@thread
                var last = ""
                for (i in 0 until 90) {
                    Thread.sleep(8000)
                    val r = try { Net.call("GET", st.tablet() + "/music/status") } catch (e: Exception) { null }
                    val j = try { org.json.JSONObject(r!!.body) } catch (e: Exception) { null } ?: continue
                    val state = j.optString("state"); val msg = j.optString("msg")
                    if (state == "done" && msg.contains("qBittorrent voit")) st.put("musicQb", "1")
                    if (state == "done" || state == "error") {
                        a.runOnUiThread { android.widget.Toast.makeText(a, (if (state == "done") "✅ " else "⚠ ") + msg, android.widget.Toast.LENGTH_LONG).show() }
                        return@thread
                    }
                    if (msg != last) { last = msg; a.runOnUiThread { android.widget.Toast.makeText(a, msg, android.widget.Toast.LENGTH_SHORT).show() } }
                }
            }
        }
        b.setNegativeButton("Annuler", null)
        b.show()
    }

    private fun link(label: String, port: Int, color: Int): View =
        a.rowItem(label, "port " + port) { open(label, port, "") }

    private fun open(label: String, port: Int, path: String) {
        info.text = "Recherche du PC…"
        thread {
            val ok = st.reach(port)
            a.runOnUiThread {
                if (!ok) {
                    info.text = "$label ne répond pas : PC éteint ou service arrêté."
                } else {
                    val url = st.base(port) + path
                    info.text = ""
                    try {
                        a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: Exception) {
                        info.text = "Impossible d'ouvrir le navigateur."
                    }
                }
            }
        }
    }

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            var now = ""
            var err = ""
            var items: JSONArray? = null
            try {
                if (st.get("kJellyfin").trim().isEmpty()) {
                    err = "Ajoute la clé API Jellyfin dans Réglages."
                } else if (st.active.isEmpty() && !st.reach(8096)) {
                    err = "Jellyfin injoignable (PC éteint ?)."
                } else {
                    val s = Jellyfin.get(st, "/Sessions?ActiveWithinSeconds=30")
                    if (s.code == 401) {
                        err = "Clé API Jellyfin refusée : recrée-en une."
                    } else if (s.ok) {
                        val arr = JSONArray(s.body)
                        val lines = ArrayList<String>()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val np = o.optJSONObject("NowPlayingItem") ?: continue
                            val ps = o.optJSONObject("PlayState")
                            val ticks = np.optLong("RunTimeTicks", 0L)
                            val pos = ps?.optLong("PositionTicks", 0L) ?: 0L
                            val pct = if (ticks > 0) (pos * 100 / ticks).toInt() else 0
                            val sn = np.str("SeriesName")
                            lines.add((if (ps?.optBoolean("IsPaused", false) == true) "En pause · " else "Lecture · ") +
                                o.str("UserName") + " · " + o.str("DeviceName") + "\n" +
                                (if (sn.isNotEmpty()) sn + " – " else "") + np.str("Name") + "   " + pct + " %")
                        }
                        now = lines.joinToString("\n\n")
                    }
                    if (System.currentTimeMillis() - lastRecent > 60000L) {
                        val r = Jellyfin.get(st, "/Items?SortBy=DateCreated&SortOrder=Descending&Recursive=true&IncludeItemTypes=Movie,Series&Limit=30&Fields=ProductionYear")
                        if (r.ok) {
                            items = org.json.JSONObject(r.body).optJSONArray("Items")
                            lastRecent = System.currentTimeMillis()
                        }
                    }
                }
            } catch (e: Exception) {
                err = "Jellyfin : " + e.message
            }
            val nowF = now
            val errF = err
            val itemsF = items
            a.runOnUiThread {
                busy = false
                nowCard.removeAllViews()
                nowCard.addView(a.tv(if (errF.isNotEmpty()) errF else if (nowF.isEmpty()) "Rien en lecture." else nowF, 14f, if (errF.isNotEmpty() || nowF.isEmpty()) Pal.MUTED else Pal.FG))
                if (itemsF != null) renderRecent(itemsF)
            }
        }
    }

    private fun renderRecent(items: JSONArray) {
        recentBox.removeAllViews()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val id = o.str("Id")
            val row = a.card()
            row.orientation = LinearLayout.HORIZONTAL
            val img = ImageView(a)
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            img.setBackgroundColor(Pal.CARD2)
            row.addView(img, LinearLayout.LayoutParams(a.dp(56), a.dp(84)))
            val tx = LinearLayout(a)
            tx.orientation = LinearLayout.VERTICAL
            tx.setPadding(a.dp(12), 0, 0, 0)
            tx.addView(a.tv(o.str("Name"), 15f, Pal.FG))
            val type = if (o.str("Type") == "Series") "Série" else "Film"
            val yr = o.optInt("ProductionYear", 0)
            tx.addView(a.tv(type + (if (yr > 0) " · $yr" else ""), 12f, Pal.MUTED))
            row.addView(tx, LinearLayout.LayoutParams(0, WRAP, 1f))
            row.setOnClickListener { open("Jellyfin", 8096, "/web/index.html#!/details?id=$id") }
            recentBox.addView(row)
            Img.load(st.base(8096) + "/Items/" + id + "/Images/Primary?maxHeight=300&quality=80", img)
        }
    }
}
