package app.yingliu.player

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class Shelf(val label: String) {
    FILMS("影片"),
    ACTORS("演员"),
    GENRES("类型"),
    STUDIOS("片商"),
    SERIES("系列"),
    LISTS("智能片单");

    fun names(e: Entry): List<String> =
        when (this) {
            ACTORS -> e.film.actors.map { it.name }
            GENRES -> e.film.genres
            STUDIOS -> e.film.studios
            SERIES -> listOfNotNull(e.collectionName().takeIf { it.isNotBlank() })
            else -> emptyList()
        }
}

internal val categories = listOf(Shelf.ACTORS, Shelf.GENRES, Shelf.STUDIOS, Shelf.SERIES)

internal enum class FilmOrder(val label: String) {
    ADDED("最近入库"),
    RATING("评分最高"),
    YEAR("最新发行"),
    NAME("片名排序"),
    LENGTH("时长最长"),
}

internal enum class WatchFilter(val label: String) {
    NEW("未观看"),
    STARTED("观看中"),
    FINISHED("已看完"),
}

internal val Entry.watchState: WatchFilter
    get() =
        when {
            completed -> WatchFilter.FINISHED
            progress > 0 || watched > 0 -> WatchFilter.STARTED
            else -> WatchFilter.NEW
        }

internal enum class LengthFilter(val label: String) {
    SHORT("60 分钟以内"),
    MEDIUM("60–120 分钟"),
    LONG("120 分钟以上"),
}

internal enum class Score(val label: String, val minimum: Double) {
    FOUR("≥ 4.0", 4.0),
    GOOD("≥ 4.2", 4.2),
    ABOVE("> 4.2", 4.2),
    TOP("≥ 4.5", 4.5);

    fun includes(value: Double) = if (this == ABOVE) value > minimum else value >= minimum
}

internal enum class Added(val label: String, val days: Long) {
    WEEK("近一周", 7),
    MONTH("近一个月", 30),
}

private val nameYear = Regex("""(?:^|[ ._(（\[])(19\d\d|20\d\d)(?:$|[ ._)）\]])""")
private val nameResolution =
    Regex("""(?i)(?:^|[ ._\[(-])(4k|uhd|2160p|1080p|720p)(?:$|[ ._\])-])""")

internal fun Entry.releaseYear() =
    film.year.takeIf { it > 0 }
        ?: nameYear.find(name.stem())?.groupValues?.get(1)?.toIntOrNull()
        ?: 0

internal fun Entry.definition(): String {
    if (width > 0 || height > 0) return resolution
    return when (val match = nameResolution.find(name.stem())?.groupValues?.get(1)?.uppercase()) {
        "4K",
        "2160P",
        "UHD" -> "4K"
        else -> match.orEmpty()
    }
}

private val wordBreak = Regex("""\s+""")

internal fun String.words() = trim().lowercase().split(wordBreak).filter { it.isNotEmpty() }

internal fun Entry.searchable() =
    buildString {
            appendLine(path)
            appendLine(display)
            appendLine(film.original)
            appendLine(film.code)
            appendLine(description)
            appendLine(collectionName())
            appendLine(episodeInfo()?.title.orEmpty())
            film.actors.forEach { appendLine(it.name) }
            film.directors.forEach { appendLine(it) }
            film.genres.forEach { appendLine(it) }
            film.studios.forEach { appendLine(it) }
            if (releaseYear() > 0) appendLine(releaseYear())
        }
        .lowercase()

internal class IndexedFilm(val entry: Entry) {
    val title = entry.display
    val year = entry.releaseYear()
    val quality = entry.definition()
    val text by lazy(LazyThreadSafetyMode.PUBLICATION) { entry.searchable() }
    val fields = categories.associateWith { it.names(entry) }
}

internal data class FilmGroup(val label: String, val count: Int, val image: String = "")

/** The caller supplies only the public SQLite snapshot, even during an unlocked session. */
internal class DiscoveryIndex(publicEntries: List<Entry>) {
    val films = publicEntries.filter { !it.folder && !it.hidden }.map(::IndexedFilm)
    val years = films.map { it.year }.filter { it > 0 }.distinct().sortedDescending()
    val ratingSources = films.flatMap { it.entry.film.ratings().keys }.distinct().sorted()
    val groups =
        categories.associateWith { shelf ->
            val counts = mutableMapOf<String, Int>()
            val images = mutableMapOf<String, String>()
            for (film in films) {
                for (name in film.fields.getValue(shelf)) counts[name] = (counts[name] ?: 0) + 1
                if (shelf == Shelf.ACTORS)
                    for (actor in film.entry.film.actors) if (actor.image.isNotEmpty())
                        images.putIfAbsent(actor.name, actor.image)
            }
            counts
                .map { (name, n) -> FilmGroup(name, n, images[name].orEmpty()) }
                .sortedWith(compareByDescending<FilmGroup> { it.count }.thenBy { it.label })
        }

    fun count(rule: FilmRule, today: LocalDate) = films.count(rule.predicate(today))

    fun results(rule: FilmRule, today: LocalDate = LocalDate.now()): List<Entry> {
        val byName = compareBy<IndexedFilm> { it.title }.thenBy { it.entry.key }
        val order =
            when (rule.order) {
                FilmOrder.ADDED ->
                    compareByDescending<IndexedFilm> { it.entry.addedAt }.then(byName)
                FilmOrder.RATING ->
                    compareByDescending<IndexedFilm> { it.entry.film.scoreFor(rule.ratingSource) }
                        .then(byName)
                FilmOrder.YEAR -> compareByDescending<IndexedFilm> { it.year }.then(byName)
                FilmOrder.LENGTH ->
                    compareByDescending<IndexedFilm> { it.entry.runningTime() }.then(byName)
                FilmOrder.NAME -> byName
            }
        return films.filter(rule.predicate(today)).sortedWith(order).map { it.entry }
    }
}

internal data class FilmRule(
    val query: String = "",
    val selected: Map<Shelf, Set<String>> = emptyMap(),
    val score: Score? = null,
    val year: Int = 0, // -1 = current and previous two calendar years
    val duration: LengthFilter? = null,
    val quality: String = "",
    val subs: Subtitles? = null,
    val watched: WatchFilter? = null,
    val added: Added? = null,
    val favorite: Boolean = false,
    val order: FilmOrder = FilmOrder.ADDED,
    val ratingSource: String = "",
) {
    fun toggle(shelf: Shelf, value: String): FilmRule {
        require(shelf in categories)
        val old = selected[shelf].orEmpty()
        val new = if (value in old) old - value else old + value
        return copy(selected = if (new.isEmpty()) selected - shelf else selected + (shelf to new))
    }

    fun predicate(today: LocalDate): (IndexedFilm) -> Boolean {
        val words = query.words()
        val firstDay =
            added?.let {
                today
                    .minusDays(it.days - 1)
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            } ?: 0L
        return match@{ item ->
            val e = item.entry
            if (favorite && !e.favorite || watched != null && e.watchState != watched)
                return@match false
            val value = e.film.scoreFor(ratingSource)
            if (ratingSource.isNotEmpty() && value <= 0 || score != null && !score.includes(value))
                return@match false
            if (
                year > 0 && item.year != year ||
                    year < 0 && item.year !in today.year - 2..today.year
            )
                return@match false
            if (added != null && (e.addedAt <= 0 || e.addedAt < firstDay)) return@match false
            if (quality.isNotEmpty() && quality != item.quality) return@match false
            if (
                subs != null &&
                    e.film.subtitles != subs &&
                    !(subs == Subtitles.OTHER && e.film.subtitles == Subtitles.CHINESE)
            )
                return@match false
            val time = e.runningTime()
            if (
                duration != null &&
                    when (duration) {
                        LengthFilter.SHORT -> time !in 1..3_600_000L
                        LengthFilter.MEDIUM -> time <= 3_600_000L || time >= 7_200_000L
                        LengthFilter.LONG -> time < 7_200_000L
                    }
            )
                return@match false
            for ((shelf, values) in selected) {
                val names = item.fields.getValue(shelf)
                // Multiple genre tags must all be present. Other categories are alternatives.
                if (shelf == Shelf.GENRES) {
                    if (!names.containsAll(values)) return@match false
                } else if (names.none { it in values }) return@match false
            }
            words.all { it in item.text }
        }
    }

    fun chips() =
        buildList<Pair<String, FilmRule>> {
            selected.forEach { (shelf, values) -> values.forEach { add(it to toggle(shelf, it)) } }
            if (ratingSource.isNotEmpty()) add("来源 · $ratingSource" to copy(ratingSource = ""))
            score?.let { add("评分 ${it.label}" to copy(score = null)) }
            if (year != 0) add((if (year < 0) "近三年" else "${year} 年") to copy(year = 0))
            duration?.let { add(it.label to copy(duration = null)) }
            if (quality.isNotBlank()) add(quality to copy(quality = ""))
            subs?.let { add(it.label to copy(subs = null)) }
            watched?.let { add(it.label to copy(watched = null)) }
            added?.let { add("${it.label}入库" to copy(added = null)) }
            if (favorite) add("仅收藏" to copy(favorite = false))
        }

    fun description() =
        (listOf(query.trim()) + chips().map { it.first } + order.label)
            .filter(String::isNotBlank)
            .joinToString(" · ")

    fun json() =
        JSONObject()
            .put("query", query)
            .put("year", year)
            .put("order", order.name)
            .put("score", score?.name)
            .put("ratingSource", ratingSource)
            .put("duration", duration?.name)
            .put("quality", quality)
            .put("subs", subs?.name)
            .put("watched", watched?.name)
            .put("added", added?.name)
            .put("favorite", favorite)
            .also { obj ->
                selected.forEach { (shelf, values) -> obj.put(shelf.name, JSONArray(values)) }
            }

    companion object {
        fun read(obj: JSONObject): FilmRule {
            fun <T : Enum<T>> find(key: String, options: List<T>) =
                if (obj.has(key)) options.first { it.name == obj.getString(key) } else null
            return FilmRule(
                query = obj.optString("query"),
                year = obj.optInt("year"),
                order = find("order", FilmOrder.entries) ?: FilmOrder.ADDED,
                score = find("score", Score.entries),
                ratingSource = ratingSite(obj.optString("ratingSource")),
                quality = obj.optString("quality"),
                duration = find("duration", LengthFilter.entries),
                subs = find("subs", Subtitles.entries),
                watched = find("watched", WatchFilter.entries),
                added = find("added", Added.entries),
                favorite = obj.optBoolean("favorite"),
                selected =
                    categories
                        .associateWith { obj.optJSONArray(it.name).strings().toSet() }
                        .filterValues { it.isNotEmpty() },
            )
        }
    }
}

internal data class SmartList(val id: String, val name: String, val rule: FilmRule) {
    fun json() = JSONObject().put("id", id).put("name", name).put("rule", rule.json())

    companion object {
        fun load(data: String): List<SmartList> {
            val array = runCatching { JSONArray(data) }.getOrNull() ?: return emptyList()
            return (0 until array.length())
                .mapNotNull { i ->
                    runCatching {
                            val row = array.getJSONObject(i)
                            SmartList(
                                row.getString("id"),
                                row.getString("name"),
                                FilmRule.read(row.getJSONObject("rule")),
                            )
                        }
                        .getOrNull()
                }
                .distinctBy { it.id }
        }
    }
}

internal class Discovery(private val prefs: SharedPreferences) {
    var lists by mutableStateOf(SmartList.load(prefs.getString("smartLists", "[]").orEmpty()))
        private set

    // Updated by the visible result page. Never serialized as part of a smart list.
    var visibleQueue: List<Entry> = emptyList()
    var rule by mutableStateOf(FilmRule())
    var shelf by mutableStateOf(Shelf.FILMS)
    var activeId by mutableStateOf<String?>(null)
        private set

    val active
        get() = lists.firstOrNull { it.id == activeId }

    fun open(filters: FilmRule = FilmRule(), id: String? = null) {
        visibleQueue = emptyList()
        activeId = id
        rule = filters
        shelf = Shelf.FILMS
    }

    private fun persist(items: List<SmartList>) {
        val data = JSONArray()
        items.forEach { data.put(it.json()) }
        prefs.edit { putString("smartLists", data.toString()) }
        lists = items
    }

    fun save(name: String, id: String? = null, filters: FilmRule = rule): SmartList {
        val title = name.trim()
        require(title.isNotBlank() && lists.none { it.id != id && it.name.equals(title, true) })
        val item = SmartList(id ?: UUID.randomUUID().toString(), title, filters)
        persist(if (id == null) lists + item else lists.map { if (it.id == id) item else it })
        return item
    }

    fun delete(id: String) {
        persist(lists.filterNot { it.id == id })
        if (activeId == id) {
            open()
            shelf = Shelf.LISTS
        }
    }
}
