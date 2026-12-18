package com.example.wolremote

import android.app.Activity
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

// Suivi des calories, gratuit : recherche d'aliments (Open Food Facts, valeurs pour 100 g) ou saisie manuelle.
class CalTab(private val a: Activity, private val st: Settings) {
    var alc: AlcTab? = null
    val view = TouchScroll(a)
    private val col = LinearLayout(a)
    private val body = LinearLayout(a)
    private val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private var day = Calendar.getInstance()
    private var data = JSONObject()
    private var busy = false

    init {
        view.isFillViewport = true
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(a.title("Calories"))
        body.orientation = LinearLayout.VERTICAL
        col.addView(body)
        render()
    }

    private fun dateStr() = iso.format(day.time)
    private fun isToday() = iso.format(Date()) == dateStr()
    private fun fmt(v: Double) = String.format(Locale.FRANCE, "%.0f", v)

    fun refresh() {
        if (busy) return
        busy = true
        val d = dateStr()
        thread {
            try {
                val r = Net.call("GET", st.tablet() + "/cal?date=" + d, timeout = 8000)
                if (r.ok) data = JSONObject(r.body)
            } catch (e: Exception) { }
            busy = false
            a.runOnUiThread { render() }
        }
    }

    private fun post(path: String, json: JSONObject, done: (JSONObject?) -> Unit) {
        thread {
            val r = try {
                val x = Net.call("POST", st.tablet() + path, json = json.put("pin", st.pin()).toString(), timeout = 15000)
                if (x.ok) JSONObject(x.body) else null
            } catch (e: Exception) { null }
            a.runOnUiThread { done(r) }
        }
    }

    private fun render() {
        body.removeAllViews()
        val items = data.optJSONArray("items") ?: JSONArray()
        val goal = data.optInt("goal", 2000)
        var kcal = 0.0; var p = 0.0; var c = 0.0; var f = 0.0
        for (i in 0 until items.length()) { val o = items.getJSONObject(i); kcal += o.optDouble("kcal"); p += o.optDouble("p"); c += o.optDouble("c"); f += o.optDouble("f") }

        val nav = LinearLayout(a)
        nav.gravity = Gravity.CENTER_VERTICAL
        val prev = a.btn2("‹", Pal.FG, 44) { day.add(Calendar.DAY_OF_YEAR, -1); data = JSONObject(); render(); refresh() }
        val next = a.btn2("›", Pal.FG, 44) { day.add(Calendar.DAY_OF_YEAR, 1); data = JSONObject(); render(); refresh() }
        val lbl = a.tv(if (isToday()) "Aujourd'hui" else SimpleDateFormat("EEEE d MMMM", Locale.FRANCE).format(day.time), 16f, Pal.FG)
        lbl.gravity = Gravity.CENTER
        nav.addView(prev, LinearLayout.LayoutParams(a.dp(56), WRAP))
        nav.addView(lbl, LinearLayout.LayoutParams(0, WRAP, 1f))
        nav.addView(next, LinearLayout.LayoutParams(a.dp(56), WRAP))
        body.addView(nav)

        val card = a.card()
        val over = kcal > goal
        card.addView(a.tv(fmt(kcal) + " / " + goal + " kcal", 28f, if (over) Pal.AMBER else Pal.FG).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD })
        card.addView(a.progress(((kcal * 100 / goal).toInt()).coerceIn(0, 100)))
        card.addView(a.tv("Protéines " + fmt(p) + " g · Glucides " + fmt(c) + " g · Lipides " + fmt(f) + " g", 13f, Pal.MUTED).also { it.setPadding(0, a.dp(8), 0, 0) })
        card.addView(a.tv(if (over) "Objectif dépassé de " + fmt(kcal - goal) + " kcal" else "Reste " + fmt(goal - kcal) + " kcal", 13f, if (over) Pal.AMBER else Pal.GREEN))
        body.addView(card)

        body.addView(a.btn("Décrire mon repas", Pal.GREEN, 52) { describe() })
        body.addView(a.btn2("Aliment + grammes (calcul auto)", Pal.GREEN, 48) { weigh() }.also { (it.layoutParams as? LinearLayout.LayoutParams)?.topMargin = a.dp(8) })
        val add = LinearLayout(a)
        add.isBaselineAligned = false
        add.setPadding(0, a.dp(8), 0, 0)
        add.addView(a.btn2("Rechercher", Pal.FG, 52) { search() }, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.rightMargin = a.dp(4) })
        add.addView(a.btn2("Saisie manuelle", Pal.FG, 52) { manual() }, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.leftMargin = a.dp(4) })
        body.addView(add)
        body.addView(a.btn2("Ajouter une boisson alcoolisée", Pal.AMBER, 48) { alc?.addDrink() })

        body.addView(a.section("Repas du jour"))
        if (items.length() == 0) body.addView(a.asCard(a.tv("Rien d'enregistré. Touche « Décrire mon repas » (ex : 2 œufs, 150 g de riz, 1 pomme), ou recherche un aliment, ou saisis-le à la main.", 14f, Pal.MUTED)))
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val isAlc = o.optBoolean("alc")
            val sub = if (isAlc) "Alcool · " + o.str("qty") else o.str("qty") + (if (o.str("qty").isNotEmpty()) " · " else "") + "P " + fmt(o.optDouble("p")) + " · G " + fmt(o.optDouble("c")) + " · L " + fmt(o.optDouble("f"))
            body.addView(a.rowItem(o.str("name"), sub, o.optInt("kcal").toString() + " kcal") {
                a.dialogBuilder().setMessage("Supprimer « " + o.str("name") + " » ?")
                    .setPositiveButton("Supprimer") { _, _ ->
                        if (isAlc) post("/alc/delete", JSONObject().put("id", o.optLong("alcId"))) { refresh() }
                        else post("/cal/delete", JSONObject().put("date", dateStr()).put("id", o.optLong("id"))) { r -> if (r != null) { data = r; render() } }
                    }.setNegativeButton("Annuler", null).show()
            })
        }

        val rec = data.optJSONArray("recent")
        if (rec != null && rec.length() > 1) {
            body.addView(a.section("Derniers jours"))
            val row = LinearLayout(a)
            row.gravity = Gravity.BOTTOM
            val last = (0 until rec.length()).map { rec.getJSONObject(it) }.takeLast(7)
            val mx = maxOf(goal, last.maxOf { it.optInt("kcal") }).toDouble()
            for (o in last) {
                val v = o.optInt("kcal")
                val c1 = LinearLayout(a)
                c1.orientation = LinearLayout.VERTICAL
                c1.gravity = Gravity.CENTER_HORIZONTAL
                c1.addView(a.tv(v.toString(), 10f, Pal.MUTED))
                val bar = View(a)
                bar.background = a.rounded(if (v > goal) Pal.AMBER else Pal.BLUE, 4)
                c1.addView(bar, LinearLayout.LayoutParams(a.dp(18), maxOf(a.dp(3), (a.dp(80) * v / mx).toInt())))
                c1.addView(a.tv(o.str("date").takeLast(5).replace('-', '/'), 10f, Pal.MUTED))
                row.addView(c1, LinearLayout.LayoutParams(0, WRAP, 1f))
            }
            body.addView(row)
        }
        val auto = data.optBoolean("auto")
        val plan = data.optJSONObject("plan")
        if (auto && plan != null) {
            body.addView(a.asCard(a.tv("Objectif calculé pour ton déficit : $goal kcal par jour maximum (dépense estimée " + plan.optInt("tdee") + " kcal, déficit " + plan.optInt("deficit") + " kcal)." +
                (if (plan.optBoolean("limited")) " Plancher de sécurité appliqué : ton rythme visé est trop rapide." else "") + " Modifiable dans l'onglet Poids.", 12f, Pal.MUTED)))
        } else {
            body.addView(a.btn2("Objectif : $goal kcal (déficit : onglet Poids)", Pal.MUTED, 44) { setGoal(goal) })
        }
    }

    private fun setGoal(goal: Int) {
        val g = a.field("Objectif quotidien (kcal)", goal.toString(), InputType.TYPE_CLASS_NUMBER)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(g)
        a.dialogBuilder().setTitle("Objectif").setView(b)
            .setPositiveButton("Enregistrer") { _, _ ->
                post("/cal/config", JSONObject().put("goal", g.text.toString().toIntOrNull() ?: 2000).put("date", dateStr())) { r -> if (r != null) { data = r; render() } }
            }.setNegativeButton("Annuler", null).show()
    }

    // ---------- Recherche d'aliments (gratuite) ----------
    private fun search() {
        val q = a.field("Ex : pâtes, poulet rôti, pomme, camembert", "", InputType.TYPE_CLASS_TEXT)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(q)
        a.dialogBuilder().setTitle("Chercher un aliment").setView(b)
            .setPositiveButton("Chercher") { _, _ -> val t = q.text.toString().trim(); if (t.isNotEmpty()) results(t) }
            .setNegativeButton("Annuler", null).show()
    }

    private fun results(q: String) {
        val wait = a.dialogBuilder().setMessage("Recherche…").setCancelable(false).show()
        thread {
            val r = try { Net.call("GET", st.tablet() + "/cal/search?q=" + Net.enc(q), timeout = 25000) } catch (e: Exception) { null }
            a.runOnUiThread {
                wait.dismiss()
                if (r == null || !r.ok) { Toast.makeText(a, "Tablette injoignable ou pas à jour (v26)", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                val o = JSONObject(r.body)
                val arr = o.optJSONArray("items") ?: JSONArray()
                if (arr.length() == 0) {
                    a.dialogBuilder().setMessage(o.optString("error").ifEmpty { "Aucun résultat. Essaie un autre mot, ou la saisie manuelle." }).setPositiveButton("OK", null).show()
                    return@runOnUiThread
                }
                val labels = (0 until arr.length()).map { val x = arr.getJSONObject(it); x.str("name") + (if (x.str("brand").isNotEmpty()) " (" + x.str("brand") + ")" else "") + " — " + x.optInt("kcal") + " kcal/100 g" }
                a.dialogBuilder().setTitle("Résultats").setItems(labels.toTypedArray()) { _, i -> quantity(arr.getJSONObject(i)) }
                    .setNegativeButton("Fermer", null).show()
            }
        }
    }

    // ---------- Aliment de la liste + poids en grammes : les calories sont calculées ----------
    private fun weigh() {
        val q = a.field("Aliment (vide = toute la liste)", "", InputType.TYPE_CLASS_TEXT)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(q)
        a.dialogBuilder().setTitle("Quel aliment ?").setView(b)
            .setPositiveButton("Voir") { _, _ -> foods(q.text.toString().trim()) }
            .setNegativeButton("Annuler", null).show()
    }

    private fun foods(q: String) {
        thread {
            val r = try { Net.call("GET", st.tablet() + "/cal/foods?q=" + Net.enc(q), timeout = 10000) } catch (e: Exception) { null }
            a.runOnUiThread {
                if (r == null || !r.ok) { Toast.makeText(a, "Tablette injoignable ou pas à jour (v39)", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                val arr = JSONObject(r.body).optJSONArray("items") ?: JSONArray()
                val labels = (0 until arr.length()).map { val x = arr.getJSONObject(it); x.str("name") + " — " + x.optInt("kcal") + " kcal/100 g" } + (if (q.isNotEmpty()) listOf("🌐 Chercher « $q » en ligne") else emptyList())
                if (labels.isEmpty()) { a.dialogBuilder().setMessage("Aucun aliment.").setPositiveButton("OK", null).show(); return@runOnUiThread }
                a.dialogBuilder().setTitle(if (q.isEmpty()) "Tous les aliments" else "Résultats").setItems(labels.toTypedArray()) { _, i ->
                    if (i < arr.length()) quantity(arr.getJSONObject(i)) else results(q)
                }.setNegativeButton("Fermer", null).show()
            }
        }
    }

    private fun quantity(x: JSONObject) {
        val serv = x.optDouble("serving", 0.0)
        val g = a.field("Quantité en grammes", if (serv > 0) fmt(serv) else "100", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val b = LinearLayout(a); b.orientation = LinearLayout.VERTICAL; b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        b.addView(a.tv(x.str("name") + " : " + x.optInt("kcal") + " kcal pour 100 g" + (if (serv > 0) " (portion indiquée : " + fmt(serv) + " g)" else ""), 13f, Pal.MUTED))
        b.addView(g)
        val live = a.tv("", 18f, Pal.GREEN).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD; it.setPadding(0, a.dp(8), 0, 0) }
        b.addView(live)
        fun upd() {
            val q = g.text.toString().replace(',', '.').toDoubleOrNull()
            live.text = if (q == null) "" else "= " + Math.round(x.optDouble("kcal") * q / 100.0) + " kcal"
        }
        g.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { upd() }
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, af: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, bf: Int, c: Int) {}
        })
        upd()
        a.dialogBuilder().setTitle("Quantité").setView(b)
            .setPositiveButton("Ajouter") { _, _ ->
                val q = g.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                val k = q / 100.0
                val it = JSONObject().put("name", x.str("name")).put("qty", fmt(q) + " g").put("kcal", Math.round(x.optDouble("kcal") * k).toInt())
                    .put("p", Math.round(x.optDouble("p") * k * 10) / 10.0).put("c", Math.round(x.optDouble("c") * k * 10) / 10.0).put("f", Math.round(x.optDouble("f") * k * 10) / 10.0)
                save(it)
            }.setNegativeButton("Annuler", null).show()
    }

    // ---------- Saisie en langage naturel ----------
    private fun describe() {
        val q = a.field("Ex : 2 œufs, 150 g de riz, 1 pomme, un yaourt", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(q)
        a.dialogBuilder().setTitle("Qu'as-tu mangé ?").setMessage("Sépare les aliments par des virgules. Sans quantité, une portion moyenne est comptée.").setView(b)
            .setPositiveButton("Calculer") { _, _ -> val t = q.text.toString().trim(); if (t.isNotEmpty()) parse(t) }
            .setNegativeButton("Annuler", null).show()
    }

    private fun parse(text: String) {
        thread {
            val r = try { Net.call("GET", st.tablet() + "/cal/parse?q=" + Net.enc(text), timeout = 10000) } catch (e: Exception) { null }
            a.runOnUiThread {
                if (r == null || !r.ok) { Toast.makeText(a, "Tablette injoignable ou pas à jour (v30)", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                val o = JSONObject(r.body)
                val arr = o.optJSONArray("items") ?: JSONArray()
                val unk = o.optJSONArray("unknown") ?: JSONArray()
                val unknown = (0 until unk.length()).map { unk.getString(it) }
                if (arr.length() == 0) {
                    a.dialogBuilder().setMessage("Rien reconnu dans « $text ». Essaie « Chercher un aliment » (base Open Food Facts) ou la saisie manuelle.").setPositiveButton("OK", null).show()
                    return@runOnUiThread
                }
                var tot = 0
                val lines = StringBuilder()
                for (i in 0 until arr.length()) { val x = arr.getJSONObject(i); tot += x.optInt("kcal"); lines.append("• ").append(x.str("name")).append(" (").append(x.str("qty")).append(") : ").append(x.optInt("kcal")).append(" kcal\n") }
                lines.append("\nTotal : ").append(tot).append(" kcal")
                if (unknown.isNotEmpty()) lines.append("\n\nNon reconnu (à ajouter à la main) : ").append(unknown.joinToString(", "))
                a.dialogBuilder().setTitle("Ajouter ce repas ?").setMessage(lines.toString())
                    .setPositiveButton("Ajouter") { _, _ ->
                        post("/cal/save", JSONObject().put("date", dateStr()).put("items", arr)) { x ->
                            if (x != null) { data = x; render() } else Toast.makeText(a, "Enregistrement impossible", Toast.LENGTH_LONG).show()
                        }
                    }.setNegativeButton("Annuler", null).show()
            }
        }
    }

    private fun manual() {
        val b = LinearLayout(a); b.orientation = LinearLayout.VERTICAL; b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val n = a.field("Nom (ex : sandwich jambon-beurre)", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val k = a.field("Calories (kcal)", "", InputType.TYPE_CLASS_NUMBER)
        val pp = a.field("Protéines (g), facultatif", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val cc = a.field("Glucides (g), facultatif", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val ff = a.field("Lipides (g), facultatif", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        listOf(n, k, pp, cc, ff).forEach { b.addView(it) }
        a.dialogBuilder().setTitle("Saisie manuelle").setView(b)
            .setPositiveButton("Ajouter") { _, _ ->
                val kc = k.text.toString().toIntOrNull() ?: return@setPositiveButton
                fun d(e: android.widget.EditText) = e.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                save(JSONObject().put("name", n.text.toString().trim().ifEmpty { "Aliment" }).put("qty", "").put("kcal", kc).put("p", d(pp)).put("c", d(cc)).put("f", d(ff)))
            }.setNegativeButton("Annuler", null).show()
    }

    private fun save(item: JSONObject) {
        post("/cal/save", JSONObject().put("date", dateStr()).put("items", JSONArray().put(item))) { x ->
            if (x != null) { data = x; render() } else Toast.makeText(a, "Enregistrement impossible", Toast.LENGTH_LONG).show()
        }
    }
}
