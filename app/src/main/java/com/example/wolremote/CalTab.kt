package com.example.wolremote

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

// Suivi des calories : photo du plat ou description, l'analyse est faite par Claude (via la tablette) et les calories sont comptées.
class CalTab(private val a: Activity, private val st: Settings) {
    val view = TouchScroll(a)
    private val col = LinearLayout(a)
    private val body = LinearLayout(a)
    private val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private var day = Calendar.getInstance()
    private var data = JSONObject()
    private var busy = false
    private var lastImage = ""     // dernière photo (base64) gardée pour « Corriger »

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

    private fun post(path: String, json: JSONObject, timeout: Int = 15000, done: (JSONObject?) -> Unit) {
        thread {
            val r = try {
                val x = Net.call("POST", st.tablet() + path, json = json.put("pin", st.pin()).toString(), timeout = timeout)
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

        // Jour : précédent / suivant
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

        // Total du jour
        val card = a.card()
        val over = kcal > goal
        card.addView(a.tv(fmt(kcal) + " / " + goal + " kcal", 28f, if (over) Pal.AMBER else Pal.FG).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD })
        card.addView(a.progress(((kcal * 100 / goal).toInt()).coerceIn(0, 100)))
        card.addView(a.tv("Protéines " + fmt(p) + " g · Glucides " + fmt(c) + " g · Lipides " + fmt(f) + " g", 13f, Pal.MUTED).also { it.setPadding(0, a.dp(8), 0, 0) })
        card.addView(a.tv(if (over) "Objectif dépassé de " + fmt(kcal - goal) + " kcal" else "Reste " + fmt(goal - kcal) + " kcal", 13f, if (over) Pal.AMBER else Pal.GREEN))
        body.addView(card)

        if (!data.optBoolean("haskey", false)) {
            body.addView(a.asCard(a.tv("Pour que l'appli compte toute seule les calories, ajoute une clé API Anthropic (console.anthropic.com) : touche « Configurer ». Elle reste stockée sur ta tablette.", 13f, Pal.AMBER)))
        }

        // Ajout
        val add = LinearLayout(a)
        add.addView(a.btn("Photo", Pal.BLUE, 52) { takePhoto() }, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.rightMargin = a.dp(4) })
        add.addView(a.btn2("Galerie", Pal.FG, 52) { pickPhoto() }, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.leftMargin = a.dp(4); it.rightMargin = a.dp(4) })
        add.addView(a.btn2("Décrire", Pal.FG, 52) { describe() }, LinearLayout.LayoutParams(0, WRAP, 1f).also { it.leftMargin = a.dp(4) })
        body.addView(add)

        // Repas du jour
        body.addView(a.section("Repas du jour"))
        if (items.length() == 0) body.addView(a.asCard(a.tv("Rien d'enregistré. Prends ton plat en photo ou décris-le.", 14f, Pal.MUTED)))
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val sub = o.str("qty") + (if (o.str("qty").isNotEmpty()) " · " else "") + "P " + fmt(o.optDouble("p")) + " · G " + fmt(o.optDouble("c")) + " · L " + fmt(o.optDouble("f"))
            body.addView(a.rowItem(o.str("name"), sub, o.optInt("kcal").toString() + " kcal") {
                a.dialogBuilder().setMessage("Supprimer « " + o.str("name") + " » ?")
                    .setPositiveButton("Supprimer") { _, _ ->
                        post("/cal/delete", JSONObject().put("date", dateStr()).put("id", o.optLong("id"))) { r -> if (r != null) { data = r; render() } }
                    }.setNegativeButton("Annuler", null).show()
            })
        }

        // 7 derniers jours
        val rec = data.optJSONArray("recent")
        if (rec != null && rec.length() > 1) {
            body.addView(a.section("Derniers jours"))
            val row = LinearLayout(a)
            row.gravity = Gravity.BOTTOM
            val last = (0 until rec.length()).map { rec.getJSONObject(it) }.takeLast(7)
            val mx = maxOf(goal, last.maxOf { it.optInt("kcal") }).toDouble()
            for (o in last) {
                val v = o.optInt("kcal")
                val col1 = LinearLayout(a)
                col1.orientation = LinearLayout.VERTICAL
                col1.gravity = Gravity.CENTER_HORIZONTAL
                col1.addView(a.tv(v.toString(), 10f, Pal.MUTED))
                val bar = View(a)
                bar.background = a.rounded(if (v > goal) Pal.AMBER else Pal.BLUE, 4)
                col1.addView(bar, LinearLayout.LayoutParams(a.dp(18), maxOf(a.dp(3), (a.dp(80) * v / mx).toInt())))
                col1.addView(a.tv(o.str("date").takeLast(5).replace('-', '/'), 10f, Pal.MUTED))
                row.addView(col1, LinearLayout.LayoutParams(0, WRAP, 1f))
            }
            body.addView(row)
        }

        body.addView(a.btn2("Configurer (clé API, objectif)", Pal.MUTED, 44) { configure() })
    }

    private fun configure() {
        val f = LinearLayout(a)
        f.orientation = LinearLayout.VERTICAL
        f.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val key = a.field(if (data.optBoolean("haskey")) "Clé API Anthropic (déjà enregistrée, laisse vide pour la garder)" else "Clé API Anthropic (sk-ant-…)", "")
        val goal = a.field("Objectif quotidien (kcal)", data.optInt("goal", 2000).toString(), InputType.TYPE_CLASS_NUMBER)
        f.addView(key); f.addView(goal)
        a.dialogBuilder().setTitle("Calories").setView(f)
            .setPositiveButton("Enregistrer") { _, _ ->
                post("/cal/config", JSONObject().put("key", key.text.toString().trim()).put("goal", goal.text.toString().toIntOrNull() ?: 2000).put("date", dateStr())) { r ->
                    if (r != null) { data = r; render() } else Toast.makeText(a, "Tablette injoignable (mets-la à jour en v25)", Toast.LENGTH_LONG).show()
                }
            }.setNegativeButton("Annuler", null).show()
    }

    // ---------- Saisie : photo, galerie, description ----------
    private fun takePhoto() {
        try {
            val dir = File(a.cacheDir, "photos"); dir.mkdirs()
            File(dir, "meal.jpg").delete()
            val uri = Uri.parse("content://com.example.wolremote.photo/meal.jpg")
            val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            i.putExtra(MediaStore.EXTRA_OUTPUT, uri)
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = android.content.ClipData.newRawUri("", uri)
            @Suppress("DEPRECATION") a.startActivityForResult(i, 81)
        } catch (e: Exception) { Toast.makeText(a, "Appareil photo indisponible : utilise « Galerie »", Toast.LENGTH_LONG).show() }
    }

    private fun pickPhoto() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
        @Suppress("DEPRECATION") a.startActivityForResult(Intent.createChooser(i, "Photo du plat"), 82)
    }

    private fun describe() {
        val f = a.field("Ex : 2 œufs au plat, 2 tranches de pain, un café avec sucre", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        f.minLines = 3
        val box = LinearLayout(a); box.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); box.addView(f)
        a.dialogBuilder().setTitle("Décris ton repas").setView(box)
            .setPositiveButton("Analyser") { _, _ -> val t = f.text.toString().trim(); if (t.isNotEmpty()) { lastImage = ""; analyze("", t) } }
            .setNegativeButton("Annuler", null).show()
    }

    fun onResult(req: Int, res: Int, d: Intent?) {
        if (res != Activity.RESULT_OK || (req != 81 && req != 82)) return
        thread {
            val b64 = try {
                val bmp = if (req == 81) decode(File(File(a.cacheDir, "photos"), "meal.jpg").absolutePath, null)
                          else decode(null, d?.data)
                bmp?.let { encode(it) }
            } catch (e: Exception) { null }
            a.runOnUiThread {
                if (b64 == null) Toast.makeText(a, "Photo illisible", Toast.LENGTH_LONG).show()
                else { lastImage = b64; analyze(b64, "") }
            }
        }
    }

    // Réduit la photo (1280 px max) et corrige l'orientation pour un envoi rapide
    private fun decode(path: String?, uri: Uri?): Bitmap? {
        fun open() = if (path != null) java.io.FileInputStream(path) else a.contentResolver.openInputStream(uri!!)!!
        val o = BitmapFactory.Options(); o.inJustDecodeBounds = true
        open().use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (o.outWidth / s > 2560 || o.outHeight / s > 2560) s *= 2
        val o2 = BitmapFactory.Options(); o2.inSampleSize = s
        var bmp = open().use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        val rot = try { open().use { android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1) } } catch (e: Exception) { 1 }
        val deg = when (rot) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f }
        val sc = 1280f / maxOf(bmp.width, bmp.height)
        val m = Matrix()
        if (sc < 1f) m.postScale(sc, sc)
        if (deg != 0f) m.postRotate(deg)
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        return bmp
    }

    private fun encode(b: Bitmap): String {
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 82, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun analyze(img: String, text: String) {
        val wait = a.dialogBuilder().setMessage("Analyse en cours… (10 à 30 s)").setCancelable(false).show()
        post("/cal/analyze", JSONObject().put("image", img).put("text", text), 100000) { r ->
            wait.dismiss()
            when {
                r == null -> Toast.makeText(a, "Tablette injoignable ou pas à jour (v25)", Toast.LENGTH_LONG).show()
                r.has("error") -> a.dialogBuilder().setMessage(r.optString("error")).setPositiveButton("OK", null).show()
                else -> result(r, img, text)
            }
        }
    }

    private fun result(r: JSONObject, img: String, text: String) {
        val items = r.optJSONArray("items") ?: JSONArray()
        if (items.length() == 0) {
            a.dialogBuilder().setMessage(r.optString("note").ifEmpty { "Aucun aliment reconnu." }).setPositiveButton("OK", null).show()
            return
        }
        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        val checks = ArrayList<CheckBox>()
        val total = a.tv("", 16f, Pal.FG)
        fun sum() {
            var k = 0
            for ((i, c) in checks.withIndex()) if (c.isChecked) k += items.getJSONObject(i).optInt("kcal")
            total.text = "Total : $k kcal"
        }
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val c = CheckBox(a)
            c.text = o.str("name") + (if (o.str("qty").isNotEmpty()) " (" + o.str("qty") + ")" else "") + " — " + o.optInt("kcal") + " kcal"
            c.setTextColor(Pal.FG)
            c.isChecked = true
            c.setOnCheckedChangeListener { _, _ -> sum() }
            checks.add(c); box.addView(c)
        }
        box.addView(total.also { it.setPadding(0, a.dp(10), 0, 0) })
        if (r.optString("note").isNotEmpty()) box.addView(a.tv(r.optString("note"), 12f, Pal.MUTED).also { it.setPadding(0, a.dp(6), 0, 0) })
        sum()
        val fr = LinearLayout(a); fr.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); fr.addView(box)
        a.dialogBuilder().setTitle("Résultat").setView(fr)
            .setPositiveButton("Ajouter") { _, _ ->
                val sel = JSONArray()
                for ((i, c) in checks.withIndex()) if (c.isChecked) sel.put(items.getJSONObject(i))
                post("/cal/save", JSONObject().put("date", dateStr()).put("items", sel)) { x -> if (x != null) { data = x; render() } else Toast.makeText(a, "Enregistrement impossible", Toast.LENGTH_LONG).show() }
            }
            .setNeutralButton("Corriger") { _, _ ->
                val f = a.field("Ex : c'est une portion de 300 g, sans sauce", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
                val bx = LinearLayout(a); bx.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); bx.addView(f)
                a.dialogBuilder().setTitle("Précise").setView(bx)
                    .setPositiveButton("Réanalyser") { _, _ -> analyze(img, (text + " " + f.text.toString()).trim()) }
                    .setNegativeButton("Annuler", null).show()
            }
            .setNegativeButton("Annuler", null).show()
    }
}
