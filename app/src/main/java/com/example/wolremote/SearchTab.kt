package com.example.wolremote

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

class SearchTab(private val a: Activity, private val st: Settings) {
    val view = LinearLayout(a)
    private val dots = listOf(a.tv("● Prowlarr", 11f, Pal.MUTED), a.tv("● Radarr", 11f, Pal.MUTED), a.tv("● Sonarr", 11f, Pal.MUTED))
    private val status = a.tv("", 13f, Pal.MUTED)
    private val query: EditText = a.field("Film, série, animé…", "")
    private val chips = LinearLayout(a)
    private val wakeBtn = a.btn2("Réveiller le PC et chercher", Pal.FG, 46) { wakeAndSearch() }
    private val results = LinearLayout(a)
    private var all: List<Rel> = emptyList()
    private var filter = ""
    private var kind = st.get("sKind")        // "" = tout, "movie", "tv"
    private var lastQuery = ""
    private var searchId = 0
    private val cache = HashMap<String, Pair<Long, List<Rel>>>()   // résultats gardés 5 min (même recherche = instantané)
    private var fY = 0      // année dans le titre (0 = toutes)
    private var fP = 0      // publiés depuis N jours (0 = toujours)
    private val dups = HashMap<String, Int>() // guid -> nombre d'indexeurs proposant la même release
    // Bibliothèque (Radarr / Sonarr) pour repérer ce qu'on a déjà ; sélection multiple
    private var libMovies: List<Pair<String, Int>> = emptyList()   // titre normalisé, année
    private var libHas: Set<String> = emptySet()                    // titre normalisé + année des films déjà téléchargés
    private var libSeries: List<String> = emptyList()
    private var libAt = 0L
    private var libBusy = false
    private val selected = LinkedHashSet<String>()
    private val bar = LinearLayout(a)
    private val barText = a.tv("", 15f, Pal.FG)
    private var fQ = st.get("sQ")      // qualité : "", 4K, 1080p, 720p, SD
    private var fL = st.get("sL")      // langue : "", vf (VF + MULTI), vostfr
    private var fS = st.get("sS").toIntOrNull() ?: 0   // taille max en Go (0 = sans limite)
    private var fSort = st.get("sSort").ifEmpty { "seeders" }

    init {
        view.orientation = LinearLayout.VERTICAL

        val header = LinearLayout(a)
        header.orientation = LinearLayout.VERTICAL
        header.setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(4))

        val top = LinearLayout(a)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.addView(a.title("Recherche"), LinearLayout.LayoutParams(0, WRAP, 1f))
        for (d in dots) {
            d.setPadding(a.dp(8), 0, 0, 0)
            top.addView(d)
        }
        header.addView(top)

        val sr = LinearLayout(a)
        sr.orientation = LinearLayout.HORIZONTAL
        sr.gravity = Gravity.CENTER_VERTICAL
        query.imeOptions = EditorInfo.IME_ACTION_SEARCH
        query.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) { search(); true } else false
        }
        val qlp = LinearLayout.LayoutParams(0, WRAP, 1f)
        qlp.topMargin = 0
        sr.addView(query, qlp)
        val sb = a.btn("Chercher", Pal.BLUE, 48) { search() }
        val slp = LinearLayout.LayoutParams(WRAP, a.dp(48))
        slp.leftMargin = a.dp(8)
        sb.layoutParams = slp
        sr.addView(sb)
        header.addView(sr)

        // Une seule rangée : type de recherche + filtres
        val hs = HorizontalScrollView(a)
        hs.isHorizontalScrollBarEnabled = false
        chips.orientation = LinearLayout.HORIZONTAL
        chips.setPadding(0, a.dp(10), 0, 0)
        hs.addView(chips)
        header.addView(hs)

        // « Réveiller » n'apparaît que si le PC ne répond pas
        wakeBtn.visibility = View.GONE
        header.addView(wakeBtn)
        thread {
            if (!st.probe()) ui { wakeBtn.visibility = View.VISIBLE; setDots(listOf(false, null, null)) }
        }

        status.setPadding(a.dp(2), a.dp(8), 0, a.dp(4))
        header.addView(status)
        view.addView(header)

        val sc = ScrollView(a)
        sc.isVerticalScrollBarEnabled = false
        results.orientation = LinearLayout.VERTICAL
        results.setPadding(a.dp(16), 0, a.dp(16), a.dp(16))
        showHistory()
        sc.addView(results)
        view.addView(sc, LinearLayout.LayoutParams(MATCH, 0, 1f))

        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(Pal.CARD)
        bar.setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(8))
        bar.visibility = View.GONE
        bar.addView(barText, LinearLayout.LayoutParams(0, WRAP, 1f))
        val cancel = a.btn2("Annuler", Pal.FG, 44) { selected.clear(); updateBar(); render() }
        cancel.layoutParams = LinearLayout.LayoutParams(WRAP, a.dp(44))
        bar.addView(cancel)
        val send = a.btn("Envoyer", Pal.BLUE, 44) { sendBatch() }
        val slp2 = LinearLayout.LayoutParams(WRAP, a.dp(44))
        slp2.leftMargin = a.dp(8)
        send.layoutParams = slp2
        bar.addView(send)
        view.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    // ---------- Historique, dictée ----------
    private fun history(): List<String> = st.get("sHist").split("\n").filter { it.isNotBlank() }

    private fun addHistory(q: String) {
        val l = listOf(q) + history().filter { !it.equals(q, true) }
        st.put("sHist", l.take(8).joinToString("\n"))
    }

    private fun showHistory() {
        results.removeAllViews()
        val h = history()
        results.addView(a.tv("Saisis un titre puis touche Chercher. Si le PC est éteint, utilise « Réveiller le PC et chercher ».", 14f, Pal.MUTED))
        if (h.isEmpty()) return
        results.addView(a.section("Recherches récentes"))
        for (q in h) {
            val row = a.rowItem(q, "") { query.setText(q); search() }
            results.addView(row)
        }
        val clear = a.tv("Effacer l'historique", 13f, Pal.MUTED)
        clear.setPadding(a.dp(2), a.dp(14), 0, a.dp(8))
        clear.setOnClickListener { st.put("sHist", ""); showHistory() }
        results.addView(clear)
    }

    private fun norm(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).filter { it.isLetterOrDigit() && it.code < 128 }

    private fun ensureLib() {
        if (libBusy || System.currentTimeMillis() - libAt < 300000L) return
        libBusy = true
        thread {
            val mv = ArrayList<Pair<String, Int>>()
            val has = HashSet<String>()
            val sr = ArrayList<String>()
            try {
                val kr = st.get("kRadarr")
                if (kr.isNotEmpty()) {
                    val r = Net.call("GET", st.base(7878) + "/api/v3/movie", kr, timeout = 20000)
                    if (r.ok) {
                        val arr = JSONArray(r.body)
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val n = norm(o.str("title"))
                            mv.add(Pair(n, o.optInt("year")))
                            if (o.optBoolean("hasFile")) has.add(n + o.optInt("year"))
                        }
                    }
                }
                val ks = st.get("kSonarr")
                if (ks.isNotEmpty()) {
                    val r = Net.call("GET", st.base(8989) + "/api/v3/series", ks, timeout = 20000)
                    if (r.ok) {
                        val arr = JSONArray(r.body)
                        for (i in 0 until arr.length()) sr.add(norm(arr.optJSONObject(i)?.str("title") ?: ""))
                    }
                }
                libMovies = mv; libHas = has; libSeries = sr
                libAt = System.currentTimeMillis()
            } catch (e: Exception) {
                libAt = System.currentTimeMillis() - 240000L
            }
            libBusy = false
            ui { render() }
        }
    }

    // "" = inconnu, "file" = film déjà là, "tracked" = film suivi sans fichier, "series" = série déjà suivie
    private fun libState(r: Rel): String {
        val rt = norm(r.title)
        for ((n, y) in libMovies) {
            if (n.length >= 3 && rt.startsWith(n + y)) return if (libHas.contains(n + y)) "file" else "tracked"
        }
        val tl = r.title.lowercase()
        if (Regex("s\\d{1,2}e\\d{1,2}|season|saison").containsMatchIn(tl)) {
            for (n in libSeries) if (n.length >= 4 && rt.startsWith(n)) return "series"
        }
        return ""
    }

    private fun updateBar() {
        bar.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        barText.text = selected.size.toString() + " sélectionné(s)"
    }

    private fun toggle(r: Rel, c: View) {
        if (!selected.add(r.guid)) selected.remove(r.guid)
        c.background = a.rounded(Pal.CARD, 16, if (selected.contains(r.guid)) Pal.BLUE else Pal.BORDER)
        updateBar()
    }

    // Envoi groupé : films vers Radarr, séries vers Sonarr, le reste vers qBittorrent via Prowlarr
    private fun sendBatch() {
        val items = all.filter { selected.contains(it.guid) }
        if (items.isEmpty()) return
        a.dialogBuilder().setMessage("Envoyer " + items.size + " résultat(s) ? Les films vont à Radarr, les séries à Sonarr, le reste à qBittorrent.")
            .setPositiveButton("Envoyer") { _, _ ->
                setStatus("Envoi de " + items.size + " résultat(s)…")
                thread {
                    var ok = 0
                    val fails = ArrayList<String>()
                    for (r in items) {
                        val movie = r.cats.any { it.first in 2000..2999 }
                        val tv = r.cats.any { it.first in 5000..5999 }
                        val msg: String? = try {
                            if (movie && st.get("kRadarr").isNotEmpty()) pushDirect(st.base(7878), st.get("kRadarr"), r, "Radarr")
                            else if (tv && st.get("kSonarr").isNotEmpty()) pushDirect(st.base(8989), st.get("kSonarr"), r, "Sonarr")
                            else {
                                val body = JSONObject().put("guid", r.guid).put("indexerId", r.indexerId).toString()
                                val res = Net.call("POST", st.base(9696) + "/api/v1/search", st.get("kProwlarr"), body, 30000)
                                if (res.ok) null else "Prowlarr " + res.code
                            }
                        } catch (e: Exception) { e.message ?: "erreur" }
                        if (msg == null) ok++ else fails.add(r.title.take(40) + " : " + msg)
                    }
                    ui {
                        selected.clear(); updateBar(); render()
                        setStatus("$ok envoyé(s)" + (if (fails.isEmpty()) "." else ", " + fails.size + " refusé(s) :\n" + fails.take(4).joinToString("\n")))
                    }
                }
            }.setNegativeButton("Annuler", null).show()
    }

    // null = accepté, sinon la raison du refus
    private fun pushDirect(base: String, key: String, r: Rel, who: String): String? {
        val push = JSONObject().put("title", r.title).put("protocol", "torrent").put("size", r.size).put("indexer", r.indexer)
        if (r.date.isNotEmpty()) push.put("publishDate", r.date)
        if (r.magnetUrl.isNotEmpty()) push.put("magnetUrl", r.magnetUrl) else push.put("downloadUrl", r.downloadUrl)
        val res = Net.call("POST", "$base/api/v3/release/push", key, push.toString(), 60000)
        if (!res.ok) return who + " HTTP " + res.code
        try {
            val o = JSONArray(res.body).optJSONObject(0)
            if (o != null && (o.optBoolean("rejected", false) || reasonsOf(o).isNotEmpty())) {
                val rs = reasonsOf(o)
                return who + " : " + (if (rs.isEmpty()) "refusé" else rs.first())
            }
        } catch (e: Exception) { }
        return null
    }

    private fun ui(f: () -> Unit) { a.runOnUiThread { f() } }

    private fun setStatus(s: String) { status.text = s }

    private fun setDots(v: List<Boolean?>) {
        val names = listOf("Prowlarr", "Radarr", "Sonarr")
        for (i in 0 until 3) {
            dots[i].text = "● " + names[i]
            val c = when (v[i]) { true -> Pal.GREEN; false -> Pal.RED; else -> Pal.MUTED }
            dots[i].setTextColor(c)
        }
    }

    // ---------- Réveil + attente des services ----------
    private fun pingAll(): List<Boolean> {
        if (!st.probe()) return listOf(false, false, false)
        return listOf(true, st.ping(7878), st.ping(8989))
    }

    private fun wakeAndSearch() {
        setStatus("Vérification des services…")
        setDots(listOf(null, null, null))
        thread {
            var s = pingAll()
            val first = s
            ui { setDots(first) }
            if (!s[0]) {
                try {
                    val body = JSONObject().put("pin", st.pin()).toString()
                    val r = Net.call("POST", st.tablet() + "/wake", json = body, timeout = 10000)
                    val m = try { JSONObject(r.body).str("message") } catch (e: Exception) { "" }
                    ui { setStatus(if (m.isNotEmpty()) m else "Réveil envoyé…") }
                } catch (e: Exception) {
                    ui { setStatus("Serveur de la tablette injoignable : " + e.message) }
                    return@thread
                }
                val end = System.currentTimeMillis() + 180000
                while (System.currentTimeMillis() < end) {
                    Thread.sleep(3000)
                    s = pingAll()
                    val cur = s
                    val left = ((end - System.currentTimeMillis()) / 1000).toInt()
                    ui { setDots(cur); setStatus("Attente du PC et des services… (" + left + " s max)") }
                    if (cur.all { it }) break
                }
            }
            if (!s[0]) {
                ui { setStatus("Le PC ne répond pas (délai de 3 min dépassé). Réessaie dans un moment.") }
                return@thread
            }
            if (!(s[1] && s[2])) {
                ui { setStatus("Prowlarr répond, mais Radarr ou Sonarr pas encore : la recherche marche, pas encore Film/Série.") }
                Thread.sleep(1500)
            }
            ui { search() }
        }
    }

    // ---------- Recherche Prowlarr ----------
    private fun search() {
        a.hideKeyboard()
        val q = query.text.toString().trim()
        if (q.isEmpty()) { setStatus("Saisis une recherche."); return }
        lastQuery = q
        searchId++
        fY = 0; fP = 0
        addHistory(q)
        val key = st.get("kProwlarr")
        if (key.isEmpty()) { setStatus("Renseigne la clé API de Prowlarr dans Réglages."); return }
        setStatus("Recherche en cours…")
        thread {
            try {
                if (!st.probe()) {
                    ui { setStatus("PC injoignable. Utilise « Réveiller le PC et chercher »."); wakeBtn.visibility = View.VISIBLE }
                    return@thread
                }
                val cats = if (kind == "movie") "&categories=2000" else if (kind == "tv") "&categories=5000" else ""
                val ck = q.lowercase() + "|" + kind
                val hit = cache[ck]
                if (hit != null && System.currentTimeMillis() - hit.first < 300000) {
                    ui { all = hit.second; filter = ""; render() }
                    return@thread
                }
                val base = st.base(9696)
                val url0 = base + "/api/v1/search?query=" + Net.enc(q) + "&type=search" + cats
                // Un indexeur lent ne bloque plus les autres : on interroge chacun en parallèle et on affiche au fil de l'eau
                val idx = ArrayList<Pair<Int, String>>()
                try {
                    val ir = Net.call("GET", base + "/api/v1/indexer", key, timeout = 6000)
                    if (ir.ok) {
                        val ia = JSONArray(ir.body)
                        for (i in 0 until ia.length()) { val o = ia.getJSONObject(i); if (o.optBoolean("enable", true)) idx.add(o.optInt("id") to o.str("name")) }
                    }
                } catch (e: Exception) { }
                if (idx.isEmpty()) {
                    val r = Net.call("GET", url0, key, timeout = 120000)
                    if (!r.ok) { ui { setStatus("Erreur Prowlarr (" + r.code + ") : " + r.body.take(200)) }; return@thread }
                    val arr = JSONArray(r.body)
                    val list = ArrayList<Rel>()
                    for (i in 0 until arr.length()) { val o = arr.optJSONObject(i) ?: continue; list.add(Rel.from(o)) }
                    ui { all = list; filter = ""; render() }
                    return@thread
                }
                val got = java.util.Collections.synchronizedList(ArrayList<Rel>())
                val finished = java.util.concurrent.atomic.AtomicInteger(0)
                val doneNames = java.util.Collections.synchronizedSet(HashSet<String>())
                val myId = searchId
                for ((id, name) in idx) thread {
                    try {
                        val r = Net.call("GET", url0 + "&indexerIds=" + id, key, timeout = 25000)
                        if (r.ok) {
                            val arr = JSONArray(r.body)
                            val part = ArrayList<Rel>()
                            for (i in 0 until arr.length()) { val o = arr.optJSONObject(i) ?: continue; part.add(Rel.from(o)) }
                            if (searchId == myId) got.addAll(part)
                        }
                    } catch (e: Exception) { }
                    doneNames.add(name)
                    finished.incrementAndGet()
                }
                val limit = System.currentTimeMillis() + 25000
                var shown = 0
                var lastAt = 0L
                while (finished.get() < idx.size && System.currentTimeMillis() < limit && searchId == myId) {
                    Thread.sleep(400)
                    val n = got.size
                    val now = System.currentTimeMillis()
                    if (n > shown && (shown == 0 || now - lastAt > 3000)) {
                        shown = n; lastAt = now
                        val snap = ArrayList(got); val f = finished.get()
                        ui { all = snap; filter = ""; render(); setStatus(snap.size.toString() + " résultats — " + f + "/" + idx.size + " indexeurs…") }
                    } else {
                        val f = finished.get()
                        if (shown == 0) ui { setStatus("Recherche en cours… " + f + "/" + idx.size + " indexeurs") }
                    }
                }
                if (searchId != myId) return@thread
                val fin = ArrayList(got)
                val slow = idx.map { it.second }.filter { !doneNames.contains(it) }
                if (slow.isEmpty()) cache[ck] = System.currentTimeMillis() to fin
                ui {
                    all = fin; filter = ""; render()
                    if (slow.isNotEmpty()) setStatus(fin.size.toString() + " résultats — trop lents, ignorés : " + slow.joinToString(", "))
                }
            } catch (e: Exception) {
                ui { setStatus("Erreur de recherche : " + e.message) }
            }
        }
    }

    private val seriesRx = Regex("s\\d{1,2}e\\d{1,3}|\\bs\\d{2}\\b|saison|season|épisode|episode", RegexOption.IGNORE_CASE)
    private val animeRx = Regex("^\\s*[\\[(][^\\])]{2,30}[\\])]|\\banime\\b|\\bbatch\\b|\\bOVA\\b|multi-?subs?|\\s-\\s\\d{1,3}(v\\d)?\\s|\\b(HorribleSubs|SubsPlease|Erai-raws|Judas|ToonsHub|EMBER|Anime Time|DKB)\\b", RegexOption.IGNORE_CASE)
    private fun isAnime(r: Rel) = r.cats.any { it.first == 5070 || it.second.contains("anime", true) } || animeRx.containsMatchIn(r.title)

    // Films : ni séries ni animés ; Séries : épisodes et saisons hors animés ; Animés : uniquement les animés
    private fun kindOk(r: Rel): Boolean {
        if (kind.isEmpty()) return true
        val series = seriesRx.containsMatchIn(r.title)
        val tvCat = r.cats.any { it.first in 5000..5999 }
        val movCat = r.cats.any { it.first in 2000..2999 }
        val anime = isAnime(r)
        return when (kind) {
            "movie" -> !series && !anime && !(tvCat && !movCat)
            "anime" -> anime
            else -> !anime && (series || tvCat || r.cats.isEmpty())
        }
    }

    // Saison complète : « S01 », « Saison 1 », « Complete », « Intégrale »… mais pas un épisode seul (S01E05)
    private var packOnly = st.get("sPack") == "1"
    private val packRx = Regex("\\bs\\d{1,2}\\b(?!\\s*e\\d)|saisons?\\s*\\d|seasons?\\s*\\d|complete|compl[èe]te|int[ée]grale|\\bpack\\b|batch", RegexOption.IGNORE_CASE)
    private val epRx = Regex("s\\d{1,2}\\s*e\\d{1,3}|\\b\\d{1,2}x\\d{2}\\b|\\bE\\d{2,3}\\b|episode|épisode", RegexOption.IGNORE_CASE)
    private fun isPack(r: Rel) = packRx.containsMatchIn(r.title) && !epRx.containsMatchIn(r.title)

    private fun videoOnly(): Boolean = st.get("videoOnly") != "0"

    private fun render() {
        ensureLib()
        chips.removeAllViews()
        results.removeAllViews()
        val vo = videoOnly()
        val strict = st.get("sStrict") != "0" && lastQuery.isNotEmpty()
        val toks = lastQuery.split(Regex("\\s+")).map { norm(it) }.filter { it.length >= 2 || it.all { c -> c.isDigit() } }.filter { it.isNotEmpty() }
        val noDisc = st.get("noDisc") != "0"
        val vis0 = all.filter { (!vo || it.isVideo()) && (!noDisc || !it.isDisc()) }
        val vis = if (strict && toks.isNotEmpty()) vis0.filter { r -> val n = norm(r.title); toks.all { n.contains(it) } } else vis0
        val offTopic = vis0.size - vis.size
        val hidden = all.size - vis0.size
        val nf = listOf(fQ.isNotEmpty(), fL.isNotEmpty(), fS != 0, fSort != "seeders", fY != 0, fP != 0, filter.isNotEmpty(), !strict, !vo).count { it }
        for ((lbl, v) in listOf("Tout" to "", "Films" to "movie", "Séries" to "tv", "Animés" to "anime")) {
            val sel = kind == v
            val t = a.tv(lbl, 14f, if (sel) Color.WHITE else Pal.MUTED)
            t.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8))
            t.background = a.rounded(if (sel) Pal.BLUE else Pal.CARD, 20, if (sel) Pal.BLUE else Pal.BORDER)
            t.setOnClickListener { kind = v; st.put("sKind", v); if (lastQuery.isNotEmpty()) search() else render() }
            val lp = LinearLayout.LayoutParams(WRAP, WRAP); lp.rightMargin = a.dp(8)
            chips.addView(t, lp)
        }
        val pk = a.tv("Saison complète", 14f, if (packOnly) Color.WHITE else Pal.MUTED)
        pk.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8))
        pk.background = a.rounded(if (packOnly) Pal.PURPLE else Pal.CARD, 20, if (packOnly) Pal.PURPLE else Pal.BORDER)
        pk.setOnClickListener {
            packOnly = !packOnly; st.put("sPack", if (packOnly) "1" else "0")
            if (packOnly && (kind.isEmpty() || kind == "movie")) { kind = "tv"; st.put("sKind", "tv"); if (lastQuery.isNotEmpty()) { search(); return@setOnClickListener } }
            render()
        }
        val plp = LinearLayout.LayoutParams(WRAP, WRAP); plp.rightMargin = a.dp(8)
        chips.addView(pk, plp)
        val fc = a.tv(if (nf > 0) "Filtres ($nf)" else "Filtres", 14f, if (nf > 0) Color.WHITE else Pal.FG)
        fc.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8))
        fc.background = a.rounded(if (nf > 0) Pal.GRAY else Pal.CARD, 20, if (nf > 0) Pal.GRAY else Pal.BORDER)
        fc.setOnClickListener { filtersDialog() }
        val flp = LinearLayout.LayoutParams(WRAP, WRAP)
        flp.leftMargin = a.dp(8)
        chips.addView(fc, flp)
        val shown = vis.filter { filter.isEmpty() || it.indexer == filter }
            .filter { kindOk(it) }
            .filter { !packOnly || isPack(it) }
            .filter { fQ.isEmpty() || it.quality() == fQ }
            .filter { fL.isEmpty() || (fL == "vf" && (it.lang() == "VF" || it.lang() == "MULTI")) || (fL == "vostfr" && it.lang() == "VOSTFR") }
            .filter { fS == 0 || it.size <= fS * 1000000000L }
            .filter { fY == 0 || it.year() == fY }
            .filter { fP == 0 || it.date.take(10) >= java.time.LocalDate.now().minusDays(fP.toLong()).toString() }
            .let { l ->
                // une même release proposée par plusieurs indexeurs n'est affichée qu'une fois
                dups.clear()
                val g = l.groupBy { norm(it.title) }
                val best = g.values.map { grp -> val b = grp.maxByOrNull { it.seeders }!!; dups[b.guid] = grp.map { it.indexer }.distinct().size; b }
                best
            }
            .let { l -> when (fSort) { "size" -> l.sortedBy { it.size }; "date" -> l.sortedByDescending { it.date }; else -> l.sortedByDescending { it.seeders } } }
            .take(100)
        setStatus(shown.size.toString() + " résultat(s)" + (if (hidden > 0 || offTopic > 0) " · " + (hidden + offTopic) + " masqué(s)" else ""))
        for (r in shown) results.addView(card(r))
        if (shown.isEmpty()) results.addView(a.tv("Aucun résultat.", 14f, Pal.MUTED))
        else results.addView(a.tv("Appui long sur un résultat pour en sélectionner plusieurs.", 13f, Pal.MUTED), 0)
    }

    // Fenêtre de filtres : chaque choix s'applique tout de suite à la liste
    private fun filtersDialog() {
        val body = LinearLayout(a)
        body.orientation = LinearLayout.VERTICAL
        body.setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(8))
        fun build() {
            body.removeAllViews()
            fun group(title: String, opts: List<Pair<String, String>>, cur: String, set: (String) -> Unit) {
                body.addView(a.section(title))
                val hs = HorizontalScrollView(a)
                hs.isHorizontalScrollBarEnabled = false
                val row = LinearLayout(a)
                row.orientation = LinearLayout.HORIZONTAL
                for ((lbl, v) in opts) {
                    val sel = cur == v
                    val t = a.tv(lbl, 14f, if (sel) Color.WHITE else Pal.MUTED)
                    t.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8))
                    t.background = a.rounded(if (sel) Pal.BLUE else Pal.CARD, 20, if (sel) Pal.BLUE else Pal.BORDER)
                    t.setOnClickListener { set(v); render(); build() }
                    val lp = LinearLayout.LayoutParams(WRAP, WRAP)
                    lp.rightMargin = a.dp(8)
                    row.addView(t, lp)
                }
                hs.addView(row)
                body.addView(hs)
            }
            val names = all.map { it.indexer }.distinct().sorted()
            group("Indexeur", listOf("Tous" to "") + names.map { it to it }, filter) { filter = it }
            group("Contenu", listOf("Vidéo seulement" to "1", "Tout (jeux, musique…)" to "0"), if (videoOnly()) "1" else "0") { st.put("videoOnly", it) }
            group("Images disque (ISO, Blu-ray complet)", listOf("Masquer" to "1", "Afficher" to "0"), if (st.get("noDisc") != "0") "1" else "0") { st.put("noDisc", it) }
            group("Correspondance", listOf("Titre exact" to "1", "Large" to "0"), if (st.get("sStrict") != "0") "1" else "0") { st.put("sStrict", it) }
            group("Qualité", listOf("Toutes" to "", "4K" to "4K", "1080p" to "1080p", "720p" to "720p", "SD" to "SD"), fQ) { fQ = it; st.put("sQ", it) }
            group("Langue", listOf("Toutes" to "", "VF / Multi" to "vf", "VOSTFR" to "vostfr"), fL) { fL = it; st.put("sL", it) }
            val years = all.map { it.year() }.filter { it > 0 }.groupingBy { it }.eachCount().entries.sortedByDescending { it.key }.take(7)
            group("Année dans le titre", listOf("Toutes" to "0") + years.map { (it.key.toString() + " (" + it.value + ")") to it.key.toString() }, fY.toString()) { fY = it.toInt() }
            group("Publié depuis", listOf("Toujours" to "0", "24 h" to "1", "7 jours" to "7", "30 jours" to "30", "1 an" to "365"), fP.toString()) { fP = it.toInt() }
            group("Taille maximale", listOf("Sans limite" to "0", "5 Go" to "5", "15 Go" to "15", "40 Go" to "40"), fS.toString()) { fS = it.toInt(); st.put("sS", it) }
            group("Trier par", listOf("Seeders" to "seeders", "Plus petit" to "size", "Plus récent" to "date"), fSort) { fSort = it; st.put("sSort", it) }
        }
        build()
        val sv = ScrollView(a)
        sv.addView(body)
        a.dialogBuilder().setTitle("Filtres").setView(sv)
            .setNeutralButton("Réinitialiser") { _, _ ->
                fQ = ""; fL = ""; fS = 0; fSort = "seeders"; fY = 0; fP = 0; filter = ""; st.put("videoOnly", "1"); st.put("sStrict", "1")
                st.put("sQ", ""); st.put("sL", ""); st.put("sS", "0"); st.put("sSort", "seeders")
                render()
            }
            .setPositiveButton("Fermer", null).show()
    }

    private fun card(r: Rel): View {
        val c = a.card()
        val t = a.tv(r.title, 15f, Pal.FG)
        t.maxLines = 2
        t.ellipsize = android.text.TextUtils.TruncateAt.END
        c.addView(t)
        val bl = FlowRow(a, a.dp(6), a.dp(6))
        bl.setPadding(0, a.dp(8), 0, 0)
        fun tag(txt: String, colr: Int) { bl.addView(a.badge(txt, colr)) }
        tag(String.format(Locale.FRANCE, "%.2f Go", r.size / 1000000000.0), Pal.MUTED)
        tag(r.seeders.toString() + " seeders", if (r.seeders >= 20) Pal.GREEN else if (r.seeders >= 5) Pal.MUTED else Pal.RED)
        if (r.isDisc()) tag("Image disque (ISO)", Pal.RED)
        if (r.quality().isNotEmpty()) tag(r.quality(), Pal.BLUE)
        if (r.lang().isNotEmpty()) tag(r.lang(), if (r.lang() == "VOSTFR") Pal.MUTED else Pal.GREEN)
        c.addView(bl)
        val n = dups[r.guid] ?: 1
        c.addView(a.tv(r.indexer + (if (n > 1) " +" + (n - 1) else "") + (if (r.date.length >= 10) "  ·  " + r.date.take(10) else ""), 12f, Pal.MUTED).also { it.setPadding(0, a.dp(6), 0, 0) })
        when (libState(r)) {
            "file" -> c.addView(a.tv("Déjà dans ta bibliothèque", 13f, Pal.GREEN))
            "series" -> c.addView(a.tv("Série déjà suivie", 13f, Pal.GREEN))
            "tracked" -> c.addView(a.tv("Suivi dans Radarr, pas encore téléchargé", 13f, Pal.MUTED))
        }
        val row = LinearLayout(a)
        row.orientation = LinearLayout.HORIZONTAL
        fun b(label: String, primary: Boolean, w: Float, f: () -> Unit) {
            val x = if (primary) a.btn(label, Pal.BLUE, 44, f) else a.btn2(label, Pal.FG, 44, f)
            val lp = LinearLayout.LayoutParams(0, WRAP, w)
            lp.topMargin = a.dp(10)
            lp.leftMargin = a.dp(3)
            lp.rightMargin = a.dp(3)
            x.layoutParams = lp
            row.addView(x)
        }
        // Boutons selon le type recherché : moins de choix à chaque carte
        if (kind != "tv" && kind != "anime") b("Film", true, 1f) { flowMovie(r) }
        if (kind != "movie") b("Série", true, 1f) { flowSeries(r) }
        b("Autre", false, 1f) { sendOther(r) }
        c.addView(row)
        c.background = a.rounded(Pal.CARD, 16, if (selected.contains(r.guid)) Pal.BLUE else Pal.BORDER)
        c.setOnLongClickListener { toggle(r, c); true }
        c.setOnClickListener { if (selected.isNotEmpty()) toggle(r, c) else preview(r) }
        return c
    }

    // ---------- Aperçu : affiche et résumé (Radarr / Sonarr lookup) ----------
    private fun preview(r: Rel) {
        val box = LinearLayout(a)
        box.orientation = LinearLayout.HORIZONTAL
        box.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(8))
        val iv = ImageView(a)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        iv.setBackgroundColor(Pal.CARD2)
        box.addView(iv, LinearLayout.LayoutParams(a.dp(110), a.dp(165)))
        val txt = LinearLayout(a)
        txt.orientation = LinearLayout.VERTICAL
        txt.setPadding(a.dp(14), 0, 0, 0)
        val head = a.tv("Recherche de la fiche…", 17f, Pal.FG)
        head.typeface = android.graphics.Typeface.DEFAULT_BOLD
        val sub = a.tv("", 12f, Pal.MUTED)
        val desc = a.tv("", 13f, Pal.FG)
        desc.setPadding(0, a.dp(8), 0, 0)
        txt.addView(head); txt.addView(sub); txt.addView(desc)
        box.addView(txt, LinearLayout.LayoutParams(0, WRAP, 1f))
        val sv = ScrollView(a)
        sv.addView(box)
        val col = LinearLayout(a)
        col.orientation = LinearLayout.VERTICAL
        col.addView(sv, LinearLayout.LayoutParams(MATCH, WRAP))
        col.addView(a.tv(r.title, 11f, Pal.MUTED).also { it.setPadding(a.dp(20), a.dp(4), a.dp(20), a.dp(4)) })
        a.dialogBuilder().setView(col).setPositiveButton("Fermer", null).show()
        thread {
            var found: JSONObject? = null
            try {
                val tvFirst = kind == "tv" || kind == "anime" || seriesRx.containsMatchIn(r.title)
                val order = if (tvFirst) listOf(true, false) else listOf(false, true)
                for (tv in order) {
                    val key = st.get(if (tv) "kSonarr" else "kRadarr")
                    if (key.isEmpty()) continue
                    val term = if (tv) Guess.seriesTerm(r.title) else Guess.movieTerm(r.title)
                    val l = lookupList(st.base(if (tv) 8989 else 7878) + "/api/v3/" + (if (tv) "series" else "movie") + "/lookup?term=" + Net.enc(term), key)
                    if (l.isNotEmpty()) { found = l[0]; break }
                }
            } catch (e: Exception) { }
            val o = found
            ui {
                if (o == null) { head.text = "Aucune fiche trouvée"; desc.text = "Le titre de la release ne correspond à aucun film ni série connu." }
                else {
                    val y = o.optInt("year", 0)
                    head.text = o.str("title") + (if (y > 0) " ($y)" else "")
                    val rt = o.optJSONObject("ratings")?.optJSONObject("tmdb")?.optDouble("value", 0.0) ?: o.optJSONObject("ratings")?.optDouble("value", 0.0) ?: 0.0
                    sub.text = listOf(if (o.optInt("runtime", 0) > 0) o.optInt("runtime").toString() + " min" else "", if (rt > 0) String.format(Locale.FRANCE, "Note %.1f / 10", rt) else "").filter { it.isNotEmpty() }.joinToString("  ·  ")
                    desc.text = o.str("overview").ifEmpty { "Pas de description." }
                    Img.load(posterUrl(o), iv)
                }
            }
        }
    }

    // ---------- Autre : Prowlarr -> qBittorrent (catégorie « autres ») ----------
    private fun sendOther(r: Rel) {
        val key = st.get("kProwlarr")
        if (key.isEmpty()) { setStatus("Renseigne la clé API de Prowlarr dans Réglages."); return }
        setStatus("Envoi à qBittorrent…")
        thread {
            try {
                val body = JSONObject().put("guid", r.guid).put("indexerId", r.indexerId).toString()
                val res = Net.call("POST", st.base(9696) + "/api/v1/search", key, body, 30000)
                ui { setStatus(if (res.ok) "Envoyé à qBittorrent (catégorie « autres »)." else "Échec Prowlarr (" + res.code + ") : " + res.body.take(200)) }
            } catch (e: Exception) {
                ui { setStatus("Erreur : " + e.message) }
            }
        }
    }

    // ---------- Sélection de la bonne fiche (affiche, titre, année) ----------
    private fun lookupList(url: String, key: String): List<JSONObject> {
        val r = Net.call("GET", url, key, timeout = 30000)
        if (!r.ok) throw Exception("HTTP " + r.code)
        val arr = JSONArray(r.body)
        val out = ArrayList<JSONObject>()
        for (i in 0 until minOf(arr.length(), 15)) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(o)
        }
        return out
    }

    private fun removeFromLib(o: JSONObject, isSeries: Boolean, files: Boolean, lib: android.widget.TextView, rm: android.widget.TextView) {
        rm.text = "Retrait…"
        thread {
            val err = try { if (isSeries) Shows.remove(st, o.optInt("tvdbId"), files) else MovieRemove.run(st, o.optInt("tmdbId"), files) } catch (e: Exception) { e.message ?: "erreur" }
            a.runOnUiThread {
                if (err == null) { o.put("id", 0); lib.text = "Retiré de la bibliothèque"; lib.setTextColor(Pal.MUTED); rm.visibility = View.GONE }
                else { rm.text = "Échec : $err" }
            }
        }
    }

    private fun matchRow(o: JSONObject, click: () -> Unit): View {
        val row = LinearLayout(a)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, a.dp(8), 0, a.dp(8))
        val iv = ImageView(a)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        row.addView(iv, LinearLayout.LayoutParams(a.dp(64), a.dp(96)))
        Img.load(posterUrl(o), iv)
        val txt = LinearLayout(a)
        txt.orientation = LinearLayout.VERTICAL
        txt.setPadding(a.dp(12), 0, 0, 0)
        val year = o.optInt("year", 0)
        txt.addView(a.tv(o.str("title") + (if (year > 0) " ($year)" else ""), 16f, Pal.FG))
        if (o.optInt("id", 0) > 0) {
            val lib = a.tv("Déjà dans la bibliothèque", 12f, Pal.GREEN)
            txt.addView(lib)
            val rm = a.tv("Retirer de la bibliothèque", 13f, Pal.RED)
            rm.setPadding(0, a.dp(4), 0, a.dp(4))
            rm.setOnClickListener {
                val isSeries = o.optInt("tvdbId", 0) > 0
                a.dialogBuilder().setTitle("Retirer « " + o.str("title") + " » ?")
                    .setMessage("Les téléchargements en cours sont arrêtés et le titre n'est plus suivi. Que faire des fichiers déjà téléchargés ?")
                    .setPositiveButton("Garder les fichiers") { _, _ -> removeFromLib(o, isSeries, false, lib, rm) }
                    .setNeutralButton("Supprimer les fichiers") { _, _ -> removeFromLib(o, isSeries, true, lib, rm) }
                    .setNegativeButton("Annuler", null).show()
            }
            txt.addView(rm)
        }
        val ov = o.str("overview")
        if (ov.isNotEmpty()) txt.addView(a.tv(ov.take(110) + "…", 12f, Pal.MUTED))
        row.addView(txt, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.setOnClickListener { click() }
        return row
    }

    private fun pickMatch(title: String, term: String, lookup: (String) -> List<JSONObject>, onPick: (JSONObject) -> Unit) {
        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(a.dp(16), a.dp(8), a.dp(16), 0)
        val f = a.field("Titre à chercher", term)
        val list = LinearLayout(a)
        list.orientation = LinearLayout.VERTICAL
        val sc = ScrollView(a)
        sc.addView(list)
        val dlg = a.dialogBuilder().setTitle(title).setView(box).setNegativeButton("Annuler", null).create()

        fun doLookup() {
            list.removeAllViews()
            list.addView(a.tv("Recherche…", 14f, Pal.MUTED))
            val t = f.text.toString().trim()
            thread {
                var err = ""
                val items = try { lookup(t) } catch (e: Exception) { err = e.message ?: "erreur"; emptyList<JSONObject>() }
                a.runOnUiThread {
                    list.removeAllViews()
                    if (items.isEmpty()) {
                        list.addView(a.tv(if (err.isEmpty()) "Aucune correspondance." else "Erreur : $err", 14f, Pal.MUTED))
                    }
                    for (o in items) list.addView(matchRow(o) { dlg.dismiss(); onPick(o) })
                }
            }
        }

        box.addView(f)
        box.addView(a.btn("Rechercher", Pal.BLUE, 44) { doLookup() })
        box.addView(sc, LinearLayout.LayoutParams(MATCH, a.dp(380)))
        dlg.show()
        doLookup()
    }

    private fun profileId(base: String, key: String, pref: String, who: String): Int {
        val p = pref.trim().toIntOrNull()
        if (p != null) return p
        val r = Net.call("GET", "$base/api/v3/qualityprofile", key)
        val arr = JSONArray(r.body)
        if (arr.length() == 0) throw Exception("Aucun profil de qualité dans $who")
        return arr.getJSONObject(0).getInt("id")
    }

    // ---------- Récupérer exactement ce fichier via Radarr / Sonarr ----------
    // À appeler depuis un thread de fond. Renvoie le message à afficher.
    private fun grabFrom(base: String, key: String, list: JSONArray, r: Rel, who: String): String {
        var found: JSONObject? = null
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (r.guid.isNotEmpty() && o.str("guid") == r.guid) { found = o; break }
        }
        if (found == null) {
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                if (o.str("title").equals(r.title, ignoreCase = true)) { found = o; break }
            }
        }
        val f = found
        if (f != null) {
            val reasons = reasonsOf(f)
            if (f.optBoolean("rejected", false) || reasons.isNotEmpty()) {
                val txt = if (reasons.isEmpty()) "(aucune raison détaillée)" else reasons.joinToString("\n") { "• $it" }
                val ok = a.confirmWait("$who a rejeté ce résultat", txt + "\n\nForcer quand même ?", "Forcer")
                if (!ok) return "Annulé."
            }
            val body = JSONObject().put("guid", f.str("guid")).put("indexerId", f.optInt("indexerId", 0)).toString()
            val res = Net.call("POST", "$base/api/v3/release", key, body, 60000)
            return if (res.ok) "Envoyé : $who a lancé le téléchargement. Suis-le dans « En cours »."
            else "$who a refusé (" + res.code + ") : " + res.body.take(250)
        }
        // Secours : envoi direct
        val push = JSONObject().put("title", r.title).put("protocol", "torrent").put("size", r.size).put("indexer", r.indexer)
        if (r.date.isNotEmpty()) push.put("publishDate", r.date)
        if (r.magnetUrl.isNotEmpty()) push.put("magnetUrl", r.magnetUrl) else push.put("downloadUrl", r.downloadUrl)
        val res = Net.call("POST", "$base/api/v3/release/push", key, push.toString(), 60000)
        if (!res.ok) return "$who n'a pas retrouvé ce fichier et l'envoi direct a échoué (" + res.code + ") : " + res.body.take(250)
        try {
            val arr = JSONArray(res.body)
            val o = arr.optJSONObject(0)
            if (o != null && (o.optBoolean("rejected", false) || reasonsOf(o).isNotEmpty())) {
                val rs = reasonsOf(o)
                return "$who a rejeté l'envoi direct : " + (if (rs.isEmpty()) "raison inconnue" else rs.joinToString(" ; "))
            }
        } catch (e: Exception) {
        }
        return "Envoyé en direct à $who. Suis-le dans « En cours »."
    }

    private fun reasonsOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val rej = o.optJSONArray("rejections") ?: return out
        for (i in 0 until rej.length()) {
            val x = rej.opt(i)
            if (x is JSONObject) out.add(x.str("reason")) else if (x != null) out.add(x.toString())
        }
        return out
    }

    // ---------- Film (Radarr) ----------
    private fun flowMovie(r: Rel) {
        val key = st.get("kRadarr")
        if (key.isEmpty()) { setStatus("Renseigne la clé API de Radarr dans Réglages."); return }
        val term = Guess.movieTerm(r.title)
        pickMatch("Quel film ?", term, { t ->
            lookupList(st.base(7878) + "/api/v3/movie/lookup?term=" + Net.enc(t), key)
        }) { m -> grabMovie(r, m) }
    }

    private fun grabMovie(r: Rel, m: JSONObject) {
        val base = st.base(7878)
        val key = st.get("kRadarr")
        setStatus("Préparation dans Radarr…")
        thread {
            try {
                val tmdb = m.optInt("tmdbId", 0)
                var movieId = 0
                val ex = Net.call("GET", "$base/api/v3/movie?tmdbId=$tmdb", key)
                if (ex.ok) {
                    val arr = JSONArray(ex.body)
                    if (arr.length() > 0) movieId = arr.getJSONObject(0).optInt("id", 0)
                }
                if (movieId == 0) {
                    val prof = profileId(base, key, st.get("pRadarr"), "Radarr")
                    val body = JSONObject(m.toString())
                    body.remove("id")
                    body.put("qualityProfileId", prof)
                    body.put("rootFolderPath", "/data/media/films")
                    body.put("monitored", true)
                    body.put("minimumAvailability", "released")
                    body.put("addOptions", JSONObject().put("searchForMovie", false))
                    val add = Net.call("POST", "$base/api/v3/movie", key, body.toString(), 30000)
                    if (!add.ok) {
                        ui { setStatus("Ajout dans Radarr refusé (" + add.code + ") : " + add.body.take(250)) }
                        return@thread
                    }
                    movieId = JSONObject(add.body).optInt("id", 0)
                }
                if (movieId == 0) {
                    ui { setStatus("Radarr n'a pas renvoyé d'identifiant pour ce film.") }
                    return@thread
                }
                ui { setStatus("Radarr cherche cette version (jusqu'à une minute)…") }
                val rel = Net.call("GET", "$base/api/v3/release?movieId=$movieId", key, timeout = 240000)
                if (!rel.ok) {
                    ui { setStatus("Recherche Radarr en erreur (" + rel.code + ") : " + rel.body.take(200)) }
                    return@thread
                }
                val msg = grabFrom(base, key, JSONArray(rel.body), r, "Radarr")
                ui { setStatus(msg) }
            } catch (e: Exception) {
                ui { setStatus("Erreur : " + e.message) }
            }
        }
    }

    // ---------- Série (Sonarr) ----------
    private fun flowSeries(r: Rel) {
        val key = st.get("kSonarr")
        if (key.isEmpty()) { setStatus("Renseigne la clé API de Sonarr dans Réglages."); return }
        val term = Guess.seriesTerm(r.title)
        pickMatch("Quelle série ?", term, { t ->
            lookupList(st.base(8989) + "/api/v3/series/lookup?term=" + Net.enc(t), key)
        }) { m ->
            val se = Guess.seasonEpisode(r.title)
            askSeasonEpisode(se.first, se.second) { s, e -> grabSeries(r, m, s, e) }
        }
    }

    private fun askSeasonEpisode(s0: String, e0: String, done: (Int, Int?) -> Unit) {
        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(a.dp(16), a.dp(8), a.dp(16), 0)
        val fs = a.field("Saison", s0, InputType.TYPE_CLASS_NUMBER)
        val fe = a.field("Épisode (vide = saison complète)", e0, InputType.TYPE_CLASS_NUMBER)
        box.addView(fs)
        box.addView(fe)
        a.dialogBuilder().setTitle("Saison / épisode").setView(box)
            .setPositiveButton("Continuer") { _, _ ->
                val s = fs.text.toString().trim().toIntOrNull()
                val e = fe.text.toString().trim().toIntOrNull()
                if (s == null) setStatus("Saison invalide.") else done(s, e)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun grabSeries(r: Rel, m: JSONObject, season: Int, episode: Int?) {
        val base = st.base(8989)
        val key = st.get("kSonarr")
        setStatus("Préparation dans Sonarr…")
        thread {
            try {
                val tvdb = m.optInt("tvdbId", 0)
                var seriesId = 0
                val ex = Net.call("GET", "$base/api/v3/series?tvdbId=$tvdb", key)
                if (ex.ok) {
                    val arr = JSONArray(ex.body)
                    if (arr.length() > 0) seriesId = arr.getJSONObject(0).optInt("id", 0)
                }
                if (seriesId == 0) {
                    val prof = profileId(base, key, st.get("pSonarr"), "Sonarr")
                    val body = JSONObject(m.toString())
                    body.remove("id")
                    body.put("qualityProfileId", prof)
                    body.put("rootFolderPath", "/data/media/series")
                    body.put("seasonFolder", true)
                    body.put("monitored", true)
                    body.put("addOptions", JSONObject().put("monitor", "none").put("searchForMissingEpisodes", false))
                    try {
                        val lp = Net.call("GET", "$base/api/v3/languageprofile", key)
                        if (lp.ok) {
                            val la = JSONArray(lp.body)
                            if (la.length() > 0) body.put("languageProfileId", la.getJSONObject(0).getInt("id"))
                        }
                    } catch (e: Exception) {
                    }
                    val add = Net.call("POST", "$base/api/v3/series", key, body.toString(), 30000)
                    if (!add.ok) {
                        ui { setStatus("Ajout dans Sonarr refusé (" + add.code + ") : " + add.body.take(250)) }
                        return@thread
                    }
                    seriesId = JSONObject(add.body).optInt("id", 0)
                }
                if (seriesId == 0) {
                    ui { setStatus("Sonarr n'a pas renvoyé d'identifiant pour cette série.") }
                    return@thread
                }
                ui { setStatus("Sonarr charge les épisodes…") }
                var eps = JSONArray()
                for (i in 0 until 12) {
                    val er = Net.call("GET", "$base/api/v3/episode?seriesId=$seriesId", key)
                    if (er.ok) {
                        eps = JSONArray(er.body)
                        if (eps.length() > 0) break
                    }
                    Thread.sleep(2500)
                }
                var url = "$base/api/v3/release?seriesId=$seriesId&seasonNumber=$season"
                if (episode != null) {
                    var epId = 0
                    for (i in 0 until eps.length()) {
                        val o = eps.optJSONObject(i) ?: continue
                        if (o.optInt("seasonNumber", -1) == season && o.optInt("episodeNumber", -1) == episode) {
                            epId = o.optInt("id", 0)
                            break
                        }
                    }
                    if (epId == 0) {
                        ui { setStatus("Épisode S" + season + "E" + episode + " introuvable dans Sonarr.") }
                        return@thread
                    }
                    url = "$base/api/v3/release?episodeId=$epId"
                }
                ui { setStatus("Sonarr cherche cette version (jusqu'à une minute)…") }
                val rel = Net.call("GET", url, key, timeout = 240000)
                if (!rel.ok) {
                    ui { setStatus("Recherche Sonarr en erreur (" + rel.code + ") : " + rel.body.take(200)) }
                    return@thread
                }
                val msg = grabFrom(base, key, JSONArray(rel.body), r, "Sonarr")
                ui { setStatus(msg) }
            } catch (e: Exception) {
                ui { setStatus("Erreur : " + e.message) }
            }
        }
    }
}
