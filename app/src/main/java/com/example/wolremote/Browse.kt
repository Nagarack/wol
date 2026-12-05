package com.example.wolremote

import android.app.Activity
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException
import kotlin.concurrent.thread

// Lecture d'un titre sur la télé : allume la télé si besoin, lance Jellyfin, puis envoie le film
object TvPlay {
    private fun isWeb(n: String) = listOf("chrome", "firefox", "edge", "safari", "opera", "brave").any { n.lowercase().contains(it) }
    private fun tvSession(l: List<Remote.Sess>): Remote.Sess? =
        l.firstOrNull { s -> listOf("samsung", "tizen", "tv", "télé").any { s.name.lowercase().contains(it) } } ?: l.firstOrNull { !isWeb(it.name) }

    fun run(a: Activity, st: Settings, itemId: String, title: String, startTicks: Long = 0L) {
        if (st.get("kTvIp").trim().isEmpty()) { RemoteUi.playOn(a, st, itemId, title, startTicks); return }
        val msg = a.tv("Préparation…", 14f, Pal.FG)
        val box = LinearLayout(a); box.orientation = LinearLayout.VERTICAL; box.setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(8)); box.addView(msg)
        val d = a.dialogBuilder().setTitle(title).setView(box).setNegativeButton("Fermer", null).show()
        fun say(t: String) = a.runOnUiThread { msg.text = t }
        thread {
            try {
                say("Allumage de la télé et lancement de Jellyfin…")
                val rr = try { Net.call("POST", st.tablet() + "/tv/openapp", json = JSONObject().put("pin", st.pin()).put("ip", st.get("kTvIp").trim()).toString(), timeout = 90000) } catch (e: Exception) { null }
                if (rr == null) { say("Tablette injoignable : impossible d'allumer la télé."); return@thread }
                if (!rr.ok) { say("Le serveur de la tablette ne connaît pas encore cette commande (mets-le à jour en v16)."); return@thread }
                val ok0 = JSONObject(rr.body).optBoolean("ok", false)
                if (!ok0) say("Lancement : " + JSONObject(rr.body).optString("message") + "\nJ'essaie quand même d'envoyer le film…")
                // On attend que l'appli de la télé se soit vraiment annoncée à Jellyfin (session récente), au lieu d'une pause fixe
                var target: Remote.Sess? = null
                for (i in 1..15) {
                    say("Démarrage de Jellyfin sur la télé… ($i/15)")
                    target = try { tvSession(Remote.sessions(st, 25)) } catch (e: Exception) { null }
                    if (target != null) break
                    Thread.sleep(1500)
                }
                if (target == null) target = try { tvSession(Remote.sessions(st)) } catch (e: Exception) { null }
                if (target == null) { say("Jellyfin ne s'est pas annoncé sur la télé. Ouvre l'appli Jellyfin sur la télé et réessaie."); return@thread }
                val tgt: Remote.Sess = target
                Thread.sleep(2500)   // laisse l'interface finir de s'afficher avant d'envoyer le film
                var done = false
                for (attempt in 1..3) {
                    say("Envoi du film à " + tgt.name + "…")
                    val ok = try { Remote.play(st, tgt.id, itemId, startTicks) } catch (e: Exception) { false }
                    if (ok) {
                        // un seul envoi, puis on laisse le temps de démarrer : renvoyer trop vite relance le film et peut déformer l'image
                        for (w in 1..8) {
                            Thread.sleep(1500)
                            val chk = try { Remote.sessions(st, 60).firstOrNull { it.id == tgt.id } } catch (e: Exception) { null }
                            if (chk != null && chk.title.isNotEmpty()) { say("Lecture lancée sur " + tgt.name + " ✓"); done = true; break }
                        }
                        if (done) break
                    }
                }
                if (!done) say("Jellyfin ne répond pas sur la télé. Ouvre l'appli Jellyfin sur la télé et réessaie.")
            } catch (e: Exception) { say("Erreur : " + e.message) }
        }
    }
}

// Bibliothèque Jellyfin dans l'appli : films et séries, touche un titre pour le lancer sur la télé
object Browse {
    fun open(a: Activity, st: Settings) {
        if (st.get("kJellyfin").trim().isEmpty()) { android.widget.Toast.makeText(a, "Renseigne la clé Jellyfin dans Réglages", android.widget.Toast.LENGTH_LONG).show(); return }
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val modes = FlowRow(a, a.dp(8), a.dp(8))
        val search = a.field("Rechercher", "")
        val sorts = FlowRow(a, a.dp(8), a.dp(8)); sorts.setPadding(0, a.dp(8), 0, 0)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        val info = a.tv("", 13f, Pal.MUTED); info.setPadding(0, a.dp(8), 0, 0)
        body.addView(modes); body.addView(search); body.addView(sorts); body.addView(info); body.addView(list)
        var series = false
        var sort = "DateCreated"
        var uid = ""
        var gen = 0
        val pageSize = 40

        fun chip(label: String, on: Boolean, f: () -> Unit) = a.tv(label, 13f, if (on) Pal.FG else Pal.MUTED).also {
            it.setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7)); it.background = a.rounded(if (on) Pal.BLUE else Pal.CARD2, 16, Pal.BORDER); it.setOnClickListener { f() }
        }

        fun episodes(s: JSONObject) {
            val eb = LinearLayout(a); eb.orientation = LinearLayout.VERTICAL
            eb.addView(a.tv("Chargement…", 13f, Pal.MUTED))
            a.bigDialog(s.str("Name"), eb)
            thread {
                try {
                    val r = Jellyfin.get(st, "/Shows/" + s.str("Id") + "/Episodes?UserId=$uid&Fields=Overview", 20000)
                    val arr = JSONObject(r.body).optJSONArray("Items") ?: JSONArray()
                    a.runOnUiThread {
                        eb.removeAllViews()
                        for (i in 0 until arr.length()) {
                            val e = arr.getJSONObject(i)
                            val label = "S" + e.optInt("ParentIndexNumber") + "E" + e.optInt("IndexNumber") + " · " + e.str("Name")
                            val c = a.tv(label + (if (e.optJSONObject("UserData")?.optBoolean("Played") == true) "  ✓" else ""), 14f, Pal.FG)
                            a.asCard(c)
                            c.setOnClickListener { TvPlay.run(a, st, e.str("Id"), s.str("Name") + " " + label) }
                            eb.addView(c)
                        }
                        if (arr.length() == 0) eb.addView(a.tv("Aucun épisode.", 13f, Pal.MUTED))
                    }
                } catch (x: Exception) { a.runOnUiThread { eb.removeAllViews(); eb.addView(a.tv("Erreur : " + x.message, 13f, Pal.RED)) } }
            }
        }

        fun load(start: Int, myGen: Int, more: android.view.View?) {
            thread {
                try {
                    if (uid.isEmpty()) uid = Follow.userId(st)
                    val q = Net.enc(search.text.toString().trim())
                    val asc = sort == "SortName"
                    val url = "/Users/$uid/Items?Recursive=true&IncludeItemTypes=" + (if (series) "Series" else "Movie") +
                        "&SortBy=$sort&SortOrder=" + (if (asc) "Ascending" else "Descending") + "&Fields=Overview,RunTimeTicks,ProductionYear,CommunityRating" +
                        "&Limit=$pageSize&StartIndex=$start" + (if (q.isNotEmpty()) "&SearchTerm=$q" else "")
                    val r = Jellyfin.get(st, url, 20000)
                    if (!r.ok) throw Exception("Jellyfin : HTTP " + r.code)
                    val o = JSONObject(r.body)
                    val arr = o.optJSONArray("Items") ?: JSONArray()
                    val total = o.optInt("TotalRecordCount")
                    a.runOnUiThread {
                        if (myGen != gen) return@runOnUiThread
                        if (more != null) list.removeView(more)
                        if (start == 0) list.removeAllViews()
                        info.text = total.toString() + (if (series) " série(s)" else " film(s)") + ". Touche un titre pour le lancer sur la télé."
                        for (i in 0 until arr.length()) {
                            val x = arr.getJSONObject(i)
                            val bd = ArrayList<Pair<String, Int>>()
                            if (x.optInt("ProductionYear") > 0) bd.add(x.optInt("ProductionYear").toString() to Pal.MUTED)
                            val rt = x.optLong("RunTimeTicks", 0L) / 600000000L
                            if (rt > 0) bd.add((rt / 60).toString() + " h " + String.format("%02d", rt % 60) to Pal.MUTED)
                            if (x.optDouble("CommunityRating", 0.0) > 0) bd.add(String.format(java.util.Locale.FRANCE, "★ %.1f", x.optDouble("CommunityRating")) to Pal.AMBER)
                            if (x.optJSONObject("UserData")?.optBoolean("Played") == true) bd.add("Vu" to Pal.GREEN)
                            val (row, col) = a.mediaCard(st.base(8096) + "/Items/" + x.str("Id") + "/Images/Primary?maxHeight=300&quality=80", 72, 108, x.str("Name"), bd)
                            row.setOnClickListener { if (series) episodes(x) else TvPlay.run(a, st, x.str("Id"), x.str("Name")) }
                            list.addView(row)
                        }
                        if (start + arr.length() < total) {
                            val b = a.btn2("Afficher la suite", Pal.BLUE, 44) {}
                            b.setOnClickListener { b.isEnabled = false; load(start + pageSize, myGen, b) }
                            list.addView(b)
                        }
                    }
                } catch (e: Exception) { a.runOnUiThread { info.text = "Erreur : " + e.message } }
            }
        }

        fun reload() {
            gen++
            info.text = "Chargement…"
            modes.removeAllViews(); sorts.removeAllViews()
            modes.addView(chip("Films", !series) { series = false; reload() })
            modes.addView(chip("Séries", series) { series = true; reload() })
            sorts.addView(chip("Récents", sort == "DateCreated") { sort = "DateCreated"; reload() })
            sorts.addView(chip("A → Z", sort == "SortName") { sort = "SortName"; reload() })
            sorts.addView(chip("Mieux notés", sort == "CommunityRating") { sort = "CommunityRating"; reload() })
            load(0, gen, null)
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            var pending: Runnable? = null
            override fun afterTextChanged(s: android.text.Editable?) {
                pending?.let { search.removeCallbacks(it) }
                pending = Runnable { gen++; load(0, gen, null) }
                search.postDelayed(pending, 450)
            }
            override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
        })
        a.bigDialog("Bibliothèque", body)
        reload()
    }
}
