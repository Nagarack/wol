package com.example.wolremote

import android.app.Activity
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

// Chercher une meilleure qualité pour un film déjà en bibliothèque (recherche manuelle Radarr, tu choisis la version)
object BetterQuality {
    private fun rank(q: JSONObject?): Int {
        if (q == null) return 0
        val res = q.optInt("resolution", 0)
        val src = q.str("source").lowercase()
        val s = when { src.contains("remux") || q.str("name").lowercase().contains("remux") -> 5; src.contains("bluray") -> 4; src.contains("web") -> 3; src.contains("dvd") -> 1; else -> 2 }
        return res * 10 + s
    }

    private fun gb(b: Long) = String.format(Locale.FRANCE, "%.1f Go", b / 1073741824.0)

    fun open(a: Activity, st: Settings) {
        val key = st.get("kRadarr")
        if (key.isEmpty()) { android.widget.Toast.makeText(a, "Renseigne la clé Radarr dans Réglages", android.widget.Toast.LENGTH_LONG).show(); return }
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val info = a.tv("Chargement des films…", 13f, Pal.MUTED)
        val search = a.field("Rechercher un film", "")
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        body.addView(info); body.addView(search); body.addView(list)
        var movies = ArrayList<JSONObject>()
        var profiles = HashMap<Int, String>()   // id -> nom des profils de qualité Radarr
        val base = st.base(7878)

        fun showReleases(m: JSONObject, holder: LinearLayout, status: android.widget.TextView) {
            val cur = m.optJSONObject("movieFile")?.optJSONObject("quality")?.optJSONObject("quality")
            val curRank = rank(cur)
            status.text = "Recherche sur tes indexeurs (jusqu'à une minute)…"; status.setTextColor(Pal.MUTED)
            holder.removeAllViews()
            thread {
                try {
                    val r = Net.call("GET", "$base/api/v3/release?movieId=" + m.optInt("id"), key, timeout = 240000)
                    if (!r.ok) { a.runOnUiThread { status.text = "Radarr : erreur " + r.code; status.setTextColor(Pal.RED) }; return@thread }
                    val arr = JSONArray(r.body)
                    val better = ArrayList<JSONObject>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val q = o.optJSONObject("quality")?.optJSONObject("quality")
                        if (rank(q) > curRank && !Rel("", 0, "", o.str("title"), 0L, 0, "", "", "", emptyList()).isDisc()) better.add(o)
                    }
                    better.sortWith(compareByDescending<JSONObject> { rank(it.optJSONObject("quality")?.optJSONObject("quality")) }.thenByDescending { it.optInt("seeders", 0) })
                    a.runOnUiThread {
                        status.text = if (better.isEmpty()) "Aucune version meilleure trouvée (actuelle : " + (cur?.str("name") ?: "?") + ")." else better.size.toString() + " version(s) meilleure(s) que " + (cur?.str("name") ?: "l'actuelle") + " :"
                        for (o in better.take(15)) {
                            val c = a.card()
                            c.addView(a.tv(o.str("title"), 12f, Pal.FG))
                            val q = o.optJSONObject("quality")?.optJSONObject("quality")?.str("name") ?: ""
                            val rej = o.optBoolean("rejected", false)
                            c.addView(a.tv(q + "  ·  " + gb(o.optLong("size")) + "  ·  " + o.optInt("seeders", 0) + " sources" + (if (rej) "  ·  refusé par Radarr" else ""), 12f, if (rej) Pal.AMBER else Pal.MUTED))
                            val reasons = (0 until (o.optJSONArray("rejections")?.length() ?: 0)).map { o.optJSONArray("rejections")!!.optString(it) }.filter { it.isNotEmpty() }
                            if (rej && reasons.isNotEmpty()) c.addView(a.tv("Pourquoi : " + reasons.take(3).joinToString(" · "), 12f, Pal.AMBER))
                            val res = a.tv("", 12f, Pal.MUTED)
                            val b = a.btn2(if (rej) "Forcer le téléchargement" else "Télécharger cette version", if (rej) Pal.AMBER else Pal.GREEN, 38) {}
                            b.setOnClickListener {
                                b.isEnabled = false; res.text = "Envoi à Radarr…"
                                thread {
                                    if (rej && !a.confirmWait("Radarr refuse cette version", (if (reasons.isEmpty()) "Aucune raison détaillée." else reasons.joinToString("\n") { "• $it" }) + "\n\nLe téléchargement peut se faire, mais Radarr risque de ne pas l'importer. Forcer quand même ?", "Forcer")) {
                                        a.runOnUiThread { b.isEnabled = true; res.text = "Annulé." }
                                        return@thread
                                    }
                                    val rr = try { Net.call("POST", "$base/api/v3/release", key, JSONObject().put("guid", o.str("guid")).put("indexerId", o.optInt("indexerId")).toString(), 60000) } catch (e: Exception) { null }
                                    a.runOnUiThread {
                                        res.text = if (rr != null && rr.ok) "Lancé : suis-le dans « En cours »." else "Refusé" + (if (rr != null) " (" + rr.code + ") " + rr.body.take(120) else " (injoignable)")
                                        res.setTextColor(if (rr != null && rr.ok) Pal.GREEN else Pal.RED)
                                        b.isEnabled = rr == null || !rr.ok
                                    }
                                }
                            }
                            c.addView(b); c.addView(res)
                            holder.addView(c, LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(6) })
                        }
                    }
                } catch (e: Exception) { a.runOnUiThread { status.text = "Erreur : " + e.message; status.setTextColor(Pal.RED) } }
            }
        }

        fun render() {
            list.removeAllViews()
            val q = search.text.toString().trim().lowercase()
            for (m in movies.filter { q.isEmpty() || it.str("title").lowercase().contains(q) }.take(50)) {
                val c = a.card()
                val cur = m.optJSONObject("movieFile")?.optJSONObject("quality")?.optJSONObject("quality")?.str("name") ?: ""
                c.addView(a.tv(m.str("title") + " (" + m.optInt("year") + ")", 15f, Pal.FG))
                c.addView(a.tv("Qualité actuelle : $cur", 12f, Pal.MUTED))
                val status = a.tv("", 12f, Pal.MUTED)
                val holder = LinearLayout(a); holder.orientation = LinearLayout.VERTICAL
                c.addView(a.btn2("Chercher une meilleure qualité", Pal.BLUE, 38) { showReleases(m, holder, status) })
                val uhd = profiles.entries.firstOrNull { it.value.lowercase().let { n -> n.contains("ultra") || n.contains("4k") || n.contains("2160") } }
                val curProf = profiles[m.optInt("qualityProfileId")] ?: ""
                if (uhd != null && m.optInt("qualityProfileId") != uhd.key) {
                    val up = a.btn2("Passer ce film en « " + uhd.value + " » (4K)", Pal.AMBER, 38) {}
                    up.setOnClickListener {
                        up.isEnabled = false; status.text = "Changement de profil (« $curProf » → « " + uhd.value + " »)…"; status.setTextColor(Pal.MUTED)
                        thread {
                            val body = JSONObject(m.toString()).put("qualityProfileId", uhd.key)
                            val rr = try { Net.call("PUT", "$base/api/v3/movie/" + m.optInt("id"), key, body.toString(), 30000) } catch (e: Exception) { null }
                            a.runOnUiThread {
                                if (rr != null && rr.ok) { m.put("qualityProfileId", uhd.key); up.visibility = android.view.View.GONE; showReleases(m, holder, status) }
                                else { up.isEnabled = true; status.text = "Radarr a refusé le changement" + (if (rr != null) " (" + rr.code + ")" else ""); status.setTextColor(Pal.RED) }
                            }
                        }
                    }
                    c.addView(up)
                }
                c.addView(status); c.addView(holder)
                list.addView(c, LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(8) })
            }
            if (list.childCount == 0) list.addView(a.tv("Aucun film.", 13f, Pal.MUTED))
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { render() }
            override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
        })
        a.bigDialog("Meilleure qualité", body)
        thread {
            try {
                val r = Net.call("GET", "$base/api/v3/movie", key, timeout = 30000)
                if (!r.ok) throw Exception("Radarr : HTTP " + r.code)
                val arr = JSONArray(r.body)
                val out = ArrayList<JSONObject>()
                for (i in 0 until arr.length()) { val o = arr.optJSONObject(i) ?: continue; if (o.has("movieFile")) out.add(o) }
                out.sortBy { it.str("title").lowercase() }
                movies = out
                // Avertit si le profil de qualité n'autorise pas les améliorations (Radarr ignorerait alors la nouvelle version)
                val pr = try { Net.call("GET", "$base/api/v3/qualityprofile", key, timeout = 15000) } catch (e: Exception) { null }
                var warn = ""
                if (pr != null && pr.ok) {
                    val pa = JSONArray(pr.body)
                    for (i in 0 until pa.length()) profiles[pa.getJSONObject(i).optInt("id")] = pa.getJSONObject(i).str("name")
                    val noUp = (0 until pa.length()).map { pa.getJSONObject(it) }.filter { !it.optBoolean("upgradeAllowed", true) }.map { it.str("name") }
                    if (noUp.isNotEmpty()) warn = "\nAttention : les profils « " + noUp.joinToString(", ") + " » n'autorisent pas les améliorations (Radarr → Réglages → Profils → Upgrades Allowed), sinon une nouvelle version peut être ignorée à l'import."
                }
                a.runOnUiThread { info.text = movies.size.toString() + " film(s). Choisis un film, puis une version meilleure." + warn; render() }
            } catch (e: Exception) { a.runOnUiThread { info.text = "Erreur : " + e.message } }
        }
    }
}
