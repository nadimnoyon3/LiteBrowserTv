package com.lite.browser

import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * English ⇄ Bangla word look-up for the start page's dictionary mode.
 * A word with Bangla letters is looked up in English, anything else in Bangla.
 * Uses Google Translate's word service; call [lookup] off the main thread.
 */
object Dictionary {
    private val cache = LruCache<String, String>(80)

    fun isBangla(s: String) = s.any { it in 'ঀ'..'৿' }

    /** {q, from, to, main, tl?, src?, groups:[{pos, items:[{w, rev:[..]}]}]} or {q, error:1} */
    fun lookup(word: String): String {
        val q = word.trim().take(120)
        cache.get(q)?.let { return it }
        val bn = isBangla(q)
        val from = if (bn) "bn" else "en"
        val to = if (bn) "en" else "bn"
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$from&tl=$to" +
            "&dt=t&dt=bd&dt=rm&q=" + URLEncoder.encode(q, "UTF-8")
        val out = JSONObject().put("q", word).put("from", from).put("to", to)
        // pinned, HTTPS-only, DNS-over-HTTPS (see Net and network_security_config.xml)
        val body = Net.bytes(url, mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android) LiteBrowser"), 2_000_000)
            ?.toString(Charsets.UTF_8) ?: return out.put("error", 1).toString()

        val root = runCatching { JSONArray(body) }.getOrNull() ?: return out.put("error", 1).toString()

        // [0]: sentence pieces, plus one row holding the spelling in Latin letters
        val main = StringBuilder()
        root.optJSONArray(0)?.let { rows ->
            for (i in 0 until rows.length()) {
                val r = rows.optJSONArray(i) ?: continue
                if (!r.isNull(0)) main.append(r.str(0))
                else {
                    r.str(2).takeIf { it.isNotBlank() }?.let { out.put("tl", it) }
                    r.str(3).takeIf { it.isNotBlank() }?.let { out.put("src", it) }
                }
            }
        }
        out.put("main", main.toString().trim())

        // [1]: dictionary entries by part of speech
        val groups = JSONArray()
        root.optJSONArray(1)?.let { list ->
            for (i in 0 until list.length()) {
                val g = list.optJSONArray(i) ?: continue
                val items = JSONArray()
                val entries = g.optJSONArray(2)
                if (entries != null) {
                    for (j in 0 until minOf(entries.length(), 6)) {
                        val e = entries.optJSONArray(j) ?: continue
                        val rev = JSONArray()
                        e.optJSONArray(1)?.let { r -> for (k in 0 until minOf(r.length(), 4)) rev.put(r.str(k)) }
                        items.put(JSONObject().put("w", e.str(0)).put("rev", rev))
                    }
                } else g.optJSONArray(1)?.let { words ->
                    for (j in 0 until minOf(words.length(), 6)) items.put(JSONObject().put("w", words.str(j)).put("rev", JSONArray()))
                }
                if (items.length() > 0) groups.put(JSONObject().put("pos", g.str(0)).put("items", items))
            }
        }
        out.put("groups", groups)
        val s = out.toString()
        cache.put(q, s)
        return s
    }

    private fun JSONArray.str(i: Int) = if (isNull(i)) "" else optString(i)
}
