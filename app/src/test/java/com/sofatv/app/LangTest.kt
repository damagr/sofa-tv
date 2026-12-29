package com.sofatv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LangTest {
    @Test fun guesses() {
        mapOf(
            "ES | Movistar" to "es", "[FR] Cinéma" to "fr", "|DE| Sport" to "de", "4K | ES | Cine" to "es",
            "PELICULAS DE ACCION" to "?", "LA LIGA" to "?", "España TDT" to "es", "ES | Cine Latino" to "lat",
            "VOD - IT - Azione" to "it", "EX-YU Sport" to "exyu", "AR: beIN" to "ar", "UK Sports" to "en",
            "Netflix" to "?", "Series (PT)" to "pt", "EN DIRECTO" to "?", "TR ┃ Ulusal" to "tr", "MULTI | 4K" to "multi",
            "CIMA ES" to "es", "CIMA LA" to "lat", "SRS EN" to "en", "SRS-ESP" to "es", "SRS-FRE" to "fr", "EN SERIES" to "en",
            "CIMA Latino" to "lat", "[MA] Maroc" to "ar", "[ES] NINOS" to "es", "[CA] CANADA" to "en",
        ).forEach { (name, lang) -> assertEquals(name, lang, Lang.guess(name)) }
    }

    @Test fun pasteMessage() {
        val a = Paste.parse("""
            Username: demo
            Password: 1234
            Access Android & Iphone & Xtream:
            HOST 1 : http://a.example:8880
            HOST 2 : http://b.example:8880/
            LINK 1 : http://c.example/n/gets.php?user=x&pass=9&t=m3uplus
        """.trimIndent())
        assertEquals(Account(listOf("http://a.example:8880", "http://b.example:8880"), "demo", "1234", listOf("http://c.example/n/gets.php?user=x&pass=9&t=m3uplus")), a)
    }

    @Test fun pasteUrl() {
        assertEquals(Account(listOf("http://h.example:80"), "u", "p w", listOf("http://h.example:80/get.php?username=u&password=p%20w&type=m3u_plus")),
            Paste.parse("http://h.example:80/get.php?username=u&password=p%20w&type=m3u_plus"))
        assertNull(Paste.parse("hola"))
        assertEquals(Account(emptyList(), "", "", listOf("http://c.example/n/gets.php?user=x&pass=9")), Paste.parse("LINK 1 : http://c.example/n/gets.php?user=x&pass=9"))
    }

    @Test fun m3u() {
        val l = mutableListOf<M3uEntry>()
        M3u.parse("""
            #EXTM3U
            #EXTINF:-1 tvg-id="a" tvg-name="La 1" tvg-logo="http://l/1.png" group-title="[ES] TDT",La 1, HD
            http://s:80/u/p/355?h=abc
            #EXTINF:-1 group-title="CIMA ES",Peli (2020)
            http://s:80/movie/u/p/9.mkv
            #EXTINF:-1 group-title="SRS-ESP",Mi Serie S02 E03
            http://s:80/series/u/p/77.mp4
        """.trimIndent().lineSequence()) { l += it }
        assertEquals(listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES), l.map { it.kind })
        assertEquals(listOf("355", "9", "77"), l.map { it.id })
        assertEquals("La 1, HD", l[0].name)
        assertEquals("[ES] TDT", l[0].group)
        assertEquals(listOf("Mi Serie", "02", "03", ""), M3u.episode(l[2].name))
    }

    @Test fun genres() {
        assertEquals(listOf("Acción", "Aventura"), Genre.parse("Action & Adventure"))
        assertEquals(Genre.parse("Sci-Fi & Fantasy"), Genre.parse("Ciencia ficción y fantasía"))
        assertEquals(listOf("Drama", "Suspense", "Terror"), Genre.parse("Terror, Suspense, Drama"))
        assertEquals(listOf("Bélica"), Genre.parse("War & Politics")); assertEquals(emptyList<String>(), Genre.parse("Película de TV"))
        assertEquals("|", Genre.pack(emptyList())); assertEquals(listOf("Crimen", "Drama"), Genre.unpack(Genre.pack(listOf("Crimen", "Drama"))))
        assertEquals(listOf("Comedia", "Drama"), Genre.parse("Comédie / Drame"))
    }

    @Test fun versions() {
        assertTrue(Updater.newer("0.8", "0.7.2")); assertTrue(Updater.newer("v0.10", "0.9")); assertTrue(Updater.newer("1.0.1", "1.0"))
        assertFalse(Updater.newer("0.8", "0.8")); assertFalse(Updater.newer("0.8.0", "0.8")); assertFalse(Updater.newer("0.7.9", "0.8")); assertFalse(Updater.newer("", "0.8"))
    }

    @Test fun tags() {
        assertEquals("@12:", Tag.of("@12:TDT")); assertEquals("", Tag.of("4130")); assertEquals("", Tag.of("[ES] @1:x"))
        val a = M3uEntry(Kind.LIVE, "G", "Uno", "", "http://h/playlist.m3u8?id=1"); val b = M3uEntry(Kind.LIVE, "G", "Dos", "", "http://h/playlist.m3u8?id=2")
        assert(a.id != b.id)
    }

    @Test fun streamOriginFromServerInfo() {
        assertEquals("http://ipp.1921681.lol:8880", streamOrigin("ipp.1921681.lol", "8880", "25463", "http"))
        assertEquals("https://tv.example:443", streamOrigin("https://tv.example", "80", "443", "https"))
        assertEquals("http://tv.example:8080", streamOrigin("http://tv.example:8080", "", "", ""))
        assertEquals("http://tv.example", streamOrigin("tv.example", "", "", ""))
        assertNull(streamOrigin("", "8880", "443", "http"))
        assertNull(streamOrigin("tv.example", "99999", "", "http"))
    }

    @Test fun mostInformativeError() {
        val dns = java.io.IOException(java.net.UnknownHostException("x")); val slow = java.net.SocketTimeoutException("timeout")
        assertEquals(slow, NetError.worst(NetError.worst(null, slow), dns))
        assertEquals(slow, NetError.worst(dns, slow))
        assertEquals("el servidor no responde", NetError.text(slow))
        assert(NetError.text(dns).startsWith("tu red no encuentra"))
    }
}
