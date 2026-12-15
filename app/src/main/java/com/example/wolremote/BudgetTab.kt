package com.example.wolremote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread

// Budget : relevés bancaires (CSV, OFX, QIF) importés dans la tablette, solde, épargne mensuelle et date d'achat des articles de la liste.
// Les données restent sur la tablette (jamais sur GitHub) et ne sont lues qu'avec le code PIN.
class BudgetTab(private val a: Activity, private val st: Settings) {
    val view = TouchScroll(a)
    private val col = LinearLayout(a)
    private val body = LinearLayout(a)
    private var data = JSONObject()
    private var loaded = false
    private var busy = false
        private val REQ = 73

    init {
        view.isFillViewport = true
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(28))
        view.addView(col)
        col.addView(a.title("Budget"))
        body.orientation = LinearLayout.VERTICAL
        col.addView(body)
        render()
    }

    private fun eur(v: Double) = String.format(Locale.FRANCE, "%,.0f €", v)
    private fun eurS(v: Double) = (if (v >= 0) "+" else "−") + eur(Math.abs(v))

    fun refresh() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && st.get("kBudRem") != "0" && st.get("budPerm") != "1") {
            st.put("budPerm", "1")
            if (a.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                a.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 6)
        }
        if (busy) return
        post("/budget/get", JSONObject()) { }
    }

    private fun post(path: String, json: JSONObject, timeout: Int = 15000, done: (JSONObject?) -> Unit) {
        busy = true
        thread {
            val r = try {
                val x = Net.call("POST", st.tablet() + path, json = json.put("pin", st.pin()).toString(), timeout = timeout)
                if (x.ok) JSONObject(x.body) else null
            } catch (e: Exception) { null }
            a.runOnUiThread {
                busy = false
                if (r != null && !r.has("error")) { data = r; loaded = true; render() }
                done(r)
            }
        }
    }

    private fun render() {
        body.removeAllViews()
        val accounts = data.optJSONArray("accounts") ?: JSONArray()
        val wish = data.optJSONArray("wish") ?: JSONArray()
        val hasBal = !data.isNull("balance") && data.has("balance")

        val card = a.card()
        if (!loaded) {
            card.addView(a.tv("Chargement…", 15f, Pal.MUTED))
        } else if (accounts.length() == 0) {
            card.addView(a.tv("Aucun relevé importé. Exporte tes opérations depuis le site de ta banque (CSV, OFX ou QIF), puis touche « Importer un relevé ».", 14f, Pal.MUTED))
        } else {
            if (hasBal) {
                card.addView(a.tv(eur(data.optDouble("balance")), 34f, Pal.FG).also { it.typeface = android.graphics.Typeface.DEFAULT_BOLD })
                card.addView(a.tv("Solde total", 12f, Pal.MUTED))
                val av = data.optDouble("available")
                card.addView(a.tv("Disponible : " + eur(av) + (if (data.optDouble("reserve") > 0) " (réserve de " + eur(data.optDouble("reserve")) + " retirée)" else ""), 14f, if (av >= 0) Pal.GREEN else Pal.RED).also { it.setPadding(0, a.dp(6), 0, 0) })
            } else {
                card.addView(a.tv("Solde inconnu : touche un compte ci-dessous pour saisir son solde actuel.", 14f, Pal.AMBER))
            }
            if (!data.isNull("save")) {
                val sv = data.optDouble("save")
                card.addView(a.tv("Épargne moyenne : " + eurS(sv) + " par mois (3 derniers mois complets)", 13f, if (sv >= 0) Pal.GREEN else Pal.AMBER).also { it.setPadding(0, a.dp(4), 0, 0) })
            } else if (accounts.length() > 0) {
                card.addView(a.tv("Épargne mensuelle : il faut au moins un mois complet d'opérations.", 12f, Pal.MUTED))
            }
        }
        body.addView(card)

        for (i in 0 until accounts.length()) {
            val ac = accounts.getJSONObject(i)
            val name = ac.str("name")
            val bal = if (ac.isNull("balance")) "solde à saisir" else eur(ac.optDouble("balance"))
            body.addView(a.rowItem(name, ac.optInt("count").toString() + " opérations" + (if (ac.str("last").isNotEmpty()) " · dernière : " + ac.str("last").takeLast(5).let { it.substring(3) + "/" + it.substring(0, 2) } else ""), bal) { setBalance(name) })
        }

        body.addView(a.btn("Importer un relevé", Pal.BLUE, 52) { pickFile() })
        val remOn = st.get("kBudRem") != "0"
        body.addView(a.btn2("Rappel chaque lundi à 9 h : " + (if (remOn) "activé" else "désactivé"), Pal.MUTED, 44) {
            st.put("kBudRem", if (remOn) "0" else "1")
            BudgetReminder.schedule(a)
            if (!remOn && android.os.Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                a.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 6)
            render()
        })
        body.addView(a.btn2("Réserve de sécurité : " + eur(data.optDouble("reserve", 0.0)), Pal.FG, 48) { setReserve() })

        if (wish.length() > 0) {
            body.addView(a.section("Mes achats"))
            var prio: JSONObject? = null
            for (i in 0 until wish.length()) {
                val w = wish.getJSONObject(i)
                if (w.optBoolean("prio")) prio = w
                val sub = when (w.str("status")) {
                    "now" -> "Achetable maintenant"
                    "later" -> "Achetable vers " + SimpleDateFormat("MMMM yyyy", Locale.FRANCE).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(w.str("when"))!!)
                    "never" -> "Épargne insuffisante pour le moment"
                    else -> "Saisis ton solde pour le savoir"
                }
                body.addView(a.rowItem((if (w.optBoolean("prio")) "★ " else "") + w.str("name"), sub, eur(w.optDouble("price"))) { prioDialog(w) })
            }
            if (prio != null && hasBal) {
                body.addView(a.tv("Objectif prioritaire : " + prio.str("name") + " (" + (prio.optDouble("progress") * 100).toInt() + " %)", 13f, Pal.MUTED).also { it.setPadding(a.dp(2), a.dp(8), 0, 0) })
                body.addView(a.progress((prio.optDouble("progress") * 100).toInt().coerceIn(0, 100)))
            }
            body.addView(a.tv("Les achats sont comptés l'un après l'autre (le premier d'abord), pour ne pas dépenser deux fois la même somme. Touche un article pour en faire l'objectif prioritaire.", 11f, Pal.MUTED).also { it.setPadding(a.dp(2), a.dp(6), a.dp(2), 0) })
        } else if (loaded) {
            body.addView(a.section("Mes achats"))
            body.addView(a.asCard(a.tv("Ajoute des articles avec un prix dans l'onglet Achats : ils apparaîtront ici avec leur date d'achat estimée.", 14f, Pal.MUTED)))
        }

        val months = data.optJSONArray("months")
        if (months != null && months.length() > 0) {
            body.addView(a.section("Mois par mois"))
            for (i in months.length() - 1 downTo 0) {
                val m = months.getJSONObject(i)
                val d = SimpleDateFormat("yyyy-MM", Locale.US).parse(m.str("month"))!!
                body.addView(a.rowItem(SimpleDateFormat("MMMM yyyy", Locale.FRANCE).format(d), "Entrées " + eur(m.optDouble("in")) + " · Sorties " + eur(m.optDouble("out")), eurS(m.optDouble("net"))) { })
            }
        }
        val cats = data.optJSONArray("cats")
        if (cats != null && cats.length() > 0) {
            body.addView(a.section("Dépenses des 30 derniers jours"))
            for (i in 0 until cats.length()) { val c = cats.getJSONObject(i); body.addView(a.rowItem(c.str("cat"), "", eur(c.optDouble("amount"))) { }) }
        }
        if (accounts.length() > 0) body.addView(a.btn2("Effacer les données bancaires", Pal.RED, 44) {
            a.dialogBuilder().setMessage("Effacer tous les relevés importés et les soldes de la tablette ? (Tes achats ne sont pas touchés.)")
                .setPositiveButton("Effacer") { _, _ -> post("/budget/clear", JSONObject()) { } }.setNegativeButton("Annuler", null).show()
        })
        body.addView(a.tv("Tes données bancaires restent sur la tablette, protégées par ton code PIN. Rien n'est envoyé sur Internet ni sur GitHub.", 11f, Pal.MUTED).also { it.setPadding(a.dp(2), a.dp(10), a.dp(2), 0) })
    }

    // ---------- Actions ----------
    private fun prioDialog(w: JSONObject) {
        val isPrio = w.optBoolean("prio")
        a.dialogBuilder().setTitle(w.str("name")).setMessage(eur(w.optDouble("price")))
            .setPositiveButton(if (isPrio) "Retirer la priorité" else "Objectif prioritaire") { _, _ ->
                post("/budget/config", JSONObject().put("prio", if (isPrio) JSONObject.NULL else w.opt("id"))) { }
            }.setNegativeButton("Fermer", null).show()
    }

    private fun setReserve() {
        val f = a.field("Montant à ne pas toucher (€)", data.optDouble("reserve", 0.0).toInt().toString(), InputType.TYPE_CLASS_NUMBER)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
        a.dialogBuilder().setTitle("Réserve de sécurité").setMessage("Cette somme est retirée de ce que tu peux dépenser.").setView(b)
            .setPositiveButton("Enregistrer") { _, _ -> post("/budget/config", JSONObject().put("reserve", f.text.toString().toDoubleOrNull() ?: 0.0)) { } }
            .setNegativeButton("Annuler", null).show()
    }

    private fun setBalance(acct: String) {
        val f = a.field("Solde actuel (€)", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
        val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
        a.dialogBuilder().setTitle("Solde de $acct").setMessage("Le solde affiché sur le site ou l'appli de ta banque, aujourd'hui. Les opérations importées ensuite s'y ajoutent.").setView(b)
            .setPositiveButton("Enregistrer") { _, _ ->
                val v = f.text.toString().trim()
                if (v.isEmpty()) return@setPositiveButton
                post("/budget/balance", JSONObject().put("acct", acct).put("amount", v)) { r -> if (r == null) Toast.makeText(a, "Tablette injoignable ou pas à jour (v36)", Toast.LENGTH_LONG).show() }
            }.setNegativeButton("Annuler", null).show()
    }

    // Choix du compte quand le fichier ne permet pas de le deviner
    private fun chooseAccount(onPick: (String) -> Unit) {
        val names = ArrayList<String>()
        names.add("Société Générale"); names.add("Boursorama")
        val accs = data.optJSONArray("accounts")
        if (accs != null) for (i in 0 until accs.length()) { val n = accs.getJSONObject(i).str("name").substringBefore(" ·"); if (n !in names) names.add(n) }
        val labels = (names + "Autre compte…").toTypedArray()
        a.dialogBuilder().setTitle("Pour quel compte est ce relevé ?").setItems(labels) { _, i ->
            if (i < names.size) onPick(names[i])
            else {
                val f = a.field("Nom du compte", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
                val b = LinearLayout(a); b.setPadding(a.dp(20), a.dp(8), a.dp(20), 0); b.addView(f)
                a.dialogBuilder().setTitle("Nom du compte").setView(b).setPositiveButton("Suivant") { _, _ ->
                    val n = f.text.toString().trim(); if (n.isNotEmpty()) onPick(n)
                }.setNegativeButton("Annuler", null).show()
            }
        }.setNegativeButton("Annuler", null).show()
    }

    // Devine la banque d'après les colonnes du fichier
    private fun guessAccount(text: String): String? {
        val h = text.take(3000).lowercase()
        return when {
            "dateop" in h && "accountbalance" in h -> "Boursorama"
            "détail de l'écriture" in h || "detail de l'ecriture" in h -> "Société Générale"
            else -> null
        }
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        a.startActivityForResult(i, REQ)
    }

    private fun decode(bytes: ByteArray): String {
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) { String(bytes, Charset.forName("windows-1252")) }
    }

    fun onResult(req: Int, res: Int, intent: Intent?) {
        if (req != REQ) return
        val uri = intent?.data
        if (res != Activity.RESULT_OK || uri == null) return
        importUri(uri)
    }

    // Fichier choisi dans le sélecteur ou partagé depuis une autre appli
    fun importUri(uri: Uri) {
        Toast.makeText(a, "Lecture du relevé…", Toast.LENGTH_SHORT).show()
        thread {
            val text = try { decode(a.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)) } catch (e: Exception) { "" }
            a.runOnUiThread {
                if (text.isBlank()) { Toast.makeText(a, "Fichier illisible", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                val g = guessAccount(text)
                if (g != null) sendImport(text, g) else chooseAccount { sendImport(text, it) }
            }
        }
    }

    private fun sendImport(text: String, acct: String) {
        post("/budget/import", JSONObject().put("text", text).put("acct", acct), 90000) { r ->
            if (r == null) { Toast.makeText(a, "Tablette injoignable ou pas à jour (v36)", Toast.LENGTH_LONG).show(); return@post }
            if (r.has("error")) { a.dialogBuilder().setMessage(r.optString("error")).setPositiveButton("OK", null).show(); return@post }
            val im = r.optJSONObject("import")
            val read = im?.optInt("read") ?: 0
            if (read > 0) st.put("budLast", System.currentTimeMillis().toString())
            val msg = if (read == 0) "Aucune opération reconnue dans ce fichier. Envoie-moi un extrait (sans nom ni IBAN) et j'adapte la lecture."
            else "$read opérations lues, " + (im?.optInt("added") ?: 0) + " nouvelles pour « $acct »." + (if (im?.optBoolean("balance") == true) " Le solde a été lu dans le fichier." else " Ce fichier ne contient pas le solde : touche le compte pour le saisir si besoin.")
            a.dialogBuilder().setTitle("Import").setMessage(msg).setPositiveButton("OK", null).show()
        }
    }
}
