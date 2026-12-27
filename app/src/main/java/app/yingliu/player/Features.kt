package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun ManageSource(m: PlayerModel, source: Source) {
    var name by remember { mutableStateOf(source.name) }
    var password by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = m::dismissForm,
        title = { Label("管理${source.kind.label}来源", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label(
                    if (source.kind == SourceKind.LOCAL) "已授予文件夹读取权限"
                    else source.endpoint() + "/" + source.share,
                    15,
                    Dim,
                    lines = 3,
                )
                OutlinedTextField(
                    name,
                    { name = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("显示名称") },
                    singleLine = true,
                )
                if (source.user.isNotEmpty()) {
                    Label(source.user, 15, Dim)
                    OutlinedTextField(
                        password,
                        { password = it },
                        Modifier.fillMaxWidth(),
                        label = { Text("新密码，留空保留原密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
                m.formError?.let { Label(it, 14, Heart, lines = 3) }
                TextButton(onClick = { remove = true }, enabled = !m.connecting) {
                    Label("移除连接", 16, Heart)
                }
            }
        },
        dismissButton = { TextButton(onClick = m::dismissForm) { Label("取消") } },
        confirmButton = {
            TextButton(
                enabled = !m.connecting && name.isNotBlank(),
                onClick = { m.connectExtra(source.copy(name = name.trim()), password) },
            ) {
                Label(if (m.connecting) "正在连接" else "连接并保存", 16, Mint)
            }
        },
    )
    if (remove)
        Confirm("移除连接？", "会清除此连接的离线下载、索引、收藏、播放记录和密码。原文件会保留。", "移除", { remove = false }) {
            m.dismissForm()
            m.remove(source)
        }
}

@Composable
fun VideoActions(m: PlayerModel, e: Entry) {
    if (e.folder || m.isPrivate(e)) return
    val downloads = m.downloads
    val task = downloads.items[e.key]
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (e.size > 0 && m.sources.none { it.id == e.source && it.kind == SourceKind.EMBY }) {
            TextButton(
                onClick = {
                    if (task == null) downloads.enqueue(e)
                    downloads.show = true
                }
            ) {
                val oldVersion = task != null && !task.item.matchesRemote(e.size, e.modified)
                Icon(
                    if (task?.ready == true && !oldVersion) I.DownloadDone else I.Download,
                    null,
                    Modifier.size(19.dp),
                )
                Label(
                    " " +
                        when {
                            task == null -> "离线下载"
                            oldVersion -> "管理旧版本"
                            task.ready -> "已下载"
                            task.running -> "下载中"
                            else -> "管理下载"
                        },
                    15,
                    Mint,
                )
            }
        }
        TextButton(onClick = { m.cast(e, if (m.resume && !e.completed) e.progress else 0) }) {
            Icon(I.Cast, null, Modifier.size(19.dp))
            Label(" 投屏", 15, Mint)
        }
        TextButton(onClick = { m.catalog.select(e) }) {
            Icon(I.ImageSearch, null, Modifier.size(19.dp))
            Label(" 匹配资料", 15, Mint)
        }
    }
}

@Composable
internal fun OptionRow(icon: ImageVector, title: String, detail: String, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = open).padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Mint)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Label(title, 17, bold = true)
            Label(detail, 14, Dim, lines = 3)
        }
        Icon(I.ChevronRight, null, tint = Dim)
    }
}

@Composable
fun FeatureSettings(m: PlayerModel) {
    var roots by remember { mutableStateOf(false) }
    val catalog = m.catalog
    val sync = m.sync
    val publicDownloads = m.downloads.items.values.filterNot { m.isPrivate(it.item) }
    Label("媒体与设备", 15, Mint, true)
    Column(Modifier.clip(Round).background(Panel)) {
        OptionRow(
            I.Download,
            "离线下载",
            "已完成 ${publicDownloads.count { it.ready }} 项  ·  共 ${sizeText(publicDownloads.sumOf { it.bytes })}",
        ) {
            m.downloads.show = true
        }
        OptionRow(I.Update, "增量扫描", if (m.automaticScan) "前台每 15 分钟检查已入库目录" else "自动检查已关闭") {
            roots = true
        }
        OptionRow(
            I.ImageSearch,
            "TMDB 影片资料",
            if (catalog.automatic) "扫描时自动匹配，优先使用本地资料"
            else if (catalog.configured) "仅在影片详情中手动匹配" else "未配置，仅读取本地资料",
        ) {
            catalog.settings = true
        }
        OptionRow(
            I.Subtitles,
            "在线字幕（伪射手 ASSRT）",
            if (m.onlineSubs.configured) "已配置令牌，可在播放页手动搜索下载字幕"
            else "未配置，填入自己的 ASSRT 令牌即可在播放页搜字幕",
        ) {
            m.onlineSubs.settings = true
        }
        OptionRow(I.Sync, "跨设备同步", if (sync.enabled) sync.status else "通过 HTTPS WebDAV 同步进度和收藏") {
            sync.show = true
        }
    }
    if (roots) ScanSettings(m) { roots = false }
}

@Composable
private fun ScanSettings(m: PlayerModel, close: () -> Unit) {
    val roots =
        m.refreshRoots.mapNotNull { key ->
            val s = m.sources.find { it.id == key.substringBefore(':') } ?: return@mapNotNull null
            val path = key.substringAfter(':')
            if (m.tools.isPrivate(s, path)) null
            else {
                val title = if (s.kind == SourceKind.EMBY && path.isNotBlank()) {
                    m.entries.find { it.source == s.id && it.path == path }?.display ?: "媒体库"
                } else path
                key to listOf(s.name, title).filter { it.isNotEmpty() }.joinToString("  /  ")
            }
        }
    AlertDialog(
        onDismissRequest = close,
        title = { Label("增量扫描", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label("前台自动检查", 17, bold = true, modifier = Modifier.weight(1f))
                    Switch(
                        m.automaticScan,
                        {
                            m.automaticScan = it
                            m.saveSettings()
                            if (it) m.refreshScans() else if (m.backgroundScan) m.stopScan()
                        },
                    )
                }
                Label(
                    "打开过的 Emby 媒体库和完成「扫描入库」的目录会出现在这里。每 15 分钟检查一次，播放时暂停。移除目录只停止检查，保留片库内容。",
                    14,
                    Dim,
                    lines = 8,
                )
                if (roots.isEmpty()) Label("暂无自动检查目录", 15, Mint)
                roots.forEach { (key, title) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label(title, 15, modifier = Modifier.weight(1f), lines = 3)
                        Tool(I.Close, "停止检查此目录", Dim, edge = 42, glyph = 20) { m.removeRoot(key) }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Label("完成") } },
        confirmButton = {
            TextButton(
                enabled = roots.isNotEmpty() && m.scanning == null,
                onClick = {
                    m.refreshScans(requested = true)
                    close()
                },
            ) {
                Text("立即检查")
            }
        },
    )
}

@Composable
fun FeatureDialogs(m: PlayerModel) {
    val catalog = m.catalog
    if (m.playing == null) {
        if (m.downloads.show) DownloadDialog(m)
        if (m.sync.show) SyncDialog(m.sync)
        if (catalog.settings) CatalogSettings(catalog)
        if (m.onlineSubs.settings) OnlineSubtitleSettings(m.onlineSubs)
        catalog.item?.let {
            if (!m.isPrivate(it)) CatalogDialog(catalog, it)
            else LaunchedEffect(it) { catalog.close() }
        }
    } else if (m.onlineSubs.settings) {
        OnlineSubtitleSettings(m.onlineSubs)
    }
    m.castTarget?.let {
        if (!m.isPrivate(it.item)) CastDialog(m, it) else LaunchedEffect(it) { m.castTarget = null }
    }
}

@Composable
private fun DownloadDialog(m: PlayerModel) {
    val downloads = m.downloads
    val tasks =
        downloads.items.values
            .filterNot { m.tools.isLockedForDownload(it.item, m.sources) }
            .sortedBy { it.item.path }
    val entries = remember(m.entries) { m.entries.associateBy { it.key } }
    var remove by remember { mutableStateOf<Entry?>(null) }
    val close = { downloads.show = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Label("离线下载", 21, bold = true) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Label(
                    if (tasks.isEmpty()) "在影片详情中点「离线下载」，视频和同名字幕会保存到本机。"
                    else "共 ${sizeText(tasks.sumOf { it.bytes })} · 播放优先使用本机副本。应用关闭后可在这里继续下载。",
                    14,
                    Dim,
                    lines = 4,
                )
                LazyColumn(
                    Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(tasks, key = { it.item.key }) { task ->
                        val stored = task.item
                        val current = entries[stored.key]
                        val changed =
                            current != null && !stored.matchesRemote(current.size, current.modified)
                        val item = current?.takeUnless { changed } ?: stored
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Label(item.shortTitle(), 16, bold = true, lines = 2)
                            Label(
                                (if (changed) "来源已更新，保存的是旧副本" else task.message) +
                                    "  ·  " +
                                    sizeText(task.bytes) +
                                    " / " +
                                    sizeText(item.size),
                                13,
                                Dim,
                                lines = 2,
                            )
                            ProgressBar(
                                (task.bytes.toFloat() / item.size.coerceAtLeast(1)).coerceIn(
                                    0f,
                                    1f,
                                ),
                                Modifier.fillMaxWidth(),
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (task.ready)
                                    TextButton(
                                        onClick = {
                                            close()
                                            m.play(item)
                                        }
                                    ) {
                                        Icon(I.PlayArrow, null)
                                        Label("播放", 15, Mint)
                                    }
                                else if (task.running)
                                    TextButton(onClick = { downloads.pause(item) }) {
                                        Label("暂停", 15, Mint)
                                    }
                                else if (!changed && !m.isPrivate(item))
                                    TextButton(onClick = { downloads.enqueue(item) }) {
                                        Label(
                                            if (item.modified <= 0 && task.bytes > 0) "重新下载"
                                            else "继续下载",
                                            15,
                                            Mint,
                                        )
                                    }
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { remove = stored }) { Label("移除", 15, Heart) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Label("完成", 16, Mint) } },
    )
    remove?.let { e ->
        if (tasks.any { it.item.key == e.key })
            Confirm("移除离线文件？", "仅移除本机的「${e.name}」和下载的字幕，原文件保留。", "移除", { remove = null }) {
                downloads.remove(e)
            }
    }
}

private fun LibraryTools.isLockedForDownload(item: Entry, sources: List<Source>): Boolean {
    val source = sources.find { it.id == item.source } ?: return true
    return isLocked(source, item.path)
}

@Composable
private fun OnlineSubtitleSettings(subs: OnlineSubtitles) {
    var token by remember { mutableStateOf("") }
    val close = { subs.settings = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Label("在线字幕（伪射手 ASSRT）", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Label(
                    "填写自己的伪射手（assrt.net）API 令牌。仅在播放页手动点击搜索时发送片名查询，私密播放期间不会启用。",
                    14,
                    Dim,
                    lines = 5,
                )
                OutlinedTextField(
                    token,
                    { token = it },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text(if (subs.configured) "令牌已保存，留空保留" else "ASSRT API 令牌") },
                )
                if (subs.status.isNotBlank()) Label(subs.status, 14, Heart, lines = 4)
                if (subs.configured)
                    TextButton(onClick = subs::clear) { Label("停用并移除令牌", 15, Heart) }
            }
        },
        dismissButton = { TextButton(onClick = close) { Label("取消") } },
        confirmButton = {
            TextButton(enabled = !subs.busy, onClick = { subs.save(token) }) { Text("保存") }
        },
    )
}

@Composable
private fun CatalogSettings(catalog: OnlineCatalog) {
    var token by remember { mutableStateOf("") }
    var auto by remember { mutableStateOf(catalog.automatic) }
    val close = { catalog.settings = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Label("TMDB 影片资料", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Label("填写自己的 TMDB API 读取访问令牌。匹配时会向 TMDB 发送片名或剧名，跳过私密内容。", 14, Dim, lines = 5)
                OutlinedTextField(
                    token,
                    { token = it },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text(if (catalog.configured) "令牌已保存，留空保留" else "API 读取访问令牌") },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label("入库时自动匹配", 16, modifier = Modifier.weight(1f))
                    Switch(auto, { auto = it })
                }
                Label("仅自动采用唯一匹配。也可在详情页搜索并手选影片。", 14, Dim, lines = 4)
                if (catalog.status.isNotBlank()) Label(catalog.status, 14, Heart, lines = 4)
                if (catalog.configured)
                    TextButton(onClick = catalog::clear) { Label("停用并移除令牌", 15, Heart) }
                HorizontalDivider(color = Line)
                Image(
                    painterResource(R.drawable.tmdb),
                    "TMDB",
                    Modifier.width(120.dp).aspectRatio(7.6f),
                )
                Label(
                    "This product uses the TMDB API but is not endorsed or certified by TMDB.",
                    12,
                    Dim,
                    lines = 4,
                )
            }
        },
        dismissButton = { TextButton(onClick = close) { Label("取消") } },
        confirmButton = {
            TextButton(enabled = !catalog.busy, onClick = { catalog.save(token, auto) }) {
                Text("保存")
            }
        },
    )
}

@Composable
private fun CatalogDialog(catalog: OnlineCatalog, item: Entry) {
    AlertDialog(
        onDismissRequest = catalog::close,
        title = { Label(if (item.episodeInfo() != null) "匹配整部剧集" else "匹配电影", 21, bold = true) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    catalog.query,
                    { catalog.query = it },
                    Modifier.fillMaxWidth(),
                    enabled = !catalog.busy,
                    label = { Text("片名或剧名") },
                    singleLine = true,
                )
                Label("选择后会将 TMDB 资料保存到本机，优先保留已有 NFO 和海报。", 14, Dim, lines = 4)
                if (catalog.busy) Busy()
                if (catalog.status.isNotEmpty()) Label(catalog.status, 14, Mint, lines = 4)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(catalog.matches) { match ->
                        Column(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = !catalog.busy) { catalog.search(match) }
                                .padding(vertical = 9.dp)
                        ) {
                            Label("${match.title}  ${match.year}", 16, bold = true, lines = 2)
                            if (match.original != match.title) Label(match.original, 14, Dim)
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = catalog::close) { Label("取消") } },
        confirmButton = {
            TextButton(onClick = { catalog.search() }, enabled = !catalog.busy) { Text("搜索") }
        },
    )
}

@Composable
private fun SyncDialog(sync: WatchSync) {
    var folder by remember { mutableStateOf(sync.address) }
    var user by remember { mutableStateOf(sync.user) }
    var pass by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(!sync.enabled) }
    val close = { sync.show = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Label("跨设备同步", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label(
                    "各设备使用同一个 HTTPS WebDAV 目录。仅同步文件标识、观看进度和收藏状态，私密内容不参与。清空历史也会同步。",
                    14,
                    Dim,
                    lines = 6,
                )
                if (editing) {
                    OutlinedTextField(
                        folder,
                        { folder = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("已存在的 HTTPS 目录") },
                        placeholder = { Text("https://nas.example/dav/映流/") },
                    )
                    OutlinedTextField(
                        user,
                        { user = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("WebDAV 账号") },
                    )
                    OutlinedTextField(
                        pass,
                        { pass = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("应用密码") },
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Label(
                        "将在目录内创建或更新 yingliu-progress-v1.json。仅使用你信任、有读写权限的目录。",
                        14,
                        Dim,
                        lines = 4,
                    )
                } else {
                    Label(sync.address, 15, lines = 3)
                    Label("前台每 5 分钟同步，退出播放或修改收藏后也会同步。停用会清除本机同步配置，保留远端记录。", 14, Dim, lines = 5)
                }
                if (sync.busy) Busy()
                Label(sync.status, 15, Mint, lines = 4)
                if (sync.enabled)
                    Row {
                        if (!editing)
                            TextButton(enabled = !sync.busy, onClick = { editing = true }) {
                                Text("更换配置")
                            }
                        TextButton(
                            enabled = !sync.busy,
                            onClick = {
                                sync.stop()
                                close()
                            },
                        ) {
                            Label("停用同步", 15, Heart)
                        }
                    }
            }
        },
        dismissButton = { TextButton(onClick = close) { Label("关闭") } },
        confirmButton = {
            TextButton(
                enabled = !sync.busy,
                onClick = {
                    if (editing)
                        sync.configure(folder, user.trim(), pass) {
                            editing = false
                            pass = ""
                        }
                    else sync.run()
                },
            ) {
                Text(if (editing) "保存并同步" else "立即同步")
            }
        },
    )
}
