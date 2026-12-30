package app.yingliu.player

import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/** Only locally cached file names are used for display. NFO thumbnail URLs are never requested. */
data class Performer(val name: String, val image: String = "", val personId: String = "")

private val sourceName = Regex("""[\p{L}\p{N}][\p{L}\p{N} ._+-]{0,39}""")

internal fun ratingSite(label: String): String {
    val name = label.trim().takeIf(sourceName::matches) ?: return ""
    return when (name.lowercase(Locale.ROOT)) {
        "javdb" -> "JavDB"
        "dmm",
        "dmm.com" -> "DMM"
        "tmdb",
        "themoviedb" -> "TMDB"
        "imdb" -> "IMDb"
        "emby" -> "Emby"
        "nfo" -> "NFO"
        else -> name
    }
}

enum class Subtitles(val label: String) {
    UNKNOWN("未识别"),
    NONE("无字幕"),
    OTHER("有字幕"),
    CHINESE("中文字幕");

    fun merge(other: Subtitles) = if (ordinal >= other.ordinal) this else other
}

data class FilmInfo(
    val code: String = "",
    val original: String = "",
    val year: Int = 0,
    val rating: Double = 0.0,
    val ratingSource: String = "",
    val minutes: Int = 0,
    val actors: List<Performer> = emptyList(),
    val directors: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val collection: String = "",
    val subtitles: Subtitles = Subtitles.UNKNOWN,
    val otherRatings: Map<String, Double> = emptyMap(),
    val stills: List<String> = emptyList(),
) {
    private val mainSite = if (rating > 0) ratingSite(ratingSource).ifEmpty { "NFO" } else ""

    fun scoreFor(site: String): Double =
        when {
            site.isEmpty() || site == mainSite && rating > 0 -> rating
            else -> otherRatings[site] ?: 0.0
        }

    fun ratings(): Map<String, Double> = buildMap {
        if (rating > 0) put(mainSite, rating)
        for ((site, value) in otherRatings) if (site !in this) put(site, value)
    }

    fun supplement(other: FilmInfo): FilmInfo =
        copy(
            code = code.ifBlank { other.code },
            original = original.ifBlank { other.original },
            year = year.takeIf { it > 0 } ?: other.year,
            rating = rating.takeIf { it > 0 } ?: other.rating,
            ratingSource = if (rating > 0) ratingSource else other.ratingSource,
            otherRatings =
                (other.ratings() + otherRatings) - (if (rating > 0) mainSite else other.mainSite),
            stills = stills.ifEmpty { other.stills },
            minutes = minutes.takeIf { it > 0 } ?: other.minutes,
            actors =
                actors
                    .ifEmpty { other.actors }
                    .map { a ->
                        if (a.image.isNotBlank()) a
                        else
                            a.copy(image = other.actors.find { it.name == a.name }?.image.orEmpty())
                    },
            directors = directors.ifEmpty { other.directors },
            genres = genres.ifEmpty { other.genres },
            studios = studios.ifEmpty { other.studios },
            collection = collection.ifBlank { other.collection },
            subtitles = subtitles.merge(other.subtitles),
        )

    fun actorData() =
        JSONArray()
            .also { out ->
                actors.forEach { out.put(JSONArray().put(it.name).put(it.image).put(it.personId)) }
            }
            .toString()

    fun ratingsData() = if (otherRatings.isEmpty()) "" else JSONObject(otherRatings).toString()

    fun onlineData() =
        JSONObject()
            .put("year", year)
            .put("rating", rating)
            .put("original", original)
            .put("actors", JSONArray(actors.map { it.name }))
            .put("genres", JSONArray(genres))
            .put("studios", JSONArray(studios))
            .put("collection", collection)
            .toString()

    companion object {
        fun actors(raw: String): List<Performer> =
            if (raw.isBlank()) emptyList()
            else
                runCatching {
                        val a = JSONArray(raw)
                        List(a.length()) {
                            val p = a.getJSONArray(it)
                            Performer(p.getString(0), p.optString(1), p.optString(2))
                        }
                    }
                    .getOrDefault(emptyList())

        fun otherRatings(raw: String): Map<String, Double> {
            if (raw.isBlank()) return emptyMap()
            val data = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
            return buildMap {
                for (key in data.keys()) {
                    val site = ratingSite(key)
                    val score = normalizedRating(data.optDouble(key, 0.0), 5.0)
                    if (site.isNotEmpty() && score > 0) put(site, score)
                    if (size >= 16) break
                }
            }
        }

        fun online(raw: String): FilmInfo =
            runCatching {
                    val o = JSONObject(raw)
                    FilmInfo(
                        year = o.optInt("year"),
                        rating = normalizedRating(o.optDouble("rating", 0.0), 5.0),
                        ratingSource = "TMDB",
                        original = o.optString("original"),
                        actors = o.optJSONArray("actors").strings().map { Performer(it) },
                        genres = o.optJSONArray("genres").strings(),
                        studios = o.optJSONArray("studios").strings(),
                        collection = o.optString("collection"),
                    )
                }
                .getOrDefault(FilmInfo())
    }
}

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else List(length()) { optString(it) }.filter(String::isNotBlank)

internal fun Entry.runningTime() = duration.takeIf { it > 0 } ?: film.minutes * 60_000L

internal fun Entry.collectionName() = film.collection.ifBlank { episodeInfo()?.title.orEmpty() }

internal fun Double.stars() = String.format(Locale.ROOT, "%.2f", this).removeSuffix("0")

internal fun normalizedRating(raw: Double, scale: Double): Double =
    if (raw.isFinite() && scale.isFinite() && scale > 0 && raw > 0 && raw <= scale)
        if (scale == 5.0) raw else raw / scale * 5.0
    else 0.0

internal data class ParsedMovie(val title: String, val plot: String, val film: FilmInfo)

private class MovieHandler : DefaultHandler() {
    private val path = mutableListOf<String>()
    private val text = StringBuilder()
    private val values = mutableMapOf<String, MutableList<String>>()
    private val actors = mutableListOf<Performer>()
    private var actor = ""
    private var thumb = ""
    private var scale = 10.0
    private var source = ""
    private var priority = 0
    private var selected = 0
    private var rating = 0.0
    private var provider = ""
    private val scores = linkedMapOf<String, Double>()
    private var subs = Subtitles.UNKNOWN

    override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

    override fun startElement(uri: String, localName: String, qName: String, a: Attributes) {
        require(path.size < 48)
        val tag = qName.ifBlank { localName }.lowercase()
        path.add(tag)
        text.setLength(0)
        if (path.size == 2 && tag == "actor") {
            actor = ""
            thumb = ""
        }
        if (tag == "rating" && (path.size == 2 || (path.size == 3 && path[1] == "ratings"))) {
            source = ratingSite(a.getValue("name").orEmpty())
            val maximum = a.getValue("max")
            scale =
                when {
                    maximum != null -> maximum.toDoubleOrNull() ?: 0.0
                    source == "JavDB" || source == "DMM" -> 5.0
                    else -> 10.0
                }
            priority =
                when {
                    source.equals("javdb", true) -> 4
                    a.getValue("default").toBoolean() -> 3
                    path.size == 3 -> 2
                    else -> 1
                }
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (text.length < 5000) text.append(ch, start, minOf(length, 5000 - text.length))
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        val tag = path.last()
        val parent = path.getOrNull(path.size - 2)
        val value = text.toString().trim()
        val direct = path.size == 2
        fun keep(k: String, v: String) {
            if (v.isNotBlank())
                values.getOrPut(k) { mutableListOf() }.let { if (it.size < 100) it.add(v) }
        }
        when {
            direct && tag == "actor" -> {
                if (actor.isBlank()) actor = value
                if (actor.isNotBlank() && actors.size < 64 && actors.none { it.name == actor })
                    actors += Performer(actor.take(120), thumb)
            }
            path.size == 3 && parent == "actor" && tag == "name" -> actor = value
            path.size == 3 &&
                parent == "actor" &&
                tag == "thumb" &&
                validSegment(value) &&
                value.ext() in setOf("jpg", "jpeg", "png", "webp") -> thumb = value
            path.size == 3 && parent == "set" && tag == "name" -> keep("set", value)
            (direct && tag == "rating") ||
                (path.size == 4 &&
                    path[1] == "ratings" &&
                    parent == "rating" &&
                    tag == "value") -> {
                val normalized = normalizedRating(value.toDoubleOrNull() ?: 0.0, scale)
                if (normalized > 0 && source.isNotEmpty() && scores.size < 16)
                    scores.putIfAbsent(source, normalized)
                if (normalized > 0 && priority > selected) {
                    rating = normalized
                    provider = source
                    selected = priority
                }
            }
            parent == "subtitle" && tag == "language" -> subs = subs.merge(subtitleLanguage(value))
            tag == "subtitle" -> subs = subs.merge(Subtitles.OTHER)
            direct -> keep(tag, value)
        }
        path.removeAt(path.lastIndex)
        text.setLength(0)
    }

    fun movie(): ParsedMovie {
        fun first(vararg keys: String) =
            keys.firstNotNullOfOrNull { values[it]?.firstOrNull() }.orEmpty()
        fun names(vararg keys: String) =
            keys
                .flatMap { values[it].orEmpty() }
                .flatMap { it.split(" / ", "、", "|") }
                .map { it.trim().take(128) }
                .filter { it.isNotBlank() && it != "-" }
                .distinctBy { it.lowercase() }
                .take(64)
        val year = first("year", "premiered", "releasedate", "aired").take(4).toIntOrNull() ?: 0
        val mins = first("runtime").takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        val film =
            FilmInfo(
                code = first("num", "code", "id").take(80),
                original = first("originaltitle").take(250),
                year = year.takeIf { it in 1800..2199 } ?: 0,
                rating = rating,
                ratingSource = provider,
                otherRatings = scores - provider,
                minutes = mins.takeIf { it in 1..10080 } ?: 0,
                actors = actors,
                directors = names("director"),
                genres = names("genre", "tag"),
                studios = names("studio", "maker"),
                collection = first("set", "series", "showtitle").take(160),
                subtitles = subs,
            )
        return ParsedMovie(first("title").take(160), first("plot", "outline").take(1500), film)
    }
}

/** UTF-8 and Unicode XML only. Reject document declarations before parsing untrusted sidecars. */
internal fun parseMovie(bytes: ByteArray): ParsedMovie {
    require(bytes.size in 1..1_048_576)
    val xml =
        when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ->
                bytes.toString(Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() ->
                bytes.toString(Charsets.UTF_16BE)
            else -> bytes.toString(Charsets.UTF_8)
        }.removePrefix("\uFEFF")
    require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true) && '\u0000' !in xml)
    val handler = MovieHandler()
    SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
    return handler.movie()
}

internal fun subtitleLanguage(label: String) =
    if (trackChoice(0, label.replace('_', ' ')).language == "zh") Subtitles.CHINESE
    else Subtitles.OTHER

internal fun FilmInfo.withCompanion(extra: FilmInfo?): FilmInfo =
    if (extra != null && code.isNotBlank() && code.equals(extra.code, true)) supplement(extra)
    else this

private val chineseMarker =
    Regex(
        """(?i)中文字幕|中字|内嵌中文|简体中文|繁體中文|(?:^|[._ -])(?:chs|cht|zh[-_]?hans|zh[-_]?hant)(?:$|[._ -])|\d[-_]C(?:$|[._ -])"""
    )

internal fun Entry.externalSubtitles(files: List<Entry>): Subtitles {
    if (chineseMarker.containsMatchIn(name.stem())) return Subtitles.CHINESE
    return files.fold(Subtitles.UNKNOWN) { state, sub ->
        val language =
            if (isSidecar(name, sub.name)) sub.name.stem().drop(name.stem().length)
            else sub.name.stem()
        state.merge(subtitleLanguage(language))
    }
}
