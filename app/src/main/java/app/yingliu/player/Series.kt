package app.yingliu.player

import java.util.Locale

data class EpisodeInfo(val groupKey: String, val title: String, val season: Int, val episode: Int) {
    val label
        get() = "第${season}季 第${episode}集"
}

private const val numeral = """[0-9零〇一二两三四五六七八九十百千]{1,8}"""
private val seasonEpisode = Regex("""(?i)s(\d{1,3})[._ -]*ep?(\d{1,5})(?!\d)""")
private val cnEpisode = Regex("""(?:第\s*($numeral)\s*季[. _-]*)?第\s*($numeral)\s*[集话話]""")
private val plainEpisode = Regex("""(?i)(?<![a-z0-9])ep?[. _-]?(\d{1,5})(?![\da-z])""")
private val seasonDirectory =
    Regex("""(?i)(?<![a-z0-9])(?:season[._ -]*|s)(\d{1,3})$|第\s*($numeral)\s*季$""")
private val numberOnly = Regex("""^(\d{1,4})(?:[. _-].*)?$""")
private val whitespace = Regex("""[\s._]+""")

private fun episodeNumber(value: String): Int? {
    value.toIntOrNull()?.let {
        return it
    }
    if (value.isEmpty()) return null
    var number = 0
    var digits = 0
    for (char in value) {
        val unit =
            when (char) {
                '十' -> 10
                '百' -> 100
                '千' -> 1000
                else -> 0
            }
        if (unit != 0) {
            number += digits.coerceAtLeast(1) * unit
            digits = 0
        } else {
            val digit =
                when (char) {
                    '〇' -> 0
                    '两' -> 2
                    else -> "零一二三四五六七八九".indexOf(char)
                }
            if (digit < 0) return null
            digits = 10 * digits + digit
        }
        if (number > 99999 || digits > 99999) return null
    }
    return (number + digits).takeIf { it <= 99999 }
}

private fun String.showName() =
    trim(' ', '.', '-', '_', '[', ']', '【', '】', '(', ')', '（', '）').replace(whitespace, " ")

/**
 * Group only explicit episode markers or numbered files in a series/season folder. Scope the title
 * to both source and parent directory. Adjacent Season 01/02 folders share a scope.
 */
internal fun Entry.parseEpisodeInfo(): EpisodeInfo? {
    if (folder) return null
    val stem = name.stem()
    val dir = parent(path)
    val leaf = dir.substringAfterLast('/')
    val seasonDir = seasonDirectory.find(leaf)
    val pair = seasonEpisode.find(stem) ?: cnEpisode.find(stem)
    val single = if (pair == null) plainEpisode.find(stem) else null
    val numeric =
        if (
            pair == null && single == null && (seasonDir != null || "剧集/" in path || "电视剧/" in path)
        )
            numberOnly.matchEntire(stem)
        else null
    val marker = pair ?: single ?: numeric ?: return null
    val episode = episodeNumber(marker.groupValues[if (pair == null) 1 else 2]) ?: return null
    val season =
        pair?.let { episodeNumber(it.groupValues[1]) }
            ?: seasonDir?.groupValues?.drop(1)?.firstNotNullOfOrNull(::episodeNumber)
            ?: 1
    val scope = if (seasonDir == null) dir else parent(dir)
    val fromFolder = seasonDir?.let { leaf.take(it.range.first).showName() }.orEmpty()
    val title =
        stem
            .take(marker.range.first)
            .showName()
            .ifEmpty { fromFolder }
            .ifEmpty { scope.substringAfterLast('/').showName() }
            .ifEmpty { "未命名剧集" }
    return EpisodeInfo(
        "$source\u0000$scope\u0000${title.lowercase(Locale.ROOT)}",
        title,
        season,
        episode,
    )
}

fun Entry.episodeInfo(): EpisodeInfo? = parsedEpisode

private val episodeOrder =
    compareBy<Entry> { it.episodeInfo()!!.season }
        .thenBy { it.episodeInfo()!!.episode }
        .thenBy { it.path }

fun playbackQueue(item: Entry, entries: List<Entry>, sort: Sort): List<Entry> {
    val episode = item.episodeInfo()
    val videos =
        entries.asSequence().filter { !it.hidden && !it.folder && it.source == item.source }
    return if (episode == null) {
        val directory = parent(item.path)
        videos.filter { parent(it.path) == directory }.toList().ordered(sort)
    } else {
        videos
            .filter { it.episodeInfo()?.groupKey == episode.groupKey }
            .sortedWith(episodeOrder)
            .toList()
    }
}

internal class Series(unsorted: List<Entry>) {
    val episodes = unsorted.sortedWith(episodeOrder)
    val title =
        episodes.firstNotNullOfOrNull { it.matchedShowTitle() }
            ?: episodes.first().episodeInfo()!!.title
    val watched = episodes.count { it.completed }
    val last = episodes.filter { it.watched > 0 }.maxByOrNull { it.watched }
    val continuation =
        when {
            last == null -> null
            !last.completed -> last
            else -> episodes.drop(episodes.indexOf(last) + 1).firstOrNull { !it.completed }
        }
    val selected = continuation ?: episodes.first()
    val cover =
        episodes.firstOrNull { it.poster.isNotEmpty() }
            ?: episodes.firstOrNull { it.artwork.isNotEmpty() }
            ?: selected
    val progress = episodes.sumOf { it.fraction.toDouble() }.toFloat() / episodes.size
}

internal fun groupSeries(videos: List<Entry>): Map<String, Series> =
    videos
        .filter { !it.folder && !it.hidden && it.episodeInfo() != null }
        .groupBy { it.episodeInfo()!!.groupKey }
        .mapValues { Series(it.value) }

internal fun continuationShelf(videos: List<Entry>, series: Collection<Series>): List<Entry> {
    val single =
        videos
            .filter {
                !it.folder &&
                    !it.hidden &&
                    it.watched > 0 &&
                    !it.completed &&
                    it.episodeInfo() == null
            }
            .map { it.watched to it }
    val shows = series.mapNotNull { s -> s.continuation?.let { s.last!!.watched to it } }
    return (single + shows).sortedByDescending { it.first }.map { it.second }
}

// Online metadata stores the show and episode label together. Local NFO titles
// belong to a single episode and should not replace the title of the whole show.
private fun Entry.matchedShowTitle(): String? {
    if (title.isBlank()) return null
    val suffix = " · ${episodeInfo()?.label ?: return null}"
    return if (title.endsWith(suffix)) title.removeSuffix(suffix).takeIf { it.isNotBlank() }
    else null
}

internal fun Entry.showTitle(group: Series? = null): String =
    group?.title ?: matchedShowTitle() ?: episodeInfo()?.title ?: display

internal fun Entry.episodeLabel(group: Series? = null): String {
    val info = episodeInfo() ?: return ""
    return if (
        title.isBlank() ||
            title == info.title ||
            title == group?.title ||
            matchedShowTitle() != null
    )
        info.label
    else "${info.label} · $title"
}

internal fun Entry.shortTitle(group: Series? = null): String =
    if (episodeInfo() == null) display else "${showTitle(group)} · ${episodeLabel(group)}"

internal fun Entry.withCover(group: Series?): Entry =
    if (group != null && poster.isEmpty() && artwork.isEmpty()) group.cover else this
