package com.sofatv.app

/** Deduce el idioma por el nombre de la categoría: Xtream no da un campo de idioma. */
object Lang {
    const val UNKNOWN = "?"
    val names = linkedMapOf(
        "es" to "Español", "lat" to "Latino", "ca" to "Catalán", "en" to "Inglés", "fr" to "Francés",
        "de" to "Alemán", "it" to "Italiano", "pt" to "Portugués", "ar" to "Árabe", "tr" to "Turco",
        "nl" to "Neerlandés", "pl" to "Polaco", "ro" to "Rumano", "gr" to "Griego", "al" to "Albanés",
        "exyu" to "Ex-Yugoslavia", "ru" to "Ruso", "nord" to "Nórdicos", "in" to "Indio",
        "multi" to "Multi-idioma", UNKNOWN to "Sin identificar",
    )
    private fun table(vararg p: Pair<String, String>) =
        p.flatMap { (lang, words) -> words.split(" ").map { it to lang } }.toMap()

    private val codes = table(
        "es" to "ES ESP SP SPA", "lat" to "LAT LATAM LA MX CO CL PE", "ca" to "CAT", "en" to "EN ENG UK US USA GB AU CA IE",
        "fr" to "FR FRA FRE VF VOSTFR", "de" to "DE GER DEU AT", "it" to "IT ITA", "pt" to "PT POR BR", "ar" to "AR ARA ARB MA DZ TN",
        "tr" to "TR TUR", "nl" to "NL NED", "pl" to "PL POL", "ro" to "RO ROM", "gr" to "GR GRE", "al" to "AL ALB",
        "exyu" to "EXYU YU RS HR BA SRB CRO", "ru" to "RU RUS", "nord" to "SE NO DK FI SWE NOR DEN FIN", "in" to "IN IND HIN",
        "multi" to "MULTI",
    )
    private val words = table(
        "lat" to "LATINO LATINOS LATINA LATINAS MEXICO COLOMBIA ARGENTINA CHILE PERU",
        "ca" to "CATALAN CATALA CATALUNYA",
        "es" to "SPAIN SPANISH ESPANA ESPANOL ESPANOLA ESPANOLAS CASTELLANO", "en" to "ENGLISH ENGLAND CANADA INGLES",
        "fr" to "FRANCE FRENCH FRANCAIS FRANCES", "de" to "GERMANY GERMAN DEUTSCH DEUTSCHLAND ALEMAN",
        "it" to "ITALY ITALIA ITALIAN ITALIANO", "pt" to "PORTUGAL PORTUGUESE BRAZIL BRASIL PORTUGUES",
        "ar" to "ARAB ARABIC ARABE MAROC ALGERIE TUNISIE", "tr" to "TURKEY TURKISH TURK TURKIYE", "nl" to "NETHERLANDS DUTCH NEDERLAND",
        "pl" to "POLAND POLISH POLSKA", "ro" to "ROMANIA ROMANIAN", "gr" to "GREECE GREEK", "al" to "ALBANIA ALBANIAN SHQIP",
        "exyu" to "EXYU SERBIA CROATIA BOSNIA", "ru" to "RUSSIA RUSSIAN",
        "nord" to "SWEDEN NORWAY DENMARK FINLAND NORDIC", "in" to "INDIA INDIAN HINDI BOLLYWOOD", "multi" to "MULTI",
    )
    private val token = Regex("[A-Za-z]+")
    private const val DELIMS = "|:-[](){}┃│•/★✪●▎_►▶"
    /** Palabras corrientes en español: solo valen como código si van delimitadas ("DE | Sport"). */
    private val ambiguous = setOf("DE", "LA", "EN", "NO", "SE", "AL", "IN", "CO", "CAT", "CA", "BA", "PE", "US", "MA")
    /** Palabras de relleno: "CIMA LA" o "EN SERIES" son sección + idioma, no una frase. */
    private val sections = setOf("CIMA", "SRS", "SERIES", "SERIE", "VOD", "MOVIES", "MOVIE", "FILMS", "CINE", "CINEMA", "PELIS", "PELICULAS", "TV", "SPORTS", "SPORT")

    fun plain(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    fun guess(raw: String): String {
        val s = plain(raw).replace(Regex("(?i)ex-?yu"), "EXYU")
        val toks = token.findAll(s).toList()
        fun delimited(m: MatchResult): Boolean {
            val before = s.substring(0, m.range.first).trimEnd().lastOrNull()
            val after = s.substring(m.range.last + 1).trimStart().firstOrNull()
            return (after != null && after in DELIMS) || (before != null && before in DELIMS && (after == null || after in DELIMS))
        }
        val code = toks.take(4).firstOrNull { it.value == it.value.uppercase() && it.value in codes && delimited(it) }
        val word = toks.firstNotNullOfOrNull { words[it.value.uppercase()] }
        // "ES | Cine latino" es latino: es el matiz más concreto.
        if (code != null) return codes.getValue(code.value).let { if (it == "es" && (word == "lat" || word == "ca")) word else it }
        if (word != null) return word
        val v = toks.map { it.value }
        if (v.size == 2) {
            if (v[0].uppercase() in sections) codes[v[1]]?.let { return it }
            if (v[1].uppercase() in sections) codes[v[0]]?.let { return it }
        }
        v.lastOrNull()?.takeIf { v.size > 1 && it !in ambiguous }?.let { codes[it] }?.let { return it }
        return toks.firstOrNull()?.value?.takeIf { it !in ambiguous }?.let { codes[it] } ?: UNKNOWN
    }
}

data class Account(val hosts: List<String>, val user: String, val pass: String, val m3u: List<String> = emptyList())

/** Extrae la cuenta del mensaje tal como lo manda el proveedor, o de una URL get.php. */
object Paste {
    private val url = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private fun field(t: String, names: String) =
        Regex("(?im)^\\W*(?:$names)\\s*[:=]\\s*(\\S+)").find(t)?.groupValues?.get(1)

    fun urls(t: String) = url.findAll(t).map { it.value }.toList()
    fun isM3u(u: String) = Regex("(?i)gets?\\.php|m3u").containsMatchIn(u)

    fun host(s: String): String? {
        val withScheme = s.trim().let { if (it.contains("://")) it else "http://$it" }
        return Regex("^(https?://[^/?#\\s]+)", RegexOption.IGNORE_CASE).find(withScheme)?.value
    }

    fun parse(t: String): Account? {
        val all = urls(t)
        val m3u = all.filter(::isM3u).distinct()
        val q = all.firstOrNull { it.contains("username=") && it.contains("password=") }
        fun param(n: String) = q?.let { Regex("[?&]$n=([^&#]+)").find(it)?.groupValues?.get(1) }
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        val user = field(t, "username|user|usuario") ?: param("username")
        val pass = field(t, "password|pass|contraseña|clave") ?: param("password")
        val hosts = all.filter { "?" !in it && !isM3u(it) }.mapNotNull(::host).ifEmpty { listOfNotNull(q?.let(::host)) }.distinct()
        if (user != null && pass != null && hosts.isNotEmpty()) return Account(hosts, user, pass, m3u)
        return if (m3u.isEmpty()) null else Account(emptyList(), "", "", m3u)
    }
}
