package com.sofatv.app

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

sealed interface Screen {
    data object Login : Screen
    data object Langs : Screen
    data class Main(val tab: Tab) : Screen
    data class Detail(val item: Item) : Screen
}

enum class Tab(val label: String, val kind: Kind? = null) {
    HOME("Inicio"), LIVE("TV", Kind.LIVE), MOVIE("Películas", Kind.MOVIE), SERIES("Series", Kind.SERIES),
    SEARCH("Buscar"), PHONE("Móvil"), SETTINGS("Ajustes")
}

/** Reproducción en curso: una lista (canales o episodios) y la posición en ella. */
data class Playing(val list: List<Item>, val index: Int) { val item get() = list[index] }

data class NowPlaying(val item: Item, val pos: Long, val dur: Long, val paused: Boolean)

/** Estado de cada sección; vive fuera de la pantalla para volver justo donde se estaba. */
class Browse(val kind: Kind) {
    var cat by mutableStateOf<String?>(null)
    var items by mutableStateOf<List<Item>>(emptyList())
    var status by mutableStateOf("")
    var catList = LazyListState()
    var grid = LazyGridState()
    /** Búsqueda dentro de la sección; con texto, la rejilla muestra [found] en vez de la categoría. */
    var query by mutableStateOf("")
    var found by mutableStateOf<List<Item>?>(null)
    var foundGrid = LazyGridState()
    var job: Job? = null
}

/** Estado global. Todo lo observable se toca solo desde el hilo principal. */
object Core {
    lateinit var db: Db
    lateinit var prefs: SharedPreferences
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile var api: Source? = null
    private lateinit var listFile: java.io.File
    val stack = mutableStateListOf<Screen>()
    var playing by mutableStateOf<Playing?>(null)
    @Volatile var now: NowPlaying? = null
    @Volatile var playError: String? = null
    var remoteUrl by mutableStateOf<String?>(null)
    var syncText by mutableStateOf("")
    var message by mutableStateOf<String?>(null)
    /** Cambia cuando cambian categorías, favoritos o historial. */
    var version by mutableIntStateOf(0)
    var query by mutableStateOf("")
    var browse = Kind.main.associateWith { Browse(it) }

    /** Foco: se recuerda al salir de una pantalla y se restaura al volver. */
    var focused: String? = null
    var restore: String? = null
    private val focusStack = ArrayList<String?>()
    private var playFocus: String? = null

    /** Los pone la pantalla activa. */
    var textSink: ((String) -> Unit)? = null
    var playerKeys: ((KeyEvent) -> Boolean)? = null
    var playerAction: ((String, Long) -> Unit)? = null

    fun init(ctx: Context) {
        db = Db(ctx)
        prefs = ctx.getSharedPreferences("sofa", Context.MODE_PRIVATE)
        listFile = java.io.File(ctx.filesDir, "lista.m3u")
        val user = prefs.getString("user", null)
        val m3u = prefs.getString("m3u", null)
        api = when {
            m3u != null -> list(m3u.split("\n"))
            user != null -> Xtream(Account(prefs.getString("hosts", "")!!.split("\n"), user, prefs.getString("pass", "")!!), prefs.getString("host", null))
            else -> { stack += Screen.Login; return }
        }
        // Al cambiar la detección de idiomas o la forma de descargar hay que rehacer el catálogo.
        if (prefs.getInt("catalog", 0) != CATALOG) prefs.edit { putInt("catalog", CATALOG); remove("synced") }
        Kind.main.forEach { browse.getValue(it).cat = prefs.getString("cat_$it", null) }
        if (langs(Kind.LIVE) == null) { stack += Screen.Langs } else {
            stack += Screen.Main(Tab.entries.firstOrNull { it.name == prefs.getString("tab", null) } ?: Tab.HOME)
        }
        sync()
    }

    private const val CATALOG = 2
    private fun list(links: List<String>) = M3uSource(links, listFile) { t -> scope.launch { syncText = t } }

    // --- Navegación ---
    fun open(s: Screen) { focusStack += focused; stack += s }
    fun reset(s: Screen) { playing = null; focusStack.clear(); restore = null; stack.clear(); stack += s }
    fun tab(t: Tab) {
        stopPlaying()
        prefs.edit { putString("tab", (if (t == Tab.PHONE || t == Tab.SETTINGS) Tab.HOME else t).name) }
        focusStack.clear(); stack.clear(); stack += Screen.Main(t)
    }
    /** Devuelve false si ya no hay a dónde volver. */
    fun back(): Boolean {
        if (stack.size > 1) { stack.removeAt(stack.lastIndex); restore = focusStack.removeLastOrNull(); return true }
        val s = stack.last()
        if (s is Screen.Main && s.tab != Tab.HOME) { tab(Tab.HOME); return true }
        return false
    }
    fun play(list: List<Item>, item: Item) {
        if (playing == null) playFocus = focused
        val i = list.indexOfFirst { it.key == item.key }
        playing = if (i >= 0) Playing(list, i) else Playing(listOf(item), 0)
    }
    fun stopPlaying() {
        if (playing == null) return
        playing = null; now = null; restore = playFocus; version++
    }
    fun fav(x: Item) {
        message = if (db.toggleFav(x)) "Añadido a favoritos" else "Quitado de favoritos"
        version++
    }

    // --- Cuenta ---
    /** [mode]: "xtream", "m3u" o "auto" (servidores y, si fallan, la lista). */
    suspend fun login(a: Account, mode: String = "auto") {
        syncJob?.cancelAndJoin()
        val hosts = a.hosts.isNotEmpty() && a.user.isNotEmpty() && mode != "m3u"
        val m3u = a.m3u.isNotEmpty() && mode != "xtream"
        if (!hosts && !m3u) throw java.io.IOException(if (mode == "m3u") "El texto no tiene ningún enlace M3U" else "El texto no tiene usuario, contraseña y servidor")
        val x: Source = withContext(Dispatchers.IO) {
            val main = if (hosts) Xtream(a, null) else list(a.m3u)
            try { main.apply { check() } } catch (e: java.io.IOException) {
                if (!hosts || !m3u) throw e
                list(a.m3u).apply { check() }
            }
        }
        val id = if (x is Xtream) a.user else "m3u:" + a.m3u.first()
        val old = prefs.getString("m3u", null)?.let { "m3u:" + it.substringBefore("\n") } ?: prefs.getString("user", null)
        if (old != null && old != id) withContext(Dispatchers.IO) { db.wipe() }
        prefs.edit {
            if (x is Xtream) {
                putString("hosts", a.hosts.joinToString("\n")); putString("host", x.host); putString("user", a.user); putString("pass", a.pass); remove("m3u")
            } else { putString("m3u", a.m3u.joinToString("\n")); remove("hosts"); remove("host"); remove("user"); remove("pass") }
        }
        if (x is Xtream) listFile.delete()
        api = x
        syncText = ""
        browse = Kind.main.associateWith { Browse(it) }
        reset(Screen.Langs)
        sync(force = true, skipDownload = true)
    }

    // --- Idiomas ---
    val defaultLangs = setOf("es")
    fun langs(kind: Kind): Set<String>? = prefs.getStringSet("langs_$kind", null)?.toSet()
    fun wanted(c: Cat, chosen: Set<String>? = langs(c.kind)) = c.manual ?: (chosen != null && c.lang in chosen)
    fun cats(kind: Kind): List<Cat> { val l = langs(kind); return db.cats(kind).filter { wanted(it, l) } }

    fun setLangs(sel: Map<Kind, Set<String>>) {
        sel.forEach { (k, v) ->
            if (v != langs(k)) { db.clearManual(k); prefs.edit { putStringSet("langs_$k", v) } }
        }
        version++; sync()
    }
    fun setCat(kind: Kind, id: String, on: Boolean) { db.setManual(kind, id, on); version++; sync() }

    // --- Sincronización ---
    private var syncJob: Job? = null

    /** Descarga categorías (una vez al día o si [force]) y el contenido de las elegidas. */
    fun sync(force: Boolean = false, skipDownload: Boolean = false) {
        val x = api ?: return
        val prev = syncJob
        syncJob = scope.launch {
            prev?.cancelAndJoin()
            try {
                val old = System.currentTimeMillis() - prefs.getLong("synced", 0) > 24 * 3600_000L
                val refresh = force || old || withContext(Dispatchers.IO) { Kind.main.all { db.cats(it).isEmpty() } }
                if (refresh) {
                    syncText = "Descargando categorías…"
                    withContext(Dispatchers.IO) {
                        if (!skipDownload) x.refresh()
                        // Primero se pide todo: si falla, se conserva lo que había.
                        Kind.main.map { it to x.categories(it) }.forEach { (k, l) -> db.saveCats(k, l) }
                    }
                    version++
                }
                if (langs(Kind.LIVE) == null) { syncText = ""; return@launch }
                val todo = withContext(Dispatchers.IO) {
                    Kind.main.flatMap { k -> cats(k).also { l -> db.purge(k, l.map { it.id }.toSet()) } }
                }.filter { refresh || !it.synced }
                var failed = 0
                val done = HashSet<Pair<Kind, String>>()
                todo.forEachIndexed { i, c ->
                    if (c.kind to c.id in done) return@forEachIndexed
                    syncText = "Actualizando ${c.kind.label.lowercase()}: ${i + 1} de ${todo.size}"
                    withContext(Dispatchers.IO) {
                        try { store(x, c.kind, c.id).forEach { done += c.kind to it } }
                        catch (e: Exception) { ensureActive(); failed++ }
                    }
                    version++ // lo ya descargado aparece sin esperar al resto
                }
                if (refresh && failed == 0) prefs.edit { putLong("synced", System.currentTimeMillis()) }
                syncText = if (failed > 0) "$failed categorías sin actualizar" else ""
                if (x is Xtream) prefs.edit { putString("host", x.host) }
                if (todo.isNotEmpty()) version++
            } catch (e: java.io.IOException) { syncText = e.message ?: "Error de red" }
        }
    }

    fun openCat(kind: Kind, id: String) {
        val b = browse.getValue(kind)
        if (b.cat == id && (b.items.isNotEmpty() || b.job?.isActive == true)) return
        if (b.cat != id) b.grid = LazyGridState()
        b.cat = id
        prefs.edit { putString("cat_$kind", id) }
        b.job?.cancel()
        b.job = scope.launch {
            b.status = "Cargando…"
            try {
                b.items = withContext(Dispatchers.IO) { load(kind, id) }
                b.status = if (b.items.isEmpty()) "Esta categoría está vacía" else ""
            } catch (e: java.io.IOException) { b.items = emptyList(); b.status = e.message ?: "Error de red" }
        }
    }

    /** Desde la base local; si aún no se ha descargado, la pide en el momento. */
    fun load(kind: Kind, cat: String): List<Item> = db.items(kind, cat).ifEmpty {
        // Se relee de la base porque ahí ya no hay ids repetidos, que romperían las listas.
        api?.let { x -> if (db.cats(kind).none { it.id == cat && it.synced }) store(x, kind, cat); db.items(kind, cat) } ?: emptyList()
    }

    /** De una en una: hay proveedores que solo admiten una conexión y listas de decenas de MB. */
    private val storeLock = Any()
    private fun store(x: Source, kind: Kind, cat: String): Set<String> = synchronized(storeLock) {
        db.store(x, kind, cat, cats(kind).map { it.id }.toSet() + cat)
    }

    // --- Emparejamiento con el móvil ---
    val token: String get() = prefs.getString("token", null) ?: newToken()
    fun newToken(): String {
        val t = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        prefs.edit(commit = true) { putString("token", t) }
        return t
    }

    fun remoteText(t: String) {
        val sink = textSink
        if (playing == null && sink != null) { sink(t); return }
        if (api == null) return
        val kind = (stack.last() as? Screen.Main)?.tab?.kind
        if (playing == null && kind != null) { browse.getValue(kind).query = t; return }
        query = t
        if ((stack.last() as? Screen.Main)?.tab != Tab.SEARCH || playing != null) tab(Tab.SEARCH)
    }
}
