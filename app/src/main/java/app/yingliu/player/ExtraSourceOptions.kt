package app.yingliu.player

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
fun ExtraSourceOptions(m: PlayerModel) {
    var selected by rememberSaveable { mutableStateOf<SourceKind?>(null) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (kind in
            listOf(
                SourceKind.EMBY,
                SourceKind.DAV,
                SourceKind.LOCAL,
                SourceKind.FTP,
                SourceKind.NFS,
            )) {
            Row(
                Modifier.clip(Round)
                    .background(Panel)
                    .clickable(enabled = !m.connecting) {
                        m.formError = null
                        m.editing = null
                        selected = kind
                    }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (kind == SourceKind.LOCAL || kind == SourceKind.DAV || kind == SourceKind.EMBY) {
                    Icon(
                        if (kind == SourceKind.LOCAL) I.Usb
                        else if (kind == SourceKind.EMBY) I.VideoLibrary else I.Cloud,
                        null,
                        Modifier.size(18.dp),
                        tint = Mint,
                    )
                }
                Label(kind.label, 15, Paper, true)
            }
        }
    }
    selected?.let { kind ->
        ExtraSourceDialog(m, kind) {
            if (m.connecting) m.dismissForm()
            m.formError = null
            selected = null
        }
    }
}

@Composable
private fun ExtraSourceDialog(m: PlayerModel, kind: SourceKind, close: () -> Unit) {
    val focus = LocalFocusManager.current
    var name by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf("") }
    var user by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<Source?>(null) }
    val local = kind == SourceKind.LOCAL
    val emby = kind == SourceKind.EMBY
    val picker =
        rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
            if (uri != null) {
                val folder =
                    runCatching {
                            DocumentsContract.getTreeDocumentId(uri)
                                .substringAfterLast('/')
                                .substringAfterLast(':')
                        }
                        .getOrNull()
                        .orEmpty()
                val source =
                    Source(
                        name = name.trim().ifBlank { folder.ifBlank { "本地视频" } },
                        host = uri.toString(),
                        port = 0,
                        share = "",
                        kind = SourceKind.LOCAL,
                    )
                m.formError = null
                m.connectExtra(source, "")
            }
        }

    @Composable
    fun field(title: String, text: String, type: KeyboardType, change: (String) -> Unit) {
        OutlinedTextField(
            value = text,
            onValueChange = {
                m.formError = null
                change(it)
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = Round,
            label = { Text(title) },
            readOnly = m.connecting,
            keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
            visualTransformation =
                if (type == KeyboardType.Password) PasswordVisualTransformation()
                else VisualTransformation.None,
        )
    }

    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier.imePadding()
                .padding(16.dp)
                .widthIn(max = 540.dp)
                .fillMaxWidth()
                .clip(Round)
                .background(Rail)
                .padding(horizontal = 22.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("添加 ${kind.label}", 21, bold = true, modifier = Modifier.weight(1f))
                Tool(I.Close, "取消", Dim, edge = 40, click = close)
            }
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Label(
                    when (kind) {
                        SourceKind.LOCAL -> "从系统文件选择器中选择本机或 U 盘的文件夹。映流只保存该目录的读取权限。"
                        SourceKind.EMBY ->
                            "如 http://192.168.1.20:8096。登录后选择媒体库，原画播放，进度和收藏会与此账号同步。私密目录需在新来源中单独设置。"
                        SourceKind.DAV ->
                            "如 https://nas.example.com/dav/电影，支持基本认证。服务器需支持 HTTP Range。"
                        SourceKind.FTP -> "如 ftp://192.168.1.20/电影。使用局域网被动模式，服务器需支持 UTF-8 和断点读取。"
                        else ->
                            "如 nfs://192.168.1.20/volume1/电影。请输入完整导出路径。支持局域网 NFSv3、TCP、匿名读取和非特权端口。"
                    },
                    15,
                    Dim,
                    lines = 5,
                )
                if (!local) {
                    field(if (emby) "Emby 服务器地址" else "服务器地址和目录", address, KeyboardType.Uri) {
                        address = it
                    }
                    if (kind != SourceKind.NFS) {
                        field(if (emby) "用户名" else "用户名（可留空）", user, KeyboardType.Text) {
                            user = it
                        }
                        field("密码", password, KeyboardType.Password) { password = it }
                    }
                }
                field("显示名称（可选）", name, KeyboardType.Text) { name = it }
            }
            m.formError?.let { Label(it, 14, Heart, lines = 3) }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (m.connecting) Busy(Modifier.padding(end = 12.dp))
                Primary(
                    if (m.connecting) "正在连接" else if (local) "选择文件夹" else "连接并保存",
                    if (local) I.FolderOpen else I.Link,
                    !m.connecting,
                ) {
                    focus.clearFocus()
                    m.formError = null
                    if (local) {
                        runCatching { picker.launch(null) }
                            .onFailure { m.formError = "此设备无法打开系统文件选择器" }
                    } else {
                        try {
                            val target = networkSource(kind, address, name, user)
                            require(user.isNotBlank() || password.isEmpty()) { "填写密码时请提供用户名" }
                            require(kind != SourceKind.FTP || password.none { it.isISOControl() }) {
                                "FTP 密码不能包含控制字符"
                            }
                            if (target.domain == "https") m.connectExtra(target, password)
                            else pending = target
                        } catch (e: IllegalArgumentException) {
                            m.formError = e.message
                        }
                    }
                }
            }
        }
    }
    pending?.let { target ->
        Confirm(
            "确认使用未加密连接？",
            "${target.endpoint()} 将以明文传输文件" +
                (if (target.user.isNotEmpty()) "和登录信息" else "") +
                "。请仅在受信任的局域网中使用。",
            "确认连接",
            { pending = null },
        ) {
            m.connectExtra(target, password)
        }
    }
}
