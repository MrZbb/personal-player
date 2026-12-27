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

internal fun nextUpdate(source: Source, files: List<Entry>, current: String): Update? {
    val installed = versionNumber(current) ?: return null
    if (source.kind != SourceKind.DAV) return null
    return files
        .asSequence()
        .filter {
            !it.folder &&
                !it.hidden &&
                it.source == source.id &&
                parent(it.path) == source.root &&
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
    val sources
        get() = m.sources.filter { it.kind == SourceKind.DAV && !m.tools.isPrivate(it, it.root) }

    val source
        get() =
            sources.let { list ->
                list.find { it.id == sourceId } ?: list.singleOrNull()?.takeIf { sourceId == null }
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

    fun select(s: Source?) {
        if (s?.id == sourceId) return
        cancel()
        sourceId = s?.id
        automatic = false
        candidate = null
        ready = false
        status = ""
        prefs.edit {
            putString("updateSource", sourceId)
            putBoolean("checkForUpdate", false)
            remove("updateCheckedAt")
        }
    }

    fun reconcile() {
        if (m.initialized && sourceId != null && source == null) select(null)
    }

    fun enable(value: Boolean) {
        val s = source ?: return
        select(s)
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

    private fun perform(message: String, action: suspend () -> Unit) {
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
                            else -> "操作失败，请检查 WebDAV 连接、安装包及存储空间后重试"
                        }
                } finally {
                    if (isActive) busy = false
                }
            }
    }

    fun check(manual: Boolean = true) {
        val s = source ?: return
        if (busy) return
        select(s)
        prefs.edit { putLong("updateCheckedAt", System.currentTimeMillis()) }
        candidate = null
        ready = false
        perform("正在检查版本…") {
            val update =
                withContext(Dispatchers.IO) {
                    Share.connect(s, m.db.password(s)).use {
                        nextUpdate(s, it.list(s.root), BuildConfig.VERSION_NAME)
                    }
                }
            if (source != s || update != null && m.isPrivate(update.file)) {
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
        val s = source ?: return
        val update = candidate ?: return
        val entry = update.file
        if (s.id != entry.source || m.isPrivate(entry)) return
        perform("正在下载…") {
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
            if (s == source && !m.isPrivate(entry)) {
                ready = true
                status = "映流 ${update.name} 已通过签名和版本校验"
            } else status = "来源已变化，请重新检查"
        }
    }

    fun install(activity: MainActivity) {
        val update = candidate ?: return
        if (!ready || source?.id != update.file.source || m.isPrivate(update.file)) return
        perform("正在验证安装包…") {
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
internal fun UpdateDialog(m: PlayerModel) {
    val u = m.updates
    val sources = u.sources
    LaunchedEffect(m.initialized, sources) { u.reconcile() }
    if (!u.dialog || m.playing != null || m.addDialog || !m.initialized) return
    val activity = LocalActivity.current as MainActivity
    val source = u.source
    AlertDialog(
        onDismissRequest = { u.dialog = false },
        title = { Label("版本更新 · ${BuildConfig.VERSION_NAME}", 21, bold = true) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label("从所选 WebDAV 的起始目录检查映流安装包。只读取该层目录，下载和安装都由你确认。", 14, Dim, lines = 4)
                if (sources.isEmpty()) Label("请先添加一个非私密的 WebDAV 来源。", 15, lines = 2)
                sources.forEach { s ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !u.busy) { u.select(s) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(s == source, onClick = { u.select(s) }, enabled = !u.busy)
                        Column(Modifier.weight(1f)) {
                            Label(s.name, 16)
                            Label(s.endpoint() + s.networkPath(s.root), 13, Dim, lines = 2)
                        }
                    }
                }
                if (source != null) {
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
                sources.isEmpty() ->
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
                    TextButton(onClick = { u.check() }, enabled = source != null) {
                        Label("立即检查", 16, if (source == null) Dim else Mint)
                    }
            }
        },
        dismissButton = { TextButton(onClick = { u.dialog = false }) { Label("关闭", 16) } },
    )
}
