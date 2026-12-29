package com.sofatv.app

import android.content.pm.ActivityInfo
import android.util.Log
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Ante un rechazo o un servidor mudo no insiste con la misma URL: la pantalla ya prueba la siguiente. */
@androidx.annotation.OptIn(UnstableApi::class)
private object FastFail : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (generateSequence(info.exception as Throwable?) { it.cause }.any {
                it is HttpDataSource.InvalidResponseCodeException || it is java.net.SocketTimeoutException ||
                    it is java.net.ConnectException || it is java.net.UnknownHostException
            }) C.TIME_UNSET
        else super.getRetryDelayMsFor(info)
}

private val NETWORK = setOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
private val REFUSED = setOf(401, 403, 406, 429)
private enum class Panel { NONE, LIST, TRACKS }
private data class Choice(val label: String, val selected: Boolean, val apply: () -> Unit)

private fun time(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Host y último tramo sin usuario, contraseña ni token, para mensajes y logs. */
private fun safeUrl(u: String): String {
    val clean = u.substringBefore('?').substringBefore('#')
    val hostPort = clean.substringAfter("://", "").substringBefore('/').substringAfterLast('@')
    if (hostPort.isEmpty()) return "enlace"
    return clean.substringBefore("://") + "://" + hostPort + "/…/" + clean.trimEnd('/').substringAfterLast('/')
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(p: Playing) {
    val ctx = LocalContext.current
    val item = p.item
    val live = item.kind == Kind.LIVE
    var panel by remember { mutableStateOf(Panel.NONE) }
    var infoUntil by remember { mutableLongStateOf(0L) }
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var paused by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var epg by remember { mutableStateOf<List<String>>(emptyList()) }
    var retry by remember { mutableIntStateOf(0) }
    var closing by remember { mutableIntStateOf(0) }
    val current by rememberUpdatedState(p)
    val urls = remember(item.key) { Core.of(item)?.urls(item).orEmpty() }
    var attempt by remember(item.key) { mutableIntStateOf(0) }
    var waits by remember(item.key) { mutableIntStateOf(0) }
    val failure = remember(item.key) { arrayOfNulls<PlaybackException>(1) }
    val failureUrl = remember(item.key) { arrayOf("") }
    /** Devuelve null si va a reintentar, o el mensaje definitivo. */
    val latestRetry = rememberUpdatedState<(PlaybackException) -> String?> { e ->
        val where = safeUrl(urls.getOrNull(attempt).orEmpty())
        val root = generateSequence(e as Throwable?) { it.cause }.lastOrNull()
        Log.w("SofaTV", "Fallo $where (${attempt + 1}/${urls.size}): ${e.errorCodeName} · ${root?.javaClass?.simpleName}: ${root?.message.orEmpty()}", e)
        val http = generateSequence(e as Throwable?) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        val worst = NetError.worst(failure[0], e) as PlaybackException?
        if (worst !== failure[0] || failureUrl[0].isEmpty()) failureUrl[0] = where
        failure[0] = worst
        when {
            // Al cambiar de canal el proveedor tarda en liberar la conexión anterior: un reintento con pausa.
            http in REFUSED && waits == 0 -> { waits = 1; null }
            attempt < urls.lastIndex -> { attempt++; null }
            else -> {
                // Manda el fallo más informativo de todos los servidores probados, no el del último.
                val c = generateSequence(worst as Throwable?) { it.cause }
                val code = c.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
                val at = failureUrl[0].ifEmpty { where }
                when {
                    code != null -> "El servidor de vídeo respondió con el error $code ($at)"
                    c.any { it is java.io.IOException && it !is HttpDataSource.HttpDataSourceException } || worst?.errorCode in NETWORK ->
                        "No se puede reproducir: " + NetError.text(worst!!) + " ($at)"
                    else -> "No se puede reproducir este formato (${worst?.errorCodeName})"
                }
            }
        }
    }

    fun showInfo() { infoUntil = System.currentTimeMillis() + if (Core.phone) 5000 else 4000 }
    fun go(delta: Int) {
        val c = current
        val i = c.index + delta
        if (c.list.size < 2) return
        if (live) Core.playing = c.copy(index = Math.floorMod(i, c.list.size)) else if (i in c.list.indices) Core.playing = c.copy(index = i)
    }

    val player = remember {
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(8000).setReadTimeoutMs(10000)
        val renderers = DefaultRenderersFactory(ctx).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        ExoPlayer.Builder(ctx).setRenderersFactory(renderers).setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(http).setLoadErrorHandlingPolicy(FastFail))
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .apply { if (Core.phone) setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true).setHandleAudioBecomingNoisy(true) }
            .build()
    }
    fun save() {
        val c = current.item
        if (c.kind == Kind.LIVE || player.currentMediaItem?.mediaId != c.key) return
        val d = player.duration.takeIf { it > 0 } ?: return
        val at = player.currentPosition
        if (at > d * 95 / 100) Core.db.dropProgress(c) else if (at > 15_000) Core.db.saveProgress(c, at, d)
    }

    DisposableEffect(Unit) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) {
                buffering = s == Player.STATE_BUFFERING
                if (s == Player.STATE_READY) error = null
                if (s == Player.STATE_ENDED) {
                    val c = current
                    if (c.item.kind == Kind.LIVE) player.run { seekToDefaultPosition(); prepare() } // el servidor cortó el directo
                    else { save(); if (c.index < c.list.lastIndex) go(1) else Core.stopPlaying() }
                }
            }
            override fun onPlayerError(e: PlaybackException) {
                latestRetry.value(e)?.let { buffering = false; error = it }
            }
            override fun onIsPlayingChanged(x: Boolean) { paused = !player.playWhenReady }
        }
        player.addListener(l)
        onDispose { save(); Core.now = null; Core.playError = null; player.release() }
    }

    LaunchedEffect(item.key) {
        error = null; epg = emptyList(); pos = 0; dur = 0; showInfo()
        if (live) {
            withContext(Dispatchers.IO) { Core.db.saveProgress(item, 0, 0) }
            delay(600) // no pedir guía mientras se hace zapping
            epg = withContext(Dispatchers.IO) { runCatching { Core.of(item)?.epg(item) }.getOrNull().orEmpty() }
        }
    }
    LaunchedEffect(error) {
        Core.playError = error
        if (error == null) return@LaunchedEffect
        // Olvidado en un error, el reproductor frenaría para siempre lo que espera a que no se vea nada.
        for (s in 60 downTo 1) { closing = s; delay(1000) }
        Core.stopPlaying(); Core.message = "Cerrado: ${current.item.name} no se puede reproducir"
    }
    fun again() { failure[0] = null; failureUrl[0] = ""; attempt = 0; waits = 0; buffering = true; error = null; retry++ }
    LaunchedEffect(item.key, attempt, waits, retry) {
        val url = urls.getOrNull(attempt) ?: run { error = "Este contenido ya no está en el catálogo"; return@LaunchedEffect }
        if (waits > 0) delay(3000)
        Log.i("SofaTV", "Reproduciendo ${safeUrl(url)} (${attempt + 1}/${urls.size})")
        val carry = if (player.currentMediaItem?.mediaId == item.key) player.currentPosition else 0L
        player.stop() // una sola conexión a la vez
        val start = if (live) 0 else maxOf(carry, withContext(Dispatchers.IO) { Core.db.progress(item)?.pos ?: 0L })
        val m = MediaItem.Builder().setMediaId(item.key).setUri(url).build()
        if (start > 0) player.setMediaItem(m, start) else player.setMediaItem(m)
        player.prepare(); player.play()
    }
    LaunchedEffect(Unit) {
        var n = 0
        while (true) {
            pos = player.currentPosition; dur = player.duration.coerceAtLeast(0)
            Core.now = NowPlaying(current.item, pos, dur, !player.playWhenReady)
            if (++n % 20 == 0) save()
            delay(500)
        }
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) { save(); player.stop() }
            if (e == Lifecycle.Event.ON_START && player.playbackState == Player.STATE_IDLE && player.currentMediaItem != null) player.prepare()
        }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o) }
    }

    if (Core.phone) DisposableEffect(Unit) {
        val a = ctx as android.app.Activity
        val bars = WindowCompat.getInsetsController(a.window, a.window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose { bars.show(WindowInsetsCompat.Type.systemBars()); a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }

    fun toggle() { if (player.playWhenReady) player.pause() else player.play(); showInfo() }
    fun seek(ms: Long) {
        if (live) return
        player.seekTo((player.currentPosition + ms).coerceIn(0, player.duration.coerceAtLeast(0))); showInfo()
    }

    DisposableEffect(live) {
        Core.playerAction = { a, v ->
            when (a) {
                "toggle" -> toggle(); "seek" -> seek(v); "stop" -> Core.stopPlaying()
                "next" -> go(1); "prev" -> go(-1); "to" -> if (!live) { player.seekTo(v); showInfo() }
            }
        }
        Core.playerKeys = keys@{ e ->
            val down = e.action == KeyEvent.ACTION_DOWN
            val step = if (e.repeatCount > 12) 60_000L else 10_000L
            val media: (() -> Unit)? = when (e.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> ::toggle
                KeyEvent.KEYCODE_MEDIA_PLAY -> { { player.play() } }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { { player.pause(); showInfo() } }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { { if (live) go(1) else seek(step * 3) } }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { { if (live) go(-1) else seek(-step * 3) } }
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> { { go(1) } }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { { go(-1) } }
                KeyEvent.KEYCODE_MENU -> { { panel = if (panel == Panel.TRACKS) Panel.NONE else Panel.TRACKS } }
                else -> null
            }
            if (media != null) { if (down) media(); return@keys true }
            if (panel != Panel.NONE) return@keys false
            // Con el error en pantalla, ←, → y OK son de sus botones.
            if (error != null && !(live && (e.keyCode == KeyEvent.KEYCODE_DPAD_UP || e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN))) return@keys false
            val nav: (() -> Unit)? = when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { { if (live) showInfo() else toggle() } }
                KeyEvent.KEYCODE_DPAD_UP -> { { if (live) go(1) else showInfo() } }
                KeyEvent.KEYCODE_DPAD_DOWN -> { { if (live) go(-1) else panel = Panel.TRACKS } }
                KeyEvent.KEYCODE_DPAD_LEFT -> { { if (live) panel = Panel.LIST else seek(-step) } }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { { if (live) panel = Panel.TRACKS else seek(step) } }
                else -> null
            }
            if (nav == null) false else { if (down) nav(); true }
        }
        onDispose { Core.playerAction = null; Core.playerKeys = null }
    }
    BackHandler { if (panel != Panel.NONE) panel = Panel.NONE else Core.stopPlaying() }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView({ PlayerView(it).apply { useController = false; this.player = player; keepScreenOn = true; isFocusable = false } }, Modifier.fillMaxSize())
        val err = error
        if (err != null && panel == Panel.NONE) Column(Modifier.align(Alignment.Center).widthIn(max = 700.dp).background(Color(0xE6161B22), RoundedCornerShape(14.dp)).padding(28.dp),
            Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
            Text(item.name, color = Accent, fontSize = 22.sp)
            Text(err, color = Color.White, fontSize = 19.sp, textAlign = TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Btn("Reintentar", initial = true) { again() }
                if (live && p.list.size > 1) Btn("Siguiente canal") { go(1) }
                Btn("Volver") { Core.stopPlaying() }
            }
            Text("Se cierra solo en $closing s", color = Muted, fontSize = 16.sp)
        } else if (err == null && buffering) Text(if (attempt > 0) "Probando servidor ${attempt + 1} de ${urls.size}…" else "Cargando…", Modifier.align(Alignment.Center), Color.White, fontSize = 20.sp)

        val info = paused || infoUntil > System.currentTimeMillis()
        LaunchedEffect(infoUntil) { delay((infoUntil - System.currentTimeMillis()).coerceAtLeast(0) + 50); infoUntil = 0 }
        if (Core.phone && err == null) Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) {
            if (panel != Panel.NONE) panel = Panel.NONE else if (info) infoUntil = 0 else showInfo()
        }) {
            if (info && panel == Panel.NONE) Column(Modifier.fillMaxSize().background(Color(0x99000000)).safeDrawingPadding().padding(16.dp), Arrangement.SpaceBetween) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Btn("Volver") { Core.stopPlaying() }
                    Column(Modifier.weight(1f)) {
                        Text(item.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        epg.firstOrNull()?.let { Text(it, color = Accent, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
                Row(Modifier.align(Alignment.CenterHorizontally), Arrangement.spacedBy(20.dp)) {
                    if (!live) Btn("−10 s") { seek(-10_000) } else if (p.list.size > 1) Btn("Anterior") { go(-1) }
                    Btn(if (paused) "Reanudar" else "Pausa") { toggle() }
                    if (!live) Btn("+10 s") { seek(10_000) } else if (p.list.size > 1) Btn("Siguiente") { go(1) }
                }
                Column {
                    if (!live && dur > 0) {
                        var drag by remember { mutableStateOf<Float?>(null) }
                        Slider(drag ?: pos.toFloat().coerceIn(0f, dur.toFloat()), { drag = it; showInfo() }, valueRange = 0f..dur.toFloat(),
                            onValueChangeFinished = { drag?.let { player.seekTo(it.toLong()); pos = it.toLong() }; drag = null })
                        Text("${time(drag?.toLong() ?: pos)} / ${time(dur)}", color = Color.White, fontSize = 14.sp)
                    }
                    Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(12.dp)) {
                        if (p.list.size > 1) Btn(if (live) "Canales" else "Episodios") { panel = Panel.LIST }
                        Btn("Audio, subtítulos y favorito") { panel = Panel.TRACKS }
                    }
                }
            }
        }
        if (!Core.phone && info && err == null && panel == Panel.NONE) Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                .padding(start = Edge, end = Edge, top = 60.dp, bottom = 32.dp)) {
            Text(item.name, color = Color.White, fontSize = 26.sp)
            if (live) {
                epg.forEachIndexed { i, t -> Text(t, color = if (i == 0) Accent else Muted, fontSize = 16.sp) }
                Text("↑↓ cambiar canal   ← lista   → favorito, audio y subtítulos", Modifier.padding(top = 8.dp), Muted, fontSize = 15.sp)
            } else {
                Spacer(Modifier.height(10.dp))
                Bar(if (dur > 0) pos.toFloat() / dur else 0f)
                Text("${if (paused) "En pausa  " else ""}${time(pos)} / ${time(dur)}      ←→ avanzar   ↓ favorito, audio y subtítulos", Modifier.padding(top = 8.dp), Muted, fontSize = 16.sp)
            }
        }
        if (panel == Panel.LIST) SidePanel(p.list.map { x -> Choice(x.name, x.key == item.key) { Core.play(p.list, x); panel = Panel.NONE } })
        if (panel == Panel.TRACKS) SidePanel(favorite(item) { panel = Panel.NONE } + tracks(player, ctx.resources) { panel = Panel.NONE })
    }
}

private fun favorite(x: Item, done: () -> Unit): List<Choice> = if (x.kind == Kind.EPISODE) emptyList()
    else listOf(Choice(if (x.key in Core.favKeys) "★ Quitar de favoritos" else "☆ Añadir a favoritos", false) { Core.fav(x); done() })

@androidx.annotation.OptIn(UnstableApi::class)
private fun tracks(pl: ExoPlayer, res: android.content.res.Resources, done: () -> Unit): List<Choice> {
    val names = androidx.media3.ui.DefaultTrackNameProvider(res)
    fun of(type: Int, title: String) = pl.currentTracks.groups.filter { it.type == type }.flatMap { g: Tracks.Group ->
        (0 until g.length).filter { g.isTrackSupported(it) }.map { i ->
            Choice("$title: ${names.getTrackName(g.getTrackFormat(i))}", g.isTrackSelected(i)) {
                pl.trackSelectionParameters = pl.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false)
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                done()
            }
        }
    }
    val subs = of(C.TRACK_TYPE_TEXT, "Subtítulos")
    val off = Choice("Sin subtítulos", subs.none { it.selected }) {
        pl.trackSelectionParameters = pl.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build(); done()
    }
    return of(C.TRACK_TYPE_AUDIO, "Audio") + off + subs
}

@Composable
private fun BoxScope.SidePanel(list: List<Choice>) {
    val sel = list.indexOfFirst { it.selected }.coerceAtLeast(0)
    LazyColumn(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(if (Core.phone) 340.dp else 420.dp).background(Color(0xF0161B22)).then(if (Core.phone) Modifier.safeDrawingPadding() else Modifier).padding(horizontal = 16.dp),
        state = rememberLazyListState((sel - 3).coerceAtLeast(0)), contentPadding = PaddingValues(vertical = 27.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        itemsIndexed(list) { i, c ->
            FocusBox(c.apply, Modifier.fillMaxWidth(), selected = c.selected, initial = i == sel) {
                Text(c.label, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), fontSize = 16.sp, maxLines = 1)
            }
        }
    }
}
