package app.grandvisor

import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel as WorkQueue

/** Keep at most three account-owned page subscriptions. The next year
 * starts as soon as any one is available. Cancellation leaves any shared
 * calendar request with its independent owner. */
internal suspend fun loadSearchYears(years: List<Int>, load: suspend (Int) -> Unit) = coroutineScope {
    val complete = WorkQueue<Unit>(3)
    try {
        var pending = 0
        for (year in years) {
            if (pending == 3) complete.receive() else pending++
            launch { try { load(year) } finally { complete.trySend(Unit) } }
        }
        repeat(pending) { complete.receive() }
    } finally {
        complete.cancel()
    }
}

internal class CatalogueSearch(query: String) {
    private val queryWords = words(Regex("""\bformula\s*1\b""", RegexOption.IGNORE_CASE).replace(query, "f1"))
    val years = queryWords.mapNotNull { it.toIntOrNull()?.takeIf { year -> year in 1000..9999 } }.toSet()
    private val terms = queryWords.filterNot { it.toIntOrNull() in years || it in connectiveWords }
    val empty = years.isEmpty() && terms.isEmpty()

    fun matches(year: Int, vararg fields: String): Boolean {
        if (empty || (years.isNotEmpty() && year !in years)) return false
        if (terms.isEmpty()) return true
        val names = words(fields.joinToString(" ")).flatMap {
            if (it == "gp") listOf("grand", "prix") else listOf(it)
        }
        val aliases = venues.asSequence()
            .filter { venue -> venue.includes(year) && venue.keys.any { names.containsPhrase(it) } }
            .flatMap { it.aliases.asSequence() }
        val candidates = (names.asSequence() + aliases).toSet()
        return terms.all { term ->
            term in candidates || (term.length >= 2 && term.any(Char::isLetter) && candidates.any { it.startsWith(term) })
        }
    }

    fun matches(year: Int, weekend: WeekendInfo) =
        matches(year, weekend.name, weekend.place, weekend.country, weekend.circuit, weekend.locality,
            weekend.round?.let { "round $it race" } ?: "testing")

    fun matches(video: CatalogItem) =
        matches(video.year, video.title, video.meeting, video.genre, video.kind, video.subtitle.orEmpty(),
            video.country, video.circuit, video.locality)

    private companion object {
        val marks = Regex("\\p{M}+")
        val tokens = Regex("[\\p{L}\\p{N}]+")
        val connectiveWords = setOf("a", "at", "the", "in", "of", "and", "f1", "gp", "grand", "prix")
        fun words(value: String) = tokens.findAll(
            Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFKD).replace(marks, ""),
        ).map { it.value }.toList()

        fun List<String>.containsPhrase(phrase: List<String>) =
            (0..size - phrase.size).any { index -> subList(index, index + phrase.size) == phrase }

        class Venue(val keys: List<List<String>>, val aliases: List<String>, val years: IntProgression) {
            fun includes(year: Int) = year in years.first..years.last && (year - years.first) % years.step == 0
        }
        fun venue(keys: String, aliases: String, years: IntProgression = 0..Int.MAX_VALUE) =
            Venue(keys.split('|').map(::words), words(aliases), years)

        // F1 TV's meeting titles often supply the race name and short circuit name only.
        // Limit alternate locations to the years they hosted the event.
        val venues = listOf(
            venue("british grand prix|silverstone|70th anniversary", "british britain united kingdom uk gb great britain england silverstone northamptonshire", 1987..Int.MAX_VALUE),
            venue("british grand prix", "british britain united kingdom uk england brands hatch kent", 1982..1986 step 2),
            venue("british grand prix", "british britain united kingdom uk england silverstone northamptonshire", 1981..1985 step 2),
            venue("dutch grand prix|zandvoort", "dutch netherlands holland zandvoort"),
            venue("bahrain grand prix|sakhir", "bahrain bahraini sakhir bahrain international circuit"),
            venue("saudi arabian grand prix|jeddah", "saudi arabia jeddah corniche circuit"),
            venue("australian grand prix|albert park", "australia australian melbourne albert park victoria", 1996..Int.MAX_VALUE),
            venue("australian grand prix|adelaide", "australia australian adelaide", 1985..1995),
            venue("japanese grand prix|suzuka", "japan japanese suzuka mie", 2009..Int.MAX_VALUE),
            venue("japanese grand prix|suzuka", "japan japanese suzuka mie", 1987..2006),
            venue("japanese grand prix|fuji", "japan japanese fuji oyama shizuoka", 2007..2008),
            venue("chinese grand prix|shanghai", "china chinese shanghai"),
            venue("miami grand prix|miami international", "united states usa american florida miami gardens"),
            venue("las vegas grand prix|las vegas strip", "united states usa american las vegas nevada"),
            venue("united states grand prix|circuit of the americas", "united states usa american austin texas cota", 2012..Int.MAX_VALUE),
            venue("united states grand prix|indianapolis", "united states usa american indianapolis indiana", 2000..2007),
            venue("canadian grand prix|gilles villeneuve", "canada canadian montreal quebec circuit gilles villeneuve"),
            venue("monaco grand prix|monte carlo", "monaco monaco ville monte carlo montecarlo monegasque"),
            venue("barcelona|catalunya|spanish grand prix", "spain spanish barcelona catalunya catalonia montmelo montmeló", 1991..2025),
            venue("barcelona catalunya|montmelo|circuit de barcelona", "spain spanish barcelona catalunya catalonia montmelo montmeló", 2026..Int.MAX_VALUE),
            venue("madrid|madring|spanish grand prix", "spain spanish madrid madring ifema", 2026..Int.MAX_VALUE),
            venue("austrian grand prix|styrian grand prix|red bull ring|spielberg", "austria austrian styria spielberg red bull ring"),
            venue("belgian grand prix|spa francorchamps", "belgium belgian spa francorchamps stavelot"),
            venue("hungarian grand prix|hungaroring", "hungary hungarian budapest mogyorod hungaroring"),
            venue("italian grand prix|monza", "italy italian monza lombardy autódromo nazionale monza", 1981..Int.MAX_VALUE),
            venue("emilia romagna|imola|san marino grand prix", "italy italian imola emilia romagna autodromo enzo dino ferrari"),
            venue("tuscan grand prix|mugello", "italy italian tuscany scarperia mugello"),
            venue("azerbaijan grand prix|baku", "azerbaijan azerbaijani baku city circuit"),
            venue("singapore grand prix|marina bay", "singapore singaporean marina bay street circuit"),
            venue("mexican grand prix|mexico city grand prix|hermanos rodriguez", "mexico mexican mexico city autódromo hermanos rodríguez"),
            venue("brazilian grand prix|sao paulo grand prix|interlagos", "brazil brazilian brasil são paulo interlagos josé carlos pace", 1990..Int.MAX_VALUE),
            venue("brazilian grand prix|jacarepagua", "brazil brazilian brasil rio de janeiro jacarepagua", 1981..1989),
            venue("qatar grand prix|lusail|losail", "qatar qatari doha lusail losail"),
            venue("abu dhabi grand prix|yas marina", "united arab emirates uae abu dhabi yas island yas marina circuit"),
            venue("french grand prix|paul ricard", "france french le castellet paul ricard", 2018..2022),
            venue("french grand prix|magny cours", "france french nevers magny cours", 1991..2008),
            venue("portuguese grand prix|portimao", "portugal portuguese portimao algarve", 2020..Int.MAX_VALUE),
            venue("portuguese grand prix|estoril", "portugal portuguese estoril cascais", 1984..1996),
            venue("turkish grand prix|istanbul park", "turkey turkish turkiye istanbul intercity"),
            venue("malaysian grand prix|sepang", "malaysia malaysian sepang kuala lumpur"),
            venue("russian grand prix|sochi", "russia russian sochi"),
            venue("eifel grand prix|nurburgring", "germany german nürburgring nürburg"),
            venue("german grand prix|hockenheim", "germany german hockenheim hockenheimring", 2018..2019),
            venue("indian grand prix|buddh", "india indian greater noida delhi buddh"),
            venue("korean grand prix|yeongam", "korea korean south korea yeongam"),
            venue("south african grand prix|kyalami", "south africa south african kyalami midrand johannesburg"),
            venue("european grand prix|valencia", "spain spanish valencia", 2008..2012),
            venue("european grand prix|baku", "azerbaijan azerbaijani baku", 2016..2016),
            venue("pacific grand prix|okayama|aida", "japan japanese okayama aida"),
        )
    }
}
