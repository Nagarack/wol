package com.example.wolremote

import android.app.Activity
import android.text.InputType
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

// Programmes à lancer sur le PC (dans la session ouverte). La liste est gardée sur la tablette.
class Programs(private val a: Activity, private val st: Settings) {
    val view = LinearLayout(a)
    private val btns = FlowRow(a, a.dp(8), a.dp(8))
    private val info = a.tv("", 12f, Pal.MUTED)
    private var items = JSONArray()
    private var loaded = false

    init {
        view.orientation = LinearLayout.VERTICAL
        view.addView(a.section("Programmes"))
        view.addView(btns)
        view.addView(info)
        try { items = JSONArray(st.get("progCache").ifEmpty { "[]" }) } catch (e: Exception) { }
        render()
    }

    fun refresh() {
        if (loaded) return
        thread {
            try {
                val r = Net.call("GET", st.tablet() + "/programs", timeout = 6000)
                if (r.ok) {
                    items = JSONObject(r.body).optJSONArray("items") ?: JSONArray()
                    st.put("progCache", items.toString())
                    loaded = true
                }
            } catch (e: Exception) { }
            a.runOnUiThread { render() }
        }
    }

    private fun save() {
        st.put("progCache", items.toString())
        render()
        thread {
            val ok = try { Net.call("POST", st.tablet() + "/programs", json = JSONObject().put("pin", st.pin()).put("items", items).toString(), timeout = 8000).ok } catch (e: Exception) { false }
            if (!ok) a.runOnUiThread { Toast.makeText(a, "Tablette injoignable : liste non enregistrée", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun render() {
        btns.removeAllViews()
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val b = a.btn2(o.str("name").ifEmpty { o.str("path").substringAfterLast('\\') }, Pal.FG, 46) { launch(o) }
            b.setOnLongClickListener { edit(i); true }
            btns.addView(b)
        }
        btns.addView(a.btn2("+ Ajouter", Pal.BLUE, 46) { edit(null) })
        info.text = if (items.length() == 0) "Ajoute un programme : nom + chemin du fichier sur le PC. Appui long sur un bouton pour le modifier." else "Appui long pour modifier ou supprimer."
    }

    private fun launch(o: JSONObject) {
        info.text = "Lancement de " + o.str("name") + "…"
        thread {
            val m = try {
                val r = Net.call("POST", st.tablet() + "/run", json = JSONObject().put("pin", st.pin()).put("path", o.str("path")).put("args", o.str("args")).put("admin", o.optBoolean("admin")).put("clickx", o.optDouble("clickx", 0.0)).put("clicky", o.optDouble("clicky", 0.0)).toString(), timeout = 30000)
                if (r.ok) JSONObject(r.body).optString("message", "OK") else "Erreur " + r.code + (if (r.code == 404) " : mets à jour le serveur de la tablette (v21)" else "")
            } catch (e: Exception) { "Tablette injoignable" }
            a.runOnUiThread { info.text = m }
        }
    }

    private fun edit(i: Int?) {
        val o = if (i != null) items.getJSONObject(i) else JSONObject()
        val f = LinearLayout(a)
        f.orientation = LinearLayout.VERTICAL
        f.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val name = a.field("Nom (ex : Steam)", o.str("name"), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val path = a.field("Chemin sur le PC (ex : C:\\Program Files (x86)\\Steam\\steam.exe)", o.str("path"), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val args = a.field("Arguments (facultatif)", o.str("args"), InputType.TYPE_CLASS_TEXT)
        val admin = android.widget.CheckBox(a)
        admin.text = "Exécuter en administrateur (sans demande UAC)"
        admin.setTextColor(Pal.FG)
        admin.isChecked = o.optBoolean("admin")
        val cx = o.optDouble("clickx", 0.0); val cy = o.optDouble("clicky", 0.0)
        val click = a.field("Clic auto sur la fenêtre : x,y en % (ex : 84.4,90.7) — facultatif", if (cx > 0 && cy > 0) "$cx,$cy" else "", InputType.TYPE_CLASS_TEXT)
        f.addView(name); f.addView(path); f.addView(args); f.addView(admin); f.addView(click)
        val b = a.dialogBuilder().setTitle(if (i == null) "Nouveau programme" else "Modifier").setView(f)
            .setPositiveButton("Enregistrer") { _, _ ->
                val p = path.text.toString().trim().trim('"')
                if (p.isEmpty()) return@setPositiveButton
                o.put("name", name.text.toString().trim()).put("path", p).put("args", args.text.toString().trim())
                val pc = click.text.toString().split(",").mapNotNull { it.trim().toDoubleOrNull() }
                o.put("admin", admin.isChecked || pc.size == 2)
                o.put("clickx", if (pc.size == 2) pc[0] else 0.0).put("clicky", if (pc.size == 2) pc[1] else 0.0)
                if (i == null) items.put(o)
                save()
            }
            .setNegativeButton("Annuler", null)
        if (i == null) b.setNeutralButton("Préréglage Delta Force") { _, _ ->
            o.put("name", "Delta Force").put("path", "C:\\Delta Force\\launcher\\df_launcher_global.exe").put("args", "")
                .put("admin", true).put("clickx", 84.4).put("clicky", 90.7)
            items.put(o)
            save()
        }
        if (i != null) b.setNeutralButton("Supprimer") { _, _ ->
            val n = JSONArray()
            for (k in 0 until items.length()) if (k != i) n.put(items.get(k))
            items = n
            save()
        }
        b.show()
    }
}
