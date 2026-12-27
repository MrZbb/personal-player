package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.time.LocalDate
import kotlinx.coroutines.*

/**
 * Accumulate elapsed wall time in active playback only. Seeking and playback speed do not add time.
 */
internal class WatchMeter {
    private var since: Long? = null
    private var accrued = 0L

    fun sample(now: Long, active: Boolean, flush: Boolean = false): Long {
        since?.let { accrued += (now - it).coerceIn(0L, 2000L) }
        since = if (active) now else null
        if (!flush && active && accrued < 10000L) return 0
        return accrued.also { accrued = 0 }
    }
}

internal data class WatchDay(val key: String, val day: Long, val millis: Long)

internal data class ViewingReport(
    val week: List<Long>,
    val total: Long,
    val titles: Int,
    val completed: Int,
    val days: Int,
    val genres: List<Pair<String, Long>>,
)

internal fun viewingReport(
    visible: List<Entry>,
    history: List<WatchDay>,
    today: Long,
): ViewingReport {
    val films = visible.availableFilms().associateBy { it.key }
    val rows = history.filter { it.key in films && it.millis > 0 && it.day <= today }
    val daily = rows.groupBy { it.day }.mapValues { it.value.sumOf { row -> row.millis } }
    val titles = rows.map { it.key }.distinct().mapNotNull { films[it] }
    val genres = mutableMapOf<String, Long>()
    for (row in rows) {
        val tags = films.getValue(row.key).film.genres.distinct()
        for (tag in tags) genres[tag] = (genres[tag] ?: 0L) + row.millis
    }
    return ViewingReport(
        (6 downTo 0).map { daily[today - it] ?: 0L },
        daily.values.sum(),
        titles.size,
        titles.count { it.completed },
        daily.size,
        genres.entries.sortedByDescending { it.value }.take(5).map { it.toPair() },
    )
}

internal fun viewDuration(ms: Long): String =
    when {
        ms >= 3600000 -> "${ms / 3600000} 时 ${ms / 60000 % 60} 分"
        ms >= 60000 -> "${ms / 60000} 分 ${ms / 1000 % 60} 秒"
        else -> "${ms / 1000} 秒"
    }

@Composable
internal fun ViewingSettings(m: PlayerModel) {
    var open by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    OptionRow(I.BarChart, "观影统计", "本机观看时长、最近七天和常看类型") { open = true }
    if (!open) return
    val library = m.tools.publicLibrary
    var report by remember(library, revision) { mutableStateOf<ViewingReport?>(null) }
    val scope = rememberCoroutineScope()
    val today = LocalDate.now()
    LaunchedEffect(library, revision, today) {
        val history = m.viewingDays()
        report =
            withContext(Dispatchers.Default) { viewingReport(library, history, today.toEpochDay()) }
    }
    Dialog(onDismissRequest = { open = false }) {
        Column(
            Modifier.fillMaxWidth()
                .clip(Round)
                .background(Panel)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("观影统计", 22, bold = true, modifier = Modifier.weight(1f))
                Tool(I.Close, "关闭") { open = false }
            }
            val stats = report
            if (stats == null) Busy()
            else {
                Label("累计观看", 14, Dim)
                Label(viewDuration(stats.total), 28, Mint, true)
                Label(
                    "${stats.titles} 个视频   ·   ${stats.completed} 个看完   ·   ${stats.days} 天",
                    15,
                    lines = 2,
                )
                HorizontalDivider(color = Line)
                Label("最近七天   ·   ${viewDuration(stats.week.sum())}", 16, bold = true)
                val high = stats.week.max().coerceAtLeast(1L)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    stats.week.forEachIndexed { i, ms ->
                        val day = today.minusDays((6 - i).toLong())
                        Column(
                            Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(Modifier.height(93.dp), contentAlignment = Alignment.BottomCenter) {
                                Box(
                                    Modifier.width(17.dp)
                                        .height(if (ms == 0L) 3.dp else (6 + 86f * ms / high).dp)
                                        .background(if (ms == 0L) Line else Mint, CircleShape)
                                )
                            }
                            Label(
                                if (i == 6) "今天" else "${day.monthValue}/${day.dayOfMonth}",
                                11,
                                Dim,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                }
                if (stats.genres.isNotEmpty()) Label("常看类型", 16, bold = true)
                stats.genres.forEach { (genre, ms) ->
                    Row {
                        Label(genre, 14, modifier = Modifier.weight(1f))
                        Label(viewDuration(ms), 14, Mint)
                    }
                }
                Label("自 1.2.0 起，只统计映流在本机播放的公开影片。暂停、缓冲和拖动不计时，类型可能重叠。", 13, Dim, lines = 5)
                if (stats.total > 0)
                    TextButton(onClick = { clear = true }) { Label("清空统计", 14, Heart) }
            }
        }
    }
    if (clear)
        Confirm("清空观影统计？", "清除全部本机观看时长，保留续播位置、收藏和服务器记录。", "清空", { clear = false }) {
            scope.launch {
                m.clearViewing()
                revision++
            }
        }
}
