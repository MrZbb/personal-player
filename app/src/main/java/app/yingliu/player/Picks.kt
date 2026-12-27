package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ln
import kotlin.random.Random

internal data class Pick(val film: Entry, val reason: String, val score: Double)

private data class Attribute(val label: String, val value: String, val weight: Int)

private fun Entry.attributes() = buildSet {
    fun include(label: String, value: String, weight: Int) {
        if (value.isNotBlank()) add(Attribute(label, value.trim(), weight))
    }
    include("系列", collectionName(), 7)
    film.actors.forEach { include("演员", it.name, 5) }
    film.directors.forEach { include("导演", it, 4) }
    film.genres.forEach { include("类型", it, 3) }
    film.studios.forEach { include("片商", it, 2) }
}

internal fun List<Entry>.availableFilms() = filter { !it.hidden && !it.folder }.distinctBy { it.key }

// Only consume the already privacy-filtered snapshot. Never persist a profile or a list of titles.
internal fun picks(public: List<Entry>, seed: Entry? = null, personalized: Boolean = true): List<Pick> {
    val videos = public.availableFilms()
    val weights = mutableMapOf<Attribute,Double>()
    if (seed != null) {
        if (seed.hidden || seed.folder || videos.none { it.key == seed.key }) return emptyList()
        for (field in seed.attributes()) weights[field] = field.weight.toDouble()
    } else if (personalized) {
        for (item in videos) {
            val interest = (if (item.favorite) 3.0 else 0.0) +
                (if (item.completed) 1.5 else if (item.fraction >= .2f) item.fraction.toDouble() else 0.0)
            if (interest == 0.0) continue
            for (field in item.attributes()) weights[field] = (weights[field] ?: 0.0) + interest
        }
        weights.replaceAll { field, weight -> field.weight * ln(1.0 + weight) }
    }
    val results = videos.mapNotNull { film ->
        if (film.key == seed?.key || (seed == null && film.watchState != WatchFilter.NEW)) return@mapNotNull null
        if (seed != null && seed.film.code.isNotBlank() && seed.film.code == film.film.code) return@mapNotNull null
        val hits = film.attributes().mapNotNull { field -> weights[field]?.let { field to it } }.sortedByDescending { it.second }
        if (seed != null && hits.isEmpty()) return@mapNotNull null
        val reason = hits.firstOrNull()?.first?.let {
            if (seed != null) "同${it.label} · ${it.value}" else "常看${it.label} · ${it.value}"
        } ?: if (film.film.rating > 0) "片库评分 · ${film.film.rating.stars()}" else "未看作品"
        Pick(film, reason, hits.take(5).sumOf { it.second } + film.film.rating * .28)
    }.sortedWith(compareByDescending<Pick> { it.score }.thenByDescending { it.film.addedAt }.thenBy { it.film.key })
    return results.distinctBy { it.film.episodeInfo()?.groupKey ?: it.film.key }.take(60)
}

internal fun surprise(eligible: List<Entry>, last: String?, random: Random = Random.Default): Entry? {
    val pool = eligible.availableFilms()
    val choices = pool.filterNot { it.key == last }.ifEmpty { pool }
    return choices.randomOrNull(random)
}

@Composable
internal fun PickShelf(m: PlayerModel, seed: Entry? = null) {
    val public = m.tools.browsingLibrary
    val personalized = m.personalized
    var matches by remember(public,seed,personalized) { mutableStateOf<List<Pick>>(emptyList()) }
    LaunchedEffect(public,seed,personalized) {
        matches = withContext(Dispatchers.Default) { picks(public,seed,personalized) }
    }
    if (matches.isEmpty()) return
    val state = rememberLazyListState()
    var offset by remember(matches) { mutableIntStateOf(0) }
    val batch = minOf(10,matches.size)
    val selected = (matches.drop(offset) + matches.take(offset)).take(batch)
    val title = if (seed != null) "相似影片" else if (personalized && matches.any { it.reason.startsWith("常看") }) "为你推荐" else "未看精选"
    val gutter = if (seed == null) Gap else 0.dp
    LaunchedEffect(offset) { state.scrollToItem(0) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal=gutter).height(49.dp), verticalAlignment=Alignment.CenterVertically) {
            Label(title, 21, bold=true, modifier=Modifier.weight(1f))
            if (matches.size > 1) TextButton(onClick = {
                offset = (offset + if(matches.size > batch) batch else 1) % matches.size
            }) {
                Icon(I.Refresh,null,Modifier.size(18.dp),tint=Mint)
                Label(" 换一批",14,Mint)
            }
        }
        LazyRow(state = state, contentPadding = PaddingValues(horizontal=gutter), horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            items(selected,key={it.film.key}) { pick ->
                Column(Modifier.width(if(LocalCompact.current) 125.dp else 150.dp)) {
                    FilmTile(pick.film) { m.inspect(FocusPage.Film(pick.film.key)) }
                    Label(pick.reason,12,Mint,modifier=Modifier.padding(top=4.dp))
                }
            }
        }
    }
}

@Composable
internal fun RandomButton(m: PlayerModel, rows: List<Entry>) {
    var last by remember { mutableStateOf<String?>(null) }
    Tool(I.Shuffle,"随机发现",Mint,Selected,38,21) {
        surprise(rows,last)?.let {
            last = it.key
            m.inspect(FocusPage.Film(it.key))
        }
    }
}
