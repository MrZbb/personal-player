package app.yingliu.player

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*

private val releaseVersion =
    Regex("""(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,3})""")

private fun versionNumber(name: String): Long? =
    releaseVersion.matchEntire(name)?.groupValues?.drop(1)?.fold(0L) { n, part ->
        n * 10000L + part.toLong()
    }

internal data class Update(val file: Entry, val name: String, val number: Long)

internal data class UpdateTarget(val source: Source, val path: String)

internal fun Source.supportsUpdateDirectory(directory: String): Boolean =
    (kind == SourceKind.DAV || kind == SourceKind.SMB) &&
        allows(directory) &&
        !isServerRoot(directory)

internal fun Source.updateLocation(directory: String): String =
    if (kind == SourceKind.SMB) "smb://${endpoint()}${networkPath(directory)}"
    else endpoint() + networkPath(directory)

internal fun nextUpdate(
    source: Source,
    files: List<Entry>,
    current: String,
    directory: String = source.root,
): Update? {
    val installed = versionNumber(current) ?: return null
    if (!source.supportsUpdateDirectory(directory)) return null
    return files
        .asSequence()
        .filter {
            !it.folder &&
                !it.hidden &&
                it.source == source.id &&
                parent(it.path) == directory &&
                it.size in 1L..200L * 1024 * 1024 &&
                it.name.startsWith("yingliu-") &&
                it.name.endsWith("-arm64.apk")
        }
        .mapNotNull { entry ->
            val name = entry.name.removePrefix("yingliu-").removeSuffix("-arm64.apk")
            val number = versionNumber(name) ?: return@mapNotNull null
            if (number > installed) Update(entry, name, number) else null
        }
        .maxByOrNull { it.number }
}

internal data class PackageIdentity(
    val id: String,
    val version: String,
    val code: Long,
    val signers: Set<String>,
)

internal fun acceptsUpdate(
    current: PackageIdentity,
    apk: PackageIdentity,
    expected: String,
): Boolean =
    apk.id == current.id &&
        apk.code > current.code &&
        apk.version == expected &&
        (versionNumber(expected) ?: -1L) > (versionNumber(current.version) ?: Long.MAX_VALUE) &&
        current.signers.isNotEmpty() &&
        apk.signers == current.signers

private fun PackageInfo.identity() =
    PackageIdentity(
        packageName,
        versionName.orEmpty(),
        longVersionCode,
        signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty(),
    )

@Suppress("DEPRECATION")
private fun validate(ctx: Context, apk: File, update: Update) {
    val pm = ctx.packageManager
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val installed = pm.getPackageInfo(ctx.packageName, flags).identity()
    val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags)?.identity()
    if (
        apk.length() != update.file.size ||
            candidate == null ||
            !acceptsUpdate(installed, candidate, update.name)
    ) {
        throw SourceProblem("安装包的包名、版本或签名不匹配，已拒绝安装")
    }
}

internal class AppUpdates(private val m: PlayerModel, private val prefs: SharedPreferences) {
    private val ctx
        get() = m.getApplication<android.app.Application>()

    private var sourceId by mutableStateOf(prefs.getString("updateSource", null))
    private var targetPath by mutableStateOf(prefs.getString("updatePath", null))

    val sources
        get() =
            m.sources.filter {
                it.supportsUpdateDirectory(it.root) && !m.tools.isPrivate(it, it.root)
            }

    val target: UpdateTarget?
        get() {
            val id = sourceId
            if (id != null) {
                val found = m.sources.find { it.id == id } ?: return null
                val dir = targetPath ?: found.root
                if (!found.supportsUpdateDirectory(dir) || m.tools.isPrivate(found, dir))
                    return null
                return UpdateTarget(found, dir)
            }
            val single = sources.singleOrNull() ?: return null
            return UpdateTarget(single, single.root)
        }

    var automatic by mutableStateOf(prefs.getBoolean("checkForUpdate", false))
        private set

    var dialog by mutableStateOf(false)
    var status by mutableStateOf("")
        private set

    var candidate by mutableStateOf<Update?>(null)
        private set

    var ready by mutableStateOf(false)
        private set

    var busy by mutableStateOf(false)
        private set

    private var job: Job? = null

    // Only delete completed downloads from previous versions and abandoned temporary files.
    suspend fun cleanCache() =
        withContext(Dispatchers.IO) {
            val installed = versionNumber(BuildConfig.VERSION_NAME) ?: return@withContext
            File(ctx.cacheDir, "updates").listFiles()?.forEach { file ->
                if (
                    file.name.startsWith("yingliu-") ||
                        (versionNumber(file.nameWithoutExtension) ?: Long.MAX_VALUE) <= installed
                )
                    file.delete()
            }
        }

    fun select(s: Source?, path: String? = s?.root) {
        val nextId = s?.id
        val nextPath = if (s == null) null else path ?: s.root
        if (s != null && (!s.supportsUpdateDirectory(nextPath!!) || m.tools.isPrivate(s, nextPath)))
            return
        if (nextId == sourceId && nextPath == (targetPath ?: s?.root)) return
        cancel()
        sourceId = nextId
        targetPath = nextPath
        automatic = false
        candidate = null
        ready = false
        status = ""
        prefs.edit {
            putString("updateSource", sourceId)
            putString("updatePath", targetPath)
            putBoolean("checkForUpdate", false)
            remove("updateCheckedAt")
        }
    }

    fun reconcile() {
        if (m.initialized && sourceId != null && target == null) select(null)
    }

    fun enable(value: Boolean) {
        val current = target ?: return
        select(current.source, current.path)
        automatic = value
        prefs.edit { putBoolean("checkForUpdate", value) }
        if (value) checkIfDue()
    }

    fun checkIfDue() {
        if (!automatic || busy || m.playing != null || m.gate.locked || sourceId == null) return
        val age = System.currentTimeMillis() - prefs.getLong("updateCheckedAt", 0)
        if (age !in 0L until 86400000L) check(manual = false)
    }

    fun cancel() {
        job?.cancel()
        job = null
        if (busy) status = "已取消"
        busy = false
    }

    private fun perform(message: String, kind: SourceKind? = null, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = message
        job =
            m.viewModelScope.launch {
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    status =
                        when (e) {
                            is SourceProblem -> e.hint
                            is NoSpace -> "可用空间不足，请清理后重试"
                            is android.content.ActivityNotFoundException,
                            is SecurityException -> "系统禁止安装或缺少安装器，请用文件管理器手动更新"
                            else ->
                                if (kind == SourceKind.SMB) errorText(e)
                                else "操作失败，请检查网络连接、安装包及存储空间后重试"
                        }
                } finally {
                    if (isActive) busy = false
                }
            }
    }

    fun check(manual: Boolean = true) {
        val current = target ?: return
        if (busy) return
        select(current.source, current.path)
        prefs.edit { putLong("updateCheckedAt", System.currentTimeMillis()) }
        candidate = null
        ready = false
        perform("正在检查版本…", current.source.kind) {
            val update =
                withContext(Dispatchers.IO) {
                    Share.connect(current.source, m.db.password(current.source)).use {
                        nextUpdate(
                            current.source,
                            it.list(current.path),
                            BuildConfig.VERSION_NAME,
                            current.path,
                        )
                    }
                }
            if (target != current || update != null && m.isPrivate(update.file)) {
                status = "来源已变化，请重新检查"
                return@perform
            }
            candidate = update
            status =
                if (update == null) "此目录中没有更高版本"
                else "发现新版 ${update.name} · ${sizeText(update.file.size)}"
            if (!manual && update != null && automatic) dialog = true
        }
    }

    private fun archive(update: Update) = File(ctx.cacheDir, "updates/${update.name}.apk")

    fun download() {
        val current = target ?: return
        val s = current.source
        val update = candidate ?: return
        val entry = update.file
        if (s.id != entry.source || parent(entry.path) != current.path || m.isPrivate(entry)) return
        perform("正在下载…", s.kind) {
            withContext(Dispatchers.IO) {
                val apk = archive(update)
                val dir = checkNotNull(apk.parentFile)
                dir.mkdirs()
                dir.listFiles()?.forEach { it.delete() }
                val part = File.createTempFile("yingliu-", ".apk", dir)
                try {
                    Share.connect(s, m.db.password(s)).use { share ->
                        share.open(entry.path).use { file ->
                            if (file.length != entry.size) throw SourceProblem("安装包大小已变化，请重新检查")
                            copyDownload(part, entry.size, file::read, canResume = false) { done ->
                                withContext(Dispatchers.Main) {
                                    status =
                                        if (done == entry.size) "正在校验版本和签名…"
                                        else "正在下载 ${done*100/entry.size}%"
                                }
                            }
                        }
                    }
                    validate(ctx, part, update)
                    ensureActive()
                    if (!part.renameTo(apk)) throw SourceProblem("无法保存安装包，请检查存储空间")
                } finally {
                    part.delete()
                }
            }
            if (target == current && !m.isPrivate(entry)) {
                ready = true
                status = "映流 ${update.name} 已通过签名和版本校验"
            } else status = "来源已变化，请重新检查"
        }
    }

    fun install(activity: MainActivity) {
        val current = target ?: return
        val update = candidate ?: return
        if (
            !ready ||
                current.source.id != update.file.source ||
                parent(update.file.path) != current.path ||
                m.isPrivate(update.file)
        )
            return
        perform("正在验证安装包…", current.source.kind) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                status = "请允许映流安装应用，返回后再次点「安装更新」"
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${activity.packageName}".toUri(),
                    )
                )
                return@perform
            }
            val apk = archive(update)
            ready = false
            withContext(Dispatchers.IO) { validate(ctx, apk, update) }
            ready = true
            status = "请在系统安装器中确认更新"
            if (
                !dialog ||
                    m.gate.locked ||
                    !activity.lifecycle.currentState.isAtLeast(
                        androidx.lifecycle.Lifecycle.State.RESUMED
                    )
            )
                return@perform
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        }
    }
}

@Composable
internal fun UpdateFolderButton(
    m: PlayerModel,
    source: Source,
    path: String,
    onClose: () -> Unit = {},
) {
    if (!source.supportsUpdateDirectory(path) || m.tools.isPrivate(source, path)) return
    val selected = m.updates.target == UpdateTarget(source, path)
    TextButton(
        onClick = {
            onClose()
            if (!selected) m.updates.select(source, path)
            m.updates.dialog = true
        }
    ) {
        Icon(I.SystemUpdate, null, tint = Mint)
        Label(if (selected) " 检查版本更新" else " 设为版本更新目录", 15, Mint)
    }
}

@Composable
internal fun UpdateDialog(m: PlayerModel) {
    val u = m.updates
    val sources = u.sources
    val target = u.target
    LaunchedEffect(m.initialized, sources, target) { u.reconcile() }
    if (!u.dialog || m.playing != null || m.addDialog || !m.initialized) return
    val activity = LocalActivity.current as MainActivity
    val options = buildList {
        if (target != null && target.path != target.source.root) add(target)
        sources.forEach { add(UpdateTarget(it, it.root)) }
    }
    val hasServerWideSmb = m.sources.any { it.kind == SourceKind.SMB && it.share.isEmpty() }
    AlertDialog(
        onDismissRequest = { u.dialog = false },
        title = { Label("版本更新 · ${BuildConfig.VERSION_NAME}", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label("从所选 SMB 或 WebDAV 目录检查映流安装包。只读取该层目录，下载和安装都由你确认。", 14, Dim, lines = 4)
                if (options.isEmpty()) {
                    Label(
                        if (hasServerWideSmb)
                            "已有 SMB 服务器连接，请先在「文件」中进入存放安装包的共享文件夹，点右上角「⋮ → 设为版本更新目录」；或添加带共享路径的 SMB / WebDAV 来源。"
                        else "请先添加一个非私密的 SMB 或 WebDAV 来源。",
                        15,
                        lines = 5,
                    )
                }
                options.forEach { option ->
                    val s = option.source
                    val title =
                        if (option.path != s.root) "${s.name} · ${option.path.substringAfterLast('/')}"
                        else s.name
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !u.busy) {
                            u.select(s, option.path)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            option == target,
                            onClick = { u.select(s, option.path) },
                            enabled = !u.busy,
                        )
                        Column(Modifier.weight(1f)) {
                            Label(title, 16)
                            Label(s.updateLocation(option.path), 13, Dim, lines = 2)
                        }
                    }
                }
                if (options.isNotEmpty() && hasServerWideSmb) {
                    Label("也可在「文件」中进入任意 SMB 或 WebDAV 文件夹，点右上角「⋮ → 设为版本更新目录」。", 13, Dim, lines = 3)
                }
                if (target != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Label("前台每天自动检查", 16, modifier = Modifier.weight(1f))
                        Switch(u.automatic, u::enable, enabled = !u.busy)
                    }
                    if (u.status.isNotBlank()) Label(u.status, 15, Mint, lines = 4)
                    if (!u.busy && u.candidate != null)
                        TextButton(onClick = { u.check() }) { Label("重新检查", 14, Dim) }
                }
            }
        },
        confirmButton = {
            when {
                options.isEmpty() && hasServerWideSmb ->
                    TextButton(
                        onClick = {
                            u.dialog = false
                            m.nav(Page.Files)
                        }
                    ) {
                        Label("去文件页选择", 16, Mint)
                    }
                options.isEmpty() ->
                    TextButton(
                        onClick = {
                            u.dialog = false
                            m.showForm()
                        }
                    ) {
                        Label("添加来源", 16, Mint)
                    }
                u.busy -> TextButton(onClick = u::cancel) { Label("取消操作", 16, Heart) }
                u.ready -> TextButton(onClick = { u.install(activity) }) { Label("安装更新", 16, Mint) }
                u.candidate != null -> TextButton(onClick = u::download) { Label("下载更新", 16, Mint) }
                else ->
                    TextButton(onClick = { u.check() }, enabled = target != null) {
                        Label("立即检查", 16, if (target == null) Dim else Mint)
                    }
            }
        },
        dismissButton = { TextButton(onClick = { u.dialog = false }) { Label("关闭", 16) } },
    )
}
