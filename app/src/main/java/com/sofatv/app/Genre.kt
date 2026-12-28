package com.sofatv.app

/** Une los géneros que los proveedores mezclan en varios idiomas ("Action & Adventure", "Acción y aventura"). */
object Genre {
    /** Las temáticas viajan como una categoría más, con este prefijo. */
    const val PREFIX = "#g:"
    /** Sin nombre detrás: todos los títulos de la sección. */
    const val ALL = PREFIX

    private val stems = listOf(
        "Acción" to "accion|action", "Aventura" to "aventur|adventure", "Animación" to "animac|animation",
        "Bélica" to "guerra|guerre|\\bwar\\b|belic", "Ciencia ficción" to "ciencia.ficcion|sci.?fi|science.fiction",
        "Comedia" to "comedi|comedy", "Crimen" to "crim|policiac", "Documental" to "document", "Drama" to "\\bdram",
        "Familiar" to "famil", "Fantasía" to "fantas|fantais", "Historia" to "histor", "Infantil" to "infantil|kids|enfant",
        "Misterio" to "misteri|myster", "Música" to "music|musique", "Reality" to "reality|telerrealidad", "Romance" to "roman",
        "Suspense" to "suspens|thriller", "Terror" to "terror|horr", "Western" to "western", "Telenovela" to "\\bsoap|telenovela",
        "Actualidad" to "\\btalk|\\bnews|entrevista|noticia|actualidad",
    ).map { (name, re) -> name to Regex(re) }

    fun parse(raw: String): List<String> {
        val s = Lang.plain(raw).lowercase()
        return stems.filter { it.second.containsMatchIn(s) }.map { it.first }
    }

    /** Formato de la base: "|Crimen|Drama|"; "|" significa consultado y sin género. */
    fun pack(l: List<String>) = l.joinToString("|", "|", if (l.isEmpty()) "" else "|")
    fun unpack(s: String) = s.split("|").filter { it.isNotEmpty() }
}
