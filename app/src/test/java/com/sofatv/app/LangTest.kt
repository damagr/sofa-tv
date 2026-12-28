package com.sofatv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LangTest {
    @Test fun guesses() {
        mapOf(
            "ES | Movistar" to "es", "[FR] Cinéma" to "fr", "|DE| Sport" to "de", "4K | ES | Cine" to "es",
            "PELICULAS DE ACCION" to "?", "LA LIGA" to "?", "España TDT" to "es", "ES | Cine Latino" to "lat",
            "VOD - IT - Azione" to "it", "EX-YU Sport" to "exyu", "AR: beIN" to "ar", "UK Sports" to "en",
            "Netflix" to "?", "Series (PT)" to "pt", "EN DIRECTO" to "?", "TR ┃ Ulusal" to "tr", "MULTI | 4K" to "multi",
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
        assertEquals(Account(listOf("http://a.example:8880", "http://b.example:8880"), "demo", "1234"), a)
    }

    @Test fun pasteUrl() {
        assertEquals(Account(listOf("http://h.example:80"), "u", "p w"),
            Paste.parse("http://h.example:80/get.php?username=u&password=p%20w&type=m3u_plus"))
        assertNull(Paste.parse("hola"))
    }
}
