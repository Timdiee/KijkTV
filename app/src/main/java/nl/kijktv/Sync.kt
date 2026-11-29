package nl.kijktv

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Verder kijken op al je apparaten.
 *
 * Elk apparaat zet de kijkpositie van films, afleveringen en terugkijk-uitzendingen (en je favoriete
 * zenders) in een eigen Firebase-database. Apparaten met dezelfde IPTV-login vinden elkaar via een
 * geheime sleutel die uit die login wordt berekend. Het IPTV-wachtwoord zelf gaat er nooit naartoe:
 * in de links wordt het vervangen door {U}/{P} en op het andere apparaat weer ingevuld.
 *
 * Dezelfde regels staan in de LG-versie (webos/app/js/sync.js); houd die gelijk.
 */
object Sync {
    private const val BASE = "https://kijktv-26626-default-rtdb.europe-west1.firebasedatabase.app/kijktv/"
    private const val PULL_EVERY = 20_000L
    private const val PUSH_DELAY = 10_000L

    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, Runnable>()
    private val latest = HashMap<String, String>()
    @Volatile private var lastPullAt = 0L
    @Volatile private var lastCode = 0
    @Volatile private var pulling = false
    /** Gevraagd terwijl er al een ronde liep: daarna nog een keer. */
    @Volatile private var again: Pair<Context, (() -> Unit)?>? = null

    /** Alleen deze soorten gaan mee (live tv heeft geen kijkpositie). */
    fun syncable(kind: String) = kind == WatchItem.MOVIE || kind == WatchItem.EPISODE || kind == WatchItem.CATCHUP

    private fun hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    private fun hostPort(server: String) =
        server.trim().lowercase().substringAfter("://").trimEnd('/')

    /** Geheime sleutel voor dit account (64 tekens); null = niet synchroniseren. */
    private fun keyFor(acc: Account?): String? {
        if (acc == null || !acc.isXtream || acc.user.isEmpty()) return null
        return hex("kijktv1|" + hostPort(acc.server) + "|" + acc.user + "|" + acc.pass)
    }

    private fun itemId(key: String) = key.replace(Regex("[^A-Za-z0-9_-]"), "_")

    /** Waar de geschiedenis van een profiel staat (het eerste profiel op de oude plek). */
    private fun hPath(pid: String) = if (pid == Profiles.MAIN) "h" else "hp/" + pid

    // ---------- Links zonder wachtwoord ----------

    private fun hideLogin(acc: Account, url: String): String {
        var u = url
        if (u.lowercase().startsWith(acc.server.lowercase())) u = "{S}" + u.substring(acc.server.length)
        u = u.replace("/" + Http.encPath(acc.user) + "/" + Http.encPath(acc.pass) + "/", "/{U}/{P}/")
        // Voor de zekerheid: staat het wachtwoord er nog in, dan de link niet meesturen.
        if (acc.pass.length >= 3 && (u.contains(acc.pass) || u.contains(Http.encPath(acc.pass)))) return ""
        return u
    }

    private fun showLogin(acc: Account, url: String): String =
        url.replace("{S}", acc.server).replace("/{U}/{P}/", "/" + Http.encPath(acc.user) + "/" + Http.encPath(acc.pass) + "/")

    private fun toJson(acc: Account, w: WatchItem) = JSONObject()
        .put("key", w.key).put("kind", w.kind).put("title", w.title).put("sub", w.subtitle)
        .put("img", w.image ?: "").put("url", hideLogin(acc, w.url)).put("pos", w.positionMs)
        .put("dur", w.durationMs).put("at", w.updatedAt).put("sid", w.seriesId).put("hide", if (w.hidden) 1 else 0)

    private fun fromJson(acc: Account, o: JSONObject): WatchItem? {
        val key = o.optString("key")
        val kind = o.optString("kind")
        val url = o.optString("url")
        if (key.isEmpty() || key.length > 200 || !syncable(kind) || url.isEmpty()) return null
        // Veiligheid: een link uit de database moet naar je eigen IPTV-server wijzen.
        if (!url.startsWith("{S}/")) return null
        val img = o.optString("img").takeIf { it.startsWith("http://") || it.startsWith("https://") }
        return WatchItem(
            key, kind, o.optString("title").take(300), o.optString("sub").take(300), img?.take(1000),
            showLogin(acc, url), o.optLong("pos").coerceAtLeast(0), o.optLong("dur").coerceAtLeast(0), o.optLong("at"), o.optInt("sid"),
            hidden = o.optInt("hide") == 1
        )
    }

    // ---------- Netwerk ----------

    private fun request(method: String, path: String, body: String? = null): String? {
        val conn = URL(BASE + path + ".json").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.requestMethod = method
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            lastCode = code
            if (code !in 200..299) return null
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kijktv_sync", Context.MODE_PRIVATE)
    private fun sentPrefs(ctx: Context) = ctx.getSharedPreferences("kijktv_sync_sent", Context.MODE_PRIVATE)

    /** Onthoud tot welke stand een item al op de server stond (voor het herkennen van verwijderen). */
    @Synchronized
    private fun markSent(ctx: Context, itemKey: String, at: Long) {
        val sp = sentPrefs(ctx)
        if (sp.getLong(itemKey, 0L) < at) sp.edit().putLong(itemKey, at).apply()
    }

    // ---------- Wijzigingen op dit apparaat ----------

    /** Een item is bekeken of de positie is veranderd: even later doorsturen. */
    fun changed(ctx: Context, w: WatchItem) {
        if (!syncable(w.kind)) return
        val app = ctx.applicationContext
        val acc = Prefs(app).account
        val key = keyFor(acc) ?: return
        val pid = Profiles.current(app)
        val id = pid + "/" + itemId(w.key)
        val path = key + "/" + hPath(pid) + "/" + itemId(w.key)
        val json = toJson(acc!!, w).toString()
        synchronized(pending) {
            latest[id] = json
            // Al ingepland? Dan gaat de nieuwste stand mee met die keer (niet steeds opnieuw uitstellen).
            if (pending.containsKey(id)) return
            val r = Runnable {
                val body = synchronized(pending) { pending.remove(id); latest.remove(id) }
                if (body != null) pool.execute {
                    try {
                        if (request("PUT", path, body) != null) markSent(app, pid + "|" + w.key, JSONObject(body).optLong("at"))
                    } catch (_: Exception) { }
                }
            }
            pending[id] = r
            main.postDelayed(r, PUSH_DELAY)
        }
    }

    /** Alles wat nog klaarstaat meteen versturen (bij het sluiten van de speler). */
    fun flush() {
        val list = synchronized(pending) {
            val l = pending.values.toList()
            pending.clear()
            l
        }
        for (r in list) { main.removeCallbacks(r); r.run() }
    }

    fun removed(ctx: Context, itemKey: String, kind: String) {
        if (!syncable(kind)) return
        val key = keyFor(Prefs(ctx).account) ?: return
        val pid = Profiles.current(ctx)
        val id = pid + "/" + itemId(itemKey)
        synchronized(pending) { pending.remove(id)?.let { main.removeCallbacks(it) }; latest.remove(id) }
        val path = key + "/" + hPath(pid) + "/" + itemId(itemKey)
        pool.execute { try { request("DELETE", path) } catch (_: Exception) { } }
    }

    fun cleared(ctx: Context) {
        val key = keyFor(Prefs(ctx).account) ?: return
        val pid = Profiles.current(ctx)
        synchronized(pending) {
            val mine = pending.keys.filter { it.startsWith(pid + "/") }
            for (k in mine) { pending.remove(k)?.let { main.removeCallbacks(it) }; latest.remove(k) }
        }
        val path = key + "/" + hPath(pid)
        pool.execute { try { request("DELETE", path) } catch (_: Exception) { } }
    }

    fun profileChanged(ctx: Context, p: Profile) {
        val key = keyFor(Prefs(ctx).account) ?: return
        val body = Profiles.toJson(p).toString()
        pool.execute { try { request("PUT", key + "/p/" + p.id, body) } catch (_: Exception) { } }
    }

    fun profileDeleted(ctx: Context, pid: String) {
        if (pid == Profiles.MAIN) return
        val key = keyFor(Prefs(ctx).account) ?: return
        pool.execute { try { request("DELETE", key + "/hp/" + pid) } catch (_: Exception) { } }
    }

    fun favoritesChanged(ctx: Context) {
        val app = ctx.applicationContext
        val acc = Prefs(app).account
        val key = keyFor(acc) ?: return
        val now = System.currentTimeMillis()
        prefs(app).edit().putLong("favT", now).apply()
        val body = favJson(app, now) ?: return
        pool.execute { try { request("PUT", "$key/f", body) } catch (_: Exception) { } }
    }

    /** Favorieten als lijst met zender-nummers (stream_id), want de links verschillen per apparaat. */
    private fun favJson(ctx: Context, t: Long): String? {
        if (Repo.all.isEmpty()) return null
        val favs = Prefs(ctx).favorites()
        val ids = JSONArray()
        Repo.all.filter { favs.contains(it.url) && it.streamId != null }.map { it.streamId!! }.distinct().forEach { ids.put(it) }
        return JSONObject().put("t", t).put("ids", ids).toString()
    }

    /** Voor in de instellingen: wanneer het koppelen met je andere apparaten voor het laatst lukte. */
    fun status(ctx: Context): String {
        if (keyFor(Prefs(ctx).account) == null) return "alleen met server, gebruikersnaam en wachtwoord"
        val sp = prefs(ctx)
        val err = sp.getString("err", null)
        val ok = sp.getLong("okAt", 0L)
        return when {
            err != null -> "mislukt: $err"
            ok == 0L -> "nog niet gelukt"
            else -> "gelukt om ${Fmt.time(ok)}"
        }
    }

    // ---------- Ophalen van de andere apparaten ----------

    /**
     * Haalt de stand van de andere apparaten op en voegt die samen met wat hier staat.
     * [onChanged] wordt (op de hoofdthread) aangeroepen als er hier iets veranderd is.
     */
    fun pull(ctx: Context, force: Boolean = false, onChanged: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        val acc = Prefs(app).account
        val key = keyFor(acc) ?: return
        val now = System.currentTimeMillis()
        if (pulling) { if (force) again = Pair(app, onChanged); return }
        if (!force && now - lastPullAt < PULL_EVERY) return
        pulling = true
        lastPullAt = now
        pool.execute {
            var changed = false
            var ok = true
            fun put(path: String, body: String) { if (request("PUT", path, body) == null) ok = false }
            try {
                val text = request("GET", key)
                if (text == null) {
                    prefs(app).edit().putString("err", "de database weigerde (code $lastCode)").apply()
                    return@execute
                }
                val root = if (text.trim() == "null") JSONObject() else JSONObject(text)
                val sp = prefs(app)

                // Profielen
                val merged = Profiles.merge(app, root.optJSONObject("p"))
                if (merged.second) changed = true
                for (p in merged.first) put(key + "/p/" + p.id, Profiles.toJson(p).toString())

                val pid = Profiles.current(app)
                val lastKey = if (pid == Profiles.MAIN) "last_$key" else "last_" + key + "_" + pid
                val lastSync = sp.getLong(lastKey, 0L)
                val syncStart = System.currentTimeMillis()
                fun same() = Profiles.current(app) == pid
                val hp = hPath(pid)

                // Kijkgeschiedenis van het gekozen profiel
                val remote = HashMap<String, WatchItem>()
                val hNode = if (pid == Profiles.MAIN) root.optJSONObject("h") else root.optJSONObject("hp")?.optJSONObject(pid)
                hNode?.let { h ->
                    for (id in h.keys()) {
                        val w = h.optJSONObject(id)?.let { fromJson(acc!!, it) } ?: continue
                        remote[w.key] = w
                    }
                }
                val local = History.all(app).filter { syncable(it.kind) }.associateBy { it.key }
                for (r in remote.values) {
                    if (!same()) { ok = false; break }
                    val l = local[r.key]
                    if (l == null || r.updatedAt > l.updatedAt) { History.applyRemote(app, r); changed = true }
                }
                for (l in local.values) {
                    if (!same()) { ok = false; break }
                    val r = remote[l.key]
                    if (r == null) {
                        if (l.updatedAt <= lastSync || l.updatedAt <= sentPrefs(app).getLong(pid + "|" + l.key, 0L)) {
                            // Op een ander apparaat verwijderd.
                            History.removeLocal(app, l.key); changed = true
                        } else {
                            put(key + "/" + hp + "/" + itemId(l.key), toJson(acc!!, l).toString())
                        }
                    } else if (l.updatedAt > r.updatedAt) {
                        put(key + "/" + hp + "/" + itemId(l.key), toJson(acc!!, l).toString())
                    }
                }

                // Favoriete zenders
                if (Repo.all.isNotEmpty()) {
                    val favT = sp.getLong("favT", 0L)
                    val f = root.optJSONObject("f")
                    val rt = f?.optLong("t") ?: 0L
                    if (f != null && rt > favT) {
                        val ids = HashSet<Int>()
                        val arr = f.optJSONArray("ids")
                        if (arr != null) for (i in 0 until arr.length()) ids.add(arr.optInt(i))
                        val urls = Repo.all.filter { it.streamId != null && ids.contains(it.streamId) }.map { it.url }.toSet()
                        // Favorieten die niet in de zenderlijst staan (bv. M3U-zenders) blijven staan.
                        val known = Repo.all.map { it.url }.toSet()
                        val keep = Prefs(app).favorites().filter { !known.contains(it) }
                        Prefs(app).setFavorites(urls + keep)
                        sp.edit().putLong("favT", rt).apply()
                        changed = true
                    } else if (favT > rt) {
                        favJson(app, favT)?.let { put("$key/f", it) }
                    }
                }

                // Alleen als alles is aangekomen: anders zou een niet-verstuurd item later als "verwijderd" gelden.
                sp.edit().putLong("okAt", System.currentTimeMillis()).remove("err").apply()
                if (ok) {
                    sp.edit().putLong(lastKey, syncStart).apply()
                    val sent = sentPrefs(app)
                    val ed = sent.edit()
                    for ((k, v) in sent.all) if (k.startsWith(pid + "|") && v is Long && v <= syncStart) ed.remove(k)
                    ed.apply()
                }
            } catch (e: Exception) {
                // Geen internet of database onbereikbaar: volgende keer opnieuw.
                prefs(app).edit().putString("err", "geen verbinding (${e.javaClass.simpleName})").apply()
            } finally {
                pulling = false
                if (changed && onChanged != null) main.post(onChanged)
                again?.let { a -> again = null; main.post { pull(a.first, true, a.second) } }
            }
        }
    }
}
