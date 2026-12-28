package com.lite.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class HistoryEntry(val url: String, var title: String, val time: Long)

/** Pages you've visited, newest first. Kept in a small file in app storage (max 3,000 visits). */
class HistoryStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, "history.json")
    private val handler = Handler(Looper.getMainLooper())
    val items = ArrayList<HistoryEntry>()

    init {
        runCatching {
            if (file.exists()) {
                val arr = JSONArray(file.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    items.add(HistoryEntry(o.getString("u"), o.optString("t"), o.getLong("d")))
                }
            }
        }
    }

    fun add(url: String, title: String?) {
        val now = System.currentTimeMillis()
        val last = items.firstOrNull()
        if (last != null && last.url == url && now - last.time < 30 * 60_000L) {
            // Same page again within 30 minutes (reloads, back/forward): keep one entry
            if (!title.isNullOrBlank()) last.title = title
        } else {
            items.add(0, HistoryEntry(url, title.orEmpty(), now))
            while (items.size > 3000) items.removeAt(items.lastIndex)
        }
        saveSoon()
    }

    fun updateTitle(url: String, title: String) {
        val e = items.firstOrNull() ?: return
        if (e.url == url && title.isNotBlank() && e.title != title) {
            e.title = title; saveSoon()
        }
    }

    fun remove(e: HistoryEntry) {
        items.remove(e); saveSoon()
    }

    fun clear() {
        items.clear(); saveSoon()
    }

    /** What to show while someone types in the address bar. */
    class Suggestions(val completion: String?, val items: List<HistoryEntry>)

    /**
     * Chrome-style suggestions from history for the typed [input].
     * [Suggestions.completion] is the whole text the bar should show, the typed part followed by the
     * rest of a site address the person has visited before ("you" → "youtube.com"), or null.
     */
    fun suggest(input: String, limit: Int = 6): Suggestions {
        val typed = input.trimStart()
        val q = bare(typed.lowercase())
        if (q.isEmpty() || typed.endsWith(' ')) return Suggestions(null, emptyList())

        class Agg(val e: HistoryEntry, val key: String) { var visits = 0 }
        val byKey = LinkedHashMap<String, Agg>()
        val hostVisits = HashMap<String, Int>()
        for (e in items) { // newest first, so each Agg keeps the latest visit
            if (!e.url.startsWith("http")) continue
            val k = bare(e.url.lowercase()).trimEnd('/')
            byKey.getOrPut(k) { Agg(e, k) }.visits++
            val h = k.substringBefore('/')
            hostVisits[h] = (hostVisits[h] ?: 0) + 1
        }
        val now = System.currentTimeMillis()
        val words = q.split(' ').filter { it.isNotEmpty() }
        fun rank(a: Agg): Int {
            val host = a.key.substringBefore('/')
            val title = a.e.title.lowercase()
            val level = when {
                a.key.startsWith(q) -> 4
                host.split('.').any { it.startsWith(q) } -> 3
                // every typed word starts a word of the address or title
                words.all { w -> (a.key + " " + title).split(SPLIT).any { it.startsWith(w) } } -> 1
                else -> return 0
            }
            val pop = minOf(a.visits * 3 + (hostVisits[host] ?: 0), 120)
            val days = ((now - a.e.time) / 86_400_000L).toInt()
            val fresh = maxOf(0, 30 - days)
            val short = if (a.key == host) 25 else 0 // a site's front page beats its deep pages
            return level * 1000 + pop * 4 + fresh + short
        }
        val ranked = byKey.values.map { it to rank(it) }.filter { it.second > 0 }.sortedByDescending { it.second }

        // Inline completion: the best visited address that starts with what was typed
        var completion: String? = null
        if (!q.contains(' ')) {
            val best = ranked.firstOrNull { it.first.key.startsWith(q) }?.first
            if (best != null) {
                val host = best.key.substringBefore('/')
                val full = if (!q.contains('/') && host.startsWith(q)) host else best.key
                if (full.length > q.length) completion = typed.trimEnd() + full.substring(q.length)
            }
        }
        return Suggestions(completion, ranked.take(limit).map { it.first.e })
    }

    private val SPLIT = Regex("[^\\p{L}\\p{N}]+")

    /** "https://www.Example.com/a" → "example.com/a" (already lower-cased) */
    private fun bare(s: String) = s.trim().removePrefix("https://").removePrefix("http://").removePrefix("www.")

    private val saver = Runnable {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("u", it.url).put("t", it.title).put("d", it.time)) }
        val text = arr.toString()
        Thread { runCatching { file.writeText(text) } }.start()
    }

    private fun saveSoon() {
        handler.removeCallbacks(saver)
        handler.postDelayed(saver, 1000)
    }
}
