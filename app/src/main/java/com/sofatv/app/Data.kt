package com.sofatv.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Reader
import java.util.concurrent.TimeUnit

enum class Kind(val label: String, val cats: String, val list: String, val path: String) {
    LIVE("TV", "get_live_categories", "get_live_streams", "live"),
    MOVIE("Películas", "get_vod_categories", "get_vod_streams", "movie"),
    SERIES("Series", "get_series_categories", "get_series", ""),
    EPISODE("Episodio", "", "", "series");

    companion object { val main = listOf(LIVE, MOVIE, SERIES) }
}

data class Cat(val kind: Kind, val id: String, val name: String, val lang: String, val manual: Boolean?, val synced: Boolean)

/** [parent] es el id de la serie cuando se trata de un episodio. */
data class Item(val kind: Kind, val id: String, val name: String, val img: String = "", val ext: String = "", val parent: String = "") {
    val key get() = "$kind:$id"
}

data class Progress(val item: Item, val pos: Long, val dur: Long)
data class Season(val name: String, val episodes: List<Item>)
data class SeriesInfo(val plot: String, val seasons: List<Season>)

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sofa.db", null, 1) {
    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE cat(kind TEXT,id TEXT,name TEXT,lang TEXT,manual INTEGER,synced INTEGER DEFAULT 0,ord INTEGER,PRIMARY KEY(kind,id))")
        db.execSQL("CREATE TABLE item(kind TEXT,id TEXT,cat TEXT,name TEXT,norm TEXT,img TEXT,ext TEXT,ord INTEGER,PRIMARY KEY(kind,cat,id)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE fav(kind TEXT,id TEXT,name TEXT,img TEXT,ext TEXT,parent TEXT,ts INTEGER,PRIMARY KEY(kind,id))")
        db.execSQL("CREATE TABLE hist(kind TEXT,id TEXT,name TEXT,img TEXT,ext TEXT,parent TEXT,pos INTEGER,dur INTEGER,ts INTEGER,PRIMARY KEY(kind,id))")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    private fun <T> query(sql: String, vararg a: String, map: (Cursor) -> T): List<T> =
        readableDatabase.rawQuery(sql, a).use { c -> buildList { while (c.moveToNext()) add(map(c)) } }

    private fun <T> tx(f: SQLiteDatabase.() -> T): T = writableDatabase.run {
        beginTransaction()
        try { f().also { setTransactionSuccessful() } } finally { endTransaction() }
    }

    private fun item(c: Cursor, parent: Boolean = true) = Item(
        Kind.valueOf(c.getString(0)), c.getString(1), c.getString(2), c.getString(3).orEmpty(), c.getString(4).orEmpty(),
        if (parent) c.getString(5).orEmpty() else "")

    fun cats(kind: Kind) = query("SELECT id,name,lang,manual,synced FROM cat WHERE kind=? ORDER BY ord", kind.name) {
        Cat(kind, it.getString(0), it.getString(1), it.getString(2), if (it.isNull(3)) null else it.getInt(3) == 1, it.getInt(4) == 1)
    }

    /** Sustituye las categorías pero respeta las correcciones manuales. */
    fun saveCats(kind: Kind, list: List<Pair<String, String>>) = tx {
        val old = cats(kind).associateBy { it.id }
        delete("cat", "kind=?", arrayOf(kind.name))
        list.forEachIndexed { i, (id, name) ->
            insertWithOnConflict("cat", null, ContentValues().apply {
                put("kind", kind.name); put("id", id); put("name", name); put("lang", Lang.guess(name)); put("ord", i)
                old[id]?.manual?.let { put("manual", if (it) 1 else 0) }
                put("synced", if (old[id]?.synced == true) 1 else 0)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun setManual(kind: Kind, id: String, on: Boolean) =
        writableDatabase.execSQL("UPDATE cat SET manual=? WHERE kind=? AND id=?", arrayOf<Any>(if (on) 1 else 0, kind.name, id))

    fun clearManual(kind: Kind) = writableDatabase.execSQL("UPDATE cat SET manual=NULL WHERE kind=?", arrayOf(kind.name))

    fun saveItems(kind: Kind, cat: String, list: List<Item>) = tx {
        delete("item", "kind=? AND cat=?", arrayOf(kind.name, cat))
        compileStatement("INSERT OR REPLACE INTO item(kind,id,cat,name,norm,img,ext,ord) VALUES(?,?,?,?,?,?,?,?)").use { st ->
            list.forEachIndexed { i, x ->
                st.bindString(1, kind.name); st.bindString(2, x.id); st.bindString(3, cat); st.bindString(4, x.name)
                st.bindString(5, Lang.plain(x.name).lowercase()); st.bindString(6, x.img); st.bindString(7, x.ext); st.bindLong(8, i.toLong())
                st.executeInsert()
            }
        }
        execSQL("UPDATE cat SET synced=1 WHERE kind=? AND id=?", arrayOf(kind.name, cat))
    }

    /** Borra el contenido de las categorías que ya no se quieren ver. */
    fun purge(kind: Kind, keep: Set<String>) = tx {
        query("SELECT DISTINCT cat FROM item WHERE kind=?", kind.name) { it.getString(0) }.filter { it !in keep }.forEach {
            delete("item", "kind=? AND cat=?", arrayOf(kind.name, it))
            execSQL("UPDATE cat SET synced=0 WHERE kind=? AND id=?", arrayOf(kind.name, it))
        }
    }

    fun items(kind: Kind, cat: String) =
        query("SELECT kind,id,name,img,ext FROM item WHERE kind=? AND cat=? ORDER BY ord", kind.name, cat) { item(it, false) }

    fun find(kind: Kind, id: String): Item? =
        query("SELECT kind,id,name,img,ext FROM item WHERE kind=? AND id=? LIMIT 1", kind.name, id) { item(it, false) }.firstOrNull()
            ?: query("SELECT kind,id,name,img,ext,parent FROM fav WHERE kind=? AND id=?", kind.name, id) { item(it) }.firstOrNull()
            ?: query("SELECT kind,id,name,img,ext,parent FROM hist WHERE kind=? AND id=?", kind.name, id) { item(it) }.firstOrNull()

    fun search(kind: Kind, text: String): List<Item> {
        val words = Lang.plain(text).lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val esc = words.map { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
        return query(
            "SELECT kind,id,name,img,ext FROM item WHERE kind=?" + " AND norm LIKE ? ESCAPE '\\'".repeat(words.size) +
                " GROUP BY id ORDER BY length(name) LIMIT 40", kind.name, *esc.toTypedArray()) { item(it, false) }
    }

    fun favs(kind: Kind) = query("SELECT kind,id,name,img,ext,parent FROM fav WHERE kind=? ORDER BY ts", kind.name) { item(it) }
    fun toggleFav(x: Item): Boolean {
        if (writableDatabase.delete("fav", "kind=? AND id=?", arrayOf(x.kind.name, x.id)) > 0) return false
        writableDatabase.insert("fav", null, values(x)); return true
    }

    private fun values(x: Item) = ContentValues().apply {
        put("kind", x.kind.name); put("id", x.id); put("name", x.name); put("img", x.img); put("ext", x.ext)
        put("parent", x.parent); put("ts", System.currentTimeMillis())
    }

    fun saveProgress(x: Item, pos: Long, dur: Long) {
        writableDatabase.insertWithOnConflict("hist", null, values(x).apply { put("pos", pos); put("dur", dur) }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun dropProgress(x: Item) { writableDatabase.delete("hist", "kind=? AND id=?", arrayOf(x.kind.name, x.id)) }
    fun progress(x: Item): Progress? =
        query("SELECT pos,dur FROM hist WHERE kind=? AND id=?", x.kind.name, x.id) { Progress(x, it.getLong(0), it.getLong(1)) }.firstOrNull()

    fun history(live: Boolean) = query(
        "SELECT kind,id,name,img,ext,parent,pos,dur FROM hist WHERE kind ${if (live) "=" else "<>"} 'LIVE' ORDER BY ts DESC LIMIT 20") {
        Progress(item(it), it.getLong(6), it.getLong(7))
    }

    /** Al cambiar de cuenta los ids dejan de valer. */
    fun wipe() = tx { listOf("cat", "item", "fav", "hist").forEach { delete(it, null, null) } }
}

class AuthException : IOException("Usuario o contraseña incorrectos, o cuenta caducada")

class Xtream(val account: Account, first: String?) {
    @Volatile var host: String = first?.takeIf { it in account.hosts } ?: account.hosts.first()
        private set
    /** El host que funciona primero, luego el resto. */
    val hosts get() = listOf(host) + account.hosts.filter { it != host }

    private fun <T> call(action: String?, vararg params: Pair<String, String>, read: (Reader) -> T): T {
        var last: Exception = IOException("Sin servidores")
        for (h in hosts) {
            try {
                val url = "$h/player_api.php".toHttpUrl().newBuilder()
                    .addQueryParameter("username", account.user).addQueryParameter("password", account.pass)
                    .apply { action?.let { addQueryParameter("action", it) }; params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("El servidor respondió ${r.code}")
                    return read(r.body.charStream()).also { host = h }
                }
            } catch (e: AuthException) {
                throw e
            } catch (e: Exception) { last = e } // host caído o respuesta que no es JSON: probamos el siguiente
        }
        throw IOException("Ningún servidor responde (${last.message ?: last.javaClass.simpleName})")
    }

    fun login() = call(null) { r ->
        val u = JSONObject(r.readText()).getJSONObject("user_info")
        if (u.optString("auth") != "1" || u.optString("status", "Active").let { it.isNotEmpty() && it != "Active" && it != "null" }) throw AuthException()
    }

    fun categories(kind: Kind): List<Pair<String, String>> = call(kind.cats) { r ->
        rows(r).map { it["category_id"].orEmpty() to it["category_name"].orEmpty() }.filter { it.first.isNotEmpty() }
    }

    fun items(kind: Kind, cat: String): List<Item> = call(kind.list, "category_id" to cat) { r ->
        rows(r).filter { row ->
            // Algunos paneles ignoran category_id y devuelven todo.
            val c = row["category_id"]; c.isNullOrEmpty() || c == cat || cat in row["category_ids"].orEmpty().split(",")
        }.mapNotNull { row ->
            val id = row[if (kind == Kind.SERIES) "series_id" else "stream_id"] ?: return@mapNotNull null
            Item(kind, id, row["name"].orEmpty().trim(), row[if (kind == Kind.SERIES) "cover" else "stream_icon"].orEmpty(),
                row["container_extension"].orEmpty())
        }
    }

    private val wanted = setOf("category_id", "category_ids", "category_name", "series_id", "stream_id", "name", "cover", "stream_icon", "container_extension")

    /** Lectura en streaming: las listas pueden pesar decenas de MB. */
    private fun rows(r: Reader): List<Map<String, String>> {
        val j = JsonReader(r).apply { isLenient = true }
        if (j.peek() != JsonToken.BEGIN_ARRAY) { j.skipValue(); return emptyList() }
        return buildList {
            j.beginArray()
            while (j.hasNext()) {
                if (j.peek() != JsonToken.BEGIN_OBJECT) { j.skipValue(); continue }
                val row = HashMap<String, String>(8)
                j.beginObject()
                while (j.hasNext()) {
                    val k = j.nextName()
                    when {
                        k !in wanted -> j.skipValue()
                        j.peek() == JsonToken.STRING || j.peek() == JsonToken.NUMBER -> row[k] = j.nextString()
                        j.peek() == JsonToken.BEGIN_ARRAY -> {
                            val l = ArrayList<String>(); j.beginArray()
                            while (j.hasNext()) if (j.peek() == JsonToken.STRING || j.peek() == JsonToken.NUMBER) l += j.nextString() else j.skipValue()
                            j.endArray(); row[k] = l.joinToString(",")
                        }
                        else -> j.skipValue()
                    }
                }
                j.endObject(); add(row)
            }
            j.endArray()
        }
    }

    fun series(s: Item): SeriesInfo = call("get_series_info", "series_id" to s.id) { r ->
        val o = JSONObject(r.readText())
        val eps = o.opt("episodes")
        val groups: List<Pair<String, JSONArray>> = when (eps) {
            is JSONObject -> eps.keys().asSequence().sortedBy { it.toIntOrNull() ?: 0 }.mapNotNull { k -> eps.optJSONArray(k)?.let { k to it } }.toList()
            is JSONArray -> (0 until eps.length()).mapNotNull { i -> eps.optJSONArray(i)?.let { "${i + 1}" to it } }
            else -> emptyList()
        }
        SeriesInfo(o.optJSONObject("info").text("plot"), groups.map { (n, a) ->
            Season("Temporada $n", (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { e ->
                val num = e.optString("episode_num")
                val title = e.text("title")
                Item(Kind.EPISODE, e.optString("id"), "${s.name} · T$n E$num" + if (title.isEmpty() || title.startsWith(s.name)) "" else " · $title",
                    e.optJSONObject("info").text("movie_image").ifEmpty { s.img }, e.optString("container_extension"), s.id)
            }.distinctBy { it.id })
        })
    }

    fun plot(movie: Item): String = call("get_vod_info", "vod_id" to movie.id) { r ->
        JSONObject(r.readText()).optJSONObject("info").let { i -> i.text("plot").ifEmpty { i.text("description") } }
    }

    /** Programa actual y siguiente, si el proveedor da guía. */
    fun epg(ch: Item): List<String> = call("get_short_epg", "stream_id" to ch.id, "limit" to "2") { r ->
        val a = JSONObject(r.readText()).optJSONArray("epg_listings") ?: JSONArray()
        val f = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
        (0 until minOf(2, a.length())).map { i ->
            val e = a.getJSONObject(i)
            val title = runCatching { String(Base64.decode(e.optString("title"), Base64.DEFAULT)) }.getOrDefault("")
            val at = e.optLong("start_timestamp")
            (if (at > 0) f.format(java.util.Date(at * 1000)) + "  " else "") + title
        }
    }

    /** Todas las direcciones posibles, por orden de preferencia. */
    fun urls(x: Item): List<String> = hosts.flatMap { h ->
        val exts = if (x.kind == Kind.LIVE) listOf("ts", "m3u8") else listOf(x.ext.ifEmpty { "mp4" })
        exts.map { ext ->
            h.toHttpUrl().newBuilder().addPathSegment(x.kind.path).addPathSegment(account.user).addPathSegment(account.pass)
                .addPathSegment("${x.id}.$ext").build().toString()
        }
    }

    companion object {
        val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
        private fun JSONObject?.text(k: String) = this?.optString(k)?.takeIf { it != "null" }.orEmpty().trim()
    }
}
