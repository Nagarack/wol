package com.example.wolremote

import android.app.Activity
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

// Listes à cocher : nom, catégorie, prix. Synchronisées via la tablette, avec copie locale de secours.
class ListTab(private val a: Activity, private val st: Settings) {
    val view = TouchScroll(a)
    private val col = LinearLayout(a)
    private val summary = a.card()
    private val chips = FlowRow(a, a.dp(8), a.dp(8))
    private val body = LinearLayout(a)
    private var items = JSONArray()
    private var filter = 0 // 0 tous, 1 à faire, 2 fait
    private var catFilter = ""
    private var recap = false
    private var busy = false

    init {
        view.isFillViewport = true
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(20), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(a.title("Listes"))
        col.addView(summary, LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(10) })
        col.addView(a.btn("Ajouter un élément", Pal.BLUE, 48) { edit(null) }, LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(10) })
        chips.setPadding(0, a.dp(12), 0, a.dp(4))
        col.addView(chips)
        body.orientation = LinearLayout.VERTICAL
        col.addView(body)
        try { items = JSONArray(st.get("listCache").ifEmpty { "[]" }) } catch (e: Exception) { }
        render()
    }

    private fun eur(v: Double) = String.format(Locale.FRANCE, "%.2f €", v)

    // Synchronisation : le serveur fait foi, sauf si des modifications locales n'ont pas encore été envoyées
    fun refresh() {
        if (busy) return
        busy = true
        thread {
            try {
                if (st.get("listDirty") == "1") push()
                else {
                    val r = Net.call("GET", st.tablet() + "/list", timeout = 8000)
                    if (r.ok) {
                        val arr = JSONObject(r.body).optJSONArray("items") ?: JSONArray()
                        if (arr.length() == 0 && items.length() > 0) push()
                        else { items = arr; st.put("listCache", arr.toString()) }
                    }
                }
            } catch (e: Exception) { }
            busy = false
            a.runOnUiThread { render() }
        }
    }

    private fun push(): Boolean {
        val ok = try {
            Net.call("POST", st.tablet() + "/list", json = JSONObject().put("pin", st.pin()).put("items", items).toString(), timeout = 8000).ok
        } catch (e: Exception) { false }
        st.put("listDirty", if (ok) "0" else "1")
        return ok
    }

    private fun save() {
        st.put("listCache", items.toString())
        st.put("listDirty", "1")
        val snapshot = items.toString()
        thread { if (!push()) a.runOnUiThread { Toast.makeText(a, "Tablette injoignable : modification gardée sur ce téléphone", Toast.LENGTH_SHORT).show() } else if (snapshot != items.toString()) push() }
        render()
    }

    private fun cats(): List<String> {
        val s = LinkedHashSet<String>()
        for (i in 0 until items.length()) items.getJSONObject(i).str("cat").trim().let { if (it.isNotEmpty()) s.add(it) }
        return s.sortedBy { it.lowercase() }
    }

    private fun render() {
        var total = 0.0; var done = 0.0; var nDone = 0
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val p = o.optDouble("price", 0.0)
            total += p
            if (o.optBoolean("done")) { done += p; nDone++ }
        }
        summary.removeAllViews()
        summary.addView(a.tv("$nDone / ${items.length()} fait", 17f).also { it.typeface = Typeface.DEFAULT_BOLD })
        summary.addView(a.tv("Total ${eur(total)}  ·  Fait ${eur(done)}  ·  Reste ${eur(total - done)}", 13f, Pal.MUTED))

        chips.removeAllViews()
        chips.addView(chip("Récap", recap) { recap = !recap; render() })
        if (!recap) {
            val fl = listOf("Tous", "À faire", "Fait")
            for ((i, n) in fl.withIndex()) chips.addView(chip(n, filter == i) { filter = i; render() })
            for (c in cats()) chips.addView(chip(c, catFilter == c) { catFilter = if (catFilter == c) "" else c; render() })
        }

        body.removeAllViews()
        if (recap) { renderRecap(); return }
        if (items.length() == 0) {
            body.addView(a.tv("Aucun élément. Appuie sur « Ajouter un élément ».", 14f, Pal.MUTED).also { it.setPadding(0, a.dp(16), 0, 0) })
            return
        }
        val groups = LinkedHashMap<String, MutableList<Int>>()
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val d = o.optBoolean("done")
            if (filter == 1 && d) continue
            if (filter == 2 && !d) continue
            val c = o.str("cat").trim()
            if (catFilter.isNotEmpty() && c != catFilter) continue
            groups.getOrPut(c.ifEmpty { "Sans catégorie" }) { ArrayList() }.add(i)
        }
        for (g in groups.keys.sortedBy { if (it == "Sans catégorie") "~" else it.lowercase() }) {
            val idx = groups[g]!!
            val sub = idx.sumOf { items.getJSONObject(it).optDouble("price", 0.0) }
            val head = a.section("$g  ·  ${eur(sub)}")
            body.addView(head)
            for (i in idx) body.addView(row(i))
        }
        if (groups.isEmpty()) body.addView(a.tv("Rien à afficher avec ce filtre.", 14f, Pal.MUTED).also { it.setPadding(0, a.dp(16), 0, 0) })
    }

    // Avancement et montants par catégorie ; un appui ouvre la liste de la catégorie
    private fun renderRecap() {
        val names = ArrayList<String>(cats())
        if ((0 until items.length()).any { items.getJSONObject(it).str("cat").isBlank() }) names.add("")
        if (names.isEmpty()) { body.addView(a.tv("Rien à résumer pour l'instant.", 14f, Pal.MUTED)); return }
        for (c in names) {
            var n = 0; var d = 0; var tot = 0.0; var fait = 0.0
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                if (o.str("cat").trim() != c) continue
                n++; val p = o.optDouble("price", 0.0); tot += p
                if (o.optBoolean("done")) { d++; fait += p }
            }
            val cd = a.card()
            cd.addView(a.tv(c.ifEmpty { "Sans catégorie" }, 16f).also { it.typeface = Typeface.DEFAULT_BOLD })
            cd.addView(a.tv("$d / $n fait  ·  Total ${eur(tot)}", 13f, Pal.MUTED))
            cd.addView(a.tv("Fait ${eur(fait)}  ·  Reste ${eur(tot - fait)}", 13f, Pal.MUTED))
            cd.addView(a.progress(if (n == 0) 0 else d * 100 / n), LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(8) })
            cd.setOnClickListener { recap = false; catFilter = c; filter = 0; render() }
            body.addView(cd, LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(8) })
        }
    }

    private fun chip(t: String, on: Boolean, f: () -> Unit): TextView {
        val v = a.tv(t, 13f, if (on) Pal.FG else Pal.MUTED)
        v.setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7))
        v.background = a.rounded(if (on) Pal.BLUE else Pal.CARD2, 16, Pal.BORDER)
        v.setOnClickListener { f() }
        return v
    }

    private fun row(i: Int): LinearLayout {
        val o = items.getJSONObject(i)
        val d = o.optBoolean("done")
        val r = LinearLayout(a)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12))
        r.background = a.rounded(Pal.CARD, 12, Pal.BORDER)
        val box = a.tv(if (d) "☑" else "☐", 24f, if (d) Pal.GREEN else Pal.MUTED)
        r.addView(box, LinearLayout.LayoutParams(a.dp(36), WRAP))
        val name = a.tv(o.str("name"), 16f, if (d) Pal.MUTED else Pal.FG)
        if (d) name.paintFlags = name.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
        r.addView(name, LinearLayout.LayoutParams(0, WRAP, 1f))
        val p = o.optDouble("price", 0.0)
        if (p > 0) r.addView(a.tv(eur(p), 14f, if (d) Pal.MUTED else Pal.AMBER).also { it.typeface = Typeface.DEFAULT_BOLD })
        r.layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).also { it.topMargin = a.dp(6) }
        r.setOnClickListener { o.put("done", !d); save() }
        r.setOnLongClickListener { edit(i); true }
        return r
    }

    private fun edit(i: Int?) {
        val o = if (i != null) items.getJSONObject(i) else JSONObject()
        val f = LinearLayout(a)
        f.orientation = LinearLayout.VERTICAL
        f.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val name = a.field("Nom", o.str("name"), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val cat = a.field("Catégorie", o.str("cat").ifEmpty { catFilter }, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val pr = o.optDouble("price", 0.0)
        val price = a.field("Prix (€)", if (pr > 0) pr.toString().removeSuffix(".0") else "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        f.addView(name); f.addView(cat)
        val cs = cats()
        if (cs.isNotEmpty()) {
            val fl = FlowRow(a, a.dp(6), a.dp(6))
            fl.setPadding(0, a.dp(8), 0, 0)
            for (c in cs) fl.addView(chip(c, false) { cat.setText(c) })
            f.addView(fl)
        }
        f.addView(price)
        val b = a.dialogBuilder().setTitle(if (i == null) "Nouvel élément" else "Modifier").setView(f)
            .setPositiveButton("Enregistrer") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isEmpty()) return@setPositiveButton
                o.put("name", n).put("cat", cat.text.toString().trim())
                    .put("price", price.text.toString().replace(',', '.').trim().toDoubleOrNull() ?: 0.0)
                if (i == null) { o.put("done", false).put("id", System.currentTimeMillis()); items.put(o) }
                save()
            }
            .setNegativeButton("Annuler", null)
        if (i != null) b.setNeutralButton("Supprimer") { _, _ ->
            val n = JSONArray()
            for (k in 0 until items.length()) if (k != i) n.put(items.get(k))
            items = n
            save()
        }
        b.show()
    }
}
