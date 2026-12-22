package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun PlaybackOption(label: String, selected: Boolean = false, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(Round)
            .background(if (selected) Mint.copy(.1f) else Color.Transparent)
            .clickable(onClick = action)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(label, 16, if (selected) Mint else Paper, selected, Modifier.weight(1f), lines = 2)
        if (selected) Icon(I.Check, null, Modifier.size(20.dp), tint = Mint)
    }
}

@Composable
internal fun SkipMenu(p: Playback) {
    var intro by remember { mutableStateOf(p.prefs.skip.intro.toString()) }
    var outro by remember { mutableStateOf(p.prefs.skip.outro.toString()) }
    @Composable
    fun duration(label: String, text: String, change: (String) -> Unit) {
        OutlinedTextField(
            value = text,
            onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) change(it) },
            label = { Text(label) },
            singleLine = true,
            suffix = { Text("秒") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp),
        )
    }
    Column(Modifier.padding(horizontal = 12.dp).imePadding()) {
        Label("对${p.group}生效。输入 0 关闭对应跳过功能。", 14, Dim, lines = 3)
        duration("片头时长", intro) { intro = it }
        duration("片尾时长", outro) { outro = it }
        val value = SkipTimes(intro.toIntOrNull() ?: 0, outro.toIntOrNull() ?: 0)
        val valid = value.validFor(p.length.takeIf { it > 0 } ?: Long.MAX_VALUE)
        Label(
            when {
                !valid -> "每项最多 1800 秒，合计需短于视频时长。"
                p.session.sleep.endOfEpisode -> "已设置本集结束后停止，本集将完整播放片尾。"
                else -> "从开头播放时自动跳过片头。进入片尾前有 5 秒可取消跳过。"
            },
            14,
            if (valid) Dim else Heart,
            lines = 5,
            modifier = Modifier.padding(top = 6.dp, bottom = 18.dp),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Primary("保存", I.Check, valid) {
                p.panel = null
                p.setSkip(value)
                p.taps++
            }
            TextButton(
                onClick = {
                    intro = "0"
                    outro = "0"
                }
            ) {
                Label("清零", 15, Mint)
            }
        }
    }
}

@Composable
internal fun StyleMenu(p: Playback) {
    var style by remember { mutableStateOf(p.session.captionStyle) }
    var size by remember { mutableIntStateOf(p.m.subSize) }
    Column(Modifier.padding(horizontal = 12.dp)) {
        Label("文字颜色", 15, Dim)
        Row(
            Modifier.fillMaxWidth().padding(vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            captionColors.forEachIndexed { i, color ->
                Box(
                    Modifier.size(42.dp)
                        .clip(CircleShape)
                        .background(Color(0xff000000L + color))
                        .clickable { style = style.copy(color = i) },
                    Alignment.Center,
                ) {
                    if (style.color == i) Icon(I.Check, "当前颜色", tint = Ink)
                }
            }
        }
        Segments(listOf("小", "中", "大"), size) { size = it }
        Spacer(Modifier.height(10.dp))
        PlaybackOption("黑色半透明背景", style.background) {
            style = style.copy(background = !style.background)
        }
        PlaybackOption("文字描边", style.outline) { style = style.copy(outline = !style.outline) }
        Label(
            "适用于普通文字字幕。部分 ASS 特效字幕和图形字幕保留原有样式。应用后将从当前位置重新播放。",
            14,
            Dim,
            lines = 6,
            modifier = Modifier.padding(vertical = 16.dp),
        )
        Primary("应用样式", I.Check) {
            p.m.subSize = size
            p.m.saveSettings()
            p.session.setStyle(style)
            p.retry()
        }
    }
}

@Composable
internal fun SleepMenu(p: Playback) {
    val timer = p.session.sleep
    if (timer.deadline > 0)
        Label("距离暂停还剩 " + clock(p.session.remaining), 15, Mint, modifier = Modifier.padding(12.dp))
    fun set(minutes: Int) {
        p.setSleep(minutes)
        p.panel = null
        p.taps++
    }
    PlaybackOption("关闭定时", timer == SleepTimer()) { set(0) }
    PlaybackOption("本集结束后停止", timer.endOfEpisode) { set(-1) }
    for (minutes in listOf(15, 30, 45, 60, 90)) {
        PlaybackOption("$minutes 分钟后暂停") { set(minutes) }
    }
    Label("定时在连续播放时保持有效，退出播放器后自动取消。", 14, Dim, lines = 3, modifier = Modifier.padding(12.dp))
}
