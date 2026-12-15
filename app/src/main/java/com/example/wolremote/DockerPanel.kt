package com.example.wolremote

import android.app.Activity
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject
import kotlin.concurrent.thread

// Contrôle de Docker depuis le téléphone : pause (pour jouer), reprise, redémarrage de la pile, redémarrage du moteur.
class DockerPanel(private val a: Activity, private val st: Settings) {
    val view = LinearLayout(a)
    private val info = a.tv("…", 13f, Pal.MUTED)
    private val btns = FlowRow(a, a.dp(8), a.dp(8))
    private var data = JSONObject()
    private var lastAt = 0L
    private var busy = false

    init {
        view.orientation = LinearLayout.VERTICAL
        view.addView(info)
        view.addView(btns)
        render()
    }

    private fun ctl(): JSONObject? = data.optJSONObject("ctl")
    private fun running() = ctl()?.optString("state") == "running"

    fun refresh() {
        val now = System.currentTimeMillis()
        if (busy || now - lastAt < (if (running()) 4000 else 15000)) return
        busy = true
        lastAt = now
        thread {
            try {
                val r = Net.call("GET", st.tablet() + "/docker/stack", timeout = 18000)
                if (r.ok) data = JSONObject(r.body)
            } catch (e: Exception) { data = JSONObject().put("engine", "unreachable") }
            busy = false
            a.runOnUiThread { render() }
        }
    }

    private fun send(action: String, mem: Int = 0) {
        info.text = "Envoi…"
        thread {
            val m = try {
                val r = Net.call("POST", st.tablet() + "/docker/ctl", json = JSONObject().put("pin", st.pin()).put("action", action).put("mem", mem).toString(), timeout = 25000)
                if (r.ok) JSONObject(r.body).optString("message", "OK") else "Erreur " + r.code + (if (r.code == 404) " : mets à jour la tablette (v24)" else "")
            } catch (e: Exception) { "Tablette injoignable" }
            lastAt = 0
            a.runOnUiThread { Toast.makeText(a, m, Toast.LENGTH_SHORT).show(); data = JSONObject(data.toString()).put("ctl", JSONObject().put("state", "running").put("msg", m)); render(); refresh() }
        }
    }

    private fun confirm(msg: String, action: String) {
        a.dialogBuilder().setMessage(msg).setPositiveButton("Oui") { _, _ -> send(action) }.setNegativeButton("Annuler", null).show()
    }

    private fun limitDialog() {
        val gb = intArrayOf(4, 6, 8, 12, 16)
        a.dialogBuilder().setTitle("Mémoire maximale de Docker").setItems(gb.map { "$it Go" + (if (it == 8) " (conseillé)" else "") }.toTypedArray()) { _, i ->
            a.dialogBuilder().setMessage("Limiter Docker à " + gb[i] + " Go de RAM et lui faire rendre la mémoire inutilisée au fur et à mesure ? Le réglage s'applique au prochain démarrage de Docker (utilise « Pause complète » puis « Reprendre » pour l'appliquer).")
                .setPositiveButton("Oui") { _, _ -> send("wslconfig", gb[i]) }.setNegativeButton("Annuler", null).show()
        }.setNegativeButton("Annuler", null).show()
    }

    // Noms des conteneurs arrêtés (ex. « 8 / 10 » : voir lesquels ne tournent pas)
    private fun downNames(): String {
        val d = data.optJSONArray("down") ?: return ""
        if (d.length() == 0) return ""
        return "\nArrêtés : " + (0 until d.length()).joinToString(", ") { d.optString(it) }
    }

    private fun render() {
        btns.removeAllViews()
        val eng = data.optString("engine")
        val tot = data.optInt("total")
        val run = data.optInt("running")
        val c = ctl()
        val labels = mapOf("pause" to "Pause en cours…", "resume" to "Reprise en cours…", "restart" to "Redémarrage en cours…", "engine" to "Redémarrage du moteur…",
            "deeppause" to "Pause complète (libération de la mémoire)…", "deepresume" to "Reprise complète (démarrage de Docker)…", "wslconfig" to "Réglage de la mémoire…")
        if (c != null && c.optString("state") == "running") {
            val msg = c.optString("msg")
            info.text = (labels[c.optString("action")] ?: "Opération en cours…") + (if (msg.isNotEmpty() && c.has("action")) " $msg" else "")
            return
        }
        val doneMsg = if (c != null && c.optString("state") == "done" && c.optString("action") == "wslconfig" && c.optString("msg").isNotEmpty()) "\n" + c.optString("msg") else ""
        info.text = when (eng) {
            "ok" -> if (tot == 0) "Docker : aucun conteneur" else if (run == 0) "Docker en pause : $tot conteneurs arrêtés" else "Docker : $run / $tot conteneurs en marche" + downNames()
            "hung" -> "Docker ne répond plus (moteur bloqué)"
            "off" -> "Docker est arrêté (mémoire libérée)"
            "unreachable" -> "PC ou tablette injoignable"
            else -> "…"
        } + (if (c != null && c.optString("state") == "error") " — dernière action en erreur : " + c.optString("msg") else "") + doneMsg
        if (eng == "ok") btns.addView(a.btn2("Pause complète (libère la RAM)", Pal.AMBER, 46) { confirm("Arrêter les conteneurs ET fermer Docker pour rendre toute sa mémoire au PC (jeu) ? Pour reprendre il faudra 1 à 2 minutes.", "deeppause") })
        if (eng == "off") btns.addView(a.btn2("Reprendre (relance Docker)", Pal.GREEN, 46) { confirm("Relancer Docker puis tous les conteneurs (1 à 2 minutes) ?", "deepresume") })
        if (eng == "ok" && run > 0) btns.addView(a.btn2("Pause rapide", Pal.AMBER, 46) { confirm("Arrêter Radarr, Sonarr, Prowlarr, qBittorrent et Jellyfin pour libérer le PC (jeu) ? Les téléchargements s'arrêtent.", "pause") })
        if (eng == "ok" && run < tot) btns.addView(a.btn2("Reprendre", Pal.GREEN, 46) { send("resume") })
        if (eng == "ok") btns.addView(a.btn2("Redémarrer la pile", Pal.FG, 46) { confirm("Redémarrer tous les conteneurs ?", "restart") })
        if (eng == "ok" || eng == "off") btns.addView(a.btn2("Limiter la mémoire de Docker", Pal.FG, 46) { limitDialog() })
        if (eng == "hung" || eng == "off" || eng == "ok") btns.addView(a.btn2("Redémarrer Docker", if (eng == "ok") Pal.FG else Pal.RED, 46) { confirm("Fermer et relancer Docker Desktop (1 à 3 minutes) ? À utiliser s'il est bloqué.", "engine") })
    }
}
