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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

sealed interface Screen {
    data object Login : Screen
    data object Langs : Screen
    data object Groups : Screen
    data object NewVersion : Screen
    data object Lists : Screen
    data class Main(val tab: Tab) : Screen
    data class Detail(val item: Item) : Screen
}

enum class Tab(val label: String, val kind: Kind? = null) {
    HOME("Inicio"), LIVE("TV", Kind.LIVE), MOVIE("Películas", Kind.MOVIE), SERIES("Series", Kind.SERIES),
    PHONE("Móvil"), SETTINGS("Ajustes")
}

/** Reproducción en curso: una lista (canales o episodios) y la posición en ella. */
data class Playing(val list: List<Item>, val index: Int) { val item get() = list[index] }

/** Lista M3U añadida a la cuenta principal. */
data class Extra(val tag: String, val name: String, val url: String, val source: Source)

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
    /** Menú por temática (lo normal) o por los grupos del proveedor. */
    var byGenre by mutableStateOf(true)
    var genres by mutableStateOf<List<Pair<String, Int>>?>(null)
    var job: Job? = null
}

/** Estado global. Todo lo observable se toca solo desde el hilo principal. */
object Core {
    lateinit var db: Db
    lateinit var prefs: SharedPreferences
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile var api: Source? = null
    private lateinit var listFile: java.io.File
    @Volatile var extras: List<Extra> = emptyList()
        private set
    private val sources get() = extras.map { it.source } + listOfNotNull(api)
    /** La fuente de la que salió un título o categoría. */
    fun of(id: String): Source? { val t = Tag.of(id); return if (t.isEmpty()) api else extras.firstOrNull { it.tag == t }?.source }
    fun of(x: Item) = of(x.id)
    fun listName(id: String) = Tag.of(id).let { t -> if (t.isEmpty()) null else extras.firstOrNull { it.tag == t }?.name }
    val stack = mutableStateListOf<Screen>()
    var playing by mutableStateOf<Playing?>(null)
    @Volatile var now: NowPlaying? = null
    @Volatile var playError: String? = null
    var remoteUrl by mutableStateOf<String?>(null)
    var syncText by mutableStateOf("")
    var message by mutableStateOf<String?>(null)
    /** Cambia cuando cambian categorías, favoritos o historial. */
    var version by mutableIntStateOf(0)
    /** Avanza cada pocas películas clasificadas. */
    var genreVersion by mutableIntStateOf(0)
    var genreText by mutableStateOf("")
    var browse = Kind.main.associateWith { Browse(it) }
    private fun newBrowse() = Kind.main.associateWith { k -> Browse(k).apply { byGenre = prefs.getBoolean("genre_$k", k != Kind.MOVIE) } }

    /** Foco: se recuerda al salir de una pantalla y se restaura al volver. */
    var focused by mutableStateOf<String?>(null)
    /** Cambia al pedir una sección, aunque ya se esté en ella: se vuelve a dibujar desde arriba. */
    var visit by mutableIntStateOf(0)
        private set
    var restore: String? = null
    /** Menú de categorías en pantalla: ahí lleva ↓ desde las pestañas, esté donde esté cada cosa. */
    var menu by mutableStateOf<androidx.compose.ui.focus.FocusRequester?>(null)
    private val focusStack = ArrayList<String?>()
    private var playFocus: String? = null

    /** Los pone la pantalla activa. */
    var textSink: ((String) -> Unit)? = null
    var playerKeys: ((KeyEvent) -> Boolean)? = null
    var playerAction: ((String, Long) -> Unit)? = null

    /** Teléfono o tableta: diseño táctil y sin mando desde otro móvil. */
    var phone = false
        private set
    private lateinit var net: android.net.ConnectivityManager
    /** En el móvil, no gastar datos con descargas que pueden esperar. */
    private fun saveData() = phone && net.isActiveNetworkMetered

    fun init(ctx: Context) {
        val tv = listOf("android.software.leanback", "amazon.hardware.fire_tv").any(ctx.packageManager::hasSystemFeature) ||
            ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
        phone = !tv
        net = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        db = Db(ctx)
        power = ctx.getSystemService(android.os.PowerManager::class.java)
        ctx.registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) { dreaming = i.action == android.content.Intent.ACTION_DREAMING_STARTED }
        }, android.content.IntentFilter(android.content.Intent.ACTION_DREAMING_STARTED).apply { addAction(android.content.Intent.ACTION_DREAMING_STOPPED) })
        prefs = ctx.getSharedPreferences("sofa", Context.MODE_PRIVATE)
        browse = newBrowse()
        loadFavs()
        listFile = java.io.File(ctx.filesDir, "lista.m3u")
        extras = org.json.JSONArray(prefs.getString("extras", "[]")).let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.map { extra(it.getString("tag"), it.getString("name"), it.getString("url")) }
        }
        val user = prefs.getString("user", null)
        val m3u = prefs.getString("m3u", null)
        api = when {
            m3u != null -> list(m3u.split("\n"))
            user != null -> Xtream(Account(prefs.getString("hosts", "")!!.split("\n"), user, prefs.getString("pass", "")!!), prefs.getString("host", null))
                .also { it.loadStreamHosts(prefs.getString("streamHosts", null)) }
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

    private const val CATALOG = 4
    private fun list(links: List<String>) = M3uSource(links, listFile) { t -> scope.launch { syncText = t } }
    private fun extra(tag: String, name: String, url: String) = Extra(tag, name, url,
        M3uSource(listOf(url), java.io.File(listFile.parentFile, "lista-${tag.filter(Char::isDigit)}.m3u"), tag, name) { t -> scope.launch { syncText = t } })

    // --- Favoritos ---
    /** Categoría que reúne los favoritos de la sección. */
    const val FAVS = "#fav"
    var favKeys by mutableStateOf<Set<String>>(emptySet())
        private set
    private fun loadFavs() { favKeys = Kind.main.flatMap { db.favs(it) }.map { it.key }.toSet() }

    // --- Navegación ---
    fun open(s: Screen) { focusStack += focused; stack += s }
    fun reset(s: Screen) { playing = null; focusStack.clear(); restore = null; stack.clear(); stack += s }
    fun tab(t: Tab) {
        stopPlaying()
        prefs.edit { putString("tab", (if (t == Tab.PHONE || t == Tab.SETTINGS) Tab.HOME else t).name) }
        focusStack.clear(); stack.clear(); stack += Screen.Main(t); visit++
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
        loadFavs()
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
        if (old != null && old != id) { withContext(Dispatchers.IO) { db.wipe("") }; loadFavs() }
        prefs.edit {
            if (x is Xtream) {
                putString("hosts", a.hosts.joinToString("\n")); putString("host", x.host); putString("user", a.user); putString("pass", a.pass); remove("m3u")
            } else { putString("m3u", a.m3u.joinToString("\n")); remove("hosts"); remove("host"); remove("user"); remove("pass") }
        }
        if (x is Xtream) listFile.delete()
        api = x
        syncText = ""
        browse = newBrowse()
        reset(Screen.Langs)
        sync(force = true, fresh = x)
    }

    // --- Listas añadidas ---
    const val TDT = "https://www.tdtchannels.com/lists/tv.m3u8"

    suspend fun addList(name: String, url: String) {
        if (api == null) throw java.io.IOException("Primero conecta tu cuenta")
        if (extras.any { it.url == url }) throw java.io.IOException("Esa lista ya está añadida")
        val n = prefs.getInt("listSeq", 0) + 1
        val x = extra("@$n:", name.ifBlank { "Lista $n" }.take(20), url)
        try { withContext(Dispatchers.IO) { x.source.check() } } finally { syncText = "" }
        prefs.edit { putInt("listSeq", n) }
        saveExtras(extras + x)
        sync(only = x.source, fresh = x.source)
    }

    suspend fun removeList(tag: String) {
        if (extras.none { it.tag == tag }) return
        syncJob?.cancelAndJoin()
        saveExtras(extras.filter { it.tag != tag })
        withContext(Dispatchers.IO) { db.wipe(tag); java.io.File(listFile.parentFile, "lista-${tag.filter(Char::isDigit)}.m3u").delete() }
        loadFavs()
        browse = newBrowse()
        version++
        sync()
    }

    private fun saveExtras(l: List<Extra>) {
        extras = l
        prefs.edit { putString("extras", org.json.JSONArray(l.map { org.json.JSONObject().put("tag", it.tag).put("name", it.name).put("url", it.url) }).toString()) }
    }

    // --- Idiomas ---
    val defaultLangs = setOf("es")
    /** Categorías por idioma de la cuenta principal; las listas añadidas se ven enteras. */
    fun langCounts(kind: Kind) = db.cats(kind).filter { Tag.of(it.id).isEmpty() }.groupingBy { it.lang }.eachCount()
    fun langs(kind: Kind): Set<String>? = prefs.getStringSet("langs_$kind", null)?.toSet()
    fun wanted(c: Cat, chosen: Set<String>? = langs(c.kind)) = c.manual ?: (Tag.of(c.id).isNotEmpty() || chosen != null && c.lang in chosen)
    fun cats(kind: Kind): List<Cat> { val l = langs(kind); return db.cats(kind).filter { wanted(it, l) } }

    fun setLangs(sel: Map<Kind, Set<String>>) {
        sel.forEach { (k, v) ->
            if (v != langs(k)) { db.clearManual(k); prefs.edit { putStringSet("langs_$k", v) } }
        }
        version++; sync()
    }
    fun setCat(kind: Kind, id: String, on: Boolean) = setCats(kind, listOf(id), on)
    fun setCats(kind: Kind, ids: List<String>, on: Boolean) { db.setManual(kind, ids, on); version++; sync() }
    /** Grupos que se ofrecen en Ajustes: los de las listas añadidas y los del idioma elegido. */
    fun groups(kind: Kind): List<Cat> { val l = langs(kind); return db.cats(kind).filter { wanted(it.copy(manual = null), l) || it.manual == true } }

    // --- Sincronización ---
    private var syncJob: Job? = null

    /** Descarga categorías (una vez al día o si [force]) y el contenido de las elegidas. */
    /** [only] limita la actualización a una lista; [fresh] acaba de descargarse. */
    fun sync(force: Boolean = false, only: Source? = null, fresh: Source? = null) {
        val x = api ?: return
        val prev = syncJob
        syncJob = scope.launch {
            prev?.cancelAndJoin()
            try {
                // Al restaurar una cuenta guardada no se pasa por login: hay que leer server_info una vez.
                if (x is Xtream && x.needsServerInfo) withContext(Dispatchers.IO) { runCatching { x.check() } }
                val old = System.currentTimeMillis() - prefs.getLong("synced", 0) > 24 * 3600_000L && !saveData()
                val all = force || old || withContext(Dispatchers.IO) { Kind.main.all { db.cats(it).isEmpty() } }
                val refresh = if (all) sources else listOfNotNull(only)
                val broken = ArrayList<Source>()
                if (refresh.isNotEmpty()) {
                    syncText = "Descargando categorías…"
                    withContext(Dispatchers.IO) {
                        refresh.forEach { s ->
                            try {
                                if (s !== fresh) s.refresh()
                                // Primero se pide todo: si falla, se conserva lo que había.
                                Kind.main.map { it to s.categories(it) }.forEach { (k, l) -> db.saveCats(k, s.tag, l) }
                            } catch (e: java.io.IOException) {
                                if (sources.size == 1) throw e
                                broken += s // una lista caída no impide actualizar las demás
                            }
                        }
                    }
                    version++
                }
                if (langs(Kind.LIVE) == null) { syncText = ""; return@launch }
                val todo = withContext(Dispatchers.IO) {
                    Kind.main.flatMap { k -> cats(k).also { l -> db.purge(k, l.map { it.id }.toSet()) } }
                }.filter { c -> !c.synced || refresh.any { it.tag == Tag.of(c.id) && it !in broken } }
                var failed = 0; var mainFailed = x in broken
                val done = HashSet<Pair<Kind, String>>()
                todo.forEachIndexed { i, c ->
                    if (c.kind to c.id in done) return@forEachIndexed
                    syncText = "Actualizando ${c.kind.label.lowercase()}: ${i + 1} de ${todo.size}"
                    withContext(Dispatchers.IO) {
                        try { store(of(c.id) ?: return@withContext, c.kind, c.id).forEach { done += c.kind to it } }
                        catch (e: Exception) { ensureActive(); failed++; if (Tag.of(c.id).isEmpty()) mainFailed = true }
                    }
                    version++ // lo ya descargado aparece sin esperar al resto
                }
                if (all && !mainFailed) prefs.edit { putLong("synced", System.currentTimeMillis()) }
                syncText = when {
                    broken.isNotEmpty() -> "Sin actualizar: " + broken.joinToString { it.label }
                    failed > 0 -> "$failed categorías sin actualizar"
                    else -> ""
                }
                if (x is Xtream) prefs.edit { putString("host", x.host) }
                // Con una lista nueva delante, el menú conservaría el desplazamiento anterior.
                if (only != null) browse = newBrowse()
                if (todo.isNotEmpty()) version++
                classify()
            } catch (e: java.io.IOException) { syncText = e.message ?: "Error de red" }
        }
    }

    // --- Temáticas de las películas ---
    @Volatile var visible = false
    private lateinit var power: android.os.PowerManager
    /** El salvapantallas tapa la app, pero para el sistema el aparato sigue en uso. */
    @Volatile private var dreaming = false
    /** Con la app a la vista y sin reproducir, con salvapantallas o en reposo; nunca mientras se usa otra app.
     *  Mientras se navega por categorías del proveedor no se clasifica: solo al ver temáticas o en reposo. */
    private fun mayClassify(): Boolean {
        val wantsGenres = browse.getValue(Kind.MOVIE).byGenre
        return if (phone) visible && playing == null && !saveData() && wantsGenres
        else if (visible) playing == null && (wantsGenres || dreaming || !power.isInteractive)
        else dreaming || !power.isInteractive
    }
    private var classifyJob: Job? = null

    /**
     * Xtream solo da el género en la ficha de cada película, así que se piden de tres en tres,
     * nunca mientras se ve algo. Al primer fallo pasa a una por vez y con pausa, por si el servidor va cargado. Lo consultado se guarda.
     */
    private fun classify() {
        if (classifyJob?.isActive == true || api !is Xtream) return
        classifyJob = scope.launch {
            val skip = HashSet<String>(); var errors = 0; var n = 0; var slow = false
            suspend fun report() {
                val (done, total) = withContext(Dispatchers.IO) { db.movieGenreProgress() }
                genreText = if (done < total) "Películas clasificadas: $done de $total" else ""
                genreVersion++
            }
            report()
            while (errors < 5) {
                val batch = withContext(Dispatchers.IO) { db.moviesWithoutGenre(50 + skip.size) }.filter { it.id !in skip }
                if (batch.isEmpty()) break
                for (group in batch.chunked(if (slow) 1 else 3)) {
                    while (!mayClassify()) delay(3000)
                    val src = api as? Xtream ?: return@launch
                    val bad = group.map { x -> async(Dispatchers.IO) {
                        try { val i = src.movie(x); if (src === api) db.saveInfo(x, i); null }
                        catch (e: java.io.IOException) { x.id }
                    } }.awaitAll().filterNotNull()
                    val before = n / 75
                    n += group.size - bad.size
                    if (n / 75 != before) report()
                    if (bad.isEmpty()) { errors = 0; if (slow) delay(1000) }
                    else { skip += bad; if (++errors >= 5) break; delay(10_000); if (!slow) { slow = true; break } }
                }
            }
            report()
        }
    }

    fun setByGenre(kind: Kind, on: Boolean) {
        browse.getValue(kind).byGenre = on
        prefs.edit { putBoolean("genre_$kind", on) }
        if (kind == Kind.MOVIE && on) classify()
    }

    fun openCat(kind: Kind, id: String) {
        val b = browse.getValue(kind)
        val genre = id == FAVS || id.startsWith(Genre.PREFIX) && id != Genre.ALL // crece mientras se clasifica: se vuelve a leer
        if (b.cat == id && (b.job?.isActive == true || b.items.isNotEmpty() && !genre)) return
        val quiet = b.cat == id && b.items.isNotEmpty()
        if (b.cat != id) b.grid = LazyGridState()
        b.cat = id
        prefs.edit { putString("cat_$kind", id) }
        b.job?.cancel()
        b.job = scope.launch {
            if (!quiet) b.status = "Cargando…"
            try {
                b.items = withContext(Dispatchers.IO) { load(kind, id) }
                b.status = if (b.items.isEmpty()) "Esta categoría está vacía" else ""
            } catch (e: java.io.IOException) { b.items = emptyList(); b.status = e.message ?: "Error de red" }
        }
    }

    /** Desde la base local; si aún no se ha descargado, la pide en el momento. */
    fun load(kind: Kind, cat: String): List<Item> = if (cat == FAVS) db.favs(kind) else if (cat == Genre.ALL) db.all(kind) else if (cat.startsWith(Genre.PREFIX)) db.byGenre(kind, cat.removePrefix(Genre.PREFIX)) else db.items(kind, cat).ifEmpty {
        // Se relee de la base porque ahí ya no hay ids repetidos, que romperían las listas.
        of(cat)?.let { x -> if (db.cats(kind).none { it.id == cat && it.synced }) store(x, kind, cat); db.items(kind, cat) } ?: emptyList()
    }

    /** De una en una: hay proveedores que solo admiten una conexión y listas de decenas de MB. */
    private val storeLock = Any()
    private fun store(x: Source, kind: Kind, cat: String): Set<String> = synchronized(storeLock) {
        db.store(x, kind, cat, cats(kind).map { it.id }.toSet() + cat)
    }

    // --- Actualizaciones ---
    var update by mutableStateOf<Update?>(null)

    /** Al abrir la app, como mucho una vez al día y sin molestar si falla; con [asked] siempre responde algo. */
    fun checkUpdate(ctx: Context, asked: Boolean = false) {
        if (!asked && System.currentTimeMillis() - prefs.getLong("updateCheck", 0) in 0..24 * 3600_000L) return
        if (asked) message = "Buscando actualizaciones…"
        scope.launch {
            try {
                val u = withContext(Dispatchers.IO) { Updater.check(ctx) }
                update = u
                if (u == null) { if (asked) message = "Ya tienes la última versión" }
                else if (playing != null || stack.last() !is Screen.Main) return@launch // se vuelve a mirar en la próxima apertura
                else open(Screen.NewVersion)
                prefs.edit { putLong("updateCheck", System.currentTimeMillis()) }
            } catch (e: java.io.IOException) { if (asked) message = e.message }
        }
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
        if (t.isNotBlank()) message = "Para buscar, entra en TV, Películas o Series"
    }
}
