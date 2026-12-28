package com.sofatv.app

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest

/** Servidor web local que usa el móvil. Toda la API exige la clave que viaja en el QR. */
class Remote(private val ctx: Context, port: Int, private val key: (String) -> Unit) : NanoHTTPD(port) {

    override fun serve(s: IHTTPSession): Response {
        if (s.uri == "/") return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8",
            ctx.assets.open("remote.html").use { it.readBytes().decodeToString() })
        if (!s.uri.startsWith("/api/")) return json(Response.Status.NOT_FOUND, err("No existe"))
        if (!MessageDigest.isEqual(s.headers["x-key"].orEmpty().toByteArray(), Core.token.toByteArray()))
            return json(Response.Status.UNAUTHORIZED, err("Vuelve a escanear el QR de la tele"))
        return try {
            val body = if (s.method == Method.POST) body(s) else JSONObject()
            json(Response.Status.OK, handle(s.uri.removePrefix("/api/"), s.method == Method.POST, s.parameters.mapValues { it.value.firstOrNull().orEmpty() }, body))
        } catch (e: IllegalArgumentException) { json(Response.Status.BAD_REQUEST, err(e.message ?: "Petición no válida"))
        } catch (e: org.json.JSONException) { json(Response.Status.BAD_REQUEST, err("Petición no válida"))
        } catch (e: java.io.IOException) { json(Response.Status.INTERNAL_ERROR, err(e.message ?: "Error de red")) }
    }

    private fun body(s: IHTTPSession): JSONObject {
        val n = s.headers["content-length"]?.toIntOrNull() ?: 0
        require(n in 0..65536) { "Petición demasiado grande" }
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = s.inputStream.read(b, off, n - off); if (r < 0) break; off += r }
        return if (off == 0) JSONObject() else JSONObject(String(b, 0, off))
    }

    private fun json(st: Response.Status, o: Any) =
        newFixedLengthResponse(st, "application/json; charset=utf-8", o.toString()).apply { addHeader("Cache-Control", "no-store") }
    private fun err(m: String) = JSONObject().put("error", m)
    private fun <T> ui(f: suspend () -> T): T = runBlocking(Dispatchers.Main) { f() }
    private fun kind(v: String?) = Kind.entries.firstOrNull { it.name == v } ?: throw IllegalArgumentException("Tipo no válido")

    private fun out(l: List<Item>): JSONArray = JSONArray().also { a ->
        l.forEach { a.put(JSONObject().put("kind", it.kind.name).put("id", it.id).put("name", it.name).put("img", it.img).put("src", Core.listName(it.id) ?: "")) }
    }

    private fun handle(path: String, post: Boolean, q: Map<String, String>, b: JSONObject): Any {
        val ok = JSONObject().put("ok", true)
        if (post) {
            when (path) {
                "key" -> ui { key(b.getString("key")) }
                "text" -> ui { Core.remoteText(b.getString("text").take(500)) }
                "player" -> ui { Core.playerAction?.invoke(b.getString("action"), b.optLong("value")) }
                "login" -> {
                    val a = Paste.parse(b.getString("text")) ?: throw IllegalArgumentException("No encuentro usuario, contraseña y servidor en el texto")
                    ui { Core.login(a, b.optString("mode", "auto")) }
                }
                "list" -> {
                    val u = Paste.urls(b.getString("url")).firstOrNull() ?: throw IllegalArgumentException("Pega un enlace que empiece por http")
                    ui { Core.addList(b.optString("name").trim(), u) }
                }
                "unlist" -> ui { Core.removeList(b.getString("tag")) }
                "sync" -> ui { Core.sync(force = true) }
                "play" -> play(b)
                "fav" -> { val x = find(kind(b.getString("kind")), b.getString("id")); ui { Core.fav(x) } }
                "langs" -> {
                    val sel = Kind.main.associateWith { k -> b.getJSONArray(k.name).let { a -> (0 until a.length()).map(a::getString).toSet() } }
                    ui { Core.setLangs(sel); if (Core.stack.last() == Screen.Langs) Core.reset(Screen.Main(Tab.HOME)) }
                }
                "cat" -> { val k = kind(b.getString("kind")); ui { Core.setCat(k, b.getString("id"), b.getBoolean("on")) } }
                else -> throw IllegalArgumentException("No existe")
            }
            return ok
        }
        return when (path) {
            "state" -> JSONObject().put("logged", Core.api != null).put("sync", ui { Core.syncText }).put("genres", ui { Core.genreText }).put("error", Core.playError ?: JSONObject.NULL).put("synced", Core.prefs.getLong("synced", 0)).apply {
                Core.now?.let { put("now", JSONObject().put("name", it.item.name).put("live", it.item.kind == Kind.LIVE)
                    .put("pos", it.pos).put("dur", it.dur).put("paused", it.paused)) }
            }
            "cats" -> JSONArray().also { a -> kind(q["kind"]).let { k ->
                val l = Core.langs(k)
                val all = q["all"] == "1"
                Core.db.cats(k).forEach { c -> val on = Core.wanted(c, l)
                    if (all || on) a.put(JSONObject().put("id", c.id).put("name", c.name).put("lang", Lang.names[c.lang]).put("on", on)) }
            } }
            "genres" -> JSONArray().also { a -> val k = kind(q["kind"])
                Core.db.genreCounts(k).forEach { (g, n) -> a.put(JSONObject().put("id", Genre.PREFIX + g).put("name", "$g ($n)")) } }
            "items" -> { val k = kind(q["kind"]); out(if (q["cat"] == "fav") Core.db.favs(k) else Core.load(k, q["cat"].orEmpty())) }
            "search" -> JSONArray().also { a -> val only = q["kind"]?.let(::kind)
                (if (only != null) listOf(only) else Kind.main).forEach { k -> val r = out(Core.db.search(k, q["q"].orEmpty(), if (only != null) 200 else 40)); for (i in 0 until r.length()) a.put(r[i]) } }
            "series" -> JSONArray().also { a ->
                find(Kind.SERIES, q["id"].orEmpty()).let { s -> Core.of(s)?.series(s) }?.seasons?.forEach { a.put(JSONObject().put("name", it.name).put("episodes", out(it.episodes))) }
            }
            "lists" -> JSONArray().also { a -> Core.extras.forEach { a.put(JSONObject().put("tag", it.tag).put("name", it.name).put("tdt", it.url == Core.TDT)) } }
            "langs" -> JSONObject().also { o -> Kind.main.forEach { k ->
                val n = Core.langCounts(k); val sel = Core.langs(k) ?: Core.defaultLangs
                o.put(k.name, JSONArray().also { a -> Lang.names.forEach { (c, name) -> n[c]?.let { cnt ->
                    a.put(JSONObject().put("code", c).put("name", name).put("count", cnt).put("on", c in sel)) } } })
            } }
            else -> throw IllegalArgumentException("No existe")
        }
    }

    private fun find(k: Kind, id: String) = Core.db.find(k, id) ?: throw IllegalArgumentException("Ese contenido ya no está")

    private fun play(b: JSONObject) {
        val k = kind(b.getString("kind")); val id = b.getString("id")
        if (k == Kind.EPISODE) {
            val s = find(Kind.SERIES, b.getString("series"))
            val all = Core.of(s)?.series(s)?.seasons.orEmpty().flatMap { it.episodes }
            val e = all.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Ese episodio ya no está")
            ui { Core.play(all, e) }
            return
        }
        require(k != Kind.SERIES) { "Elige un episodio" }
        val x = find(k, id); val cat = b.optString("cat")
        val list = if (k == Kind.LIVE) (if (cat == "fav") Core.db.favs(k) else if (cat.isNotEmpty()) Core.db.items(k, cat) else listOf(x)) else listOf(x)
        ui { Core.play(list, x) }
    }

    companion object {
        fun start(ctx: Context, key: (String) -> Unit): Remote? {
            for (p in 8099..8109) try {
                return Remote(ctx, p, key).apply { start(SOCKET_READ_TIMEOUT, true) }
            } catch (_: java.io.IOException) {} // puerto ocupado
            return null
        }

        fun ip(): String? = NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .sortedByDescending { it.name.startsWith("wlan") || it.name.startsWith("eth") }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }
}
