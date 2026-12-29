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
data class Item(val kind: Kind, val id: String, val name: String, val img: String = "", val ext: String = "", val parent: String = "",
    /** Género tal cual lo da el proveedor; solo viene al descargar. */ val genre: String = "",
    /** Segundos Unix en que el proveedor lo añadió; solo viene al descargar. */ val added: Long = 0) {
    val key get() = "$kind:$id"
}

data class Progress(val item: Item, val pos: Long, val dur: Long)
/** [audio]: idioma que declara el proveedor ("spa", "eng"…), vacío si no lo dice. */
data class MovieInfo(val plot: String, val genres: List<String>, val audio: String = "")
data class Season(val name: String, val episodes: List<Item>)
data class SeriesInfo(val plot: String, val seasons: List<Season>)

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sofa.db", null, 4) {
    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE cat(kind TEXT,id TEXT,name TEXT,lang TEXT,manual INTEGER,synced INTEGER DEFAULT 0,ord INTEGER,PRIMARY KEY(kind,id))")
        db.execSQL("CREATE TABLE item(kind TEXT,id TEXT,cat TEXT,name TEXT,norm TEXT,img TEXT,ext TEXT,ord INTEGER,added INTEGER DEFAULT 0,PRIMARY KEY(kind,cat,id)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE fav(kind TEXT,id TEXT,name TEXT,img TEXT,ext TEXT,parent TEXT,ts INTEGER,PRIMARY KEY(kind,id))")
        db.execSQL("CREATE TABLE hist(kind TEXT,id TEXT,name TEXT,img TEXT,ext TEXT,parent TEXT,pos INTEGER,dur INTEGER,ts INTEGER,PRIMARY KEY(kind,id))")
        db.execSQL(ADDED)
        genres(db)
    }
    private val ADDED get() = "CREATE INDEX item_added ON item(kind,added)"

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) genres(db) else if (old < 3) db.execSQL("ALTER TABLE genre ADD COLUMN audio TEXT")
        if (old < 4) { db.execSQL("ALTER TABLE item ADD COLUMN added INTEGER DEFAULT 0"); db.execSQL(ADDED) }
    }

    /** Aparte de item para que sobreviva a cada actualización del catálogo. */
    private fun genres(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE genre(kind TEXT,id TEXT,genres TEXT,audio TEXT,PRIMARY KEY(kind,id)) WITHOUT ROWID")
        db.execSQL("CREATE INDEX item_id ON item(kind,id)")
    }

    fun saveInfo(x: Item, i: MovieInfo) =
        writableDatabase.execSQL("INSERT OR REPLACE INTO genre(kind,id,genres,audio) VALUES(?,?,?,?)", arrayOf(x.kind.name, x.id, Genre.pack(i.genres), i.audio))
    fun audio(x: Item): String = query("SELECT audio FROM genre WHERE kind=? AND id=?", x.kind.name, x.id) { it.getString(0).orEmpty() }.firstOrNull().orEmpty()
    fun count(kind: Kind): Int = query("SELECT count(DISTINCT id) FROM item WHERE kind=?", kind.name) { it.getInt(0) }.first()
    fun all(kind: Kind) = query("SELECT kind,id,name,img,ext FROM item WHERE kind=? GROUP BY id ORDER BY min(ord)", kind.name) { item(it, false) }
    fun genres(x: Item): List<String> = query("SELECT genres FROM genre WHERE kind=? AND id=?", x.kind.name, x.id) { Genre.unpack(it.getString(0)) }.firstOrNull().orEmpty()

    /** Géneros con cuántos títulos tiene cada uno, por orden alfabético. */
    fun genreCounts(kind: Kind): List<Pair<String, Int>> {
        val n = java.util.TreeMap<String, Int>(java.text.Collator.getInstance(java.util.Locale("es")))
        query("SELECT genres FROM genre WHERE kind=?1 AND EXISTS(SELECT 1 FROM item WHERE item.kind=?1 AND item.id=genre.id)", kind.name) { it.getString(0) }
            .forEach { g -> Genre.unpack(g).forEach { n[it] = (n[it] ?: 0) + 1 } }
        return n.toList()
    }
    fun byGenre(kind: Kind, genre: String) = query(
        "SELECT i.kind,i.id,i.name,i.img,i.ext FROM item i JOIN genre g ON g.kind=i.kind AND g.id=i.id WHERE i.kind=? AND g.genres LIKE ? GROUP BY i.id ORDER BY min(i.ord)",
        kind.name, "%|$genre|%") { item(it, false) }

    /** Películas de la cuenta principal todavía sin consultar, en el orden del proveedor. */
    fun moviesWithoutGenre(limit: Int) = query(
        "SELECT i.kind,i.id,i.name,i.img,i.ext FROM item i LEFT JOIN genre g ON g.kind=i.kind AND g.id=i.id WHERE i.kind='MOVIE' AND g.audio IS NULL AND ${Tag.sql("i.id", "")} GROUP BY i.id ORDER BY min(i.ord) LIMIT $limit") { item(it, false) }
    /** Clasificadas y total. */
    fun movieGenreProgress(): Pair<Int, Int> = query(
        "SELECT count(DISTINCT CASE WHEN g.audio IS NOT NULL THEN g.id END),count(DISTINCT i.id) FROM item i LEFT JOIN genre g ON g.kind=i.kind AND g.id=i.id WHERE i.kind='MOVIE' AND ${Tag.sql("i.id", "")}") { it.getInt(0) to it.getInt(1) }.first()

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
    fun saveCats(kind: Kind, tag: String, list: List<Pair<String, String>>) = tx {
        val old = cats(kind).associateBy { it.id }
        delete("cat", "kind=? AND ${Tag.sql("id", tag)}", arrayOf(kind.name))
        // Las listas añadidas van delante de la cuenta principal.
        val first = if (tag.isEmpty()) 0 else -1_000_000 + tag.filter(Char::isDigit).toInt() * 10_000
        list.forEachIndexed { i, (id, name) ->
            insertWithOnConflict("cat", null, ContentValues().apply {
                put("kind", kind.name); put("id", id); put("name", name); put("lang", Lang.guess(name)); put("ord", first + i)
                old[id]?.manual?.let { put("manual", if (it) 1 else 0) }
                put("synced", if (old[id]?.synced == true) 1 else 0)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun setManual(kind: Kind, id: String, on: Boolean) =
        writableDatabase.execSQL("UPDATE cat SET manual=? WHERE kind=? AND id=?", arrayOf<Any>(if (on) 1 else 0, kind.name, id))

    fun setManual(kind: Kind, ids: List<String>, on: Boolean) = tx { ids.forEach { setManual(kind, it, on) } }

    fun clearManual(kind: Kind) = writableDatabase.execSQL("UPDATE cat SET manual=NULL WHERE kind=? AND ${Tag.sql("id", "")}", arrayOf(kind.name))

    /**
     * Descarga con [Source.fetch] y guarda por lotes: catálogos de cientos de miles de títulos no caben
     * en memoria, y una transacción única bloquearía favoritos e historial.
     */
    fun store(src: Source, kind: Kind, cat: String, wanted: Set<String>): Set<String> {
        val seen = HashSet<String>(); val batch = ArrayList<Pair<String, Item>>(500); var ord = 0
        fun flush() { val from = ord; ord += batch.size; if (batch.isNotEmpty()) insert(batch, from, seen); batch.clear() }
        val done = src.fetch(kind, cat, wanted) { c, x -> batch += c to x; if (batch.size >= 500) flush() }
        flush()
        tx { done.forEach { c ->
            if (c !in seen) delete("item", "kind=? AND cat=?", arrayOf(kind.name, c))
            execSQL("UPDATE cat SET synced=1 WHERE kind=? AND id=?", arrayOf(kind.name, c))
        } }
        return done
    }

    private fun insert(list: List<Pair<String, Item>>, from: Int, seen: MutableSet<String>) = tx {
        list.forEach { (c, x) -> if (seen.add(c)) delete("item", "kind=? AND cat=?", arrayOf(x.kind.name, c)) }
        compileStatement("INSERT OR REPLACE INTO item(kind,id,cat,name,norm,img,ext,ord,added) VALUES(?,?,?,?,?,?,?,?,?)").use { st ->
            list.forEachIndexed { i, (cat, x) ->
                st.bindString(1, x.kind.name); st.bindString(2, x.id); st.bindString(3, cat); st.bindString(4, x.name)
                st.bindString(5, Lang.plain(x.name).lowercase()); st.bindString(6, x.img); st.bindString(7, x.ext); st.bindLong(8, (from + i).toLong()); st.bindLong(9, x.added)
                st.executeInsert()
                if (x.genre.isNotEmpty()) execSQL("INSERT OR REPLACE INTO genre(kind,id,genres,audio) VALUES(?,?,?,'')", arrayOf(x.kind.name, x.id, Genre.pack(Genre.parse(x.genre))))
            }
        }
    }

    /** Borra el contenido de las categorías que ya no se quieren ver. */
    fun purge(kind: Kind, keep: Set<String>) = tx {
        query("SELECT DISTINCT cat FROM item WHERE kind=?", kind.name) { it.getString(0) }.filter { it !in keep }.forEach {
            delete("item", "kind=? AND cat=?", arrayOf(kind.name, it))
            execSQL("UPDATE cat SET synced=0 WHERE kind=? AND id=?", arrayOf(kind.name, it))
        }
        if (kind == Kind.SERIES) execSQL("DELETE FROM item WHERE kind='EPISODE' AND cat NOT IN (SELECT id FROM item WHERE kind='SERIES')")
    }

    /** Lo último que ha añadido el proveedor. */
    fun newest(kind: Kind, limit: Int) = query("SELECT kind,id,name,img,ext FROM item WHERE kind=? AND added>0 ORDER BY added DESC LIMIT ${limit * 3}", kind.name) { item(it, false) }
        .distinctBy { it.id }.take(limit)

    fun items(kind: Kind, cat: String) =
        query("SELECT kind,id,name,img,ext FROM item WHERE kind=? AND cat=? ORDER BY ord", kind.name, cat) { item(it, false) }

    /** Con categoría si se conoce (episodios); si no, busca en las del tipo. */
    fun fresh(x: Item): Item? = if (x.parent.isEmpty()) inCatalog(x.kind, x.id)
        else query("SELECT kind,id,name,img,ext FROM item WHERE kind=? AND cat=? AND id=?", x.kind.name, x.parent, x.id) { item(it, false) }.firstOrNull()

    private fun inCatalog(kind: Kind, id: String) =
        query("SELECT kind,id,name,img,ext FROM item WHERE kind=? AND id=? LIMIT 1", kind.name, id) { item(it, false) }.firstOrNull()

    fun find(kind: Kind, id: String): Item? = inCatalog(kind, id)
            ?: query("SELECT kind,id,name,img,ext,parent FROM fav WHERE kind=? AND id=?", kind.name, id) { item(it) }.firstOrNull()
            ?: query("SELECT kind,id,name,img,ext,parent FROM hist WHERE kind=? AND id=?", kind.name, id) { item(it) }.firstOrNull()

    fun search(kind: Kind, text: String, limit: Int = 40): List<Item> {
        val words = Lang.plain(text).lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val esc = words.map { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
        return query(
            "SELECT kind,id,name,img,ext FROM item WHERE kind=?" + " AND norm LIKE ? ESCAPE '\\'".repeat(words.size) +
                " GROUP BY id ORDER BY length(name) LIMIT $limit", kind.name, *esc.toTypedArray()) { item(it, false) }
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

    /** Al cambiar de cuenta (o quitar una lista) sus ids dejan de valer. */
    fun wipe(tag: String) = tx {
        listOf("cat" to "id", "item" to "cat", "fav" to "id", "hist" to "id", "genre" to "id").forEach { (t, col) -> delete(t, Tag.sql(col, tag), null) }
    }
}

/** IP pública y operador con los servicios que usa «Ver mi IP»; solo se llama a petición del usuario. */
fun netInfo(): String {
    val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS).callTimeout(9, TimeUnit.SECONDS).build()
    try {
        val req = Request.Builder().url("https://ipinfo.io/json").header("Accept", "application/json").build()
        client.newCall(req).execute().use { r ->
            if (r.isSuccessful) {
                val o = JSONObject(r.body.string())
                val ip = o.optString("ip").trim()
                val org = o.optString("org").trim()
                val place = listOf(o.optString("city").trim(), o.optString("country").trim()).filter { it.isNotEmpty() && it != "null" }.joinToString(", ")
                if (ip.isNotEmpty() && ip != "null")
                    return "IP pública: " + listOf(ip, org, place).filter { it.isNotEmpty() && it != "null" }.joinToString(" · ")
            }
        }
    } catch (_: Exception) {}
    try {
        val req = Request.Builder().url("https://api.ipify.org").build()
        client.newCall(req).execute().use { r ->
            val ip = r.body.string().trim()
            if (r.isSuccessful && ip.isNotEmpty()) return "IP pública: $ip (sin datos del operador)"
        }
    } catch (_: Exception) {}
    throw IOException("no se pudo consultar la IP")
}

/** De los fallos de varios servidores, el que más dice: un nombre que no existe solo cuenta si no hay otra cosa. */
object NetError {
    fun isDns(e: Throwable) = generateSequence(e) { it.cause }.any { it is java.net.UnknownHostException }
    fun worst(a: Exception?, b: Exception): Exception = if (a == null || (isDns(a) && !isDns(b))) b else a
    fun text(e: Throwable): String = when {
        isDns(e) -> "tu red no encuentra el servidor; revisa el DNS, la VPN o si la dirección sigue existiendo"
        generateSequence(e) { it.cause }.any { it is java.net.SocketTimeoutException } -> "el servidor no responde"
        generateSequence(e) { it.cause }.any { it is java.net.ConnectException } -> "el servidor no acepta la conexión"
        else -> e.message ?: e.javaClass.simpleName
    }
}

class AuthException : IOException("Usuario o contraseña incorrectos, o cuenta caducada")

/**
 * Los ids de las listas añadidas llevan delante "@1:", "@2:"…; los de la cuenta principal van tal cual.
 * Así conviven en las mismas tablas sin pisarse.
 */
object Tag {
    private val re = Regex("^@\\d+:")
    fun of(id: String) = re.find(id)?.value.orEmpty()
    /** Condición SQL para las filas de una lista (o de la cuenta principal si está vacía). */
    fun sql(col: String, tag: String) = if (tag.isEmpty()) "$col NOT GLOB '@[0-9]*:*'" else "$col GLOB '$tag*'"
}

/** De dónde sale el catálogo: un servidor Xtream o una lista M3U. */
interface Source {
    val tag: String get() = ""
    val label: String
    fun check()
    /** Vuelve a bajar lo que se guarde en local, si procede. */
    fun refresh() {}
    fun categories(kind: Kind): List<Pair<String, String>>
    /** Pide [cat]; si la fuente lo entrega todo junto, aprovecha las [wanted]. Devuelve las categorías completas. */
    fun fetch(kind: Kind, cat: String, wanted: Set<String>, add: (String, Item) -> Unit): Set<String>
    fun series(s: Item): SeriesInfo
    fun movie(x: Item): MovieInfo
    fun epg(ch: Item): List<String>
    fun urls(x: Item): List<String>
}

/** Origen para los enlaces de vídeo que declara el panel en `server_info` (como hace IPTV Smarters). */
internal fun streamOrigin(url: String, port: String, httpsPort: String, protocol: String): String? {
    val raw = url.trim()
    val withoutScheme = raw.substringAfter("://")
    val hostPort = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val host = if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBefore(':')
    if (host.isEmpty()) return null
    val portInUrl = hostPort.removePrefix(host).removePrefix(":").toIntOrNull()
    val scheme = when (protocol.trim().lowercase()) {
        "https" -> "https"
        "http" -> "http"
        else -> if (raw.startsWith("https://", true)) "https" else "http"
    }
    val chosen = (if (scheme == "https") httpsPort else port).trim().toIntOrNull() ?: portInUrl
    if (chosen != null && chosen !in 1..65535) return null
    return scheme + "://" + host + (chosen?.let { ":$it" } ?: "")
}

class Xtream(val account: Account, first: String?) : Source {
    override val label get() = host
    @Volatile var host: String = first?.takeIf { it in account.hosts } ?: account.hosts.first()
        private set
    /** El host que funciona primero, luego el resto. */
    val hosts get() = listOf(host) + account.hosts.filter { it != host }
    /** Origen de los enlaces de vídeo según `server_info`; vacío para usar el de la API. */
    @Volatile private var streamHosts: List<String> = emptyList()
    @Volatile private var serverInfoLoaded = false
    val needsServerInfo get() = !serverInfoLoaded
    fun loadStreamHosts(saved: String?) {
        val l = saved.orEmpty().split("\n").filter { it.isNotBlank() }
        if (l.isNotEmpty()) { streamHosts = l; serverInfoLoaded = true }
    }

    private fun <T> call(action: String?, vararg params: Pair<String, String>, read: (Reader) -> T): T {
        var last: Exception? = null
        for (h in (hosts + streamHosts).distinct()) {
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
            } catch (e: Exception) { last = NetError.worst(last, e) } // host caído o respuesta que no es JSON: probamos el siguiente
        }
        throw IOException("No se puede conectar: ${NetError.text(last ?: IOException("no hay servidores"))}")
    }

    override fun check() = call(null) { r ->
        val o = JSONObject(r.readText())
        val u = o.getJSONObject("user_info")
        if (u.optString("auth") != "1" || u.optString("status", "Active").let { it.isNotEmpty() && it != "Active" && it != "null" }) throw AuthException()
        val si = o.optJSONObject("server_info")
        streamHosts = listOfNotNull(si?.let { streamOrigin(it.text("url"), it.text("port"), it.text("https_port"), it.text("server_protocol")) })
        serverInfoLoaded = true
        Core.prefs.edit().putString("streamHosts", streamHosts.joinToString("\n")).apply()
        android.util.Log.i("SofaTV", "Origen de vídeo del panel: ${streamHosts.firstOrNull() ?: "(el de la API)"}")
        Unit
    }

    override fun categories(kind: Kind): List<Pair<String, String>> = call(kind.cats) { r ->
        buildList { rows(r) { row -> row["category_id"]?.takeIf { it.isNotEmpty() }?.let { add(it to row["category_name"].orEmpty()) } } }
    }

    override fun fetch(kind: Kind, cat: String, wanted: Set<String>, add: (String, Item) -> Unit): Set<String> {
        // Como IPTV Smarters: una sola petición sin category_id y reparto local por categoría.
        val ownCats = wanted.filter { Tag.of(it).isEmpty() }.toSet() + cat
        val bulk = runCatching { fetchBulk(kind, ownCats, add) }.getOrNull()
        if (bulk != null) return bulk
        return fetchOne(kind, cat, ownCats, add) // respaldo para paneles que exigen category_id
    }

    /** Devuelve null si el panel no da las categorías de cada fila o no devuelve nada. */
    private fun fetchBulk(kind: Kind, wanted: Set<String>, add: (String, Item) -> Unit): Set<String>? {
        var count = 0
        var missing = false
        return call(kind.list) { r ->
            rows(r) { row ->
                val id = row[if (kind == Kind.SERIES) "series_id" else "stream_id"] ?: return@rows
                val own = (row["category_ids"].orEmpty().split(",") + row["category_id"].orEmpty()).filter { it.isNotEmpty() }.toSet()
                if (own.isEmpty()) { missing = true; return@rows }
                count++
                val x = Item(kind, id, row["name"].orEmpty().trim(), row[if (kind == Kind.SERIES) "cover" else "stream_icon"].orEmpty(),
                    row["container_extension"].orEmpty(), genre = row["genre"].orEmpty().trim(),
                    added = if (kind == Kind.LIVE) 0 else row[if (kind == Kind.SERIES) "last_modified" else "added"]?.toLongOrNull() ?: 0)
                own.forEach { if (it in wanted) add(it, x) }
            }
            if (count == 0 || missing) null else wanted
        }
    }

    private fun fetchOne(kind: Kind, cat: String, wanted: Set<String>, add: (String, Item) -> Unit): Set<String> =
        call(kind.list, "category_id" to cat) { r ->
            var everything = false // algunos paneles ignoran category_id y devuelven el catálogo entero
            rows(r) { row ->
                val id = row[if (kind == Kind.SERIES) "series_id" else "stream_id"] ?: return@rows
                val own = (row["category_ids"].orEmpty().split(",") + row["category_id"].orEmpty()).filter { it.isNotEmpty() }.toSet()
                val x = Item(kind, id, row["name"].orEmpty().trim(), row[if (kind == Kind.SERIES) "cover" else "stream_icon"].orEmpty(),
                    row["container_extension"].orEmpty(), genre = row["genre"].orEmpty().trim(),
                    added = if (kind == Kind.LIVE) 0 else row[if (kind == Kind.SERIES) "last_modified" else "added"]?.toLongOrNull() ?: 0)
                if (own.isEmpty() || cat in own) add(cat, x) else everything = true
                own.forEach { if (it != cat && it in wanted) add(it, x) }
            }
            if (everything) wanted + cat else setOf(cat)
        }

    private val fields = setOf("category_id", "category_ids", "category_name", "series_id", "stream_id", "name", "cover", "stream_icon", "container_extension", "genre", "added", "last_modified")

    /** Lectura en streaming: las listas pueden pesar decenas de MB. */
    private fun rows(r: Reader, each: (Map<String, String>) -> Unit) {
        val j = JsonReader(r).apply { isLenient = true }
        if (j.peek() != JsonToken.BEGIN_ARRAY) { j.skipValue(); return }
        run {
            j.beginArray()
            while (j.hasNext()) {
                if (j.peek() != JsonToken.BEGIN_OBJECT) { j.skipValue(); continue }
                val row = HashMap<String, String>(8)
                j.beginObject()
                while (j.hasNext()) {
                    val k = j.nextName()
                    when {
                        k !in fields -> j.skipValue()
                        j.peek() == JsonToken.STRING || j.peek() == JsonToken.NUMBER -> row[k] = j.nextString()
                        j.peek() == JsonToken.BEGIN_ARRAY -> {
                            val l = ArrayList<String>(); j.beginArray()
                            while (j.hasNext()) if (j.peek() == JsonToken.STRING || j.peek() == JsonToken.NUMBER) l += j.nextString() else j.skipValue()
                            j.endArray(); row[k] = l.joinToString(",")
                        }
                        else -> j.skipValue()
                    }
                }
                j.endObject(); each(row)
            }
            j.endArray()
        }
    }

    override fun series(s: Item): SeriesInfo = call("get_series_info", "series_id" to s.id) { r ->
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

    override fun movie(x: Item): MovieInfo = call("get_vod_info", "vod_id" to x.id) { r ->
        val t = r.readText() // una ficha rota cuenta como "sin datos", no como servidor caído
        val i = runCatching { JSONObject(t).optJSONObject("info") }.getOrNull()
        MovieInfo(i.text("plot").ifEmpty { i.text("description") }, Genre.parse(i.text("genre")),
            i?.optJSONObject("audio")?.optJSONObject("tags").text("language"))
    }

    /** Programa actual y siguiente, si el proveedor da guía. */
    override fun epg(ch: Item): List<String> = call("get_short_epg", "stream_id" to ch.id, "limit" to "2") { r ->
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
    override fun urls(x: Item): List<String> = (streamHosts + hosts).distinct().flatMap { h ->
        val base = runCatching { h.toHttpUrl() }.getOrNull() ?: return@flatMap emptyList()
        val exts = if (x.kind == Kind.LIVE) listOf("ts", "m3u8") else listOf(x.ext.ifEmpty { "mp4" })
        exts.map { ext ->
            base.newBuilder().addPathSegment(x.kind.path).addPathSegment(account.user).addPathSegment(account.pass)
                .addPathSegment("${x.id}.$ext").build().toString()
        }
    }

    companion object {
        val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
        private fun JSONObject?.text(k: String) = this?.optString(k)?.takeIf { it != "null" }.orEmpty().trim()
    }
}
