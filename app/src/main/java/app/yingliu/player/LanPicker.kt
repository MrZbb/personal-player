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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/** The Files page and the add dialog share one foreground search. */
@Composable
fun DiscoverServers(m: PlayerModel) {
    val owner = LocalLifecycleOwner.current
    val app = LocalContext.current.applicationContext
    LaunchedEffect(owner, m.discoveryRequest) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            discoverSmb(app) { m.lan = it }
        }
    }
}

@Composable
private fun LanHeader(m: PlayerModel, sidebar: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().padding(start = if (sidebar) 9.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(
            "局域网设备",
            if (sidebar) 15 else 16,
            if (sidebar) Dim else Mint,
            true,
            Modifier.weight(1f),
        )
        if (m.lan.searching) {
            CircularProgressIndicator(Modifier.size(16.dp), color = Mint, strokeWidth = 2.dp)
            if (!sidebar && m.lan.devices.isNotEmpty())
                Label("正在扫描", 14, Dim, modifier = Modifier.padding(start = 8.dp))
        }
        Tool(I.Refresh, "重新扫描局域网", Mint, edge = 42, glyph = 22) { m.refreshDevices() }
    }
}

@Composable
private fun DeviceRow(device: LanDevice, sidebar: Boolean, choose: (LanDevice) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(Round)
            .background(if (sidebar) Rail else Panel)
            .clickable { choose(device) }
            .padding(if (sidebar) 10.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (sidebar) 9.dp else 13.dp),
    ) {
        if (sidebar) Icon(I.Lan, null, Modifier.size(22.dp), tint = Mint)
        else
            Box(Modifier.size(42.dp).background(Selected, CircleShape), Alignment.Center) {
                Icon(I.Dns, null, tint = Mint)
            }
        Column(Modifier.weight(1f)) {
            Label(device.name, if (sidebar) 15 else 17, bold = true)
            Label(device.address, if (sidebar) 12 else 14, Dim, lines = 2)
        }
        if (!sidebar) Icon(I.ChevronRight, "使用此服务器", tint = Dim)
    }
}

@Composable
fun LanSidebar(m: PlayerModel, close: () -> Unit) {
    val state = m.lan
    val newDevices =
        state.devices.filterNot { device -> m.sources.any { it.endpoint() == device.address } }
    LanHeader(m, sidebar = true)
    if (newDevices.isEmpty()) {
        Label(
            state.error ?: if (state.searching) "正在查找 SMB 服务器…" else "未发现新设备，点 + 添加",
            13,
            Dim,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            lines = 3,
        )
    } else
        newDevices.forEach { device ->
            key(device.address) {
                DeviceRow(device, sidebar = true) {
                    close()
                    m.showForm(device = it)
                }
            }
        }
}

@Composable
fun ColumnScope.LanPicker(m: PlayerModel, manual: () -> Unit, choose: (LanDevice) -> Unit) {
    val state = m.lan
    ExtraSourceOptions(m)
    LanHeader(m)
    Column(
        Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.devices.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().clip(Round).background(Panel).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    if (state.searching) I.WifiFind else I.Lan,
                    null,
                    Modifier.size(32.dp),
                    tint = Mint,
                )
                Spacer(Modifier.height(9.dp))
                Label(
                    state.error ?: if (state.searching) "正在查找 SMB 服务器…" else "暂未发现 SMB 服务器",
                    17,
                    bold = true,
                    lines = 2,
                )
                Spacer(Modifier.height(5.dp))
                Label(
                    if (state.searching) "请让平板和 NAS 或电脑连接同一局域网。"
                    else "检查设备是否在同一局域网。未开启 Bonjour 的 SMB 服务器可手动添加。",
                    14,
                    Dim,
                    lines = 5,
                )
            }
        } else {
            state.devices.forEach { device ->
                key(device.address) { DeviceRow(device, sidebar = false, choose) }
            }
            Label("选择你信任的设备，登录后即可选择共享文件夹。", 14, Dim, lines = 2)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Primary("手动输入地址", I.Edit, onClick = manual)
    }
}

@Composable
fun AddFirstServer(m: PlayerModel) {
    Box(Modifier.fillMaxSize().padding(Gap), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 570.dp).fillMaxWidth().background(Rail, Round).padding(22.dp)
        ) {
            Label("添加视频来源", 22, bold = true)
            LanPicker(m, manual = { m.showForm(manual = true) }) { m.showForm(device = it) }
        }
    }
}
