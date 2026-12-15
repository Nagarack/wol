package com.example.wolremote

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.DashPathEffect
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

// Suivi du poids et calcul des calories maximales pour un déficit (Mifflin-St Jeor, 7700 kcal par kg).
class WeightTab(private val a: Activity, private val st: Settings) {
    val view = TouchScroll(a)
    private val col = LinearLayout(a)
    private val body = LinearLayout(a)
    private var data = JSONObject()
    private var busy = false
    private val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val human = SimpleDateFormat("d MMM yyyy", Locale.FRANCE)

    init {
        view.isFillViewport = true
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(a.title("Poids"))
        body.orientation = LinearLayout.VERTICAL
        col.addView(body)
        render()
    }

    private fun fk(v: Double) = String.format(Locale.FRANCE, "%.1f", v)

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            try {
                val r = Net.call("GET", st.tablet() + "/weight", timeout = 8000)
                if (r.ok) data = JSONObject(r.body)
            } catch (e: Exception) { }
            busy = false
            a.runOnUiThread { render() }
        }
    }

    private fun post(path: String, json: JSONObject) {
        thread {
            val r = try {
                val x = Net.call("POST", st.tablet() + path, json = json.put("pin", st.pin()).toString(), timeout = 12000)
                if (x.ok) JSONObject(x.body) else null
            } catch (e: Exception) { null }
            a.runOnUiThread {
                if (r != null) { data = r; render() } else Toast.makeText(a, "Tablette injoignable ou pas à jour (v29)", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun render() {
        body.removeAllViews()
        val pr = data.optJSONObject("profile") ?: JSONObject()
        val plan = data.optJSONObject("plan")
        val arr = data.optJSONArray("entries") ?: JSONArray()
        val ents = (0 until arr.length()).map { arr.getJSONObject(it) }
        val target = pr.optDouble("target", 0.0)

        val card = a.card()
        if (ents.isEmpty()) {
            card.addView(a.tv("Ajoute ta pesée du jour pour commencer le suivi.", 15f, Pal.AMBER))
        } else {
            val cur = ents.last().optDouble("kg")
            val start = ents.first().optDouble("kg")
            card.addView(a.tv(fk(cur) + " kg", 34f, Pal.FG).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD })
            val lost = start - cur
            card.addView(a.tv(
                if (ents.size < 2) "Première pesée" else if (lost > 0.05) "−" + fk(lost) + " kg depuis le " + SimpleDateFormat("d MMM", Locale.FRANCE).format(iso.parse(ents.first().str("date"))!!)
                else if (lost < -0.05) "+" + fk(-lost) + " kg depuis le début" else "Stable depuis le début", 14f, if (lost > 0.05) Pal.GREEN else if (lost < -0.05) Pal.AMBER else Pal.MUTED))
            val wk = ents.lastOrNull { iso.parse(it.str("date"))!!.time <= System.currentTimeMillis() - 6L * 86400000 }
            if (wk != null) {
                val d7 = wk.optDouble("kg") - cur
                card.addView(a.tv("7 derniers jours : " + (if (d7 >= 0) "−" else "+") + fk(Math.abs(d7)) + " kg", 13f, Pal.MUTED))
            }
            if (target > 0) {
                val rest = cur - target
                card.addView(a.tv(if (rest > 0) "Objectif " + fk(target) + " kg : encore " + fk(rest) + " kg" else "Objectif " + fk(target) + " kg atteint", 13f, if (rest > 0) Pal.FG else Pal.GREEN).also { it.setPadding(0, a.dp(6), 0, 0) })
                if (rest > 0) card.addView(a.progress(((start - cur) * 100 / Math.max(0.1, start - target)).toInt().coerceIn(0, 100)))
            }
        }
        body.addView(card)

        if (plan != null) {
            val c2 = a.card()
            c2.addView(a.tv(plan.optInt("goal").toString() + " kcal par jour maximum", 22f, Pal.BLUE).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD })
            c2.addView(a.tv("Dépense estimée : " + plan.optInt("tdee") + " kcal par jour (métabolisme de base " + plan.optInt("bmr") + " kcal). Déficit : " + plan.optInt("deficit") + " kcal par jour, soit environ " + fk(plan.optInt("deficit") * 7 / 7700.0) + " kg par semaine.", 13f, Pal.MUTED))
            val wks = if (plan.has("weeks") && !plan.isNull("weeks")) plan.optDouble("weeks") else 0.0
            if (wks > 0) {
                val cal = Calendar.getInstance(); cal.add(Calendar.DAY_OF_YEAR, Math.round(wks * 7).toInt())
                c2.addView(a.tv("À ce rythme : objectif vers le " + human.format(cal.time) + " (environ " + Math.round(wks) + " semaines).", 13f, Pal.FG).also { it.setPadding(0, a.dp(6), 0, 0) })
            }
            if (plan.optBoolean("limited")) c2.addView(a.tv("Plancher de sécurité appliqué (1 500 kcal pour un homme, 1 200 pour une femme) : le rythme choisi est trop rapide.", 12f, Pal.AMBER).also { it.setPadding(0, a.dp(6), 0, 0) })
            body.addView(c2)
        } else {
            body.addView(a.asCard(a.tv("Renseigne « Mon objectif » (âge, taille, activité, poids visé) et une pesée : l'appli calcule alors tes calories maximales par jour.", 14f, Pal.MUTED)))
        }

        if (ents.size >= 2) {
            val shown = ents.takeLast(60)
            val chart = object : View(a) {
                override fun onDraw(c: Canvas) {
                    val w = width.toFloat(); val h = height.toFloat()
                    val padL = a.dp(34).toFloat(); val padR = a.dp(6).toFloat(); val padT = a.dp(8).toFloat(); val padB = a.dp(18).toFloat()
                    val vals = shown.map { it.optDouble("kg") }
                    var mn = vals.min(); var mx = vals.max()
                    if (target > 0) { mn = Math.min(mn, target); mx = Math.max(mx, target) }
                    mn -= 0.5; mx += 0.5
                    fun px(i: Int) = padL + (w - padL - padR) * (if (vals.size == 1) 0.5f else i / (vals.size - 1).toFloat())
                    fun py(v: Double) = (padT + (h - padT - padB) * (1 - (v - mn) / (mx - mn))).toFloat()
                    val grid = Paint(Paint.ANTI_ALIAS_FLAG); grid.color = Pal.BORDER; grid.strokeWidth = a.dp(1).toFloat()
                    val txt = Paint(Paint.ANTI_ALIAS_FLAG); txt.color = Pal.MUTED; txt.textSize = a.dp(10).toFloat()
                    c.drawLine(padL, padT, padL, h - padB, grid); c.drawLine(padL, h - padB, w - padR, h - padB, grid)
                    c.drawText(fk(mx), 0f, padT + a.dp(8), txt); c.drawText(fk(mn), 0f, h - padB, txt)
                    c.drawText(shown.first().str("date").takeLast(5).replace('-', '/'), padL, h - a.dp(3), txt)
                    val endLbl = shown.last().str("date").takeLast(5).replace('-', '/')
                    c.drawText(endLbl, w - padR - txt.measureText(endLbl), h - a.dp(3), txt)
                    if (target > 0) {
                        val tp = Paint(Paint.ANTI_ALIAS_FLAG); tp.color = Pal.GREEN; tp.strokeWidth = a.dp(1).toFloat(); tp.style = Paint.Style.STROKE
                        tp.pathEffect = DashPathEffect(floatArrayOf(a.dp(5).toFloat(), a.dp(4).toFloat()), 0f)
                        val p = Path(); p.moveTo(padL, py(target)); p.lineTo(w - padR, py(target)); c.drawPath(p, tp)
                    }
                    val lp = Paint(Paint.ANTI_ALIAS_FLAG); lp.color = Pal.BLUE; lp.strokeWidth = a.dp(2).toFloat(); lp.style = Paint.Style.STROKE
                    val path = Path()
                    for (i in vals.indices) { if (i == 0) path.moveTo(px(i), py(vals[i])) else path.lineTo(px(i), py(vals[i])) }
                    c.drawPath(path, lp)
                    val dot = Paint(Paint.ANTI_ALIAS_FLAG); dot.color = Pal.BLUE
                    for (i in vals.indices) c.drawCircle(px(i), py(vals[i]), a.dp(3).toFloat(), dot)
                }
            }
            body.addView(a.section("Évolution"))
            body.addView(chart, LinearLayout.LayoutParams(MATCH, a.dp(170)))
        }

        if (ents.size >= 2) {
            // Variation par semaine sur les 8 dernières semaines : barre verte = perte, orange = prise
            val day = 86400000L
            val times = ents.map { iso.parse(it.str("date"))!!.time }
            fun wAt(t: Long): Double? { var r: Double? = null; for (i in ents.indices) if (times[i] <= t) r = ents[i].optDouble("kg"); return r }
            val cal0 = Calendar.getInstance(); cal0.set(Calendar.HOUR_OF_DAY, 23); cal0.set(Calendar.MINUTE, 59)
            val endNow = cal0.timeInMillis
            val ends = (0..8).map { endNow - (8 - it) * 7 * day }
            val weeks = (1..8).map { k ->
                val w0 = wAt(ends[k - 1]); val w1 = wAt(ends[k])
                Pair(ends[k], if (w0 != null && w1 != null) w0 - w1 else null)
            }
            if (weeks.any { it.second != null }) {
                val bars = object : View(a) {
                    override fun onDraw(c: Canvas) {
                        val w = width.toFloat(); val h = height.toFloat()
                        val top = a.dp(16).toFloat(); val bot = a.dp(16).toFloat()
                        val mid = top + (h - top - bot) / 2f
                        val mx = Math.max(0.5, weeks.mapNotNull { it.second }.maxOf { Math.abs(it) })
                        val txt = Paint(Paint.ANTI_ALIAS_FLAG); txt.color = Pal.MUTED; txt.textSize = a.dp(10).toFloat(); txt.textAlign = Paint.Align.CENTER
                        val line = Paint(); line.color = Pal.BORDER; line.strokeWidth = a.dp(1).toFloat()
                        c.drawLine(0f, mid, w, mid, line)
                        val slot = w / weeks.size
                        val fmtD = SimpleDateFormat("d/MM", Locale.FRANCE)
                        for ((i, wk) in weeks.withIndex()) {
                            val cx = slot * i + slot / 2
                            c.drawText(fmtD.format(Date(wk.first)), cx, h - a.dp(3), txt)
                            val v = wk.second ?: continue
                            val half = (h - top - bot) / 2f
                            val len = (Math.abs(v) / mx * half).toFloat().coerceAtLeast(a.dp(2).toFloat())
                            val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = if (v >= 0) Pal.GREEN else Pal.AMBER
                            val bw = slot * 0.55f
                            if (v >= 0) c.drawRoundRect(cx - bw / 2, mid - len, cx + bw / 2, mid, a.dp(4).toFloat(), a.dp(4).toFloat(), p)
                            else c.drawRoundRect(cx - bw / 2, mid, cx + bw / 2, mid + len, a.dp(4).toFloat(), a.dp(4).toFloat(), p)
                            val lbl = (if (v >= 0) "−" else "+") + String.format(Locale.FRANCE, "%.1f", Math.abs(v))
                            c.drawText(lbl, cx, if (v >= 0) mid - len - a.dp(3) else mid + len + a.dp(11), txt)
                        }
                    }
                }
                body.addView(a.section("Perte par semaine (kg)"))
                body.addView(bars, LinearLayout.LayoutParams(MATCH, a.dp(150)))
            }
        }

        body.addView(a.btn("Peser aujourd'hui", Pal.BLUE, 52) { weigh() })
        body.addView(a.btn2("Mon objectif et mon profil", Pal.FG, 48) { profile() })

        if (ents.isNotEmpty()) {
            body.addView(a.section("Pesées"))
            for (o in ents.takeLast(15).reversed()) {
                val d = iso.parse(o.str("date"))!!
                body.addView(a.rowItem(fk(o.optDouble("kg")) + " kg", SimpleDateFormat("EEEE d MMMM", Locale.FRANCE).format(d), "✕") {
                    a.dialogBuilder().setMessage("Supprimer la pesée du " + human.format(d) + " ?").setPositiveButton("Supprimer") { _, _ ->
                        post("/weight/delete", JSONObject().put("date", o.str("date")))
                    }.setNegativeButton("Annuler", null).show()
                })
            }
        }
        body.addView(a.tv("Calcul indicatif (formule de Mifflin-St Jeor, 7 700 kcal par kg perdu). Pèse-toi le matin, à jeun, dans les mêmes conditions : le poids varie de 1 à 2 kg selon l'eau et le sel. En cas de maladie, de grossesse ou de perte importante, demande l'avis d'un médecin.", 11f, Pal.MUTED).also { it.setPadding(a.dp(2), a.dp(10), a.dp(2), 0) })
    }

    private fun weigh() {
        val ents = data.optJSONArray("entries")
        val last = if (ents != null && ents.length() > 0) fk(ents.getJSONObject(ents.length() - 1).optDouble("kg")).replace(',', '.') else ""
        val f = a.field("Poids (kg)", last, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
        a.dialogBuilder().setTitle("Pesée du jour").setView(b)
            .setPositiveButton("Enregistrer") { _, _ ->
                val kg = f.text.toString().replace(',', '.').toDoubleOrNull() ?: return@setPositiveButton
                post("/weight/add", JSONObject().put("date", iso.format(Date())).put("kg", kg))
            }.setNegativeButton("Annuler", null).show()
    }

    private fun profile() {
        val pr = data.optJSONObject("profile") ?: JSONObject()
        fun num(k: String) = if (pr.optDouble(k, 0.0) > 0) fk(pr.optDouble(k)).replace(',', '.').removeSuffix(".0") else ""
        val b = LinearLayout(a); b.orientation = LinearLayout.VERTICAL; b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val g = RadioGroup(a); g.orientation = RadioGroup.HORIZONTAL
        val rm = RadioButton(a); rm.text = "Homme"; rm.id = 3001; rm.setTextColor(Pal.FG)
        val rf = RadioButton(a); rf.text = "Femme"; rf.id = 3002; rf.setTextColor(Pal.FG)
        g.addView(rm); g.addView(rf); g.check(if (pr.optString("sex") == "f") 3002 else 3001)
        val age = a.field("Âge", num("age"), InputType.TYPE_CLASS_NUMBER)
        val cm = a.field("Taille (cm)", num("cm"), InputType.TYPE_CLASS_NUMBER)
        val tg = a.field("Poids visé (kg)", num("target"), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        listOf<View>(g, age, cm, tg).forEach { b.addView(it) }
        a.dialogBuilder().setTitle("Mon profil").setView(b)
            .setPositiveButton("Suivant") { _, _ ->
                val j = JSONObject().put("sex", if (g.checkedRadioButtonId == 3002) "f" else "m")
                age.text.toString().toIntOrNull()?.let { j.put("age", it) }
                cm.text.toString().toIntOrNull()?.let { j.put("cm", it) }
                tg.text.toString().replace(',', '.').toDoubleOrNull()?.let { j.put("target", it) }
                activity(j)
            }.setNegativeButton("Annuler", null).show()
    }

    private fun activity(j: JSONObject) {
        val labels = arrayOf("Sédentaire (bureau, peu de sport)", "Légèrement actif (1 à 3 séances par semaine)", "Actif (3 à 5 séances par semaine)", "Très actif (6 à 7 séances ou métier physique)")
        val vals = doubleArrayOf(1.2, 1.375, 1.55, 1.725)
        a.dialogBuilder().setTitle("Niveau d'activité").setItems(labels) { _, i -> j.put("act", vals[i]); pace(j) }
            .setNegativeButton("Annuler", null).show()
    }

    private fun pace(j: JSONObject) {
        val labels = arrayOf("Lent : 0,25 kg par semaine", "Modéré : 0,5 kg par semaine (conseillé)", "Soutenu : 0,75 kg par semaine", "Rapide : 1 kg par semaine (déconseillé longtemps)")
        val vals = doubleArrayOf(0.25, 0.5, 0.75, 1.0)
        a.dialogBuilder().setTitle("Rythme de perte").setItems(labels) { _, i -> j.put("pace", vals[i]); post("/weight/profile", j) }
            .setNegativeButton("Annuler", null).show()
    }
}
