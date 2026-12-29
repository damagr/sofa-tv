package com.sofatv.app

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val Bg = Color(0xFF0E1116)
val Panel1 = Color(0xFF1B212B)
val Accent = Color(0xFFFFB454)
val Muted = Color(0xFF9AA5B4)
private val Ink = Color(0xFFF1F3F6)
/** Margen lateral: en la tele deja fuera los bordes que algunas recortan. */
val Edge get() = if (Core.phone) 16.dp else 48.dp

@Composable
fun Root() {
    MaterialTheme(darkColorScheme(background = Bg, surface = Bg, primary = Accent, onBackground = Ink, onSurface = Ink)) {
        CompositionLocalProvider(LocalContentColor provides Ink) {
            Box(Modifier.fillMaxSize().background(Bg)) {
                val playing = Core.playing
                if (playing != null) PlayerScreen(playing) else {
                    val s = Core.stack.last()
                    val atRoot = Core.stack.size == 1 && (s !is Screen.Main || s.tab == Tab.HOME)
                    // En mitad de Inicio, Atrás sube al menú; desde el menú, sale de la app.
                    val deep by remember { derivedStateOf { Core.focused?.startsWith("tab:") != true } }
                    BackHandler(!atRoot || s is Screen.Main && deep) { if (atRoot) Core.tab(Tab.HOME) else Core.back() }
                    key(s, Core.visit) { Box(if (Core.phone) Modifier.safeDrawingPadding() else Modifier) {
                        when (s) {
                            Screen.Login -> LoginScreen()
                            Screen.Langs -> LangsScreen()
                            Screen.Groups -> GroupsScreen()
                            Screen.NewVersion -> NewVersionScreen()
                            Screen.Lists -> ListsScreen()
                            is Screen.Main -> MainScreen(s.tab)
                            is Screen.Detail -> DetailScreen(s.item)
                        }
                    } }
                }
                Core.message?.let { m ->
                    LaunchedEffect(m) { delay(2500); Core.message = null }
                    Text(m, Modifier.align(Alignment.TopCenter).padding(top = if (Core.phone) 60.dp else 30.dp).clip(RoundedCornerShape(20.dp)).background(Accent)
                        .padding(horizontal = 20.dp, vertical = 8.dp), Color.Black, fontSize = 16.sp)
                }
            }
        }
    }
}

/** Pieza base: todo lo que se puede enfocar con el mando. [fkey] permite recuperar el foco al volver. */
@Composable
fun FocusBox(
    onClick: () -> Unit, modifier: Modifier = Modifier, fkey: String? = null, initial: Boolean = false, selected: Boolean = false,
    onLong: (() -> Unit)? = null, onFocus: () -> Unit = {}, zoom: Float = 1f, content: @Composable BoxScope.() -> Unit,
) {
    var on by remember { mutableStateOf(false) }
    val req = remember { FocusRequester() }
    val shape = RoundedCornerShape(10.dp)
    LaunchedEffect(Unit) {
        val back = Core.restore
        if (if (back != null) back == fkey else initial) { Core.restore = null; runCatching { req.requestFocus() } }
    }
    Box(modifier
        .graphicsLayer { val z = if (on) zoom else 1f; scaleX = z; scaleY = z }
        .focusRequester(req)
        .onFocusChanged { on = it.isFocused; if (on) { Core.focused = fkey; onFocus() } }
        .onPreviewKeyEvent { if (it.key == Key.Menu && onLong != null) { if (it.type == KeyEventType.KeyUp) onLong(); true } else false }
        .clip(shape)
        .background(if (selected) Color(0xFF3A3020) else Panel1)
        .border(if (on) 3.dp else 1.dp, if (on) Accent else if (selected) Color(0xFF7A5C2E) else Color.Transparent, shape)
        .combinedClickable(remember { MutableInteractionSource() }, null, onLongClick = onLong, onClick = onClick),
        content = content)
}

@Composable
fun Btn(label: String, modifier: Modifier = Modifier, initial: Boolean = false, selected: Boolean = false, fkey: String? = null, onClick: () -> Unit) =
    FocusBox(onClick, modifier, fkey, initial, selected) { Text(label, Modifier.padding(horizontal = 18.dp, vertical = 10.dp), fontSize = 16.sp, maxLines = 1) }

@Composable
fun Bar(f: Float) = Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x55FFFFFF))) {
    Box(Modifier.fillMaxHeight().fillMaxWidth(f.coerceIn(0f, 1f)).background(Accent))
}

/** Campo que solo abre el teclado al pulsar OK; mientras está enfocado, recibe lo que se escriba en el móvil. */
@Composable
fun Field(label: String, value: String, modifier: Modifier = Modifier, initial: Boolean = false, hint: String? = null, lines: Int = 1, onChange: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val change by rememberUpdatedState(onChange)
    val sink: (String) -> Unit = remember { { t -> change(t) } }
    DisposableEffect(Unit) { onDispose { if (Core.textSink === sink) Core.textSink = null } }
    val req = remember { FocusRequester() }
    Column(modifier) {
        if (hint == null) Text(label, color = Muted, fontSize = 15.sp, modifier = Modifier.padding(bottom = 4.dp))
        if (editing) {
            var had by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { req.requestFocus() }
            val focus = LocalFocusManager.current
            BasicTextField(value, onChange, Modifier.fillMaxWidth().focusRequester(req)
                // El campo se queda con ↑ y ↓; con un mando eso dejaría el foco atrapado.
                .onPreviewKeyEvent {
                    val dir = when (it.key) { Key.DirectionUp -> FocusDirection.Up; Key.DirectionDown -> FocusDirection.Down; else -> null }
                    if (dir != null && it.type == KeyEventType.KeyDown) focus.moveFocus(dir)
                    dir != null
                }
                .onFocusChanged { if (it.isFocused) had = true else if (had) editing = false }
                .clip(RoundedCornerShape(10.dp)).background(Panel1).border(3.dp, Accent, RoundedCornerShape(10.dp)).padding(14.dp),
                singleLine = lines == 1, maxLines = lines, textStyle = TextStyle(Ink, fontSize = 17.sp), cursorBrush = SolidColor(Accent),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { Core.restore = "field:$label"; editing = false }))
        } else FocusBox({ editing = true }, Modifier.fillMaxWidth(), "field:$label", initial, onFocus = { Core.textSink = sink }) {
            Text(value.ifEmpty { hint ?: if (Core.phone) "Toca para escribir" else "Pulsa OK o escribe desde el móvil" }, Modifier.padding(14.dp), if (value.isEmpty()) Muted else Ink, fontSize = 17.sp, maxLines = 1)
        }
    }
}

@Composable
fun Qr(size: Dp) {
    val url = Core.remoteUrl
    if (url == null) { Text("Conecta la tele a la WiFi para usar el móvil", color = Muted); return }
    val bmp = remember(url) {
        val m = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0)
        Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until m.width) for (y in 0 until m.height) setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }.asImageBitmap()
    }
    Image(bmp, "Código QR para el móvil", Modifier.size(size).clip(RoundedCornerShape(10.dp)), filterQuality = FilterQuality.None)
}

@Composable
private fun LoginScreen() {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf("http://") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    @Composable fun Form() {
        Text("O escríbelo aquí", fontSize = 24.sp)
        Field("Servidor o enlace M3U (varios separados por espacios)", host, initial = true) { host = it }
        Field("Usuario", user) { user = it }
        Field("Contraseña", pass) { pass = it }
        Text("Con un enlace M3U no hacen falta usuario ni contraseña.", color = Muted, fontSize = 15.sp)
        Btn("Entrar") {
            val m3u = Paste.urls(host).filter(Paste::isM3u)
            val hosts = if (m3u.isNotEmpty()) emptyList() else host.split(Regex("[\\s,]+")).filter { it.isNotBlank() }.mapNotNull(Paste::host)
            if (m3u.isEmpty() && (hosts.isEmpty() || user.isBlank() || pass.isBlank())) { status = "Faltan datos"; return@Btn }
            status = "Conectando…"
            scope.launch { try { Core.login(Account(hosts, user.trim(), pass.trim(), m3u)) } catch (e: java.io.IOException) { status = e.message.orEmpty() } }
        }
        Text(Core.syncText.ifEmpty { status }, color = Accent, fontSize = 17.sp)
    }
    if (Core.phone) {
        var paste by remember { mutableStateOf("") }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Edge), Arrangement.spacedBy(12.dp)) {
            Text("Conecta tu cuenta", fontSize = 26.sp)
            Field("Pega el mensaje de tu proveedor o un enlace M3U", paste, lines = 5) { paste = it }
            Btn("Conectar") {
                val a = Paste.parse(paste)
                if (a == null) { status = "No encuentro usuario, contraseña y servidor en el texto"; return@Btn }
                status = "Conectando…"
                scope.launch { try { Core.login(a) } catch (e: java.io.IOException) { status = e.message.orEmpty() } }
            }
            Form()
        }
        return
    }
    Row(Modifier.fillMaxSize().padding(Edge), Arrangement.spacedBy(60.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally) {
            Text("Hazlo desde el móvil", fontSize = 24.sp)
            Qr(230.dp)
            Text("Escanea el código con el móvil en la misma WiFi y pega el mensaje de tu proveedor.", color = Muted, fontSize = 17.sp)
        }
        Column(Modifier.weight(1f), Arrangement.spacedBy(12.dp)) { Form() }
    }
}

@Composable
private fun LangsScreen() {
    val v = Core.version
    val counts by produceState(emptyMap<Kind, Map<String, Int>>(), v) {
        value = withContext(Dispatchers.IO) { Kind.main.associateWith(Core::langCounts) }
    }
    val sel = remember { Kind.main.associateWith { mutableStateListOf<String>().apply { addAll(Core.langs(it) ?: Core.defaultLangs) } } }
    // Si se eligen desde el móvil con esta pantalla abierta, se reflejan aquí.
    LaunchedEffect(v) { sel.forEach { (k, l) -> Core.langs(k)?.let { l.clear(); l.addAll(it) } } }
    Column(Modifier.fillMaxSize().padding(horizontal = Edge, vertical = 27.dp), Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("¿Qué idiomas quieres ver?", fontSize = 26.sp, lineHeight = 32.sp)
                Text("El número indica las categorías de cada idioma." + if (Core.phone) "" else " Desde el móvil puedes ajustar categorías sueltas.", color = Muted, fontSize = 16.sp)
            }
            Btn("Guardar", initial = true) {
                Core.setLangs(sel.mapValues { it.value.toSet() })
                if (Core.stack.size > 1) Core.back() else Core.reset(Screen.Main(Tab.HOME))
            }
        }
        if (counts.values.all { it.isEmpty() }) Text(Core.syncText.ifEmpty { "Cargando…" }, color = Accent)
        if (Core.phone) {
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Kind.main.forEach { k ->
                    val chosen = sel.getValue(k)
                    item { Text(k.label, Modifier.padding(top = 10.dp), fontSize = 20.sp) }
                    items(Lang.names.keys.filter { it in counts[k].orEmpty() }) { c ->
                        Btn((if (c in chosen) "✓  " else "     ") + Lang.names[c] + "  (${counts[k]!![c]})", Modifier.fillMaxWidth(), selected = c in chosen) { if (!chosen.remove(c)) chosen.add(c) }
                    }
                }
            }
            return@Column
        }
        Row(Modifier.fillMaxSize(), Arrangement.spacedBy(24.dp)) {
            Kind.main.forEach { k ->
                val chosen = sel.getValue(k)
                Column(Modifier.weight(1f)) {
                    Text(k.label, Modifier.padding(bottom = 8.dp), fontSize = 20.sp)
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
                        items(Lang.names.keys.filter { it in counts[k].orEmpty() }) { c ->
                            FocusBox({ if (!chosen.remove(c)) chosen.add(c) }, Modifier.fillMaxWidth(), selected = c in chosen) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp), Arrangement.SpaceBetween) {
                                    Text((if (c in chosen) "✓  " else "     ") + Lang.names[c], fontSize = 16.sp)
                                    Text("${counts[k]!![c]}", color = Muted, fontSize = 16.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MainScreen(tab: Tab) {
    if (Core.phone) {
        Column(Modifier.fillMaxSize()) {
            if (Core.syncText.isNotEmpty()) Text(Core.syncText, Modifier.padding(horizontal = Edge, vertical = 4.dp), Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Box(Modifier.weight(1f).fillMaxWidth()) { TabContent(tab) }
            Row(Modifier.fillMaxWidth().background(Color(0xFF161B22))) {
                (Tab.entries - Tab.PHONE).forEach { t ->
                    Box(Modifier.weight(1f).height(56.dp).clickable { Core.tab(t) }, Alignment.Center) {
                        Text(t.label, color = if (t == tab) Accent else Muted, fontSize = 14.sp, maxLines = 1)
                    }
                }
            }
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(top = 22.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Edge).focusGroup(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Tab.entries.forEach { t -> Btn(t.label, Modifier.focusProperties { Core.menu?.let { down = it } }, selected = t == tab, fkey = "tab:$t", initial = t == tab) { Core.restore = "tab:$t"; Core.tab(t) } }
            Spacer(Modifier.weight(1f))
            Text(Core.syncText.ifEmpty { if (tab == Tab.HOME || tab.kind != null) "Mantén OK: favorito ★" else "" }, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(14.dp))
        TabContent(tab)
    }
}

@Composable
private fun TabContent(tab: Tab) = when (tab) {
    Tab.HOME -> HomeTab()
    Tab.LIVE, Tab.MOVIE, Tab.SERIES -> BrowseTab(tab.kind!!)
    Tab.PHONE -> PhoneTab()
    Tab.SETTINGS -> SettingsTab()
}

private fun activate(x: Item, list: List<Item>) = when (x.kind) {
    Kind.LIVE -> Core.play(list, x)
    Kind.EPISODE -> Core.play(listOf(x), x)
    else -> Core.open(Screen.Detail(x))
}

@Composable
private fun Card(x: Item, list: List<Item>, prefix: String, modifier: Modifier = Modifier, progress: Float? = null, onClick: () -> Unit = { activate(x, list) }) {
    val wide = x.kind == Kind.LIVE || x.kind == Kind.EPISODE
    FocusBox(onClick, modifier, "$prefix${x.key}", onLong = if (x.kind == Kind.EPISODE) null else ({ Core.fav(x) }), zoom = 1.05f) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9 else 2f / 3).background(Color(0xFF11151B)), Alignment.Center) {
                Text(x.name.take(1), color = Color(0xFF39424F), fontSize = 34.sp)
                Core.listName(x.id)?.let { Text(it, Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xCC3A3020)).padding(horizontal = 5.dp), Accent, fontSize = 12.sp) }
                if (x.img.startsWith("http")) AsyncImage(x.img, null, Modifier.fillMaxSize().padding(if (x.kind == Kind.LIVE) 10.dp else 0.dp),
                    contentScale = if (x.kind == Kind.LIVE) ContentScale.Fit else ContentScale.Crop)
                if (x.key in Core.favKeys) Text("★", Modifier.align(Alignment.TopEnd).padding(5.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xCC000000)).padding(horizontal = 5.dp), Accent, fontSize = 16.sp)
            }
            if (progress != null) Bar(progress)
            Text(x.name, Modifier.padding(8.dp), fontSize = 15.sp, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
        }
    }
}

@Composable
private fun RowOf(title: String, list: List<Item>, progress: Map<String, Float> = emptyMap(), onClick: ((Item) -> Unit)? = null) {
    if (list.isEmpty()) return
    Column(Modifier.padding(bottom = 16.dp)) {
        Text(title, Modifier.padding(start = Edge, bottom = 6.dp), fontSize = 19.sp)
        LazyRow(contentPadding = PaddingValues(horizontal = Edge, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(list, { it.key }) { x ->
                val w = if (x.kind == Kind.LIVE || x.kind == Kind.EPISODE) 190.dp else 140.dp
                Card(x, list, "$title:", Modifier.width(w), progress[x.key], onClick?.let { { it(x) } } ?: { activate(x, list) })
            }
        }
    }
}

private class Home(val going: List<Progress>, val recent: List<Item>, val favs: Map<Kind, List<Item>>, val tdt: List<Item>, val films: List<Item>, val series: List<Item>) {
    val empty get() = going.isEmpty() && recent.isEmpty() && favs.values.all { it.isEmpty() } && tdt.isEmpty() && films.isEmpty() && series.isEmpty()
}

@Composable
private fun HomeTab() {
    val v = Core.version
    // Lectura pequeña y local: en el hilo principal para que el foco pueda restaurarse al volver.
    val h = remember(v) { Home(Core.db.history(false), Core.db.history(true).map { it.item }, Kind.main.associateWith { Core.db.favs(it) },
        Core.extras.firstOrNull { it.url == Core.TDT }?.let { t -> Core.cats(Kind.LIVE).firstOrNull { c -> Tag.of(c.id) == t.tag } }?.let { Core.db.items(Kind.LIVE, it.id) }.orEmpty(),
        Core.db.newest(Kind.MOVIE, 20), Core.db.newest(Kind.SERIES, 20)) }
    if (h.empty) {
        Text("Aquí verás lo que dejes a medias, tus últimos canales y tus favoritos.\n\nPara guardar un favorito, " + (if (Core.phone) "mantén el dedo" else "mantén pulsado OK (o pulsa el botón de menú ≡)") + " sobre cualquier canal, película o serie.",
            Modifier.padding(Edge), Muted, fontSize = 18.sp)
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = if (Core.phone) 12.dp else 0.dp)) {
        RowOf("Seguir viendo", h.going.map { it.item }, h.going.associate { it.item.key to it.pos.toFloat() / it.dur.coerceAtLeast(1) }) { Core.play(listOf(it), it) }
        RowOf("Últimos canales", h.recent)
        RowOf("Canales favoritos", h.favs.getValue(Kind.LIVE))
        RowOf("Películas favoritas", h.favs.getValue(Kind.MOVIE))
        RowOf("Series favoritas", h.favs.getValue(Kind.SERIES))
        RowOf("TDT en abierto", h.tdt)
        RowOf("Películas añadidas hace poco", h.films)
        RowOf("Series añadidas o ampliadas hace poco", h.series)
    }
}

@Composable
private fun BrowseTab(kind: Kind) {
    val b = Core.browse.getValue(kind)
    val v = Core.version
    val real = remember(v) { Core.cats(kind) }
    val hasFavs = Core.favKeys.any { it.startsWith("$kind:") }
    if (real.isEmpty()) {
        Text(Core.syncText.ifEmpty { "No hay categorías con los idiomas elegidos. Cámbialos en Ajustes." }, Modifier.padding(Edge), Muted, fontSize = 18.sp); return
    }
    val gv = Core.genreVersion
    // Muchos proveedores lo meten todo en un solo grupo: entonces no hay nada que alternar.
    val canSwitch = kind != Kind.LIVE && real.size > 1
    val wantGenre = kind != Kind.LIVE && (b.byGenre || !canSwitch)
    LaunchedEffect(v, gv) { // también en modo grupos: de esto depende que salga el botón para volver
        if (kind != Kind.LIVE) b.genres = withContext(Dispatchers.IO) { Core.db.genreCounts(kind).let { g -> if (g.isEmpty()) g else listOf("" to Core.db.count(kind)) + g } }
    }
    val genres = b.genres
    // Las listas M3U no traen temáticas: ahí se usan sus grupos.
    val cats = remember(real, genres, wantGenre, hasFavs) {
        val l = if (!wantGenre || genres?.isEmpty() == true) real
        else genres.orEmpty().map { (g, n) -> Cat(kind, Genre.PREFIX + g, "${g.ifEmpty { "Todas" }}  ($n)", "", null, true) }
        if (hasFavs && l.isNotEmpty()) listOf(Cat(kind, Core.FAVS, "★ Favoritos", "", null, true)) + l else l
    }
    LaunchedEffect(Core.favKeys) { if (hasFavs && b.cat == Core.FAVS) Core.openCat(kind, Core.FAVS) }
    LaunchedEffect(cats) { if (cats.isNotEmpty()) Core.openCat(kind, (cats.firstOrNull { it.id == b.cat } ?: cats.first { it.id != Core.FAVS }).id) }
    var pending by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pending) { pending?.let { delay(300); Core.openCat(kind, it) } }
    val searching = b.query.isNotBlank()
    val content = remember { FocusRequester() } // → desde cualquier categoría va al contenido, no a la casilla
    val scope = rememberCoroutineScope()
    // Lo enfocado desaparece con los resultados: se espera a la rejilla nueva y se enfoca.
    fun clear() { b.query = ""; scope.launch { delay(150); runCatching { content.requestFocus() } } }
    BackHandler(searching) { clear() }
    LaunchedEffect(b.query, v) {
        if (!searching) { b.found = null; return@LaunchedEffect }
        delay(250)
        val r = withContext(Dispatchers.IO) { Core.db.search(kind, b.query, 200) }
        if (r != b.found) { b.foundGrid = LazyGridState(); b.found = r }
    }
    @Composable fun Search() {
        Row(Modifier.fillMaxWidth().padding(start = if (Core.phone) Edge else 6.dp, end = Edge, bottom = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Field("Buscar en ${kind.label}", b.query, Modifier.weight(1f), hint = "Buscar en ${kind.label}…") { b.query = it }
            if (searching) Btn("✕ Quitar") { clear() }
            else if (!Core.phone && canSwitch && !genres.isNullOrEmpty()) Btn(if (b.byGenre) "Grupos del proveedor" else "Ver por categorías") { Core.setByGenre(kind, !b.byGenre); b.catList = LazyListState() }
        }
    }
    @Composable fun Results() {
        val found = b.found
        Box(Modifier.fillMaxSize().focusRequester(content).focusGroup()) {
        if (searching && found != null && found.isEmpty()) Text("Nada en ${kind.label} con «${b.query}»", Modifier.padding(20.dp), Muted, fontSize = 17.sp)
        else if (searching && found == null) Text("Buscando…", Modifier.padding(20.dp), Muted, fontSize = 17.sp)
        else if (!searching && cats.isEmpty()) Text("Cargando…", Modifier.padding(20.dp), Muted, fontSize = 17.sp)
        else if (!searching && b.status.isNotEmpty()) Text(b.status, Modifier.padding(20.dp), Muted, fontSize = 17.sp)
        else LazyVerticalGrid(if (Core.phone) GridCells.Adaptive(if (kind == Kind.LIVE) 150.dp else 105.dp) else GridCells.Fixed(if (kind == Kind.LIVE) 4 else 5), Modifier.fillMaxSize(), if (searching) b.foundGrid else b.grid,
            PaddingValues(start = if (Core.phone) Edge else 6.dp, end = Edge, top = 6.dp, bottom = 27.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val shown = if (searching) found.orEmpty() else b.items
            items(shown, { it.id }) { Card(it, shown, "grid:") }
        }
        }
    }
    if (Core.phone) {
        Column(Modifier.fillMaxSize().padding(top = 10.dp)) {
            Search()
            LazyRow(state = b.catList, contentPadding = PaddingValues(horizontal = Edge, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(cats, { it.id }) { c -> Btn(c.name, selected = !searching && c.id == b.cat) { b.query = ""; Core.openCat(kind, c.id) } }
                if (canSwitch && !genres.isNullOrEmpty()) item { Btn(if (b.byGenre) "Grupos del proveedor" else "Ver por categorías") { Core.setByGenre(kind, !b.byGenre); b.catList = LazyListState() } }
            }
            if (wantGenre && kind == Kind.MOVIE && Core.genreText.isNotEmpty()) Text(Core.genreText, Modifier.padding(horizontal = Edge), Muted, fontSize = 13.sp)
            Results()
        }
        return
    }
    Row(Modifier.fillMaxSize().padding(start = Edge)) {
        val menu = remember { FocusRequester() }
        DisposableEffect(Unit) { Core.menu = menu; onDispose { if (Core.menu === menu) Core.menu = null } }
        LazyColumn(Modifier.width(270.dp).focusRequester(menu).focusRestorer(), b.catList, PaddingValues(bottom = 27.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items(cats, { it.id }) { c ->
                FocusBox({ b.query = ""; Core.openCat(kind, c.id) }, Modifier.fillMaxWidth().focusProperties { right = content }, "cat:${c.id}", selected = !searching && c.id == b.cat,
                    onFocus = { if (!searching) pending = c.id }) {
                    Text(c.name, Modifier.padding(horizontal = 12.dp, vertical = 9.dp), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (wantGenre && kind == Kind.MOVIE && Core.genreText.isNotEmpty()) item { Text(Core.genreText, Modifier.padding(8.dp), Muted, fontSize = 14.sp) }
        }
        Spacer(Modifier.width(18.dp))
        Column(Modifier.fillMaxSize()) {
            Search()
            Results()
        }
    }
}

/** Qué grupos de canales aparecen en TV; cada cambio se guarda al momento. */
@Composable
private fun GroupsScreen() {
    val v = Core.version
    val l = remember(v) { Core.groups(Kind.LIVE) }
    val langs = Core.langs(Kind.LIVE)
    Column(Modifier.fillMaxSize().padding(horizontal = Edge, vertical = 27.dp), Arrangement.spacedBy(14.dp)) {
        FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Arrangement.spacedBy(10.dp)) {
            Column(if (Core.phone) Modifier.fillMaxWidth() else Modifier.weight(1f)) {
                Text("¿Qué canales quieres ver?", fontSize = 26.sp)
                Text("Solo los grupos marcados salen en TV. Se guarda al momento.", color = Muted, fontSize = 16.sp)
            }
            Btn("Marcar todos") { Core.setCats(Kind.LIVE, l.map { it.id }, true) }
            Btn("Quitar todos") { Core.setCats(Kind.LIVE, l.map { it.id }, false) }
            Btn("Listo", initial = true) { Core.back() }
        }
        if (l.isEmpty()) Text(Core.syncText.ifEmpty { "No hay grupos de canales" }, color = Accent)
        LazyVerticalGrid(GridCells.Fixed(if (Core.phone) 1 else 3), Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(l, { it.id }) { c ->
                val on = Core.wanted(c, langs)
                FocusBox({ Core.setCat(Kind.LIVE, c.id, !on) }, Modifier.fillMaxWidth(), selected = on) {
                    Text((if (on) "✓  " else "     ") + c.name, Modifier.padding(horizontal = 14.dp, vertical = 9.dp), if (on) Ink else Muted, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun PhoneTab() = Row(Modifier.fillMaxSize().padding(Edge), Arrangement.spacedBy(Edge), Alignment.CenterVertically) {
    Qr(280.dp)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Tu móvil como mando", fontSize = 28.sp)
        Text("Escanéalo con la cámara, en la misma WiFi que la tele.\nPodrás escribir, buscar, elegir qué ver y controlar la reproducción.\nGuarda la página en favoritos: el código no cambia.", color = Muted, fontSize = 17.sp, lineHeight = 26.sp)
        Core.remoteUrl?.let { Text(it.substringBefore("#"), color = Accent, fontSize = 17.sp) }
    }
}

@Composable
private fun SettingsTab() {
    val act = LocalContext.current as MainActivity
    val scope = rememberCoroutineScope()
    var netText by remember { mutableStateOf<String?>(null) }
    var checkingNet by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Edge, vertical = 10.dp).widthIn(max = 520.dp), Arrangement.spacedBy(10.dp)) {
        Btn("Idiomas de TV, películas y series", Modifier.fillMaxWidth(), fkey = "set:langs") { Core.open(Screen.Langs) }
        Btn("Elegir qué canales se ven (TDT y otros)", Modifier.fillMaxWidth(), fkey = "set:groups") { Core.open(Screen.Groups) }
        Btn("Actualizar el catálogo ahora", Modifier.fillMaxWidth()) { Core.sync(true) }
        if (Core.extras.none { it.url == Core.TDT }) Btn("Añadir la TDT en abierto", Modifier.fillMaxWidth()) {
            Core.message = "Añadiendo la TDT…"
            scope.launch { Core.message = try { Core.addList("TDT", Core.TDT); "TDT añadida: está en la sección TV" } catch (e: java.io.IOException) { e.message } }
        }
        Btn("Listas añadidas", Modifier.fillMaxWidth(), fkey = "set:lists") { Core.open(Screen.Lists) }
        Btn("Cambiar de cuenta", Modifier.fillMaxWidth(), fkey = "set:login") { Core.open(Screen.Login) }
        if (!Core.phone) Btn("Desvincular los móviles", Modifier.fillMaxWidth()) { Core.newToken(); act.updateUrl(); Core.message = "Hay que volver a escanear el QR" }
        Btn(if (checkingNet) "Consultando IP…" else "Ver mi IP y conexión", Modifier.fillMaxWidth(), fkey = "set:ip") {
            if (!checkingNet) {
                checkingNet = true; netText = null
                scope.launch {
                    netText = try { withContext(Dispatchers.IO) { netInfo() } } catch (e: java.io.IOException) { "No se pudo consultar: ${e.message}" }
                    checkingNet = false
                }
            }
        }
        netText?.let { Text(it, color = Muted, fontSize = 16.sp, lineHeight = 24.sp) }
        val version = remember { Updater.current(act) }
        Btn("Buscar actualizaciones", Modifier.fillMaxWidth(), fkey = "set:update") { Core.checkUpdate(act.applicationContext, asked = true) }
        Text("Versión $version", color = Muted, fontSize = 16.sp)
        Remote.ip()?.let { Text("IP local: $it", color = Muted, fontSize = 16.sp) }
        Core.api?.let { Text("Origen: ${(listOf(it.label) + Core.extras.map { e -> e.name }).joinToString()}", color = Muted, fontSize = 16.sp) }
    }
}

/** Listas M3U que se suman a la cuenta principal. */
@Composable
private fun ListsScreen() {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var sure by remember { mutableStateOf<String?>(null) }
    val v = Core.version
    val lists = remember(v) { Core.extras }
    fun add(n: String, u: String) {
        Core.message = "Añadiendo…"
        scope.launch { Core.message = try { Core.addList(n, u); name = ""; url = ""; Core.version++; "Lista añadida" } catch (e: java.io.IOException) { e.message } }
    }
    LaunchedEffect(sure) { if (sure != null) { delay(4000); sure = null } }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Edge, vertical = 27.dp).widthIn(max = 620.dp), Arrangement.spacedBy(12.dp)) {
        Text("Listas añadidas", fontSize = 26.sp)
        Text("Se suman a tu cuenta, sin sustituirla.", color = Muted, fontSize = 16.sp)
        lists.forEach { x -> key(x.tag) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Text(x.name, Modifier.weight(1f), fontSize = 18.sp)
                Btn(if (sure == x.tag) "¿Seguro?" else "Quitar") { if (sure == x.tag) { sure = null; scope.launch { Core.removeList(x.tag) } } else sure = x.tag }
            }
        } }
        if (lists.none { it.url == Core.TDT }) Btn("Añadir la TDT en abierto", Modifier.fillMaxWidth()) { add("TDT", Core.TDT) }
        Field("Nombre", name, initial = true) { name = it }
        Field("Enlace M3U", url) { url = it }
        Btn("Añadir lista") { Paste.urls(url).firstOrNull()?.let { add(name.trim(), it) } ?: run { Core.message = "Pega un enlace que empiece por http" } }
    }
}

@Composable
private fun NewVersionScreen() {
    val ctx = LocalContext.current.applicationContext
    val u = Core.update ?: return
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(Edge), Arrangement.spacedBy(18.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Text("Hay una versión nueva: ${u.version}", fontSize = 28.sp)
        Text("Tienes la ${Updater.current(ctx)}. Se conservan tu cuenta, favoritos y ajustes.\nEl sistema te pedirá confirmar y, la primera vez, permitir que Sofá TV instale aplicaciones.",
            color = Muted, fontSize = 16.sp, lineHeight = 24.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Btn("Actualizar", initial = true) {
                if (busy) return@Btn
                busy = true; status = "Descargando…"
                scope.launch {
                    status = try {
                        val f = withContext(Dispatchers.IO) { Updater.download(ctx, u) { p -> scope.launch { status = "Descargando… $p %" } } }
                        Updater.install(ctx, f); "Confirma la instalación. Si no aparece, pulsa Actualizar otra vez."
                    } catch (e: java.io.IOException) { e.message.orEmpty() }
                    catch (e: android.content.ActivityNotFoundException) { "Este aparato no permite instalar desde la app" }
                    busy = false
                }
            }
            Btn("Ahora no") { Core.back() }
        }
        Text(status, color = Accent, fontSize = 17.sp)
    }
}

/** Carátula y texto: en paralelo en la tele, uno sobre otro en el móvil. */
@Composable
private fun Split(side: @Composable () -> Unit, main: @Composable () -> Unit) =
    if (Core.phone) Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Edge), Arrangement.spacedBy(16.dp)) { side(); main() }
    else Row(Modifier.fillMaxSize().padding(start = Edge, top = 27.dp), Arrangement.spacedBy(32.dp)) { side(); Box(Modifier.weight(1f)) { main() } }

@Composable
private fun DetailScreen(x: Item) {
    val v = Core.version
    var plot by remember { mutableStateOf("") }
    var genres by remember { mutableStateOf(Core.db.genres(x)) }
    var audio by remember { mutableStateOf(Core.db.audio(x)) }
    var info by remember { mutableStateOf<SeriesInfo?>(cache?.takeIf { it.first == x.key }?.second) }
    var status by remember { mutableStateOf("") }
    val fav = remember(v) { Core.db.favs(x.kind).any { it.id == x.id } }
    LaunchedEffect(Unit) {
        try {
            if (x.kind == Kind.MOVIE) withContext(Dispatchers.IO) { Core.of(x)?.movie(x)?.also { Core.db.saveInfo(x, it) } }?.let { plot = it.plot; genres = it.genres; audio = it.audio }
            else if (info == null) { status = "Cargando episodios…"; info = withContext(Dispatchers.IO) { Core.of(x)?.series(x) }; cache = info?.let { x.key to it }; status = "" }
        } catch (e: java.io.IOException) { if (x.kind == Kind.SERIES) status = e.message.orEmpty() }
    }
    val all = info?.seasons.orEmpty().flatMap { it.episodes }
    val seen = remember(v, info) { Core.db.history(false).filter { it.item.parent == x.id && it.item.kind == Kind.EPISODE } }
    Split({
        Box(Modifier.width(if (Core.phone) 140.dp else 220.dp).aspectRatio(2f / 3).clip(RoundedCornerShape(12.dp)).background(Panel1)) {
            if (x.img.startsWith("http")) AsyncImage(x.img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(x.name, Modifier.padding(end = Edge), fontSize = 28.sp, maxLines = 2, lineHeight = 34.sp)
            if (genres.isNotEmpty()) Text(genres.joinToString(" · "), color = Accent, fontSize = 16.sp)
            if (audio.isNotEmpty() && audio != "und") Text("Audio: " + java.util.Locale(audio).getDisplayLanguage(java.util.Locale("es")), color = Muted, fontSize = 16.sp)
            Text((info?.plot ?: plot), Modifier.padding(end = Edge), Muted, fontSize = 17.sp, maxLines = if (x.kind == Kind.MOVIE) 10 else 3, overflow = TextOverflow.Ellipsis, lineHeight = 21.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (x.kind == Kind.MOVIE) {
                    val p = remember(v) { Core.db.progress(x) }
                    Btn(if (p != null) "Continuar" else "Ver", initial = true, fkey = "play") { Core.play(listOf(x), x) }
                    if (p != null) Btn("Desde el principio", fkey = "restart") { Core.db.dropProgress(x); Core.play(listOf(x), x) }
                } else seen.firstOrNull()?.let { s -> Btn("Continuar", fkey = "play") { Core.play(all, s.item) } }
                Btn(if (fav) "★ En favoritos" else "☆ Favorito", initial = x.kind == Kind.SERIES, fkey = "fav") { Core.fav(x) }
            }
            if (x.kind == Kind.SERIES) {
                Text(status, color = Accent)
                info?.let { i ->
                    if (i.seasons.isEmpty()) Text("No hay episodios disponibles", color = Muted)
                    var n by remember { mutableIntStateOf(i.seasons.indexOfFirst { s -> s.episodes.any { it.id == seen.firstOrNull()?.item?.id } }.coerceAtLeast(0)) }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(end = Edge)) {
                        itemsIndexed(i.seasons) { k, s -> Btn(s.name, selected = k == n) { n = k } }
                    }
                    val eps = i.seasons.getOrNull(n)?.episodes.orEmpty()
                    @Composable fun Episode(e: Item) {
                            val p = seen.firstOrNull { it.item.id == e.id }
                            FocusBox({ Core.play(all, e) }, Modifier.fillMaxWidth(), "ep:${e.id}") {
                                Column {
                                    Text(e.name.removePrefix("${x.name} · "), Modifier.padding(horizontal = 14.dp, vertical = 10.dp), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (p != null) Bar(p.pos.toFloat() / p.dur.coerceAtLeast(1))
                                }
                            }
                    }
                    if (Core.phone) eps.forEach { e -> key(e.id) { Episode(e) } } // la ficha entera ya se desplaza
                    else LazyColumn(Modifier.padding(end = Edge), verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 27.dp)) {
                        items(eps, { it.id }) { Episode(it) }
                    }
                }
            }
        }
    }
}

/** Última serie abierta: evita recargar (y perder el foco) al volver de un episodio. */
private var cache: Pair<String, SeriesInfo>? = null
