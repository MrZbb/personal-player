package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

@Composable
fun Confirm(
    title: String,
    explanation: String,
    verb: String,
    dismiss: () -> Unit,
    action: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Label(title, 21, bold = true) },
        text = { Label(explanation, 16, Dim, lines = 6) },
        confirmButton = {
            TextButton(
                onClick = {
                    dismiss()
                    action()
                }
            ) {
                Label(verb, 16, Heart, true)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Label("取消") } },
    )
}

@Composable
fun SourceDialog(m: PlayerModel) {
    val old = m.editing
    if (old != null && old.kind != SourceKind.SMB) {
        ManageSource(m, old)
        return
    }
    val device = m.suggestedDevice
    var name by remember { mutableStateOf(old?.name ?: device?.name.orEmpty()) }
    var address by remember {
        mutableStateOf(old?.let { smbEndpoint(it.host, 445) } ?: device?.address.orEmpty())
    }
    var port by remember {
        mutableStateOf(old?.port?.takeUnless { it == 445 }?.toString().orEmpty())
    }
    var path by remember {
        mutableStateOf(
            old?.let { listOf(it.share, it.root).filter(String::isNotBlank).joinToString("/") }
                .orEmpty()
        )
    }
    var user by remember { mutableStateOf(old?.user.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf(old?.domain.orEmpty()) }
    var reveal by remember { mutableStateOf(false) }
    var advanced by remember {
        mutableStateOf(
            old != null && (path.isNotBlank() || domain.isNotBlank() || port.isNotEmpty())
        )
    }
    val formScroll = rememberScrollState()
    LaunchedEffect(m.needsSharePath) { if (m.needsSharePath) advanced = true }
    // Reveal the new fields once. Re-scrolling on every IME resize hides the focused field.
    LaunchedEffect(advanced, m.needsSharePath) {
        if (advanced && old == null) {
            withFrameNanos {}
            formScroll.scrollTo(formScroll.maxValue)
        }
    }
    var remove by remember { mutableStateOf(false) }
    @Composable
    fun field(
        title: String,
        text: String,
        hint: String,
        modifier: Modifier = Modifier,
        editable: Boolean = true,
        secret: Boolean = false,
        numeric: Boolean = false,
        update: (String) -> Unit,
    ) {
        OutlinedTextField(
            text,
            {
                m.formError = null
                update(it)
            },
            modifier,
            readOnly = !editable || m.connecting,
            label = { Text(title) },
            placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            shape = Round,
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType =
                        when {
                            secret -> KeyboardType.Password
                            numeric -> KeyboardType.Number
                            else -> KeyboardType.Text
                        },
                ),
            visualTransformation =
                if (secret && !reveal) PasswordVisualTransformation()
                else VisualTransformation.None,
            trailingIcon =
                if (secret)
                    ({
                        Tool(
                            if (reveal) I.VisibilityOff else I.Visibility,
                            "显示或隐藏密码",
                            Dim,
                            edge = 40,
                            glyph = 21,
                        ) {
                            reveal = !reveal
                        }
                    })
                else null,
        )
    }
    Dialog(
        onDismissRequest = m::dismissForm,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier.imePadding()
                .padding(16.dp)
                .widthIn(max = 570.dp)
                .fillMaxWidth()
                .background(Rail, RoundedCornerShape(22.dp))
                .padding(horizontal = 23.dp, vertical = 15.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(I.Dns, null, tint = Mint)
                Label(
                    if (m.pickingDevice) "添加视频来源" else if (old == null) "添加 SMB 服务器" else "管理服务器",
                    21,
                    bold = true,
                    modifier = Modifier.padding(start = 10.dp).weight(1f),
                )
                Tool(I.Close, "取消", Dim) { m.dismissForm() }
            }
            if (m.pickingDevice) {
                LanPicker(m, manual = { m.pickingDevice = false }) { selected ->
                    if (address != selected.address || port.isNotBlank()) {
                        password = ""
                        user = ""
                        domain = ""
                        path = ""
                        port = ""
                        reveal = false
                        advanced = false
                    }
                    name = selected.name
                    address = selected.address
                    m.pickingDevice = false
                }
                return@Column
            }
            val focus = LocalFocusManager.current
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(formScroll),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (old == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label(
                            "登录后选择共享文件夹，也可粘贴完整的 SMB 地址",
                            14,
                            Dim,
                            modifier = Modifier.weight(1f),
                            lines = 2,
                        )
                        TextButton(
                            enabled = !m.connecting,
                            onClick = {
                                m.formError = null
                                m.pickingDevice = true
                                m.refreshDevices()
                            },
                        ) {
                            Icon(I.WifiFind, null, Modifier.size(20.dp))
                            Label(" 扫描局域网", 14, Mint, true)
                        }
                    }
                } else Label("密码留空会保留原密码，其他地址或账号请添加新连接", 14, Dim, lines = 2)
                field(
                    "服务器地址",
                    address,
                    "192.168.1.20 或 smb://nas/Media",
                    Modifier.fillMaxWidth(),
                    old == null,
                ) {
                    address = it
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    field("用户名", user, "留空为访客", Modifier.weight(1f), old == null) { user = it }
                    field(
                        "密码",
                        password,
                        if (old == null) "可选" else "留空不改",
                        Modifier.weight(1f),
                        secret = true,
                    ) {
                        password = it
                    }
                }
                field("显示名称", name, "可选，例如 家庭 NAS", Modifier.fillMaxWidth()) { name = it }
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = !m.connecting) {
                            focus.clearFocus()
                            advanced = !advanced
                        }
                        .padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Label("高级设置", 15, Dim, true)
                    Icon(
                        if (advanced) I.ExpandLess else I.ExpandMore,
                        null,
                        Modifier.size(20.dp),
                        tint = Dim,
                    )
                    Spacer(Modifier.width(10.dp))
                    Label("共享路径、域、端口（选填）", 13, Dim)
                }
                if (advanced) {
                    field(
                        "共享名称 / 起始路径（可选）",
                        path,
                        "如 Media/电影，留空则登录后选择",
                        Modifier.fillMaxWidth(),
                        old == null,
                    ) {
                        path = it
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        field("域（可选）", domain, "普通账号留空", Modifier.weight(1f), old == null) {
                            domain = it
                        }
                        field(
                            "端口（可选）",
                            port,
                            "默认 445",
                            Modifier.weight(1f),
                            old == null,
                            numeric = true,
                        ) {
                            port = it
                        }
                    }
                }
            }
            m.formError?.let {
                Label(it, 14, Heart, modifier = Modifier.padding(top = 6.dp), lines = 3)
            }
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (old != null)
                    TextButton(onClick = { remove = true }, enabled = !m.connecting) {
                        Label("移除连接", 15, Heart)
                    }
                Spacer(Modifier.weight(1f))
                if (m.connecting) Busy(Modifier.padding(end = 12.dp))
                Primary(if (m.connecting) "正在连接" else "连接并保存", I.Link, !m.connecting) {
                    focus.clearFocus()
                    m.connect(name, address, path, user, password, domain, port)
                }
            }
        }
    }
    if (remove && old != null)
        Confirm("移除连接？", "会清除此连接的离线下载、索引、收藏、播放记录和密码。服务器上的文件会保留。", "移除", { remove = false }) {
            m.dismissForm()
            m.remove(old)
        }
}

@Composable
fun SettingsPage(m: PlayerModel) {
    var clear by remember { mutableStateOf(false) }
    @Composable
    fun toggle(title: String, hint: String, checked: Boolean, update: (Boolean) -> Unit) {
        Row(
            Modifier.fillMaxWidth()
                .clickable {
                    update(!checked)
                    m.saveSettings()
                }
                .padding(horizontal = 19.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Label(title, 17, bold = true)
                Label(
                    hint,
                    14,
                    Dim,
                    modifier = Modifier.padding(top = 3.dp, end = 10.dp),
                    lines = 2,
                )
            }
            Switch(
                checked,
                {
                    update(it)
                    m.saveSettings()
                },
            )
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Gap),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Label("设置", 27, bold = true)
        Column(Modifier.clip(Round).background(Panel)) {
            LockOptions(m)
            HorizontalDivider(color = Line)
            ViewingSettings(m)
            HorizontalDivider(color = Line)
            OptionRow(I.SystemUpdate, "版本更新", "当前版本 ${BuildConfig.VERSION_NAME} · 通过 SMB 或 WebDAV 检查新版") {
                m.updates.dialog = true
            }
        }
        Column(Modifier.clip(Round).background(Panel)) {
            toggle("个性化推荐","仅根据公开片库的收藏和观看进度在本机计算。关闭后显示未看精选。",m.personalized) { m.personalized = it }
        }
        Label("播放", 15, Mint, true)
        Column(Modifier.clip(Round).background(Panel)) {
            toggle("记住播放位置", "再次打开时接着上次的位置播放", m.resume) { m.resume = it }
            SettingChoiceRow(
                "播放模式",
                "控制当前视频播完后的行为",
                m.playMode.label,
                PlayMode.entries.map { it.label },
                PlayMode.entries.indexOf(m.playMode),
            ) { idx ->
                m.playMode = PlayMode.entries[idx]
                m.saveSettings()
            }
            SettingChoiceRow("首选播放内核", "播放时也能在「更多」中切换，VLC 支持完整高级功能", m.primaryEngine.label,
                VideoEngine.entries.map { it.label }, m.primaryEngine.ordinal) { index ->
                m.primaryEngine = VideoEngine.entries[index]
                m.saveSettings()
            }
            toggle("自动切换内核", "解码失败或播放卡死时换用其他内核，保留进度",m.autoFallback) { m.autoFallback = it }
            toggle("硬件解码", "优先使用设备解码。遇到黑屏或花屏可关闭后重试", m.hw) { m.hw = it }
            SettingChoiceRow(
                "网络缓冲策略",
                m.bufferPreset.detail,
                m.bufferPreset.label,
                BufferPreset.entries.map { it.label },
                BufferPreset.entries.indexOf(m.bufferPreset),
            ) { idx ->
                m.bufferPreset = BufferPreset.entries[idx]
                m.saveSettings()
            }
            toggle("长按倍速", "播放时长按画面临时切换到设定倍率", m.times) { m.times = it }
            if (m.times) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 19.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Label("长按倍率", 16, Dim, modifier = Modifier.weight(1f))
                    Segments(
                        boostRates.map(::rateText),
                        boostRates.indexOfFirst { it == m.boostRate }.coerceAtLeast(0),
                    ) {
                        m.boostRate = boostRates[it]
                        m.saveSettings()
                    }
                }
            }
            toggle("音量增益（最高 200%）", "低音量影片可通过右侧滑动放大音量", m.volumeBoost) {
                m.volumeBoost = it
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 19.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label("快进 / 后退步长", 17, bold = true, modifier = Modifier.weight(1f))
                Segments(
                    seekSteps.map { "${it}秒" },
                    seekSteps.indexOf(m.seekSeconds).coerceAtLeast(0),
                ) {
                    m.seekSeconds = seekSteps[it]
                    m.saveSettings()
                }
            }
            toggle("双击左右快进退", "开启后左侧双击后退、右侧双击快进、中间双击暂停", m.doubleTapSeek) {
                m.doubleTapSeek = it
            }
            toggle("后台播放音频", "锁屏或切换应用时继续播放声音，并显示媒体通知栏（私密视频除外）", m.backgroundAudio) {
                m.backgroundAudio = it
            }
            toggle("切后台自动进画中画", "播放中返回桌面自动切为悬浮小窗（私密视频除外）", m.autoPip) {
                m.autoPip = it
            }
            SettingChoiceRow(
                "默认首选字幕语言",
                "首次播放无记忆时，自动优先匹配内嵌和外挂字幕",
                preferredSubLangOptions.firstOrNull { it.first == m.preferredSubLang }?.second
                    ?: "中文优先",
                preferredSubLangOptions.map { it.second },
                preferredSubLangOptions.indexOfFirst { it.first == m.preferredSubLang }.coerceAtLeast(0),
            ) { idx ->
                m.preferredSubLang = preferredSubLangOptions[idx].first
                m.saveSettings()
            }
            SettingChoiceRow(
                "默认首选音轨语言",
                "首次播放无记忆时自动优先匹配的音轨语言",
                preferredAudioLangOptions.firstOrNull { it.first == m.preferredAudioLang }?.second
                    ?: "跟随视频默认",
                preferredAudioLangOptions.map { it.second },
                preferredAudioLangOptions.indexOfFirst { it.first == m.preferredAudioLang }.coerceAtLeast(0),
            ) { idx ->
                m.preferredAudioLang = preferredAudioLangOptions[idx].first
                m.saveSettings()
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 19.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label("字幕大小", 17, bold = true, modifier = Modifier.weight(1f))
                Segments(listOf("小", "中", "大"), m.subSize) {
                    m.subSize = it
                    m.saveSettings()
                }
            }
        }
        LibrarySettings(m)
        FeatureSettings(m)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("视频来源", 15, Mint, true, Modifier.weight(1f))
            Tool(I.Add, "添加服务器", Mint) { m.showForm() }
        }
        m.sources
            .filterNot { m.tools.isLocked(it, it.root) }
            .forEach { source ->
                Row(
                    Modifier.fillMaxWidth()
                        .clip(Round)
                        .background(Panel)
                        .clickable { m.showForm(source) }
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(I.Dns, null, tint = Dim)
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Label(source.name, 17, bold = true)
                        Label(
                            if (source.kind == SourceKind.LOCAL) source.kind.label
                            else
                                "${source.kind.label}  ·  ${source.endpoint()}  ·  ${source.share.ifEmpty { "根目录" }}  ·  ${source.user.ifBlank { "访客" }}",
                            14,
                            Dim,
                        )
                    }
                    Icon(I.ChevronRight, "管理", tint = Dim)
                }
            }
        Label("本地记录", 15, Mint, true)
        TextButton(onClick = { clear = true }) { Label("清空播放记录", 16, Heart) }
        Label(
            "映流  ${BuildConfig.VERSION_NAME}   ·   ARM64   ·   VLC / ExoPlayer / mpv",
            14,
            Dim,
            lines = 2,
        )
        Label(
            "双击暂停或快进退，长按临时倍速，横滑拖动进度，左侧调亮度，右侧调音量；支持外接键盘空格暂停与方向键控制。",
            14,
            Dim,
            lines = 3,
        )
    }
    if (clear)
        Confirm(
            "清空播放记录？",
            "本机的续播位置和观影统计将清空，收藏会保留。" +
                (if (m.sources.any { it.kind == SourceKind.EMBY }) "Emby 服务端记录保留，刷新时会重新读取。" else "") +
                (if (m.sync.enabled) "清空操作也会同步到 WebDAV。" else ""),
            "清空",
            { clear = false },
        ) {
            m.clearHistory()
        }
}

@Composable
private fun SettingChoiceRow(
    title: String,
    hint: String,
    currentLabel: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth()
                .clickable { expanded = true }
                .padding(horizontal = 19.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Label(title, 17, bold = true)
                Label(hint, 14, Dim, modifier = Modifier.padding(top = 3.dp, end = 10.dp), lines = 2)
            }
            Label(currentLabel, 15, Mint, true)
            Icon(I.ExpandMore, null, tint = Dim, modifier = Modifier.padding(start = 4.dp))
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = Panel) {
            options.forEachIndexed { idx, label ->
                DropdownMenuItem(
                    text = { Label(label, 15, if (idx == selectedIndex) Mint else Paper, idx == selectedIndex) },
                    onClick = {
                        expanded = false
                        onSelect(idx)
                    },
                )
            }
        }
    }
}

@Composable
fun Segments(labels: List<String>, selected: Int, change: (Int) -> Unit) {
    Row(Modifier.clip(CircleShape).background(Panel).padding(3.dp)) {
        labels.forEachIndexed { i, label ->
            val on = selected == i
            Label(
                label,
                15,
                if (on) Paper else Dim,
                on,
                Modifier.clip(CircleShape)
                    .background(if (on) Color(0xff353c48) else Color.Transparent)
                    .clickable { change(i) }
                    .padding(
                        horizontal = if (LocalCompact.current) 11.dp else 16.dp,
                        vertical = 8.dp,
                    ),
            )
        }
    }
}
