package app.yingliu.player

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
fun LibrarySettings(m: PlayerModel) {
    val tools = m.tools
    Label("片单和隐私", 15, Mint, true)
    Column(Modifier.fillMaxWidth().clip(Round).background(Panel)) {
        Row(
            Modifier.fillMaxWidth().clickable { tools.managing = true }.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null, tint = Mint)
            Label(
                "我的片单",
                17,
                bold = true,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            Label("${tools.playlists.size} 个", 15, Dim)
            Icon(I.ChevronRight, null, tint = Dim)
        }
        HorizontalDivider(color = Line)
        Row(
            Modifier.fillMaxWidth()
                .clickable {
                    m.discovery.shelf = Shelf.LISTS
                    m.nav(Page.Discover)
                }
                .padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(I.AutoAwesome, null, tint = Mint)
            Label(
                "智能片单",
                17,
                bold = true,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            Label("${m.discovery.lists.size} 个", 15, Dim)
            Icon(I.ChevronRight, null, tint = Dim)
        }
        HorizontalDivider(color = Line)
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (tools.unlocked) I.LockOpen else I.Lock, null, tint = Mint)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Label("私密文件夹", 17, bold = true)
                Label(
                    if (tools.rules.isEmpty()) "在文件夹详情中开启，使用设备锁屏验证"
                    else if (tools.unlocked) "已解锁，切到后台后自动上锁" else "已上锁，验证身份后可在文件页查看",
                    14,
                    Dim,
                    lines = 3,
                )
            }
            if (tools.rules.isNotEmpty()) {
                TextButton(onClick = tools::requestUnlock) {
                    Label(if (tools.unlocked) "管理" else "解锁", 15, Mint)
                }
                if (tools.unlocked) Tool(I.Lock, "立即上锁", Mint) { tools.lock() }
            }
        }
    }
}

@Composable
internal fun ProtectFolder(m: PlayerModel, source: Source, path: String, onClose: () -> Unit = {}) {
    val tools = m.tools
    var confirm by remember(source.id, path) { mutableStateOf(false) }
    if (tools.isPrivate(source, path)) {
        TextButton(
            onClick = {
                onClose()
                tools.requestUnlock()
            }
        ) {
            Icon(I.Lock, null, tint = Mint)
            Label(" 管理私密文件夹", 15, Mint)
        }
    } else {
        TextButton(onClick = { confirm = true }) {
            Icon(I.Lock, null, tint = Mint)
            Label(" 设为私密文件夹", 15, Mint)
        }
    }
    if (confirm)
        Confirm(
            "保护此文件夹？",
            "开启后，可在「文件」或「设置」中验证身份并访问此目录及子目录。首页、片单、搜索和历史记录将隐藏相关内容。此功能仅在映流内隐藏文件，原文件和已同步的数据仍保留。",
            "继续",
            {
                confirm = false
                onClose()
            },
        ) {
            tools.protect(source, path)
        }
}

@Suppress("DEPRECATION")
@Composable
private fun Authenticate(tools: LibraryTools) {
    val activity = requireNotNull(LocalActivity.current)
    val credential =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            tools.authenticated(it.resultCode == Activity.RESULT_OK && tools.authenticating)
        }
    LaunchedEffect(tools.authRequested) {
        if (!tools.authRequested || tools.authenticating) return@LaunchedEffect
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (!keyguard.isDeviceSecure) {
            tools.authenticated(false)
            tools.m.notice = "请先在系统设置中启用锁屏密码"
            return@LaunchedEffect
        }
        tools.authenticating = true
        val subtitle = if (tools.pendingProtection == null) "解锁私密文件夹" else "保护此文件夹及子目录"
        runCatching {
                if (Build.VERSION.SDK_INT >= 30) {
                    val signal = CancellationSignal()
                    tools.authSignal = signal
                    val prompt =
                        BiometricPrompt.Builder(activity)
                            .setTitle("映流 · 身份验证")
                            .setSubtitle(subtitle)
                            .setAllowedAuthenticators(
                                Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
                            )
                            .build()
                    prompt.authenticate(
                        signal,
                        activity.mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(
                                result: BiometricPrompt.AuthenticationResult
                            ) {
                                if (tools.authSignal === signal)
                                    tools.authenticated(!signal.isCanceled)
                            }

                            override fun onAuthenticationError(code: Int, message: CharSequence) {
                                if (tools.authSignal !== signal) return
                                tools.authenticated(false)
                                if (!signal.isCanceled) tools.m.notice = message.toString()
                            }
                        },
                    )
                } else {
                    credential.launch(
                        checkNotNull(
                            keyguard.createConfirmDeviceCredentialIntent("映流 · 身份验证", subtitle)
                        )
                    )
                }
            }
            .onFailure {
                tools.authenticated(false)
                tools.m.notice = "暂时无法使用系统身份验证，请检查设备锁屏设置"
            }
    }
}

@Composable
private fun PrivateFolders(tools: LibraryTools) {
    val m = tools.m
    var remove by remember { mutableStateOf<PrivateDirectory?>(null) }
    AlertDialog(
        onDismissRequest = { tools.showPrivate = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Label("私密文件夹", 21, bold = true) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Label("已解锁。可以从此处或文件页打开，退到后台后自动上锁。", 14, Dim, lines = 3)
                tools.rules.forEach { directory ->
                    val source =
                        m.sources.firstOrNull {
                            it.id == directory.sourceId &&
                                it.privacyKey(directory.path) == directory.key
                        }
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = source != null) {
                                if (source != null) {
                                    tools.showPrivate = false
                                    m.open(source, directory.path)
                                }
                            }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Label(directory.title, 16, bold = true, lines = 3)
                            Label(
                                if (directory.key.isEmpty()) "移除此记录可恢复其他来源"
                                else if (source == null) "原连接已移除" else "打开目录",
                                13,
                                if (source == null) Dim else Mint,
                            )
                        }
                        TextButton(onClick = { remove = directory }) { Label("移除保护", 14, Heart) }
                    }
                    HorizontalDivider(color = Line)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { tools.showPrivate = false }) { Label("完成", 16, Mint) }
        },
        dismissButton = { TextButton(onClick = tools::lock) { Label("立即上锁", 16) } },
    )
    remove?.let { target ->
        Confirm("移除保护？", "「${target.title}」中的影片将恢复公开显示。", "移除保护", { remove = null }) {
            tools.removeProtection(target)
        }
    }
}

@Composable
internal fun PlaylistButton(m: PlayerModel, entry: Entry) {
    val selected = m.tools.playlists.any { entry.key in it.keys }
    TextButton(onClick = { m.tools.addingKey = entry.key }) {
        Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null, tint = Mint)
        Label(if (selected) " 编辑所属片单" else " 加入片单", 15, Mint)
    }
}

@Composable
private fun EditPlaylist(tools: LibraryTools, current: Playlist?, done: () -> Unit) {
    var name by remember { mutableStateOf(current?.name.orEmpty()) }
    val duplicate =
        tools.playlists.any { it.id != current?.id && it.name.equals(name.trim(), true) }
    val valid = name.isNotBlank() && !duplicate
    AlertDialog(
        onDismissRequest = done,
        title = { Label(if (current == null) "新建片单" else "重命名片单", 21, bold = true) },
        text = {
            OutlinedTextField(
                name,
                { name = it.take(48) },
                singleLine = true,
                label = { Text("片单名称") },
                isError = duplicate,
                supportingText = { if (duplicate) Text("已存在同名片单") },
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    tools.upsert(current?.id, name, tools.addingKey)
                    done()
                },
                enabled = valid,
            ) {
                Label(
                    if (current == null && tools.addingKey != null) "创建并加入" else "保存",
                    16,
                    if (valid) Mint else Dim,
                )
            }
        },
        dismissButton = { TextButton(onClick = done) { Label("取消", 16) } },
    )
}

@Composable
private fun Playlists(tools: LibraryTools, target: Entry?) {
    var viewId by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf<Playlist?>(null) }
    var delete by remember { mutableStateOf<Playlist?>(null) }
    val current = tools.playlists.find { it.id == viewId }
    val index = tools.publicIndex
    fun dismiss() {
        if (current != null) viewId = null
        else {
            tools.managing = false
            tools.addingKey = null
        }
    }
    Dialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier.padding(18.dp)
                .widthIn(max = 540.dp)
                .fillMaxWidth()
                .heightIn(max = 570.dp)
                .clip(Round)
                .background(Panel)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (current != null) Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回") { dismiss() }
                Label(
                    current?.name ?: if (target != null) "加入片单" else "我的片单",
                    20,
                    bold = true,
                    modifier = Modifier.weight(1f),
                )
                if (current == null)
                    TextButton(
                        onClick = {
                            rename = null
                            edit = true
                        }
                    ) {
                        Label("新建片单", 15, Mint)
                    }
                if (current == null) Tool(I.Close, "关闭片单") { dismiss() }
            }
            val contents = remember(current, index) { current?.items(index).orEmpty() }
            if (current != null && contents.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Label("按添加顺序播放", 14, Dim, modifier = Modifier.weight(1f))
                    TextButton(onClick = { tools.playPlaylist(current.id, contents.first()) }) {
                        Icon(I.PlayArrow, null, tint = Mint)
                        Label("从第一部播放", 15, Mint)
                    }
                }
            } else if (target != null) Label(target.shortTitle(), 15, Dim)
            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Line)
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                if (
                    (current == null && tools.playlists.isEmpty()) ||
                        (current != null && contents.isEmpty())
                ) {
                    item {
                        Label(
                            if (current == null) "新建片单，按自己的喜好整理影片。" else "在影片详情中点「加入片单」添加视频。",
                            15,
                            Dim,
                            modifier = Modifier.padding(vertical = 24.dp),
                            lines = 3,
                        )
                    }
                } else if (current != null) {
                    items(contents, key = { it.key }) { e ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { tools.playPlaylist(current.id, e) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Poster(e, modifier = Modifier.size(80.dp, 48.dp).clip(Round))
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Label(e.shortTitle(), 16, bold = true, lines = 2)
                                Label(
                                    if (e.completed) "已看完"
                                    else if (e.progress > 0) "看到 ${clock(e.progress)}"
                                    else if (e.duration > 0) clock(e.duration)
                                    else sizeText(e.size),
                                    13,
                                    Dim,
                                )
                            }
                            Tool(I.RemoveCircleOutline, "移出片单", Dim) {
                                tools.toggle(current, e.key)
                            }
                        }
                    }
                } else {
                    items(tools.playlists, key = { it.id }) { list ->
                        val selected = target?.key in list.keys
                        val count = remember(list, index) { list.items(index).size }
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    if (target == null) viewId = list.id
                                    else tools.toggle(list, target.key)
                                }
                                .padding(vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Label(list.name, 16, if (selected) Mint else Paper, true)
                                Label("$count 部影片", 13, Dim)
                            }
                            if (target == null) {
                                Tool(I.Edit, "重命名", Dim) {
                                    rename = list
                                    edit = true
                                }
                                Tool(I.DeleteOutline, "删除片单", Dim) { delete = list }
                                Icon(I.ChevronRight, null, tint = Dim)
                            } else {
                                Checkbox(
                                    checked = selected,
                                    onCheckedChange = { tools.toggle(list, target.key) },
                                )
                            }
                        }
                    }
                }
            }
            if (target != null)
                TextButton(onClick = ::dismiss, modifier = Modifier.align(Alignment.End)) {
                    Label("完成", 16, Mint)
                }
        }
    }
    if (edit) EditPlaylist(tools, rename) { edit = false }
    delete?.let { targetList ->
        Confirm("删除片单？", "将移除片单「${targetList.name}」。视频原文件、收藏和播放记录会保留。", "删除片单", { delete = null }) {
            tools.removeList(targetList.id)
        }
    }
}

@Composable
fun LibraryDialogs(m: PlayerModel) {
    val tools = m.tools
    val activity = requireNotNull(LocalActivity.current)
    Authenticate(tools)
    val pip = (activity as? MainActivity)?.inPip == true
    LaunchedEffect(pip, tools.unlocked) { if (pip && tools.unlocked) tools.lock() }
    if (tools.unlocked) {
        DisposableEffect(activity) {
            val secure = WindowManager.LayoutParams.FLAG_SECURE
            val wasSecure = (activity.window.attributes.flags and secure) != 0
            activity.window.addFlags(secure)
            onDispose { if (!wasSecure) activity.window.clearFlags(secure) }
        }
        if (tools.showPrivate) PrivateFolders(tools)
    }
    val target = tools.addingKey?.let { tools.publicIndex[it] }
    if (m.playing == null && (tools.managing || target != null)) Playlists(tools, target)
}
