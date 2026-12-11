package com.example.wolremote

import android.app.Activity
import android.graphics.Color
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.concurrent.thread

// Récap des statistiques YouTube et TikTok (2 comptes par plateforme). La tablette récupère et mémorise les chiffres.
object Stats {
    private fun fmt(n: Long): String = when {
        n >= 1_000_000 -> String.format(Locale.FRANCE, "%.1f M", n / 1_000_000.0)
        n >= 10_000 -> String.format(Locale.FRANCE, "%.1f k", n / 1000.0)
        else -> NumberFormat.getInstance(Locale.FRANCE).format(n)
    }

    private fun delta(label: String, v: Any?): String {
        if (v == null || v == JSONObject.NULL) return ""
        val n = (v as? Number)?.toLong() ?: return ""
        return label + " " + (if (n > 0) "+" else "") + fmt(n)
    }

    fun open(a: Activity, st: Settings) {
        val body = LinearLayout(a)
        body.orientation = LinearLayout.VERTICAL
        val d = a.bigDialog("Statistiques", body, "Fermer")
        val info = a.tv("Chargement…", 12f, Pal.MUTED)
        var data = JSONObject()

        fun render() {
            body.removeAllViews()
            body.addView(info)
            val items = data.optJSONArray("items") ?: JSONArray()
            if (items.length() == 0) {
                body.addView(a.asCard(a.tv("Aucun compte configuré. Appuie sur « Configurer » pour ajouter tes 2 chaînes YouTube et tes 2 comptes TikTok.", 14f, Pal.MUTED)))
            }
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                val yt = o.str("platform") == "youtube"
                val c = a.card()
                c.addView(a.tv((if (yt) "YouTube" else "TikTok") + " · " + o.str("handle"), 12f, if (yt) Pal.RED else Pal.PURPLE))
                c.addView(a.tv(o.str("name").ifEmpty { o.str("handle") }, 17f, Pal.FG))
                if (o.has("followers") && !o.isNull("followers")) {
                    c.addView(a.tv(fmt(o.getLong("followers")) + " abonnés", 26f, Pal.FG))
                    val ds = listOf(delta("24 h", o.opt("d1")), delta("7 j", o.opt("d7"))).filter { it.isNotEmpty() }
                    if (ds.isNotEmpty()) c.addView(a.tv(ds.joinToString("   "), 13f, Pal.GREEN))
                    val line = if (yt) "${fmt(o.optLong("views"))} vues · ${o.optLong("videos")} vidéos" + (o.opt("v7").let { v -> if (v is Number) " · " + delta("7 j", v) + " vues" else "" })
                    else "${fmt(o.optLong("likes"))} likes · ${o.optLong("videos")} vidéos" + (o.opt("v7").let { v -> if (v is Number) " · " + delta("7 j", v) + " likes" else "" })
                    c.addView(a.tv(line, 13f, Pal.MUTED))
                    val rec = o.optJSONArray("recent")
                    if (rec != null && rec.length() > 0) {
                        c.addView(a.tv("Dernières vidéos", 12f, Pal.MUTED).also { it.setPadding(0, a.dp(8), 0, 0) })
                        for (k in 0 until rec.length()) {
                            val r = rec.getJSONObject(k)
                            c.addView(a.tv("• ${r.str("title")} — ${fmt(r.optLong("views"))} vues", 12f, Pal.FG))
                        }
                    }
                }
                if (o.str("error").isNotEmpty()) c.addView(a.tv("⚠ " + o.str("error"), 12f, Pal.AMBER))
                body.addView(c)
            }
            val ts = (0 until items.length()).map { items.getJSONObject(it).optLong("ts") }.filter { it > 0 }.maxOrNull()
            info.text = if (ts != null) "Mis à jour " + android.text.format.DateUtils.getRelativeTimeSpanString(ts * 1000).toString().lowercase() + " (la tablette actualise toutes les 3 h)" else ""
            body.addView(a.btn2("Actualiser maintenant", Pal.FG, 48) { load(a, st, true) { data = it; render() } })
            body.addView(a.btn2("Configurer", Pal.BLUE, 48) { configure(a, st, data) { data = it; render() } })
        }

        load(a, st, false) { data = it; render() }
        render()
        d.setOnDismissListener { }
    }

    private fun load(a: Activity, st: Settings, refresh: Boolean, done: (JSONObject) -> Unit) {
        thread {
            val r = try {
                if (refresh) Net.call("POST", st.tablet() + "/stats/refresh", json = JSONObject().put("pin", st.pin()).toString(), timeout = 90000)
                else Net.call("GET", st.tablet() + "/stats", timeout = 8000)
            } catch (e: Exception) { null }
            a.runOnUiThread {
                if (r != null && r.ok) done(JSONObject(r.body))
                else Toast.makeText(a, if (r != null && r.code == 404) "Mets à jour le serveur de la tablette (v22)" else "Tablette injoignable", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun configure(a: Activity, st: Settings, data: JSONObject, done: (JSONObject) -> Unit) {
        val accs = data.optJSONArray("accounts") ?: JSONArray()
        fun get(pf: String, n: Int): String {
            var k = 0
            for (i in 0 until accs.length()) { val o = accs.getJSONObject(i); if (o.str("platform") == pf) { if (k == n) return o.str("handle"); k++ } }
            return ""
        }
        val f = LinearLayout(a)
        f.orientation = LinearLayout.VERTICAL
        f.setPadding(a.dp(20), a.dp(8), a.dp(20), 0)
        val key = a.field(if (data.optBoolean("haskey")) "Clé API YouTube (déjà enregistrée, laisse vide pour la garder)" else "Clé API YouTube (Google Cloud, gratuite)", "")
        val y1 = a.field("YouTube 1 (ex : @machaine)", get("youtube", 0))
        val y2 = a.field("YouTube 2", get("youtube", 1))
        val t1 = a.field("TikTok 1 (ex : moncompte)", get("tiktok", 0))
        val t2 = a.field("TikTok 2", get("tiktok", 1))
        listOf(key, y1, y2, t1, t2).forEach { f.addView(it) }
        a.dialogBuilder().setTitle("Comptes suivis").setView(f)
            .setPositiveButton("Enregistrer") { _, _ ->
                val arr = JSONArray()
                fun add(pf: String, v: String) { if (v.trim().isNotEmpty()) arr.put(JSONObject().put("platform", pf).put("handle", v.trim())) }
                add("youtube", y1.text.toString()); add("youtube", y2.text.toString())
                add("tiktok", t1.text.toString()); add("tiktok", t2.text.toString())
                Toast.makeText(a, "Récupération des chiffres…", Toast.LENGTH_SHORT).show()
                thread {
                    val r = try { Net.call("POST", st.tablet() + "/stats/config", json = JSONObject().put("pin", st.pin()).put("ytkey", key.text.toString().trim()).put("accounts", arr).toString(), timeout = 90000) } catch (e: Exception) { null }
                    a.runOnUiThread {
                        if (r != null && r.ok) done(JSONObject(r.body)) else Toast.makeText(a, "Échec de l'enregistrement", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Annuler", null).show()
    }
}
