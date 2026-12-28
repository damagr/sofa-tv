package com.sofatv.app

import okhttp3.Request
import java.io.File
import java.io.IOException

data class M3uEntry(val kind: Kind, val group: String, val name: String, val logo: String, val url: String) {
    /** El número del enlace es estable aunque cambien el servidor o la firma de la URL. */
    val id: String get() {
        val path = url.substringBefore('?')
        val last = path.substringAfterLast('/').substringBeforeLast('.')
        return when {
            last.isNotEmpty() && last.all(Char::isDigit) -> last
            // Muchos canales comparten ruta y solo cambian los parámetros.
            kind == Kind.LIVE -> Integer.toHexString("$group\u0000$name".hashCode())
            else -> Integer.toHexString(path.hashCode())
        }
    }
}

object M3u {
    private val episode = Regex("^(.*?)[\\s._-]*[Ss](\\d{1,2})[\\s._-]*[Ee](\\d{1,4})\\b(.*)$")
    private val video = setOf("mp4", "mkv", "avi", "m4v", "mov", "wmv")

    /** Serie, temporada, episodio y resto del título, o null si no lo parece. */
    fun episode(name: String): List<String>? = episode.find(name)?.groupValues?.drop(1)?.map { it.trim() }

    private fun attr(line: String, name: String): String {
        val i = line.indexOf("$name=\""); if (i < 0) return ""
        val from = i + name.length + 2
        val to = line.indexOf('"', from)
        return if (to < 0) "" else line.substring(from, to)
    }

    fun parse(lines: Sequence<String>, each: (M3uEntry) -> Unit) {
        var info: String? = null
        for (raw in lines) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF")) { info = l; continue }
            if (l.isEmpty() || l.startsWith("#")) continue
            val i = info ?: continue
            info = null
            val name = i.substring(i.lastIndexOf('"') + 1).substringAfter(',').trim().ifEmpty { attr(i, "tvg-name") }
            val kind = when {
                "/movie/" in l -> Kind.MOVIE
                "/series/" in l -> Kind.SERIES
                l.substringBefore('?').substringAfterLast('.').lowercase() in video -> if (episode(name) != null) Kind.SERIES else Kind.MOVIE
                else -> Kind.LIVE
            }
            each(M3uEntry(kind, attr(i, "group-title").ifEmpty { "Sin grupo" }, name, attr(i, "tvg-logo"), l))
        }
    }
}

/** Lista M3U: se guarda en disco (pueden ser decenas de MB) y se recorre en streaming. */
class M3uSource(
    private val links: List<String>, private val file: File, override val tag: String = "", private val name: String = "",
    private val progress: (String) -> Unit,
) : Source {
    override val label get() = name.ifEmpty { "Lista M3U" }
    private var groups: Map<Kind, Set<String>>? = null

    override fun check() = download()
    override fun refresh() = download()

    private fun download() {
        val tmp = File(file.path + ".tmp")
        var last: Exception? = null
        for (u in links) try {
            Xtream.http.newCall(Request.Builder().url(u).build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("el servidor respondió ${r.code}")
                r.body.byteStream().use { inp -> tmp.outputStream().use { out ->
                    val b = ByteArray(65536); var total = 0L; var shown = 0L
                    while (true) {
                        val n = inp.read(b); if (n < 0) break
                        if (total == 0L && "#EXTM3U" !in String(b, 0, n)) throw IOException("el enlace no devuelve una lista M3U")
                        out.write(b, 0, n); total += n
                        if (total - shown > 3_000_000) { shown = total; progress("Descargando lista: ${total / 1_000_000} MB") }
                    }
                    if (total == 0L) throw IOException("la lista está vacía")
                } }
            }
            if (!tmp.renameTo(file)) throw IOException("no se puede guardar la lista")
            groups = null
            return
        } catch (e: IOException) { last = NetError.worst(last, e)
        } catch (e: IllegalArgumentException) { last = NetError.worst(last, IOException("enlace no válido", e)) }
        tmp.delete()
        throw IOException("Ningún enlace M3U funciona: ${NetError.text(last ?: IOException("no hay enlaces"))}")
    }

    private fun read(each: (M3uEntry) -> Unit) {
        if (!file.exists()) download()
        file.bufferedReader().useLines { M3u.parse(it, each) }
    }

    override fun categories(kind: Kind): List<Pair<String, String>> {
        val g = groups ?: Kind.main.associateWith { LinkedHashSet<String>() }.also { m -> read { m.getValue(it.kind).add(it.group) }; groups = m }
        return g.getValue(kind).map { tag + it to if (name.isEmpty()) it else "$name · $it" }
    }

    override fun fetch(kind: Kind, cat: String, wanted: Set<String>, add: (String, Item) -> Unit): Set<String> {
        val seen = HashSet<String>()
        // Un canal repetido con el mismo nombre es una dirección alternativa: se guardan juntas.
        val live = LinkedHashMap<String, Pair<String, Item>>()
        read { e ->
            val group = tag + e.group
            if (e.kind != kind || group !in wanted) return@read
            if (kind == Kind.LIVE) {
                live.merge("$group\u0000${e.name}", group to Item(kind, tag + e.id, e.name, e.logo, e.url)) { a, n -> a.first to a.second.copy(ext = a.second.ext + "\n" + n.second.ext) }
                return@read
            }
            if (kind == Kind.MOVIE) { add(group, Item(kind, tag + e.id, e.name, e.logo, e.url)); return@read }
            val p = M3u.episode(e.name) ?: listOf(e.name, "1", "1", "")
            val sid = tag + Integer.toHexString("${e.group}\u0000${p[0]}".hashCode())
            if (seen.add(sid)) add(group, Item(Kind.SERIES, sid, p[0], e.logo))
            add(sid, Item(Kind.EPISODE, tag + e.id, "${p[0]} · T${p[1].toInt()} E${p[2].toInt()}" + if (p[3].isEmpty()) "" else " · ${p[3].trimStart('-', ' ')}", e.logo, e.url, sid))
        }
        live.values.forEach { (g, x) -> add(g, x) }
        return wanted.filter { Tag.of(it) == tag }.toSet()
    }

    override fun series(s: Item): SeriesInfo {
        val n = Regex(" · T(\\d+) E(\\d+)")
        fun num(x: Item, g: Int) = n.find(x.name)?.groupValues?.get(g)?.toIntOrNull() ?: 0
        return SeriesInfo("", Core.db.items(Kind.EPISODE, s.id).map { it.copy(parent = s.id) }.groupBy { num(it, 1) }.toSortedMap()
            .map { (t, l) -> Season("Temporada $t", l.sortedBy { num(it, 2) }) })
    }

    override fun movie(x: Item) = MovieInfo("", emptyList())
    override fun epg(ch: Item) = emptyList<String>()
    /** Favoritos e historial guardan la URL de entonces: se prefiere la de la última lista. */
    override fun urls(x: Item) = (Core.db.fresh(x)?.ext ?: x.ext).split("\n").filter { it.startsWith("http") }
}
