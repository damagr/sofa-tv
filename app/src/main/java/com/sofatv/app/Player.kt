package com.sofatv.app

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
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
        if (generateSequence(info.exception as Throwable?) { it.cause }.any { it is HttpDataSource.InvalidResponseCodeException || it is java.net.SocketTimeoutException }) C.TIME_UNSET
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
    val current by rememberUpdatedState(p)
    val urls = remember(item.key) { Core.of(item)?.urls(item).orEmpty() }
    var attempt by remember(item.key) { mutableIntStateOf(0) }
    var waits by remember(item.key) { mutableIntStateOf(0) }
    val failure = remember(item.key) { arrayOfNulls<PlaybackException>(1) }
    /** Devuelve null si va a reintentar, o el mensaje definitivo. */
    val latestRetry = rememberUpdatedState<(PlaybackException) -> String?> { e ->
        val http = generateSequence(e as Throwable?) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        val worst = NetError.worst(failure[0], e) as PlaybackException?
        failure[0] = worst
        when {
            // Al cambiar de canal el proveedor tarda en liberar la conexión anterior: un reintento con pausa.
            http in REFUSED && waits == 0 -> { waits = 1; null }
            http in REFUSED -> "El proveedor rechaza la conexión ($http). Suele pasar si la cuenta ya se usa en otro dispositivo o app."
            attempt < urls.lastIndex -> { attempt++; null }
            else -> {
                // Manda el fallo más informativo de todos los servidores probados, no el del último.
                val c = generateSequence(worst as Throwable?) { it.cause }
                val code = c.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
                when {
                    code != null -> "El servidor de vídeo respondió con el error $code"
                    c.any { it is java.io.IOException && it !is HttpDataSource.HttpDataSourceException } || worst?.errorCode in NETWORK ->
                        "No se puede reproducir: " + NetError.text(worst!!)
                    else -> "No se puede reproducir este formato (${worst?.errorCodeName})"
                }
            }
        }
    }

    fun showInfo() { infoUntil = System.currentTimeMillis() + 4000 }
    fun go(delta: Int) {
        val c = current
        val i = c.index + delta
        if (c.list.size < 2) return
        if (live) Core.playing = c.copy(index = Math.floorMod(i, c.list.size)) else if (i in c.list.indices) Core.playing = c.copy(index = i)
    }

    val player = remember {
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(8000).setReadTimeoutMs(10000)
        ExoPlayer.Builder(ctx).setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(http).setLoadErrorHandlingPolicy(FastFail))
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build()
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
    LaunchedEffect(error) { Core.playError = error }
    LaunchedEffect(item.key, attempt, waits) {
        val url = urls.getOrNull(attempt) ?: run { error = "Este contenido ya no está en el catálogo"; return@LaunchedEffect }
        if (waits > 0) delay(3000)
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
        if (error != null) Text(error!!, Modifier.align(Alignment.Center).background(Color(0xCC000000)).padding(20.dp), Color.White, fontSize = 20.sp)
        else if (buffering) Text(if (attempt > 0) "Probando servidor ${attempt + 1} de ${urls.size}…" else "Cargando…", Modifier.align(Alignment.Center), Color.White, fontSize = 20.sp)

        val info = paused || infoUntil > System.currentTimeMillis()
        LaunchedEffect(infoUntil) { delay((infoUntil - System.currentTimeMillis()).coerceAtLeast(0) + 50); infoUntil = 0 }
        if (info && panel == Panel.NONE) Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                .padding(start = 48.dp, end = 48.dp, top = 60.dp, bottom = 32.dp)) {
            Text(item.name, color = Color.White, fontSize = 26.sp)
            if (live) {
                epg.forEachIndexed { i, t -> Text(t, color = if (i == 0) Accent else Muted, fontSize = 16.sp) }
                Text("↑↓ cambiar canal   ← lista   → audio y subtítulos", Modifier.padding(top = 8.dp), Muted, fontSize = 13.sp)
            } else {
                Spacer(Modifier.height(10.dp))
                Bar(if (dur > 0) pos.toFloat() / dur else 0f)
                Text("${if (paused) "En pausa  " else ""}${time(pos)} / ${time(dur)}      ←→ avanzar   ↓ audio y subtítulos", Modifier.padding(top = 8.dp), Muted, fontSize = 14.sp)
            }
        }
        if (panel == Panel.LIST) SidePanel(p.list.map { x -> Choice(x.name, x.key == item.key) { Core.play(p.list, x); panel = Panel.NONE } })
        if (panel == Panel.TRACKS) SidePanel(tracks(player, ctx.resources) { panel = Panel.NONE })
    }
}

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
    LazyColumn(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(420.dp).background(Color(0xF0161B22)).padding(horizontal = 16.dp),
        state = rememberLazyListState((sel - 3).coerceAtLeast(0)), contentPadding = PaddingValues(vertical = 27.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        itemsIndexed(list) { i, c ->
            FocusBox(c.apply, Modifier.fillMaxWidth(), selected = c.selected, initial = i == sel) {
                Text(c.label, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), fontSize = 16.sp, maxLines = 1)
            }
        }
    }
}
