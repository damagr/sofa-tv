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
    var job: Job? = null
}

/** Estado global. Todo lo observable se toca solo desde el hilo principal. */
object Core {
    lateinit var db: Db
    lateinit var prefs: SharedPreferences
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile var api: Xtream? = null
    val stack = mutableStateListOf<Screen>()
    var playing by mutableStateOf<Playing?>(null)
    @Volatile var now: NowPlaying? = null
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
        val user = prefs.getString("user", null)
        if (user == null) { stack += Screen.Login; return }
        api = Xtream(Account(prefs.getString("hosts", "")!!.split("\n"), user, prefs.getString("pass", "")!!), prefs.getString("host", null))
        Kind.main.forEach { browse.getValue(it).cat = prefs.getString("cat_$it", null) }
        if (langs(Kind.LIVE) == null) { stack += Screen.Langs } else {
            stack += Screen.Main(Tab.entries.firstOrNull { it.name == prefs.getString("tab", null) } ?: Tab.HOME)
        }
        sync()
    }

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
    suspend fun login(a: Account) {
        val x = Xtream(a, null)
        withContext(Dispatchers.IO) { x.login() }
        syncJob?.cancelAndJoin()
        val other = prefs.getString("user", null).let { it != null && it != a.user }
        if (other) withContext(Dispatchers.IO) { db.wipe() }
        prefs.edit {
            putString("hosts", a.hosts.joinToString("\n")); putString("host", x.host); putString("user", a.user); putString("pass", a.pass)
        }
        api = x
        browse = Kind.main.associateWith { Browse(it) }
        reset(Screen.Langs)
        sync(force = true)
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
    fun sync(force: Boolean = false) {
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
                todo.forEachIndexed { i, c ->
                    syncText = "Actualizando ${i + 1} de ${todo.size}"
                    withContext(Dispatchers.IO) {
                        try { db.saveItems(c.kind, c.id, x.items(c.kind, c.id)) }
                        catch (e: Exception) { ensureActive(); failed++ }
                    }
                }
                if (refresh && failed == 0) prefs.edit { putLong("synced", System.currentTimeMillis()) }
                syncText = if (failed > 0) "$failed categorías sin actualizar" else ""
                prefs.edit { putString("host", x.host) }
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
        api?.let { db.saveItems(kind, cat, it.items(kind, cat)); db.items(kind, cat) } ?: emptyList()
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
        query = t
        if ((stack.last() as? Screen.Main)?.tab != Tab.SEARCH || playing != null) tab(Tab.SEARCH)
    }
}
