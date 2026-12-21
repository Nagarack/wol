package com.example.wolremote

import android.app.Activity
import android.content.Intent
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// Envoi d'un fichier de sous-titres (.srt, .ass…) depuis le téléphone vers Bazarr, pour un épisode ou un film
object BazarrUpload {
    const val REQ = 74
    private class Target(val movie: Boolean, val id: Int, val epId: Int, val label: String, val lang: String)
    private var target: Target? = null

    private fun get(st: Settings, path: String): Resp =
        Net.call("GET", st.base(6767) + path, "", null, 25000, mapOf("X-API-KEY" to st.get("kBazarr").trim()))

    fun open(a: Activity, st: Settings) {
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val modes = LinearLayout(a)
        val search = a.field("Rechercher un titre", "")
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        var movies = false
        var series: List<Pair<Int, String>> = emptyList()
        var films: List<Pair<Int, String>> = emptyList()
        var dlg: android.app.AlertDialog? = null

        fun toast(m: String) = a.runOnUiThread { Toast.makeText(a, m, Toast.LENGTH_LONG).show() }

        fun chooseLang(t: (String) -> Target) {
            val items = arrayOf("Français", "Anglais")
            a.dialogBuilder().setTitle("Langue du fichier").setItems(items) { _, i ->
                target = t(if (i == 0) "fr" else "en")
                val it = Intent(Intent.ACTION_OPEN_DOCUMENT)
                it.addCategory(Intent.CATEGORY_OPENABLE)
                it.type = "*/*"
                a.startActivityForResult(it, REQ)
                toast("Choisis le fichier de sous-titres (.srt)")
            }.setNegativeButton("Annuler", null).show()
        }

        fun showEpisodes(sid: Int, title: String) {
            list.removeAllViews(); search.visibility = android.view.View.GONE
            list.addView(a.btn2("‹ Retour aux séries", Pal.FG, 40) { search.visibility = android.view.View.VISIBLE; dlg?.dismiss(); open(a, st) })
            list.addView(a.tv("Chargement des épisodes…", 13f, Pal.MUTED))
            thread {
                try {
                    val r = get(st, "/api/episodes?seriesid%5B%5D=$sid")
                    if (!r.ok) throw Exception("HTTP " + r.code)
                    val d = JSONObject(r.body).optJSONArray("data") ?: JSONArray()
                    val eps = (0 until d.length()).map { d.getJSONObject(it) }.sortedWith(compareBy({ it.optInt("season") }, { it.optInt("episode") }))
                    a.runOnUiThread {
                        list.removeViewAt(list.childCount - 1)
                        for (e in eps) {
                            val miss = (e.optJSONArray("missing_subtitles")?.length() ?: 0) > 0
                            val label = "S" + e.optInt("season") + "E" + e.optInt("episode") + " · " + e.str("title")
                            val row = a.tv((if (miss) "⚠ " else "✓ ") + label, 14f, if (miss) Pal.AMBER else Pal.FG)
                            a.asCard(row)
                            row.setOnClickListener { chooseLang { l -> Target(false, sid, e.optInt("sonarrEpisodeId"), title + " " + label, l) } }
                            list.addView(row)
                        }
                        if (eps.isEmpty()) list.addView(a.tv("Aucun épisode.", 13f, Pal.MUTED))
                    }
                } catch (e: Exception) { a.runOnUiThread { list.addView(a.tv("Erreur : " + e.message, 13f, Pal.RED)) } }
            }
        }

        fun render() {
            list.removeAllViews()
            val q = search.text.toString().trim().lowercase()
            val src = if (movies) films else series
            for ((id, title) in src.filter { q.isEmpty() || it.second.lowercase().contains(q) }.take(80)) {
                val row = a.tv(title, 15f, Pal.FG)
                a.asCard(row)
                row.setOnClickListener {
                    if (movies) chooseLang { l -> Target(true, id, 0, title, l) } else showEpisodes(id, title)
                }
                list.addView(row)
            }
            if (list.childCount == 0) list.addView(a.tv("Rien à afficher.", 13f, Pal.MUTED))
        }

        val bS = a.btn2("Séries", Pal.BLUE, 40) { movies = false; render() }
        val bF = a.btn2("Films", Pal.BLUE, 40) { movies = true; render() }
        modes.addView(bS, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.rightMargin = a.dp(4) })
        modes.addView(bF, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.leftMargin = a.dp(4) })
        body.addView(a.tv("Choisis un épisode ou un film, puis le fichier .srt enregistré sur ton téléphone. ⚠ = sous-titre manquant.", 13f, Pal.MUTED))
        body.addView(modes); body.addView(search); body.addView(list)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { render() }
            override fun beforeTextChanged(s: CharSequence?, st2: Int, c: Int, af: Int) {}
            override fun onTextChanged(s: CharSequence?, st2: Int, b: Int, c: Int) {}
        })
        dlg = a.bigDialog("Importer des sous-titres", body)
        thread {
            try {
                val rs = get(st, "/api/series?start=0&length=-1")
                if (!rs.ok) throw Exception("Bazarr : HTTP " + rs.code)
                val ds = JSONObject(rs.body).optJSONArray("data") ?: JSONArray()
                series = (0 until ds.length()).map { ds.getJSONObject(it) }.map { it.optInt("sonarrSeriesId") to it.str("title") }.sortedBy { it.second.lowercase() }
                val rm = get(st, "/api/movies?start=0&length=-1")
                if (rm.ok) {
                    val dm = JSONObject(rm.body).optJSONArray("data") ?: JSONArray()
                    films = (0 until dm.length()).map { dm.getJSONObject(it) }.map { it.optInt("radarrId") to it.str("title") }.sortedBy { it.second.lowercase() }
                }
                a.runOnUiThread { render() }
            } catch (e: Exception) { a.runOnUiThread { list.addView(a.tv("Erreur : " + e.message, 13f, Pal.RED)) } }
        }
    }

    fun onResult(a: Activity, st: Settings, req: Int, res: Int, data: Intent?) {
        if (req != REQ) return
        val t = target ?: return
        target = null
        val uri = data?.data
        if (res != Activity.RESULT_OK || uri == null) return
        thread {
            val msg = try {
                val name = a.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "sous-titres.srt"
                val bytes = a.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw Exception("fichier illisible")
                if (bytes.size > 5_000_000) throw Exception("fichier trop gros pour des sous-titres")
                val code = upload(st, t, name, bytes)
                if (code in 200..299) "Sous-titres envoyés : " + t.label else "Bazarr a refusé le fichier (HTTP $code)"
            } catch (e: Exception) { "Échec : " + (e.message ?: "erreur") }
            a.runOnUiThread { Toast.makeText(a, msg, Toast.LENGTH_LONG).show() }
        }
    }

    // POST multipart : /api/episodes/subtitles ou /api/movies/subtitles
    private fun upload(st: Settings, t: Target, name: String, bytes: ByteArray): Int {
        val url = if (t.movie) st.base(6767) + "/api/movies/subtitles?radarrid=" + t.id
        else st.base(6767) + "/api/episodes/subtitles?seriesid=" + t.id + "&episodeid=" + t.epId
        val b = "----wol" + System.currentTimeMillis()
        val out = ByteArrayOutputStream()
        fun part(n: String, v: String) { out.write(("--$b\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$v\r\n").toByteArray()) }
        part("language", t.lang); part("forced", "false"); part("hi", "false")
        out.write(("--$b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name.replace("\"", "") + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").toByteArray())
        out.write(bytes)
        out.write(("\r\n--$b--\r\n").toByteArray())
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = 5000; c.readTimeout = 60000
            c.setRequestProperty("X-API-KEY", st.get("kBazarr").trim())
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
            c.outputStream.use { it.write(out.toByteArray()) }
            return c.responseCode
        } finally { c.disconnect() }
    }
}
