package com.example.wolremote

import android.app.Activity
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.net.Socket
import kotlin.concurrent.thread

// Resynchronisation des sous-titres d'un film via Bazarr (équivalent du bouton « Sync » de sa fiche)
object BazarrSync {
    // HttpURLConnection refuse PATCH : requête HTTP/1.1 écrite à la main (Bazarr est en http sur le réseau local)
    private fun patch(st: Settings, pathAndQuery: String): Resp {
        val base = st.base(6767).removePrefix("http://")
        val host = base.substringBefore(":")
        val port = base.substringAfter(":", "6767").trim('/').toIntOrNull() ?: 6767
        Socket().use { s ->
            s.connect(java.net.InetSocketAddress(host, port), 5000)
            s.soTimeout = 20000
            val req = "PATCH $pathAndQuery HTTP/1.1\r\nHost: $host:$port\r\nX-API-KEY: ${st.get("kBazarr").trim()}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            s.getOutputStream().write(req.toByteArray()); s.getOutputStream().flush()
            val text = s.getInputStream().bufferedReader().readText()
            val code = text.lineSequence().firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 0
            return Resp(code, text.substringAfter("\r\n\r\n", ""))
        }
    }

    private fun get(st: Settings, path: String): Resp =
        Net.call("GET", st.base(6767) + path, "", null, 20000, mapOf("X-API-KEY" to st.get("kBazarr").trim()))

    class Sub(val movieId: Int, val title: String, val path: String, val lang: String)

    fun subs(st: Settings): List<Sub> {
        val r = get(st, "/api/movies?start=0&length=-1")
        if (!r.ok) throw Exception("Bazarr : HTTP " + r.code)
        val d = JSONObject(r.body).optJSONArray("data") ?: JSONArray()
        val out = ArrayList<Sub>()
        for (i in 0 until d.length()) {
            val m = d.getJSONObject(i)
            val a = m.optJSONArray("subtitles") ?: continue
            for (k in 0 until a.length()) {
                val s = a.getJSONObject(k)
                val p = s.str("path")
                if (p.isNotEmpty()) out.add(Sub(m.optInt("radarrId"), m.str("title"), p, s.str("code2").ifEmpty { "fr" }))
            }
        }
        return out.sortedBy { it.title.lowercase() }
    }

    fun sync(st: Settings, s: Sub): String? = try {
        val r = patch(st, "/api/subtitles?action=sync&language=${Net.enc(s.lang)}&path=${Net.enc(s.path)}&type=movie&id=${s.movieId}")
        if (r.ok) null else "HTTP " + r.code
    } catch (e: Exception) { e.message ?: "injoignable" }

    // Tâches en cours dans Bazarr (selon la version, l'avancement n'est pas toujours exposé)
    fun jobs(st: Settings): String {
        val r = try { get(st, "/api/system/jobs") } catch (e: Exception) { return "Bazarr injoignable" }
        if (!r.ok) return "Avancement non disponible dans cette version : voir Bazarr → Système → Tâches."
        val arr = try { JSONObject(r.body).optJSONArray("data") ?: JSONArray(r.body) } catch (e: Exception) { return "Réponse illisible" }
        val lines = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val status = j.str("status")
            if (status.isNotEmpty() && status.lowercase() !in listOf("running", "pending", "queued", "failed")) continue
            val max = j.optInt("progress_max", 0)
            lines.add("• " + j.str("job_name").ifEmpty { j.str("name") } + " : " + status + (if (max > 0) " " + j.optInt("progress_value") + "/" + max else ""))
        }
        return if (lines.isEmpty()) "Aucune tâche en cours." else lines.joinToString("\n")
    }

    fun open(a: Activity, st: Settings) {
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val prog = a.tv("Avancement : …", 13f, Pal.AMBER)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        val search = a.field("Rechercher un film", "")
        body.addView(prog); body.addView(search); body.addView(list)
        var alive = true
        var all: List<Sub> = emptyList()
        fun render() {
            list.removeAllViews()
            val q = search.text.toString().trim().lowercase()
            for (s in all.filter { q.isEmpty() || it.title.lowercase().contains(q) }.take(60)) {
                val c = a.card()
                c.addView(a.tv(s.title, 14f, Pal.FG))
                c.addView(a.tv(s.path.substringAfterLast('/'), 11f, Pal.MUTED))
                val res = a.tv("", 12f, Pal.MUTED)
                val b = a.btn2("Resynchroniser", Pal.PURPLE, 38) {}
                b.setOnClickListener {
                    b.isEnabled = false; res.text = "Envoi à Bazarr…"; res.setTextColor(Pal.MUTED)
                    thread {
                        val err = sync(st, s)
                        a.runOnUiThread {
                            b.isEnabled = true
                            res.text = if (err == null) "Synchro lancée : suis l'avancement en haut." else "Échec : $err"
                            res.setTextColor(if (err == null) Pal.GREEN else Pal.RED)
                        }
                    }
                }
                c.addView(b); c.addView(res)
                list.addView(c)
            }
            if (list.childCount == 0) list.addView(a.tv("Aucun sous-titre trouvé.", 13f, Pal.MUTED))
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { render() }
            override fun beforeTextChanged(s: CharSequence?, st2: Int, c: Int, af: Int) {}
            override fun onTextChanged(s: CharSequence?, st2: Int, b: Int, c: Int) {}
        })
        a.bigDialog("Synchroniser les sous-titres", body) { alive = false }
        thread {
            try { all = subs(st); a.runOnUiThread { render() } }
            catch (e: Exception) { a.runOnUiThread { list.addView(a.tv("Erreur : " + e.message, 13f, Pal.RED)) } }
        }
        thread {
            while (alive) {
                val t = jobs(st)
                a.runOnUiThread { prog.text = "Avancement Bazarr :\n$t" }
                Thread.sleep(4000)
            }
        }
    }
}
