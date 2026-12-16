package com.example.wolremote

import android.app.Activity
import android.graphics.Color
import android.text.InputType
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

// Consommation d'alcool et estimation du taux d'alcoolémie (formule de Widmark, élimination 0,15 g/L par heure).
// Ce n'est qu'une estimation : elle ne remplace pas un éthylotest et ne sert jamais à décider de conduire.
class AlcTab(private val a: Activity, private val st: Settings) {
    val view = TouchScroll(a)
    private val col = LinearLayout(a)
    private val body = LinearLayout(a)
    private var data = JSONObject()
    private var busy = false
    private val clock = SimpleDateFormat("HH:mm", Locale.FRANCE)
    private val tick = object : Runnable {
        override fun run() {
            if (view.isShown) render()
            view.postDelayed(this, 60000)
        }
    }

    private class Fmt(val label: String, val ml: Int)
    private class Dr(val name: String, val abv: Double, val fmts: List<Fmt>, val res: Double = -1.0)
    var onChanged: (() -> Unit)? = null

    // Calories hors alcool (sucres, glucides) pour 100 ml ; l'alcool compte 7 kcal par gramme
    private fun resFor(cat: String, n: String): Double = when (cat) {
        "Bière" -> 14.0
        "Vin" -> 15.0
        "Champagne / mousseux" -> 12.0
        "Cidre" -> 20.0
        "Pastis" -> 8.0
        "Spiritueux" -> if (n.startsWith("Jäger")) 80.0 else 0.0
        "Apéritif / liqueur" -> when { n.startsWith("Porto") -> 40.0; n.startsWith("Martini") -> 55.0; n.startsWith("Get") -> 150.0; n.startsWith("Crème") -> 235.0; n.startsWith("Limoncello") -> 120.0; n.startsWith("Kir") -> 30.0; else -> 50.0 }
        "Cocktail" -> when { n.startsWith("Spritz") -> 30.0; n.startsWith("Mojito") -> 45.0; n.startsWith("Gin") -> 15.0; n.startsWith("Margarita") -> 55.0; n.startsWith("Long") -> 40.0; else -> 30.0 }
        else -> 0.0
    }
    private fun kcalOf(ml: Int, qty: Int, abv: Double, res: Double) = Math.round(ml * qty * (abv * 0.8 * 7 / 100.0 + res / 100.0)).toInt()
    private val genericFmts = listOf(Fmt("Verre (12 cl)", 120), Fmt("Demi (25 cl)", 250), Fmt("Pinte (50 cl)", 500), Fmt("Bouteille / canette (33 cl)", 330), Fmt("Bouteille (75 cl)", 750), Fmt("Dose de bar (4 cl)", 40), Fmt("Shot (3 cl)", 30))

    private val beerFmts = listOf(Fmt("Demi (25 cl)", 250), Fmt("Pinte (50 cl)", 500), Fmt("Galopin (12,5 cl)", 125), Fmt("Bouteille / canette 33 cl", 330), Fmt("Bouteille 50 cl", 500), Fmt("Bouteille 75 cl", 750))
    private val wineFmts = listOf(Fmt("Verre (12 cl)", 120), Fmt("Petit verre (10 cl)", 100), Fmt("Grand verre (15 cl)", 150), Fmt("Bouteille (75 cl)", 750))
    private val spiritFmts = listOf(Fmt("Dose de bar (4 cl)", 40), Fmt("Shot (3 cl)", 30), Fmt("Dose généreuse (5 cl)", 50), Fmt("Double (8 cl)", 80))
    private val pastisFmts = listOf(Fmt("Dose de bar (2 cl)", 20), Fmt("Dose généreuse (3 cl)", 30), Fmt("Double (4 cl)", 40), Fmt("Serveur généreux (5 cl)", 50))
    private val aperoFmts = listOf(Fmt("Verre (6 cl)", 60), Fmt("Petit verre (4 cl)", 40), Fmt("Grand verre (8 cl)", 80))
    private val cats: List<Pair<String, List<Dr>>> = listOf(
        "Bière" to listOf(
            Dr("Blonde / lager (5 %)", 5.0, beerFmts), Dr("Blanche (4,8 %)", 4.8, beerFmts), Dr("IPA (6,5 %)", 6.5, beerFmts),
            Dr("Ambrée / rousse (6 %)", 6.0, beerFmts), Dr("Brune / stout (5,5 %)", 5.5, beerFmts), Dr("Triple (8,5 %)", 8.5, beerFmts),
            Dr("Heineken (5 %)", 5.0, beerFmts), Dr("Kronenbourg 1664 (5,5 %)", 5.5, beerFmts), Dr("Leffe blonde (6,6 %)", 6.6, beerFmts),
            Dr("Chouffe (8 %)", 8.0, beerFmts), Dr("Delirium (8,5 %)", 8.5, beerFmts), Dr("Desperados (5,9 %)", 5.9, beerFmts),
            Dr("Corona (4,5 %)", 4.5, beerFmts), Dr("Guinness (4,2 %)", 4.2, beerFmts), Dr("Bière forte (8 %)", 8.0, beerFmts),
            Dr("Autre bière (je saisis le degré)", -1.0, beerFmts)),
        "Vin" to listOf(Dr("Vin rouge (13 %)", 13.0, wineFmts), Dr("Vin blanc (12 %)", 12.0, wineFmts), Dr("Vin rosé (12,5 %)", 12.5, wineFmts)),
        "Champagne / mousseux" to listOf(Dr("Champagne (12 %)", 12.0, listOf(Fmt("Flûte (12 cl)", 120), Fmt("Coupe (15 cl)", 150), Fmt("Bouteille (75 cl)", 750))),
            Dr("Prosecco / crémant (11 %)", 11.0, listOf(Fmt("Flûte (12 cl)", 120), Fmt("Coupe (15 cl)", 150), Fmt("Bouteille (75 cl)", 750)))),
        "Cidre" to listOf(Dr("Cidre (5 %)", 5.0, listOf(Fmt("Verre (25 cl)", 250), Fmt("Bolée (33 cl)", 330), Fmt("Bouteille (75 cl)", 750)))),
        "Pastis" to listOf(Dr("Pastis / Ricard (45 %)", 45.0, pastisFmts), Dr("Pastis 51 (45 %)", 45.0, pastisFmts)),
        "Spiritueux" to listOf(Dr("Whisky (40 %)", 40.0, spiritFmts), Dr("Vodka (40 %)", 40.0, spiritFmts), Dr("Rhum (40 %)", 40.0, spiritFmts),
            Dr("Gin (40 %)", 40.0, spiritFmts), Dr("Tequila (38 %)", 38.0, spiritFmts), Dr("Cognac / armagnac (40 %)", 40.0, spiritFmts),
            Dr("Jägermeister (35 %)", 35.0, spiritFmts), Dr("Autre spiritueux (je saisis le degré)", -1.0, spiritFmts)),
        "Apéritif / liqueur" to listOf(Dr("Porto (20 %)", 20.0, aperoFmts), Dr("Martini / vermouth (15 %)", 15.0, aperoFmts), Dr("Get 27 (17 %)", 17.0, aperoFmts),
            Dr("Crème de whisky / Baileys (17 %)", 17.0, aperoFmts), Dr("Limoncello (28 %)", 28.0, aperoFmts), Dr("Kir (8 %)", 8.0, listOf(Fmt("Verre (12 cl)", 120)))),
        "Cocktail" to listOf(Dr("Spritz (7 %)", 7.0, listOf(Fmt("Verre (20 cl)", 200))), Dr("Mojito (6,4 %)", 6.4, listOf(Fmt("Verre (25 cl)", 250))),
            Dr("Gin tonic (8 %)", 8.0, listOf(Fmt("Verre (20 cl)", 200))), Dr("Cuba libre (6,4 %)", 6.4, listOf(Fmt("Verre (25 cl)", 250))),
            Dr("Margarita (15 %)", 15.0, listOf(Fmt("Verre (12 cl)", 120))), Dr("Long Island (13 %)", 13.0, listOf(Fmt("Verre (30 cl)", 300))),
            Dr("Rhum-coca / whisky-coca (7 %)", 7.0, listOf(Fmt("Verre (25 cl)", 250))))
    )

    init {
        view.isFillViewport = true
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(a.title("Alcool"))
        body.orientation = LinearLayout.VERTICAL
        col.addView(body)
        render()
        view.postDelayed(tick, 60000)
    }

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            try {
                val r = Net.call("GET", st.tablet() + "/alc", timeout = 8000)
                if (r.ok) data = JSONObject(r.body)
            } catch (e: Exception) { }
            busy = false
            a.runOnUiThread { render() }
        }
    }

    private fun post(path: String, json: JSONObject, done: (Boolean) -> Unit) {
        thread {
            val r = try {
                val x = Net.call("POST", st.tablet() + path, json = json.put("pin", st.pin()).toString(), timeout = 12000)
                if (x.ok) JSONObject(x.body) else null
            } catch (e: Exception) { null }
            a.runOnUiThread { if (r != null) data = r; done(r != null); if (r != null) render() }
        }
    }

    // ---------- Calcul ----------
    private class Sim(val now: Double, val peak: Double, val minTo05: Int, val minTo0: Int)

    private fun gramsOf(o: JSONObject) = o.optDouble("ml") * o.optInt("qty", 1) * o.optDouble("abv") / 100.0 * 0.8

    private fun simulate(drinks: List<JSONObject>, kg: Double, r: Double, nowMs: Long): Sim {
        val list = drinks.filter { it.optLong("ts") > nowMs - 48L * 3600000 && it.optLong("ts") <= nowMs + 60000 }.sortedBy { it.optLong("ts") }
        if (list.isEmpty()) return Sim(0.0, 0.0, 0, 0)
        val elimPerMin = 0.15 / 60.0
        var bac = 0.0
        var peak = 0.0
        var idx = 0
        var t = list.first().optLong("ts") / 60000
        val nowMin = nowMs / 60000
        while (t <= nowMin) {
            while (idx < list.size && list[idx].optLong("ts") / 60000 <= t) { bac += gramsOf(list[idx]) / (r * kg); idx++ }
            if (bac > peak) peak = bac
            if (t < nowMin) bac = maxOf(0.0, bac - elimPerMin)
            t++
        }
        val nowBac = bac
        var m05 = 0; var m0 = 0
        var b = nowBac
        var k = 0
        while (b > 0.0 && k < 48 * 60) {
            b = maxOf(0.0, b - elimPerMin); k++
            if (m05 == 0 && b <= 0.5) m05 = k
        }
        if (nowBac > 0.0) m0 = k
        return Sim(nowBac, peak, if (nowBac <= 0.5) 0 else m05, m0)
    }

    private fun dur(min: Int): String = if (min >= 60) (min / 60).toString() + " h " + String.format("%02d", min % 60) else "$min min"

    private fun render() {
        body.removeAllViews()
        val pr = data.optJSONObject("profile")
        val kg = pr?.optDouble("kg", 0.0) ?: 0.0
        val female = pr?.optString("sex") == "f"
        val drinksArr = data.optJSONArray("drinks") ?: JSONArray()
        val drinks = (0 until drinksArr.length()).map { drinksArr.getJSONObject(it) }
        val nowMs = System.currentTimeMillis()

        val card = a.card()
        if (kg <= 0) {
            card.addView(a.tv("Renseigne ton poids et ton sexe pour estimer ton taux d'alcool.", 15f, Pal.AMBER))
            card.addView(a.btn("Mon profil", Pal.BLUE, 48) { profile() })
        } else {
            val sim = simulate(drinks, kg, if (female) 0.55 else 0.68, nowMs)
            val color = if (sim.now >= 0.5) Pal.RED else if (sim.now >= 0.2) Pal.AMBER else Pal.GREEN
            card.addView(a.tv(String.format(Locale.FRANCE, "%.2f g/L", sim.now), 34f, color).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD })
            card.addView(a.tv(
                when {
                    sim.now <= 0.0 -> "Aucune alcoolémie estimée"
                    sim.now >= 0.5 -> "Au-dessus de la limite légale pour conduire (0,5 g/L ; 0,2 pour les jeunes conducteurs)"
                    sim.now >= 0.2 -> "Sous 0,5 g/L, mais ne conduis pas : l'effet est déjà là"
                    else -> "Faible, mais pas nul"
                }, 13f, color))
            if (sim.now > 0.0) {
                if (sim.minTo05 > 0) card.addView(a.tv("Sous 0,5 g/L dans environ " + dur(sim.minTo05) + " (vers " + clock.format(Date(nowMs + sim.minTo05 * 60000L)) + ")", 14f, Pal.FG).also { it.setPadding(0, a.dp(8), 0, 0) })
                card.addView(a.tv("À zéro dans environ " + dur(sim.minTo0) + " (vers " + clock.format(Date(nowMs + sim.minTo0 * 60000L)) + ")", 14f, Pal.FG))
                card.addView(a.tv(String.format(Locale.FRANCE, "Pic estimé : %.2f g/L", sim.peak), 13f, Pal.MUTED))
            }
            val last = drinks.filter { it.optLong("ts") > nowMs - 24L * 3600000 }
            val u24 = last.sumOf { gramsOf(it) } / 10.0
            val u7 = drinks.filter { it.optLong("ts") > nowMs - 7L * 86400000 }.sumOf { gramsOf(it) } / 10.0
            card.addView(a.tv(String.format(Locale.FRANCE, "Verres standard (10 g d'alcool) : %.1f sur 24 h · %.1f sur 7 jours", u24, u7), 13f, Pal.MUTED).also { it.setPadding(0, a.dp(8), 0, 0) })
        }
        body.addView(card)
        body.addView(a.tv("Estimation indicative (formule de Widmark, absorption immédiate, élimination 0,15 g/L par heure). Elle varie selon la personne, le repas, la fatigue : ne l'utilise jamais pour décider de conduire.", 11f, Pal.MUTED).also { it.setPadding(a.dp(2), a.dp(6), a.dp(2), 0) })

        body.addView(a.btn("Ajouter un verre", Pal.BLUE, 52) { if (kg <= 0) profile() else pickCategory() })

        body.addView(a.section("Dernières 24 h"))
        val recent = drinks.filter { it.optLong("ts") > nowMs - 24L * 3600000 }.sortedByDescending { it.optLong("ts") }
        if (recent.isEmpty()) body.addView(a.asCard(a.tv("Aucun verre dans les dernières 24 h.", 14f, Pal.MUTED)))
        for (o in recent) {
            val q = o.optInt("qty", 1)
            val sub = clock.format(Date(o.optLong("ts"))) + " · " + (if (q > 1) "$q × " else "") + fmtCl(o.optInt("ml")) + " à " + fmtAbv(o.optDouble("abv"))
            body.addView(a.rowItem(o.str("name"), sub, "✕") {
                a.dialogBuilder().setMessage("Supprimer « " + o.str("name") + " » de " + clock.format(Date(o.optLong("ts"))) + " ?")
                    .setPositiveButton("Supprimer") { _, _ -> post("/alc/delete", JSONObject().put("id", o.optLong("id"))) { ok -> if (ok) onChanged?.invoke() } }
                    .setNegativeButton("Annuler", null).show()
            })
        }
        if (kg > 0) body.addView(a.btn2("Mon profil : " + fmtKg(kg) + " kg, " + (if (female) "femme" else "homme") + (if (pr?.optBoolean("fromWeight") == true) " (onglet Poids)" else ""), Pal.MUTED, 44) { profile() })
        if (recent.isNotEmpty()) body.addView(a.btn2("Tout effacer", Pal.RED, 44) {
            a.dialogBuilder().setMessage("Effacer tout l'historique d'alcool ?").setPositiveButton("Effacer") { _, _ -> post("/alc/clear", JSONObject()) { } }.setNegativeButton("Annuler", null).show()
        })
    }

    private fun fmtKg(v: Double) = if (v == Math.floor(v)) v.toInt().toString() else String.format(Locale.FRANCE, "%.1f", v)
    private fun fmtCl(ml: Int): String = (if (ml % 10 == 0) (ml / 10).toString() else String.format(Locale.FRANCE, "%.1f", ml / 10.0)) + " cl"
    private fun fmtAbv(v: Double) = (if (v == Math.floor(v)) v.toInt().toString() else String.format(Locale.FRANCE, "%.1f", v)) + " %"

    // ---------- Profil ----------
    private fun profile() {
        val pr = data.optJSONObject("profile")
        if (pr?.optBoolean("fromWeight") == true) {
            a.dialogBuilder().setTitle("Mon profil").setMessage("Ton poids (" + fmtKg(pr.optDouble("kg")) + " kg, dernière pesée) et ton sexe viennent de l'onglet Poids et se mettent à jour à chaque pesée. La taille n'intervient pas dans ce calcul.")
                .setPositiveButton("OK", null).show()
            return
        }
        val b = LinearLayout(a); b.orientation = LinearLayout.VERTICAL; b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val w = a.field("Poids (kg)", pr?.optDouble("kg", 0.0)?.takeIf { it > 0 }?.let { fmtKg(it) } ?: "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val g = RadioGroup(a); g.orientation = RadioGroup.HORIZONTAL
        val rm = RadioButton(a); rm.text = "Homme"; rm.id = 1001; rm.setTextColor(Pal.FG)
        val rf = RadioButton(a); rf.text = "Femme"; rf.id = 1002; rf.setTextColor(Pal.FG)
        g.addView(rm); g.addView(rf)
        g.check(if (pr?.optString("sex") == "f") 1002 else 1001)
        b.addView(w); b.addView(g)
        a.dialogBuilder().setTitle("Mon profil").setMessage("Sert uniquement au calcul (la répartition de l'alcool dans le corps dépend du poids et du sexe).").setView(b)
            .setPositiveButton("Enregistrer") { _, _ ->
                val kg = w.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                post("/alc/profile", JSONObject().put("kg", kg).put("sex", if (g.checkedRadioButtonId == 1002) "f" else "m")) { ok -> if (!ok) Toast.makeText(a, "Tablette injoignable ou pas à jour (v26)", Toast.LENGTH_LONG).show() }
            }.setNegativeButton("Annuler", null).show()
    }

    // ---------- Ajout d'un verre : catégorie → boisson → format → quantité et heure ----------
    fun addDrink() = pickCategory()

    private fun pickCategory() {
        val labels = cats.map { it.first } + "🥃 Mélange alcool + soft" + "🔍 Chercher une marque" + "✏️ Saisie libre"
        a.dialogBuilder().setTitle("Quelle boisson ?").setItems(labels.toTypedArray()) { _, i ->
            when {
                i < cats.size -> pickDrink(cats[i].first, cats[i].second)
                i == cats.size -> pickMix()
                i == cats.size + 1 -> searchBrand()
                else -> freeEntry()
            }
        }.setNegativeButton("Annuler", null).show()
    }

    // ---------- Mélanges : alcool + soft (whisky-coca, gin tonic, vodka-orange, panaché…) ----------
    private class Mx(val name: String, val kcal: Double)
    private val mixers = listOf(
        Mx("Coca-Cola", 42.0), Mx("Coca zéro", 0.3), Mx("Orangina", 45.0), Mx("Tonic (Schweppes)", 34.0), Mx("Tonic zéro", 1.0),
        Mx("Ginger ale", 35.0), Mx("Ginger beer", 40.0), Mx("Jus d'orange", 45.0), Mx("Jus de pomme", 46.0), Mx("Jus de cranberry", 50.0),
        Mx("Jus d'ananas", 53.0), Mx("Limonade / Sprite", 40.0), Mx("Red Bull", 46.0), Mx("Eau (plate ou gazeuse)", 0.0))

    private fun askCl(title: String, hint: String, cb: (Int) -> Unit) {
        val f = a.field(hint, "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
        a.dialogBuilder().setTitle(title).setView(b)
            .setPositiveButton("Suivant") { _, _ ->
                val cl = f.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                if (cl > 0) cb(Math.round(cl * 10).toInt())
            }.setNegativeButton("Annuler", null).show()
    }

    private fun pickMix() {
        val bases = ArrayList<Pair<String, Dr>>()
        for ((c, l) in cats) if (c == "Spiritueux" || c == "Pastis" || c == "Apéritif / liqueur")
            for (d in l) if (d.abv >= 0 && !d.name.startsWith("Kir")) bases.add(c to d)
        bases.add("Bière" to Dr("Bière blonde (5 %)", 5.0, listOf(Fmt("Galopin (12,5 cl)", 125), Fmt("Demi (25 cl)", 250), Fmt("Pinte (50 cl)", 500))))
        a.dialogBuilder().setTitle("Mélange : l'alcool").setItems(bases.map { it.second.name }.toTypedArray()) { _, i ->
            val (cat, base) = bases[i]
            val bn = base.name.substringBefore(" (")
            a.dialogBuilder().setTitle(bn + " + …").setItems(mixers.map { it.name }.toTypedArray()) { _, j ->
                val mx = mixers[j]
                val dl = base.fmts.map { it.label } + "Autre dose (en cl)"
                a.dialogBuilder().setTitle("Quantité de " + bn.lowercase(Locale.FRANCE)).setItems(dl.toTypedArray()) { _, k ->
                    val withDose = { dose: Int ->
                        val totals = listOf(Fmt("Verre (20 cl)", 200), Fmt("Verre (25 cl)", 250), Fmt("Verre (30 cl)", 300), Fmt("Canette / bouteille (33 cl)", 330), Fmt("Grand verre (40 cl)", 400), Fmt("Pinte (50 cl)", 500)).filter { it.ml > dose }
                        val tl = totals.map { it.label } + "Autre volume total (en cl)"
                        a.dialogBuilder().setTitle("Volume total du verre").setItems(tl.toTypedArray()) { _, m ->
                            if (m < totals.size) mixAdd(cat, base, bn, mx, dose, totals[m].ml)
                            else askCl("Volume total", "Volume du verre (cl)") { tot -> if (tot > dose) mixAdd(cat, base, bn, mx, dose, tot) else Toast.makeText(a, "Le verre doit être plus grand que la dose d'alcool", Toast.LENGTH_LONG).show() }
                        }.setNegativeButton("Annuler", null).show()
                    }
                    if (k < base.fmts.size) withDose(base.fmts[k].ml) else askCl("Dose d'alcool", "Dose (cl)") { withDose(it) }
                }.setNegativeButton("Annuler", null).show()
            }.setNegativeButton("Retour") { _, _ -> pickMix() }.show()
        }.setNegativeButton("Retour") { _, _ -> pickCategory() }.show()
    }

    private fun mixAdd(cat: String, base: Dr, bn: String, mx: Mx, dose: Int, total: Int) {
        val soft = total - dose
        val abv = dose * base.abv / total
        val baseRes = if (base.res >= 0) base.res else resFor(cat, base.name)
        val res = (dose * baseRes + soft * mx.kcal) / total
        finish(Dr(bn + " + " + mx.name.substringBefore(" (").substringBefore(" /") + " · " + fmtAbv(Math.round(abv * 10) / 10.0), abv, emptyList(), res), total, fmtCl(dose) + " + " + fmtCl(soft))
    }

    // Recherche d'une marque dans la base Open Food Facts (degré et calories pour 100 ml)
    private fun searchBrand() {
        val q = a.field("Ex : Leffe, Jupiler, Ricard, Get 27", "", InputType.TYPE_CLASS_TEXT)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(q)
        a.dialogBuilder().setTitle("Chercher une boisson").setView(b)
            .setPositiveButton("Chercher") { _, _ ->
                val t = q.text.toString().trim()
                if (t.isEmpty()) return@setPositiveButton
                val wait = a.dialogBuilder().setMessage("Recherche…").setCancelable(false).show()
                thread {
                    val r = try { Net.call("GET", st.tablet() + "/alc/search?q=" + Net.enc(t), timeout = 25000) } catch (e: Exception) { null }
                    a.runOnUiThread {
                        wait.dismiss()
                        if (r == null || !r.ok) { Toast.makeText(a, "Tablette injoignable ou pas à jour (v30)", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                        val o = JSONObject(r.body)
                        val arr = o.optJSONArray("items") ?: JSONArray()
                        if (arr.length() == 0) {
                            a.dialogBuilder().setMessage(o.optString("error").ifEmpty { "Aucun résultat avec un degré d'alcool connu. Essaie un autre nom, ou la saisie libre." }).setPositiveButton("OK", null).show()
                            return@runOnUiThread
                        }
                        val labels = (0 until arr.length()).map { val x = arr.getJSONObject(it); x.str("name") + (if (x.str("brand").isNotEmpty()) " (" + x.str("brand") + ")" else "") + " — " + fmtAbv(x.optDouble("abv")) }
                        a.dialogBuilder().setTitle("Résultats").setItems(labels.toTypedArray()) { _, i ->
                            val x = arr.getJSONObject(i)
                            val abv = x.optDouble("abv")
                            val res = if (x.isNull("kcal")) 14.0 else Math.max(0.0, x.optDouble("kcal") - abv * 0.8 * 7)
                            pickFormat("", Dr(x.str("name") + (if (x.str("brand").isNotEmpty()) " · " + x.str("brand") else ""), abv, genericFmts, res))
                        }.setNegativeButton("Fermer", null).show()
                    }
                }
            }.setNegativeButton("Annuler", null).show()
    }

    private fun freeEntry() {
        val b = LinearLayout(a); b.orientation = LinearLayout.VERTICAL; b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val n = a.field("Nom (ex : Ricard, bière du bar)", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val abv = a.field("Degré d'alcool (% vol.)", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val kc = a.field("Calories pour 100 ml (facultatif)", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        listOf(n, abv, kc).forEach { b.addView(it) }
        a.dialogBuilder().setTitle("Saisie libre").setView(b)
            .setPositiveButton("Suivant") { _, _ ->
                val v = abv.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                val k = kc.text.toString().replace(',', '.').toDoubleOrNull()
                val res = if (k != null) Math.max(0.0, k - v * 0.8 * 7) else 14.0
                pickFormat("", Dr(n.text.toString().trim().ifEmpty { "Boisson" } + " " + fmtAbv(v), v, genericFmts, res))
            }.setNegativeButton("Annuler", null).show()
    }

    private fun pickDrink(cat: String, list: List<Dr>) {
        a.dialogBuilder().setTitle(cat).setItems(list.map { it.name }.toTypedArray()) { _, i ->
            val d = list[i]
            if (d.abv < 0) {
                val f = a.field("Degré d'alcool (% vol., ex : 7,5)", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
                val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
                a.dialogBuilder().setTitle("Degré").setView(b)
                    .setPositiveButton("Suivant") { _, _ ->
                        val v = f.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                        pickFormat(cat, Dr(cat + " " + fmtAbv(v), v, d.fmts))
                    }.setNegativeButton("Annuler", null).show()
            } else pickFormat(cat, d)
        }.setNegativeButton("Retour") { _, _ -> pickCategory() }.show()
    }

    private fun pickFormat(cat: String, d0: Dr) {
        val d = if (d0.res >= 0) d0 else Dr(d0.name, d0.abv, d0.fmts, resFor(cat, d0.name))
        val labels = d.fmts.map { it.label } + "Autre quantité (en cl)"
        a.dialogBuilder().setTitle(d.name).setItems(labels.toTypedArray()) { _, i ->
            if (i < d.fmts.size) finish(d, d.fmts[i].ml, d.fmts[i].label)
            else {
                val f = a.field("Volume (cl)", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
                val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
                a.dialogBuilder().setTitle("Volume").setView(b)
                    .setPositiveButton("Suivant") { _, _ ->
                        val cl = f.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                        finish(d, Math.round(cl * 10).toInt(), fmtCl(Math.round(cl * 10).toInt()))
                    }.setNegativeButton("Annuler", null).show()
            }
        }.setNegativeButton("Annuler", null).show()
    }

    private fun finish(d: Dr, ml: Int, fmtLabel: String) {
        val b = LinearLayout(a); b.orientation = LinearLayout.VERTICAL; b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        b.addView(a.tv(d.name + " · " + fmtLabel + String.format(Locale.FRANCE, " · %.1f g d'alcool", ml * d.abv / 100.0 * 0.8), 13f, Pal.MUTED))
        val q = a.field("Nombre de verres identiques", "1", InputType.TYPE_CLASS_NUMBER)
        b.addView(q)
        b.addView(a.tv("Bu :", 14f, Pal.FG).also { it.setPadding(0, a.dp(10), 0, 0) })
        val times = listOf("Maintenant" to 0, "Il y a 30 min" to 30, "Il y a 1 h" to 60, "Il y a 2 h" to 120, "Il y a 3 h" to 180, "Il y a 5 h" to 300)
        val g = RadioGroup(a)
        for ((i, t) in times.withIndex()) { val r = RadioButton(a); r.text = t.first; r.id = 2000 + i; r.setTextColor(Pal.FG); g.addView(r) }
        g.check(2000)
        b.addView(g)
        a.dialogBuilder().setTitle("Ajouter").setView(b)
            .setPositiveButton("Ajouter") { _, _ ->
                val n = (q.text.toString().toIntOrNull() ?: 1).coerceIn(1, 30)
                val min = times[(g.checkedRadioButtonId - 2000).coerceIn(0, times.size - 1)].second
                post("/alc/add", JSONObject().put("name", d.name).put("ml", ml).put("abv", d.abv).put("qty", n).put("kcal", kcalOf(ml, n, d.abv, d.res)).put("ts", System.currentTimeMillis() - min * 60000L)) { ok ->
                    if (ok) onChanged?.invoke() else Toast.makeText(a, "Tablette injoignable ou pas à jour (v30)", Toast.LENGTH_LONG).show()
                }
            }.setNegativeButton("Annuler", null).show()
    }
}
