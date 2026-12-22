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

@Composable
internal fun SeriesPoster(m: PlayerModel, group: Series) {
    val count = group.episodes.size
    Column(Modifier.clip(Round).clickable { m.detailId = group.selected.key }) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(Round)) {
            Poster(group.cover, true, Modifier.fillMaxSize())
            ChipLabel("$count 集", Modifier.align(Alignment.TopEnd).padding(8.dp))
            if (group.episodes.any { it.favorite }) {
                Icon(
                    I.Favorite,
                    "已收藏",
                    Modifier.align(Alignment.TopStart).padding(9.dp).size(18.dp),
                    tint = Heart,
                )
            }
            if (group.progress > 0)
                ProgressBar(group.progress, Modifier.align(Alignment.BottomStart).fillMaxWidth())
        }
        Label(group.title, 15, bold = true, modifier = Modifier.padding(top = 7.dp))
        val hint =
            when {
                group.watched == count -> "已看完"
                group.continuation != null -> group.continuation.episodeInfo()!!.label
                else ->
                    "${group.episodes.distinctBy { it.episodeInfo()!!.season }.size} 季 · $count 集"
            }
        Label(hint, 13, Dim, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
internal fun EpisodePicker(m: PlayerModel, group: Series, entry: Entry) {
    val selected = entry.episodeInfo() ?: return
    val seasons = remember(group) { group.episodes.groupBy { it.episodeInfo()!!.season } }
    var season by remember(entry.key) { mutableIntStateOf(selected.season) }
    val episodes = seasons[season] ?: seasons.getValue(selected.season)
    val active = remember(episodes, entry.key) { episodes.indexOfFirst { it.key == entry.key } }
    val scroll = rememberLazyListState()
    LaunchedEffect(season, active) { scroll.scrollToItem((active - 1).coerceAtLeast(0)) }
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label("选集", 17, bold = true, modifier = Modifier.weight(1f))
        Label("已看完 ${group.watched} / ${group.episodes.size} 集", 14, Dim)
    }
    if (seasons.size > 1) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(seasons.keys.toList()) { index ->
                TextButton(onClick = { season = index }) {
                    Label("第${index}季", 15, if (index == season) Mint else Dim, index == season)
                }
            }
        }
    }
    LazyRow(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        state = scroll,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        items(episodes, key = { it.key }) { e ->
            val current = entry.key == e.key
            val number = e.episodeInfo()!!.episode
            Column(
                Modifier.width(85.dp)
                    .clip(Round)
                    .background(if (current) Selected else Panel)
                    .then(if (current) Modifier.border(1.dp, Mint, Round) else Modifier)
                    .clickable { m.detailId = e.key }
                    .padding(horizontal = 9.dp, vertical = 11.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Label("第${number}集", 15, if (current) Mint else Paper, true)
                Label(
                    when {
                        e.completed -> "已看完"
                        e.progress > 0 -> clock(e.progress)
                        e.duration > 0 -> clock(e.duration)
                        else -> "未观看"
                    },
                    12,
                    Dim,
                )
                Spacer(Modifier.height(5.dp))
                ProgressBar(e.fraction, Modifier.fillMaxWidth())
            }
        }
    }
}
