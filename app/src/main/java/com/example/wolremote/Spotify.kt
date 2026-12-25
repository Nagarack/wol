package com.example.wolremote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// Liaison au compte Spotify (OAuth PKCE, sans mot de passe dans l'appli) : playlists privées, titres likés, plus de 100 titres.
object Spotify {
    const val REDIRECT = "monpc://spotify"
    private const val SCOPE = "playlist-read-private playlist-read-collaborative user-library-read"

    fun linked(st: Settings) = st.get("spRef").isNotEmpty()

    private fun rnd(n: Int): String {
        val b = ByteArray(n); java.security.SecureRandom().nextBytes(b)
        return android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    }

    fun login(a: Activity, st: Settings) {
        val cid = st.get("kSpotifyId").trim()
        if (cid.isEmpty()) { Toast.makeText(a, "Entre d'abord l'identifiant client Spotify dans Réglages", Toast.LENGTH_LONG).show(); return }
        val ver = rnd(64); val state = rnd(16)
        st.put("spVer", ver); st.put("spState", state)
        val ch = android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(ver.toByteArray()),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        val u = "https://accounts.spotify.com/authorize?client_id=" + Net.enc(cid) + "&response_type=code&redirect_uri=" + Net.enc(REDIRECT) +
            "&scope=" + Net.enc(SCOPE) + "&code_challenge_method=S256&code_challenge=" + ch + "&state=" + state
        a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
    }

    private fun form(body: String): Resp {
        val c = URL("https://accounts.spotify.com/api/token").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 8000; c.readTimeout = 20000; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val s = if (code < 400) c.inputStream else c.errorStream
            return Resp(code, s?.bufferedReader()?.readText() ?: "")
        } finally { c.disconnect() }
    }

    private fun saveTokens(st: Settings, j: JSONObject) {
        st.put("spTok", j.optString("access_token"))
        st.put("spExp", (System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 60) * 1000).toString())
        val r = j.optString("refresh_token"); if (r.isNotEmpty()) st.put("spRef", r)
    }

    // Retour du navigateur : monpc://spotify?code=…
    fun onCallback(a: Activity, st: Settings, uri: Uri) {
        val err = uri.getQueryParameter("error")
        if (err != null) { Toast.makeText(a, "Spotify : connexion refusée (" + err + ")", Toast.LENGTH_LONG).show(); return }
        val code = uri.getQueryParameter("code") ?: return
        if (uri.getQueryParameter("state") != st.get("spState")) { Toast.makeText(a, "Spotify : réponse inattendue, recommence.", Toast.LENGTH_LONG).show(); return }
        thread {
            val r = try {
                form("grant_type=authorization_code&code=" + Net.enc(code) + "&redirect_uri=" + Net.enc(REDIRECT) +
                    "&client_id=" + Net.enc(st.get("kSpotifyId").trim()) + "&code_verifier=" + Net.enc(st.get("spVer")))
            } catch (e: Exception) { Resp(0, e.message ?: "") }
            a.runOnUiThread {
                if (r.ok) { saveTokens(st, JSONObject(r.body)); Toast.makeText(a, "Compte Spotify lié ✅", Toast.LENGTH_LONG).show(); Music.spotifyAccount(a, st) }
                else Toast.makeText(a, "Spotify : échec (" + r.code + ") " + r.body.take(120), Toast.LENGTH_LONG).show()
            }
        }
    }

    fun unlink(st: Settings) { st.put("spRef", ""); st.put("spTok", ""); st.put("spExp", "0") }

    // Jeton valide (rafraîchi si besoin) ; null si le compte n'est pas lié ou si la liaison a expiré.
    fun token(st: Settings): String? {
        if (!linked(st)) return null
        if (st.get("spTok").isNotEmpty() && (st.get("spExp").toLongOrNull() ?: 0L) > System.currentTimeMillis()) return st.get("spTok")
        val r = try {
            form("grant_type=refresh_token&refresh_token=" + Net.enc(st.get("spRef")) + "&client_id=" + Net.enc(st.get("kSpotifyId").trim()))
        } catch (e: Exception) { return null }
        if (!r.ok) { if (r.code == 400 || r.code == 401) unlink(st); return null }
        saveTokens(st, JSONObject(r.body))
        return st.get("spTok")
    }

    fun api(st: Settings, path: String): JSONObject {
        val t = token(st) ?: throw Exception("Compte Spotify non lié ou liaison expirée : relie-le dans Playlist Spotify.")
        var r = Net.call("GET", "https://api.spotify.com/v1" + path, timeout = 25000, headers = mapOf("Authorization" to "Bearer $t"))
        var n = 0
        while (r.code == 429 && n < 3) { Thread.sleep(3000); n++; r = Net.call("GET", "https://api.spotify.com/v1" + path, timeout = 25000, headers = mapOf("Authorization" to "Bearer $t")) }
        if (!r.ok) throw Exception("Spotify " + r.code + " : " + r.body.take(120))
        return JSONObject(r.body)
    }

    class Pl(val id: String, val name: String, val count: Int)

    fun playlists(st: Settings): List<Pl> {
        val out = ArrayList<Pl>()
        var off = 0
        while (off < 500) {
            val j = api(st, "/me/playlists?limit=50&offset=$off")
            val items = j.optJSONArray("items") ?: break
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val cnt = (o.optJSONObject("items") ?: o.optJSONObject("tracks"))?.optInt("total", 0) ?: 0
                out.add(Pl(o.optString("id"), o.optString("name"), cnt))
            }
            if (items.length() < 50 || j.isNull("next")) break
            off += 50
        }
        return out
    }

    // Titres d'une playlist ("liked" = titres likés) : paires (titre, artiste).
    fun tracks(st: Settings, id: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var off = 0
        while (off < 5000) {
            val j = if (id == "liked") api(st, "/me/tracks?limit=50&offset=$off") else api(st, "/playlists/$id/items?limit=50&offset=$off")
            val items = j.optJSONArray("items") ?: break
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val t = o.optJSONObject("item") ?: o.optJSONObject("track") ?: continue
                val name = t.optString("name")
                val ar = t.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
                if (name.isNotEmpty()) out.add(Pair(name, ar))
            }
            if (items.length() < 50 || j.isNull("next")) break
            off += 50
        }
        return out
    }
}
