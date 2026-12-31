package com.example.wolremote

import android.app.Activity
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

// Musique : recherche / téléchargement via Lidarr (comme Radarr et Sonarr), et import d'une playlist Spotify.
object Music {
    private const val PORT = 8686

    private fun key(st: Settings) = st.get("kLidarr").trim()

    fun ready(a: Activity, st: Settings): Boolean {
        if (key(st).isEmpty()) {
            Toast.makeText(a, "Ajoute d'abord la clé API de Lidarr dans Réglages", Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    private fun get(st: Settings, path: String, t: Int = 20000): Resp = Net.call("GET", st.base(PORT) + "/api/v1" + path, key(st), timeout = t)
    private fun send(st: Settings, m: String, path: String, j: JSONObject, t: Int = 30000): Resp = Net.call(m, st.base(PORT) + "/api/v1" + path, key(st), j.toString(), t)

    private class Prof(val quality: Int, val meta: Int, val root: String)

    private fun profiles(st: Settings): Prof {
        val q = get(st, "/qualityprofile"); if (!q.ok) throw Exception("Lidarr : profils de qualité illisibles (" + q.code + ")")
        val m = get(st, "/metadataprofile"); if (!m.ok) throw Exception("Lidarr : profils de métadonnées illisibles (" + m.code + ")")
        val r = get(st, "/rootfolder"); if (!r.ok) throw Exception("Lidarr : dossiers racine illisibles (" + r.code + ")")
        val qa = JSONArray(q.body); val ma = JSONArray(m.body); val ra = JSONArray(r.body)
        if (qa.length() == 0 || ma.length() == 0) throw Exception("Lidarr n'a aucun profil de qualité ou de métadonnées")
        if (ra.length() == 0) throw Exception("Lidarr n'a pas de dossier racine : ajoute /music dans Lidarr (Réglages, Media Management)")
        fun pick(arr: JSONArray, vararg names: String): Int {
            for (n in names) for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); if (o.str("name").equals(n, true)) return o.optInt("id") }
            return arr.getJSONObject(0).optInt("id")
        }
        return Prof(pick(qa, "Any", "Standard"), pick(ma, "Standard"), ra.getJSONObject(0).str("path"))
    }

    // Ajoute (ou relance) la recherche d'un album. Renvoie un message court.
    private fun addAlbum(st: Settings, look: JSONObject, p: Prof): String {
        val fid = look.str("foreignAlbumId")
        val ex = get(st, "/album?foreignAlbumId=" + Net.enc(fid))
        if (ex.ok) {
            val arr = JSONArray(ex.body)
            if (arr.length() > 0) {
                val id = arr.getJSONObject(0).optInt("id")
                send(st, "PUT", "/album/monitor", JSONObject().put("albumIds", JSONArray().put(id)).put("monitored", true))
                val c = send(st, "POST", "/command", JSONObject().put("name", "AlbumSearch").put("albumIds", JSONArray().put(id)))
                return if (c.ok) "Déjà dans Lidarr : recherche relancée" else "Recherche refusée (" + c.code + ")"
            }
        }
        val body = JSONObject(look.toString())
        body.remove("id")
        body.put("monitored", true)
        body.put("addOptions", JSONObject().put("addType", "automatic").put("searchForNewAlbum", true))
        val art = body.optJSONObject("artist") ?: JSONObject()
        art.put("qualityProfileId", p.quality)
        art.put("metadataProfileId", p.meta)
        art.put("rootFolderPath", p.root)
        art.put("monitored", true)
        art.put("addOptions", JSONObject().put("monitor", "none").put("searchForMissingAlbums", false))
        body.put("artist", art)
        val r = send(st, "POST", "/album", body)
        return if (r.ok) "Ajouté, recherche en cours" else "Refusé (" + r.code + ") : " + r.body.take(160)
    }

    private fun addArtist(st: Settings, look: JSONObject, p: Prof): String {
        val fid = look.str("foreignArtistId")
        val ex = get(st, "/artist?foreignArtistId=" + Net.enc(fid))
        if (ex.ok && JSONArray(ex.body).length() > 0) return "Déjà dans Lidarr"
        val body = JSONObject(look.toString())
        body.remove("id")
        body.put("qualityProfileId", p.quality)
        body.put("metadataProfileId", p.meta)
        body.put("rootFolderPath", p.root)
        body.put("monitored", true)
        body.put("addOptions", JSONObject().put("monitor", "all").put("searchForMissingAlbums", true))
        val r = send(st, "POST", "/artist", body)
        return if (r.ok) "Discographie ajoutée, recherche en cours" else "Refusé (" + r.code + ") : " + r.body.take(160)
    }

    // ---------- Recherche d'albums / d'artistes ----------
    fun search(a: Activity, st: Settings) {
        if (!ready(a, st)) return
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        var mode = 0   // 0 albums, 1 artistes, 2 titres
        val modes = FlowRow(a, a.dp(8), a.dp(8))
        val q = a.field("Artiste ou album", "")
        q.imeOptions = EditorInfo.IME_ACTION_SEARCH
        q.setSingleLine(true)
        val q2 = a.field("Titre de la chanson", "")
        q2.setSingleLine(true)
        q2.visibility = android.view.View.GONE
        val info = a.tv("", 13f, Pal.MUTED); info.setPadding(0, a.dp(8), 0, 0)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        var gen = 0

        fun chip(label: String, on: Boolean, f: () -> Unit) = a.tv(label, 13f, if (on) Pal.FG else Pal.MUTED).also {
            it.setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7)); it.background = a.rounded(if (on) Pal.BLUE else Pal.CARD2, 16, Pal.BORDER); it.setOnClickListener { f() }
        }

        fun status(row: LinearLayout, tv: TextView, f: () -> String) {
            tv.text = "…"
            thread {
                val m = try { f() } catch (e: Exception) { "Erreur : " + (e.message ?: "inconnue") }
                a.runOnUiThread { tv.text = m }
            }
        }

        fun lookup() {
            val t = q.text.toString().trim()
            if (mode == 2) {
                val tt = q2.text.toString().trim()
                if (t.isEmpty() && tt.isEmpty()) return
                a.hideKeyboard()
                trackSearch(a, st, t, tt, list, info, ++gen) { gen }
                return
            }
            if (t.length < 2) return
            a.hideKeyboard()
            val my = ++gen
            list.removeAllViews(); info.text = "Recherche…"
            thread {
                try {
                    val artists = mode == 1
                    val r = get(st, (if (artists) "/artist/lookup?term=" else "/album/lookup?term=") + Net.enc(t), 30000)
                    if (!r.ok) throw Exception("Lidarr : erreur " + r.code + (if (r.code == 401) " (clé API refusée)" else ""))
                    val arr = JSONArray(r.body)
                    a.runOnUiThread {
                        if (my != gen) return@runOnUiThread
                        info.text = if (arr.length() == 0) "Aucun résultat." else ""
                        val artists = mode == 1
                        for (i in 0 until minOf(arr.length(), 25)) {
                            val o = arr.getJSONObject(i)
                            val c = a.card()
                            val title = if (artists) o.str("artistName") else o.str("title")
                            val tt = a.tv(title, 15f, Pal.FG); tt.typeface = android.graphics.Typeface.DEFAULT_BOLD
                            c.addView(tt)
                            val sub = if (artists) o.str("disambiguation").ifEmpty { o.str("artistType") }
                            else o.optJSONObject("artist")?.str("artistName").orEmpty() + (o.str("releaseDate").take(4).let { if (it.isNotEmpty()) " · $it" else "" }) + (o.str("albumType").let { if (it.isNotEmpty()) " · $it" else "" })
                            if (sub.isNotEmpty()) c.addView(a.tv(sub, 13f, Pal.MUTED))
                            val res = a.tv("", 13f, Pal.GREEN)
                            val btn = a.btn2(if (artists) "Télécharger toute la discographie" else "Télécharger cet album", Pal.FG, 44) {
                                a.dialogBuilder().setMessage((if (artists) "Ajouter tous les albums de « $title » et lancer leur recherche ?" else "Ajouter « $title » et lancer la recherche ?"))
                                    .setPositiveButton("Télécharger") { _, _ ->
                                        status(c, res) { val p = profiles(st); if (artists) addArtist(st, o, p) else addAlbum(st, o, p) }
                                    }.setNegativeButton("Annuler", null).show()
                            }
                            c.addView(btn)
                            if (!artists) c.addView(a.btn2("Un seul titre de cet album", Pal.FG, 44) {
                                tracksOf(a, st, o.str("foreignAlbumId"), o.optJSONObject("artist")?.str("artistName").orEmpty(), title)
                            })
                            c.addView(res)
                            list.addView(c)
                        }
                    }
                } catch (e: Exception) {
                    a.runOnUiThread { if (my == gen) info.text = "Erreur : " + (e.message ?: "Lidarr injoignable (PC éteint ?)") }
                }
            }
        }
        fun modeBar() {
            modes.removeAllViews()
            fun set(m: Int) {
                mode = m
                q.hint = if (m == 2) "Artiste (facultatif)" else "Artiste ou album"
                q2.visibility = if (m == 2) android.view.View.VISIBLE else android.view.View.GONE
                modeBar()
                if (m != 2) lookup()
            }
            modes.addView(chip("Albums", mode == 0) { set(0) })
            modes.addView(chip("Artistes", mode == 1) { set(1) })
            modes.addView(chip("Titres", mode == 2) { set(2) })
        }
        modeBar()
        q.setOnEditorActionListener { _, _, _ -> lookup(); true }
        body.addView(a.tv("Albums et artistes : cherchés par Lidarr puis envoyés dans qBittorrent, rangés dans D:\\Musique. Titres : recherche directe sur les indexeurs, avec possibilité de ne garder qu'un seul fichier.", 13f, Pal.MUTED))
        body.addView(modes); body.addView(q); body.addView(q2)
        body.addView(a.btn2("Chercher", Pal.FG, 44) { lookup() })
        body.addView(info); body.addView(list)
        a.bigDialog("Chercher de la musique", body)
    }

    // ---------- Un seul titre ----------
    private val audioExt = Regex("\\.(mp3|flac|m4a|ogg|opus|wav|aac|wma|alac|ape|aiff)$", RegexOption.IGNORE_CASE)

    private fun norm(s: String): String = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

    // Liste des titres d'un album (MusicBrainz) ; un clic lance la recherche de ce titre.
    private fun tracksOf(a: Activity, st: Settings, rg: String, artist: String, album: String) {
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val info = a.tv("Chargement des titres…", 13f, Pal.MUTED)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        body.addView(info); body.addView(list)
        a.bigDialog(album, body)
        thread {
            try {
                var r: Resp? = null
                for (k in 0 until 2) {
                    r = Net.call("GET", "https://musicbrainz.org/ws/2/release?fmt=json&limit=1&status=official&inc=recordings&release-group=" + Net.enc(rg), timeout = 20000,
                        headers = mapOf("User-Agent" to "MonPC/3.82 (https://github.com/Nagarack/wol)"))
                    if (r.ok) break
                    Thread.sleep(2500)
                }
                if (r == null || !r.ok) throw Exception("MusicBrainz : erreur " + (r?.code ?: 0))
                val rel = JSONObject(r.body).optJSONArray("releases")?.optJSONObject(0) ?: throw Exception("Liste des titres introuvable pour cet album")
                val media = rel.optJSONArray("media") ?: JSONArray()
                val titles = ArrayList<String>()
                for (i in 0 until media.length()) {
                    val tr = media.getJSONObject(i).optJSONArray("tracks") ?: continue
                    for (j in 0 until tr.length()) titles.add(tr.getJSONObject(j).str("title"))
                }
                a.runOnUiThread {
                    info.text = if (titles.isEmpty()) "Aucun titre trouvé." else "Choisis le titre à télécharger :"
                    for ((i, t) in titles.withIndex()) {
                        val row = a.tv((i + 1).toString() + ". " + t, 15f, Pal.FG)
                        a.asCard(row)
                        row.setOnClickListener { trackDialog(a, st, artist, album, t) }
                        list.addView(row)
                    }
                }
            } catch (e: Exception) { a.runOnUiThread { info.text = "Erreur : " + (e.message ?: "inconnue") } }
        }
    }

    // Résultats de la recherche pour un titre précis (artiste + album ou titre), avec choix « ce titre seulement ».
    private fun trackDialog(a: Activity, st: Settings, artist: String, album: String, track: String) {
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val info = a.tv("", 13f, Pal.MUTED)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        body.addView(info); body.addView(list)
        a.bigDialog(track, body)
        trackSearch(a, st, artist, track, list, info, 1, album) { 1 }
    }

    private fun trackSearch(a: Activity, st: Settings, artist: String, track: String, list: LinearLayout, info: TextView, my: Int, album: String = "", cur: () -> Int) {
        val pk = st.get("kProwlarr").trim()
        if (pk.isEmpty()) { info.text = "Ajoute la clé API de Prowlarr dans Réglages."; return }
        list.removeAllViews(); info.text = "Recherche sur les indexeurs…"
        thread {
            try {
                val terms = ArrayList<String>()
                if (album.isNotEmpty()) terms.add((artist + " " + album).trim())
                terms.add((artist + " " + track).trim())
                val rows = findReleases(st, terms, artist, track, album)
                a.runOnUiThread {
                    if (cur() != my) return@runOnUiThread
                    info.text = if (rows.isEmpty()) "Aucun résultat avec des sources. Essaie un autre orthographe ou ajoute des indexeurs dans Prowlarr." else
                        "Un fichier seul est rare : choisis une sortie, puis « Seulement ce titre » pour ne télécharger que lui (les autres fichiers sont ignorés)."
                    for (o in rows.take(30)) {
                        val c = a.card()
                        val tt = a.tv(o.str("title"), 14f, Pal.FG); tt.maxLines = 3; tt.ellipsize = android.text.TextUtils.TruncateAt.END
                        c.addView(tt)
                        val fl = FlowRow(a, a.dp(6), a.dp(6))
                        fl.addView(a.badge(o.optInt("seeders", 0).toString() + " sources", Pal.GREEN))
                        fl.addView(a.badge(String.format(java.util.Locale.FRANCE, "%.0f Mo", o.optDouble("size", 0.0) / 1048576.0), Pal.MUTED))
                        fl.addView(a.badge(o.str("indexer"), Pal.PURPLE))
                        c.addView(fl)
                        val res = a.tv("", 13f, Pal.GREEN)
                        if (track.isNotEmpty()) c.addView(a.btn2("Seulement ce titre", Pal.FG, 44) { sendRelease(a, st, o, track, res) })
                        c.addView(a.btn2("Tout télécharger", Pal.FG, 44) { sendRelease(a, st, o, "", res) })
                        c.addView(res)
                        list.addView(c)
                    }
                }
            } catch (e: Exception) { a.runOnUiThread { if (cur() == my) info.text = "Erreur : " + (e.message ?: "Prowlarr injoignable") } }
        }
    }

    // Envoie la sortie à qBittorrent via Prowlarr ; si `only` n'est pas vide, ne garde que le fichier de ce titre.
    private fun sendRelease(a: Activity, st: Settings, o: JSONObject, only: String, res: TextView) {
        res.text = "Envoi…"
        thread {
            val m = try { grab(st, o, if (only.isEmpty()) emptyList() else listOf(only)) { x -> a.runOnUiThread { res.text = x } }.second } catch (e: Exception) { "Erreur : " + (e.message ?: "inconnue") }
            a.runOnUiThread { res.text = m }
        }
    }

    // Envoie une sortie à qBittorrent via Prowlarr ; si `only` n'est pas vide, ne garde que les fichiers de ces titres.
    // Renvoie (code, message, nombre de titres gardés) : code = "ok", "notfound" (aucun titre dans le torrent, torrent retiré) ou "fail".
    private fun grab(st: Settings, o: JSONObject, only: List<String>, say: (String) -> Unit): Triple<String, String, Int> {
        val qb = QbClient(st)
        val before = HashSet<String>()
        if (only.isNotEmpty()) { val b = qb.torrents(); for (i in 0 until b.data.length()) before.add(b.data.getJSONObject(i).str("hash").lowercase()) }
        val body = JSONObject().put("guid", o.str("guid")).put("indexerId", o.optInt("indexerId")).toString()
        val r = Net.call("POST", st.base(9696) + "/api/v1/search", st.get("kProwlarr").trim(), body, 40000)
        if (!r.ok) return Triple("fail", "Échec Prowlarr (" + r.code + ") : " + r.body.take(120), 0)
        if (only.isEmpty()) return Triple("ok", "Envoyé à qBittorrent.", 0)
        say("Envoyé. Récupération de la liste des fichiers…")
        // On retrouve le torrent par son nom (plusieurs envois peuvent se croiser) ; à défaut, le premier nouveau torrent.
        val rn = norm(o.str("title")).take(30)
        var h = ""
        for (k in 0 until 40) {
            Thread.sleep(1000)
            val t = qb.torrents()
            var fresh = ""
            for (i in 0 until t.data.length()) {
                val x = t.data.getJSONObject(i)
                val nm = norm(x.str("name"))
                if (rn.isNotEmpty() && (nm.startsWith(rn) || rn.startsWith(nm.take(30)) && nm.length > 8)) { h = x.str("hash"); break }
                if (x.str("hash").lowercase() !in before && fresh.isEmpty()) fresh = x.str("hash")
            }
            if (h.isEmpty() && k >= 20 && fresh.isNotEmpty()) h = fresh
            if (h.isNotEmpty()) break
        }
        if (h.isEmpty()) return Triple("fail", "Envoyé, mais je ne retrouve pas le torrent dans qBittorrent : sélection impossible.", 0)
        var files = JSONArray()
        for (k in 0 until 80) {
            files = qb.files(h)
            if (files.length() > 0) break
            Thread.sleep(1500)
        }
        if (files.length() == 0) return Triple("fail", "Les fichiers ne sont pas encore connus (aucune source ?). Le torrent reste entier dans qBittorrent.", 0)
        val tns = only.map { norm(it) }.filter { it.isNotEmpty() }
        var kept = 0
        val others = ArrayList<Int>()
        val got = HashSet<String>()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val name = f.str("name")
            val idx = f.optInt("index", i)
            val base = norm(name.substringAfterLast('/').substringBeforeLast('.'))
            val hit = if (audioExt.containsMatchIn(name)) tns.firstOrNull { it !in got && (base == it || base.contains(it)) } else null
            if (hit != null) { got.add(hit); kept++ } else others.add(idx)
        }
        if (kept == 0) {
            qb.delete(h, true)
            return Triple("notfound", "Ce titre n'est pas dans ce torrent : il a été retiré de qBittorrent. Essaie une autre sortie.", 0)
        }
        qb.filePrio(h, others, 0)
        val saved = if (st.get("musicQb") == "1") qb.setLocation(h, "/music/Titres") else false
        return Triple("ok", "Téléchargement de " + kept + " titre(s)" + (if (saved) ", dans D:\\Musique\\Titres." else ". (Pour le ranger dans D:\\Musique, relance « Installer la musique » dans Maintenance.)"), kept)
    }

    // Cherche des sorties pour un titre (ou un album) sur Prowlarr, classées par pertinence.
    private fun findReleases(st: Settings, terms: List<String>, artist: String, track: String, album: String): List<JSONObject> {
        val pk = st.get("kProwlarr").trim()
        val seen = HashSet<String>()
        val rows = ArrayList<JSONObject>()
        for (t in terms) {
            val r = Net.call("GET", st.base(9696) + "/api/v1/search?type=search&limit=100&categories=3000&query=" + Net.enc(t), pk, timeout = 90000)
            if (!r.ok) throw Exception("Prowlarr : erreur " + r.code)
            val arr = JSONArray(r.body)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (seen.add(o.str("guid")) && o.optInt("seeders", 0) > 0) rows.add(o)
            }
        }
        val tn = norm(track); val an = norm(artist); val bn = norm(album)
        fun score(o: JSONObject): Int {
            val n = norm(o.str("title"))
            val gb = o.optDouble("size", 0.0) / 1073741824.0
            return (if (tn.isNotEmpty() && n.contains(tn)) 2000 else 0) + (if (bn.isNotEmpty() && n.contains(bn)) 1500 else 0) + (if (an.isNotEmpty() && n.contains(an)) 1000 else 0) +
                minOf(o.optInt("seeders", 0), 99) - (if (gb > 2.0) 800 else 0)
        }
        return rows.sortedByDescending { score(it) }
    }

    // Playlist -> un fichier par titre : un envoi par album (tous ses titres d'un coup), 3 recherches en parallèle.
    private fun oneByOne(st: Settings, items: List<Triple<String, String, String>>, say: (String) -> Unit, stop: () -> Boolean): String {
        val groups = LinkedHashMap<String, MutableList<Triple<String, String, String>>>()
        for (it in items) groups.getOrPut(if (it.second.isNotEmpty()) norm(it.first) + "|" + norm(it.second) else norm(it.first) + "|#" + norm(it.third)) { ArrayList() }.add(it)
        val list = groups.values.toList()
        val okN = java.util.concurrent.atomic.AtomicInteger(); val missN = java.util.concurrent.atomic.AtomicInteger(); val doneN = java.util.concurrent.atomic.AtomicInteger()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        val fs = list.map { g -> pool.submit {
            val artist = g[0].first; val album = g[0].second
            val titles = g.map { it.third }
            if (!stop()) try {
                val terms = ArrayList<String>()
                if (album.isNotEmpty()) terms.add("$artist $album")
                terms.add("$artist " + titles[0])
                val cands = findReleases(st, terms, artist, titles[0], album).take(3)
                var matched = 0
                for (c in cands) {
                    if (stop()) break
                    val r = grab(st, c, titles) { }
                    if (r.first == "ok") { matched = r.third; break }
                    if (r.first == "fail") break
                }
                okN.addAndGet(matched); missN.addAndGet(titles.size - matched)
            } catch (e: Exception) { missN.addAndGet(titles.size) }
            say("Titres : " + doneN.incrementAndGet() + " / " + list.size + " albums traités (" + okN.get() + " titres en téléchargement)")
        } }
        fs.forEach { try { it.get() } catch (e: Exception) { } }
        pool.shutdown()
        return "Terminé : " + okN.get() + " titre(s) en cours de téléchargement" + (if (missN.get() > 0) ", " + missN.get() + " introuvable(s) (essaie-les à la main dans l'onglet Titres)" else "") + "."
    }

    // ---------- Playlist Spotify ----------
    private class Track(val title: String, val artist: String)
    private class Alb(val rg: String, val title: String, val artist: String, val track: String = "") { var n = 1; val titles = ArrayList<String>().also { if (track.isNotEmpty()) it.add(track) } }

    private fun playlistId(s: String): String? {
        val m = Regex("playlist[/:]([A-Za-z0-9]{10,30})").find(s.trim()) ?: return null
        return m.groupValues[1]
    }

    private fun findTracks(o: Any?): JSONArray? {
        when (o) {
            is JSONObject -> {
                val t = o.optJSONArray("trackList")
                if (t != null) return t
                val it = o.keys()
                while (it.hasNext()) { val r = findTracks(o.opt(it.next())); if (r != null) return r }
            }
            is JSONArray -> for (i in 0 until o.length()) { val r = findTracks(o.opt(i)); if (r != null) return r }
        }
        return null
    }

    private fun spotifyTracks(id: String): List<Track> {
        val r = Net.call("GET", "https://open.spotify.com/embed/playlist/$id", timeout = 25000,
            headers = mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36", "Accept-Language" to "fr-FR,fr;q=0.9"))
        if (!r.ok) throw Exception("Spotify : erreur " + r.code + " (playlist privée ou lien invalide ?)")
        val a0 = r.body.indexOf("id=\"__NEXT_DATA__\"")
        val a1 = if (a0 >= 0) r.body.indexOf('>', a0) else -1
        val a2 = if (a1 >= 0) r.body.indexOf("</script>", a1) else -1
        if (a2 < 0) throw Exception("Spotify : page illisible (le format a peut-être changé)")
        val arr = findTracks(JSONObject(r.body.substring(a1 + 1, a2))) ?: throw Exception("Spotify : aucune liste de titres trouvée (playlist privée ?)")
        val out = ArrayList<Track>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.str("title").trim(); val ar = o.str("subtitle").replace('\u00a0', ' ').split(",")[0].trim()
            if (t.isNotEmpty()) out.add(Track(t, ar))
        }
        return out
    }

    // Titre + artiste -> album (groupe de sorties MusicBrainz), en préférant l'album studio officiel.
    private fun cleanTitle(t: String): String = t.replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "").replace(Regex("\\s+-\\s+.*$"), "").trim().ifEmpty { t }

    // Titre + artiste -> album, via iTunes (rapide, sans clé) : on évite compilations et singles, on prend la sortie la plus ancienne.
    private fun itunesAlbum(t: Track): Alb? {
        val title = cleanTitle(t.title)
        val term = (t.artist + " " + title).trim()
        var r: Resp? = null
        for (k in 0 until 3) {
            r = Net.call("GET", "https://itunes.apple.com/search?media=music&entity=song&limit=15&term=" + Net.enc(term), timeout = 15000)
            if (r.ok) break
            Thread.sleep(1500L)
        }
        if (r == null || !r.ok) return null
        val arr = JSONObject(r.body).optJSONArray("results") ?: return null
        val an = norm(t.artist); val tn = norm(title)
        var best: Alb? = null; var bestKey = Int.MAX_VALUE; var bestDate = "9999"
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val name = norm(o.str("trackName"))
            if (!(name == tn || name.startsWith(tn) || tn.startsWith(name))) continue
            val art = norm(o.str("artistName"))
            if (an.isNotEmpty() && !art.contains(an) && !an.contains(art)) continue
            val coll = o.str("collectionName")
            val cn = coll.lowercase()
            var key = 0
            if (norm(o.str("collectionArtistName")).contains("various")) key += 5
            if (cn.contains("- single") || cn.contains("- ep") || cn.endsWith(" ep")) key += 2
            if (cn.contains("hits") || cn.contains("best of") || cn.contains("greatest") || cn.contains("now that") || cn.contains("this is ") || cn.contains("mtv")) key += 5
            val date = o.str("releaseDate").take(10).ifEmpty { "9999" }
            if (key < bestKey || (key == bestKey && date < bestDate)) {
                bestKey = key; bestDate = date
                best = Alb("", coll.replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "").replace(Regex("\\s+-\\s+(Single|EP)$", RegexOption.IGNORE_CASE), "").trim(), t.artist, title)
            }
        }
        return best
    }

    // Résout tous les titres en parallèle (4 à la fois). Renvoie les albums (clé artiste|album) et les titres sans album.
    private fun resolveAll(tr: List<Track>, say: (String) -> Unit, stop: () -> Boolean): Pair<LinkedHashMap<String, Alb>, List<Track>> {
        val uniq = ArrayList<Track>(); val seen = HashSet<String>()
        for (t in tr) if (seen.add((t.artist + "|" + t.title).lowercase())) uniq.add(t)
        val res = arrayOfNulls<Alb>(uniq.size)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val done = java.util.concurrent.atomic.AtomicInteger()
        val fs = uniq.mapIndexed { i, t -> pool.submit {
            if (!stop()) res[i] = try { itunesAlbum(t) } catch (e: Exception) { null }
            say("Recherche des albums… " + done.incrementAndGet() + " / " + uniq.size)
        } }
        fs.forEach { try { it.get() } catch (e: Exception) { } }
        pool.shutdown()
        val albums = LinkedHashMap<String, Alb>(); val missed = ArrayList<Track>()
        for ((i, t) in uniq.withIndex()) {
            val al = res[i]
            if (al == null) { missed.add(t); continue }
            val k = norm(al.artist) + "|" + norm(al.title)
            val ex = albums[k]
            if (ex != null) { ex.n++; ex.titles.addAll(al.titles) } else albums[k] = al
        }
        return Pair(albums, missed)
    }

    // Retrouve l'album dans Lidarr (par identifiant MusicBrainz s'il est connu, sinon par nom).
    private fun lookupAlbum(st: Settings, al: Alb): JSONObject? {
        val term = if (al.rg.isNotEmpty()) "lidarr:" + al.rg else al.artist + " " + al.title
        val lr = get(st, "/album/lookup?term=" + Net.enc(term), 30000)
        if (!lr.ok) return null
        val arr = JSONArray(lr.body)
        if (al.rg.isNotEmpty()) return if (arr.length() > 0) arr.getJSONObject(0) else null
        val an = norm(al.artist); val tn = norm(al.title)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val art = norm(o.optJSONObject("artist")?.str("artistName").orEmpty())
            val tt = norm(o.str("title"))
            if ((art.contains(an) || an.contains(art)) && (tt == tn || tt.contains(tn) || tn.contains(tt))) return o
        }
        return null
    }

    private fun mbAlbum(t: Track): Alb? {
        val clean = { s: String -> s.replace("\"", " ").replace("\\", " ") }
        // « Titanium (feat. Sia) » -> « Titanium » ; « Satisfaction - Uk Radio Edit » -> « Satisfaction »
        val title = t.title.replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "").replace(Regex("\\s+-\\s+.*$"), "").trim().ifEmpty { t.title }
        val q = "recording:\"" + clean(title) + "\"" + (if (t.artist.isNotEmpty()) " AND artist:\"" + clean(t.artist) + "\"" else "")
        var r: Resp? = null
        for (k in 0 until 5) {
            r = Net.call("GET", "https://musicbrainz.org/ws/2/recording/?fmt=json&limit=6&query=" + Net.enc(q), timeout = 20000,
                headers = mapOf("User-Agent" to "MonPC/3.82 (https://github.com/Nagarack/wol)"))
            if (r.ok) break
            Thread.sleep(3000L + k * 2000L)   // 503 = trop de requêtes : on patiente puis on réessaie
        }
        if (r == null || !r.ok) return null
        val recs = JSONObject(r.body).optJSONArray("recordings") ?: return null
        var best: Alb? = null; var bestKey = Int.MAX_VALUE; var bestDate = "9999"
        val an = norm(t.artist)
        for (i in 0 until recs.length()) {
            val rec = recs.getJSONObject(i)
            if (rec.optInt("score", 0) < 85) continue
            val rels = rec.optJSONArray("releases") ?: continue
            for (j in 0 until rels.length()) {
                val rel = rels.getJSONObject(j)
                val rg = rel.optJSONObject("release-group") ?: continue
                val prim = rg.str("primary-type")
                val sec = rg.optJSONArray("secondary-types")?.length() ?: 0
                val off = rel.str("status") == "Official"
                var rank = when {
                    prim == "Album" && sec == 0 && off -> 0
                    prim == "Album" && sec == 0 -> 1
                    prim == "EP" || prim == "Single" -> 2
                    prim == "Album" -> 3
                    else -> 4
                }
                // Compilations « Various Artists » ou d'un autre artiste : on les évite ; on préfère l'album de l'artiste, le plus ancien
                val ac = rel.optJSONArray("artist-credit")
                var names = ""
                if (ac != null) for (x in 0 until ac.length()) names += " " + ac.getJSONObject(x).str("name")
                val nn = norm(names)
                if (nn.contains("various") || rg.str("title").lowercase().let { it.contains("hits") || it.contains("best of") || it.contains("mtv") || it.contains("now that") || it.contains("this is ") }) rank += 5
                else if (ac != null && an.isNotEmpty() && !nn.contains(an) && !an.contains(nn.trim())) rank += 3
                val key = rank
                val date = rel.str("date").ifEmpty { "9999" }
                if (key < bestKey || (key == bestKey && date < bestDate)) { bestKey = key; bestDate = date; best = Alb(rg.str("id"), rg.str("title"), t.artist, title) }
            }
        }
        return best
    }

    // ---- Mode automatique : tout se déroule sans intervention (lancé depuis un service en arrière-plan) ----
    @Volatile var autoStop = false
    @Volatile var autoRunning = false
    @Volatile var autoText = ""

    private fun sourceTracks(st: Settings, url: String): List<Track> =
        if (url.startsWith("sp:")) Spotify.tracks(st, url.removePrefix("sp:").substringBefore("|")).map { Track(it.first, it.second) }
        else spotifyTracks(playlistId(url) ?: throw Exception("Lien Spotify non reconnu."))

    // Plusieurs playlists à la suite (une par ligne) : chacune est traitée en entier, puis la suivante.
    fun runPlaylist(st: Settings, urls: String, titlesOnly: Boolean, say: (String) -> Unit): String {
        autoStop = false
        val list = urls.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (list.size <= 1) return runOne(st, list.firstOrNull() ?: "", titlesOnly, say)
        val out = ArrayList<String>()
        for ((i, u) in list.withIndex()) {
            if (autoStop) { out.add("Arrêté avant les " + (list.size - i) + " dernière(s)."); break }
            val name = if (u.startsWith("sp:") && u.contains("|")) u.substringAfter("|") else "Playlist " + (i + 1)
            val pre = "(" + (i + 1) + "/" + list.size + ") " + name + " : "
            val r = try { runOne(st, u, titlesOnly) { x -> say(pre + x) } } catch (e: Exception) { "Erreur : " + (e.message ?: "inconnue") }
            out.add(name + " : " + r.removePrefix("Terminé : "))
        }
        return out.joinToString("\n")
    }

    private fun runOne(st: Settings, url: String, titlesOnly: Boolean, say: (String) -> Unit): String {
        say("Lecture de la playlist…")
        val tr = try { sourceTracks(st, url) } catch (e: Exception) { return "Erreur : " + (e.message ?: "inconnue") }
        if (tr.isEmpty()) return "La playlist est vide ou illisible (est-elle publique ?)."
        say("Recherche des albums… 0 / " + tr.size)
        val (albums, missedList) = resolveAll(tr, say) { autoStop }
        if (autoStop) return "Arrêté."
        if (titlesOnly) {
            val items = ArrayList<Triple<String, String, String>>()
            for (al in albums.values) for (t in al.titles) items.add(Triple(al.artist, al.title, t))
            for (t in missedList) items.add(Triple(t.artist, "", t.title))
            return oneByOne(st, items, say) { autoStop }
        }
        val p = profiles(st)
        var ok = 0; var fail = 0; var done = 0
        for (al in albums.values) {
            if (autoStop) return "Arrêté."
            done++
            say("Ajout dans Lidarr… $done / " + albums.size)
            try {
                val lo = lookupAlbum(st, al)
                if (lo == null) fail++ else if (addAlbum(st, lo, p).startsWith("Refus")) fail++ else ok++
            } catch (e: Exception) { fail++ }
        }
        return "Terminé : $ok album(s) envoyés à Lidarr" + (if (fail + missedList.size > 0) ", " + (fail + missedList.size) + " introuvable(s)" else "") + "."
    }

    fun startAuto(a: Activity, st: Settings, url: String, titlesOnly: Boolean): Boolean {
        val lines = url.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines.any { !it.startsWith("sp:") && playlistId(it) == null }) { Toast.makeText(a, "Chaque ligne doit être un lien de playlist Spotify.", Toast.LENGTH_LONG).show(); return false }
        if (autoRunning) { Toast.makeText(a, "Une playlist est déjà en cours de traitement.", Toast.LENGTH_LONG).show(); return false }
        val i = android.content.Intent(a, MusicService::class.java).putExtra("url", url).putExtra("titles", titlesOnly)
        if (android.os.Build.VERSION.SDK_INT >= 26) a.startForegroundService(i) else a.startService(i)
        Toast.makeText(a, (if (lines.size > 1) lines.size.toString() + " playlists lancées, l'une après l'autre. " else "C'est lancé : ") + "tout se déroule en arrière-plan (notification en haut).", Toast.LENGTH_LONG).show()
        return true
    }

    // Compte Spotify lié : choisir une de mes playlists (ou les titres likés).
    fun spotifyAccount(a: Activity, st: Settings) {
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val info = a.tv("", 13f, Pal.MUTED); info.setPadding(0, a.dp(8), 0, 0)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        val d = a.bigDialog("Mes playlists Spotify", body)
        body.addView(info); body.addView(list)
        if (!Spotify.linked(st)) {
            info.text = "Compte non lié. Appuie sur « Lier mon compte Spotify » : Spotify s'ouvre, tu acceptes, et tu reviens ici."
            body.addView(a.btn("Lier mon compte Spotify", Pal.GREEN) { d.dismiss(); Spotify.login(a, st) })
            return
        }
        info.text = "Lecture de tes playlists…"
        thread {
            try {
                val pls = ArrayList<Spotify.Pl>()
                pls.add(Spotify.Pl("liked", "Titres likés", 0)); pls.addAll(Spotify.playlists(st))
                a.runOnUiThread {
                    info.text = "Coche une ou plusieurs playlists : elles seront téléchargées l'une après l'autre, en arrière-plan."
                    val boxes = ArrayList<Pair<android.widget.CheckBox, Spotify.Pl>>()
                    for (p in pls) {
                        val cb = android.widget.CheckBox(a); cb.text = p.name + (if (p.count > 0) "  (" + p.count + ")" else "")
                        cb.textSize = 15f; cb.setTextColor(Pal.FG)
                        boxes.add(Pair(cb, p)); list.addView(cb)
                    }
                    fun chosen(): String = boxes.filter { it.first.isChecked }.joinToString("\n") { "sp:" + it.second.id + "|" + it.second.name }
                    list.addView(a.btn("Seulement les titres des playlists cochées", Pal.GREEN) {
                        val c = chosen(); if (c.isEmpty()) Toast.makeText(a, "Coche au moins une playlist.", Toast.LENGTH_SHORT).show() else if (startAuto(a, st, c, true)) d.dismiss()
                    })
                    list.addView(a.btn2("Albums entiers des playlists cochées", Pal.FG, 46) {
                        val c = chosen(); if (c.isEmpty()) Toast.makeText(a, "Coche au moins une playlist.", Toast.LENGTH_SHORT).show() else if (startAuto(a, st, c, false)) d.dismiss()
                    })
                    list.addView(a.btn2("Délier mon compte", Pal.RED, 46) { Spotify.unlink(st); d.dismiss() })
                }
            } catch (e: Exception) { a.runOnUiThread { info.text = "Erreur : " + (e.message ?: "inconnue"); body.addView(a.btn("Relier mon compte", Pal.GREEN) { d.dismiss(); Spotify.login(a, st) }) } }
        }
    }

    fun playlist(a: Activity, st: Settings) {
        if (!ready(a, st)) return
        val body = LinearLayout(a); body.orientation = LinearLayout.VERTICAL
        val url = a.field("Lien(s) de playlist Spotify (un par ligne)", "")
        url.setSingleLine(false); url.minLines = 2; url.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_VARIATION_URI
        val info = a.tv("", 13f, Pal.MUTED); info.setPadding(0, a.dp(8), 0, 0)
        val list = LinearLayout(a); list.orientation = LinearLayout.VERTICAL
        var cancel = false
        var busy = false
        var d0: android.app.AlertDialog? = null

        fun ui(f: () -> Unit) { a.runOnUiThread { f() } }

        fun addAll(albums: List<Alb>) {
            list.removeAllViews()
            info.text = "Ajout dans Lidarr…"
            thread {
                var ok = 0; var fail = 0; var done = 0
                try {
                    val p = profiles(st)
                    for (al in albums) {
                        if (cancel) break
                        done++
                        try {
                            val lo = lookupAlbum(st, al)
                            if (lo == null) { fail++ } else {
                                val m = addAlbum(st, lo, p)
                                if (m.startsWith("Refus")) fail++ else ok++
                            }
                        } catch (e: Exception) { fail++ }
                        val d = done
                        ui { info.text = "Ajout dans Lidarr… $d / " + albums.size }
                    }
                    ui {
                        info.text = "Terminé : $ok album(s) envoyés à Lidarr" + (if (fail > 0) ", $fail introuvable(s) ou refusé(s)" else "") + ".\nIls apparaissent dans « En cours » dès que Lidarr les a trouvés."
                        busy = false
                    }
                } catch (e: Exception) { ui { info.text = "Erreur : " + (e.message ?: "inconnue"); busy = false } }
            }
        }

        fun confirm(albums: List<Alb>, tracks: Int, missedList: List<Track>) {
            val missed = missedList.size
            list.removeAllViews()
            info.text = "$tracks titres → " + albums.size + " album(s)" + (if (missed > 0) " ($missed titre(s) sans album trouvé)" else "") +
                ". Choisis : les albums entiers (Lidarr) ou seulement les titres de la playlist (un fichier par titre, plus lent)."
            for (al in albums.take(60)) list.addView(a.tv("• " + al.artist + " — " + al.title + (if (al.n > 1) "  (" + al.n + " titres)" else ""), 13f, Pal.FG))
            if (albums.size > 60) list.addView(a.tv("… et " + (albums.size - 60) + " autre(s)", 13f, Pal.MUTED))
            if (albums.isNotEmpty()) list.addView(a.btn(if (albums.size == 1) "Télécharger cet album" else "Télécharger les " + albums.size + " albums", Pal.GREEN) {
                a.dialogBuilder().setMessage("Envoyer " + albums.size + " album(s) à Lidarr ? Cela peut représenter plusieurs Go.")
                    .setPositiveButton("Envoyer") { _, _ -> busy = true; addAll(albums) }.setNegativeButton("Annuler", null).show()
            })
            val items = ArrayList<Triple<String, String, String>>()
            for (al in albums) for (t in al.titles) items.add(Triple(al.artist, al.title, t))
            for (t in missedList) items.add(Triple(t.artist, "", t.title))
            if (items.isNotEmpty()) list.addView(a.btn2("Seulement les " + items.size + " titres de la playlist", Pal.FG, 48) {
                a.dialogBuilder().setMessage("Chercher chaque titre et ne télécharger que son fichier ? Compte environ une à deux minutes par titre ; garde l'appli ouverte.")
                    .setPositiveButton("Lancer") { _, _ ->
                        busy = true
                        list.removeAllViews()
                        thread {
                            val m = try { oneByOne(st, items, { x -> ui { info.text = x } }, { cancel }) } catch (e: Exception) { "Erreur : " + (e.message ?: "inconnue") }
                            ui { info.text = m; busy = false }
                        }
                    }.setNegativeButton("Annuler", null).show()
            })
            busy = false
        }

        fun analyse() {
            if (busy) return
            val id = playlistId(url.text.toString().trim().lines().firstOrNull().orEmpty())
            if (id == null) { info.text = "Ce lien ne ressemble pas à une playlist Spotify (open.spotify.com/playlist/…)."; return }
            a.hideKeyboard()
            busy = true; list.removeAllViews(); info.text = "Lecture de la playlist…"
            thread {
                try {
                    val tr = spotifyTracks(id)
                    if (tr.isEmpty()) throw Exception("La playlist est vide ou illisible.")
                    val note = if (tr.size >= 100) " (Spotify ne montre que les 100 premiers titres)" else ""
                    val (albums, missedList) = resolveAll(tr, { x -> ui { info.text = x + note } }) { cancel }
                    if (cancel) return@thread
                    ui { confirm(albums.values.toList(), tr.size, missedList); if (note.isNotEmpty()) info.text = info.text.toString() + note }
                } catch (e: Exception) { ui { info.text = "Erreur : " + (e.message ?: "inconnue"); busy = false } }
            }
        }

        body.addView(a.tv("Colle un ou plusieurs liens de playlists Spotify publiques (un par ligne) : elles sont traitées l'une après l'autre. Le mode automatique fait tout seul, en arrière-plan : lecture de la playlist, recherche de chaque titre, téléchargement.", 13f, Pal.MUTED))
        body.addView(a.btn2(if (Spotify.linked(st)) "Mes playlists Spotify (compte lié)" else "Lier mon compte Spotify (playlists privées)", Pal.FG, 46) { d0?.dismiss(); spotifyAccount(a, st) })
        body.addView(url)
        body.addView(a.btn("Tout automatique : seulement les titres", Pal.GREEN) { if (startAuto(a, st, url.text.toString(), true)) d0?.dismiss() })
        body.addView(a.btn2("Tout automatique : albums entiers", Pal.FG, 46) { if (startAuto(a, st, url.text.toString(), false)) d0?.dismiss() })
        body.addView(a.btn2("Voir la liste avant de télécharger", Pal.FG, 46) { analyse() })
        if (autoRunning) body.addView(a.btn2("Une playlist est en cours : " + autoText + " (arrêter)", Pal.RED, 46) { autoStop = true; Toast.makeText(a, "Arrêt demandé.", Toast.LENGTH_SHORT).show() })
        body.addView(info); body.addView(list)
        val d = a.bigDialog("Playlist Spotify", body)
        d0 = d
        d.setOnDismissListener { cancel = true }
    }
}
