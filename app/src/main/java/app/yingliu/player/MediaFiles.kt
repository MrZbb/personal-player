package app.yingliu.player

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun identifier(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }

internal fun directorySignature(files: List<Entry>) =
    identifier(
        files
            .sortedBy { it.path }
            .joinToString("\u0000") { "${it.path}\u0000${it.folder}|${it.size}|${it.modified}" }
    )

internal fun addScanRoot(old: Set<String>, source: String, path: String): Set<String> {
    val key = "$source:$path"
    fun covers(root: String, item: String) =
        item == root || item.startsWith(if (root.substringAfter(':').isEmpty()) root else "$root/")
    if (old.any { covers(it, key) }) return old
    return old.filterNot { covers(key, it) }.toSet() + key
}

private fun offlineDirectory(ctx: Context, item: Entry) =
    File(ctx.filesDir, "offline/${identifier(item.source)}/${identifier(item.path)}")

// Paths never come from a server filename. A renamed, complete file is the commit marker.
private fun offlineFile(ctx: Context, item: Entry) =
    File(offlineDirectory(ctx, item), "${item.modified}-${item.size}.video")

internal class VideoHandle(
    val fd: ParcelFileDescriptor,
    val length: Long = 0L,
    val offline: Boolean = false,
    private val metrics: RemoteVideo? = null,
    private val owner: Closeable = fd,
) : Closeable {
    fun bytesPerSecond(): Long = metrics?.bytesPerSecond() ?: 0L

    fun bufferedAheadBytes(): Long = metrics?.bufferedAheadBytes() ?: 0L

    fun readPosition(): Long = metrics?.readPosition() ?: 0L

    fun cancelPrefetch() {
        metrics?.cancelPrefetch()
    }

    override fun close() = owner.close()
}

internal fun openPlaybackVideo(
    context: Context,
    db: LibraryDb,
    source: Source,
    item: Entry,
    preset: BufferPreset = BufferPreset.SMOOTH,
    failed: () -> Unit,
): VideoHandle {
    val file = offlineFile(context, item)
    if (item.size > 0 && file.length() == item.size) {
        return VideoHandle(
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
            length = file.length(),
            offline = true,
        )
    }
    val remote = RemoteVideo.open(context, db, source, item, preset, failed)
    return VideoHandle(remote.fd, length = remote.length, offline = false, metrics = remote, owner = remote)
}

internal fun loadPlaybackSubtitles(
    context: Context,
    dir: File,
    db: LibraryDb,
    source: Source,
    item: Entry,
    encoding: SubtitleEncoding = SubtitleEncoding.AUTO,
    allowFolder: (String) -> Boolean,
): List<File> {
    if (item.size > 0 && offlineFile(context, item).length() == item.size) {
        val offlineSubs =
            offlineDirectory(context, item)
                .listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.lowercase() in subExt }
                .sortedBy { it.name }
        if (encoding == SubtitleEncoding.AUTO) return offlineSubs
        return offlineSubs.mapIndexedNotNull { i, src ->
            runCatching {
                val out = File(dir, "offline-$i.${src.extension.lowercase()}")
                out.writeBytes(decodeSubtitleBytes(src.readBytes(), encoding))
                out
            }.getOrNull()
        }
    }
    return loadSubtitles(dir, db, source, item, encoding, allowFolder)
}

internal class ChangedFile : IOException()

internal class NoSpace : IOException()

internal suspend fun copyDownload(
    part: File,
    size: Long,
    read: (ByteArray, Long, Int, Int) -> Int,
    canResume: Boolean = true,
    progress: suspend (Long) -> Unit,
) {
    require(size > 0)
    val scope = currentCoroutineContext()
    RandomAccessFile(part, "rw").use { dst ->
        // A provider without a modification time cannot identify a same-size replacement.
        if (!canResume || dst.length() > size) dst.setLength(0)
        var at = dst.length()
        if (part.usableSpace < size - at + 8L * 1024 * 1024) throw NoSpace()
        dst.seek(at)
        val buffer = ByteArray(512 * 1024)
        var lastUpdate = 0L
        while (at < size) {
            scope.ensureActive()
            val count = minOf(buffer.size.toLong(), size - at).toInt()
            val n = read(buffer, at, 0, count)
            if (n !in 1..count) throw IOException("Incomplete download")
            dst.write(buffer, 0, n)
            at += n
            val now = System.nanoTime()
            if (at == size || now - lastUpdate > 250_000_000) {
                progress(at)
                lastUpdate = now
            }
        }
        dst.fd.sync()
    }
}

data class DownloadState(
    val item: Entry,
    val bytes: Long = 0L,
    val ready: Boolean = false,
    val running: Boolean = false,
    val message: String = "已暂停",
)

// Keep the return to the caller's dispatcher inside the cancellation shield too.
// Otherwise a pause can discard the disk snapshot before the UI and job map are updated.
internal suspend fun finishDownload(
    error: String?,
    snapshot: () -> DownloadState,
    publish: (DownloadState) -> Unit,
) {
    withContext(NonCancellable) {
        val state = withContext(Dispatchers.IO) { snapshot() }
        publish(if (error == null) state else state.copy(message = error))
    }
}

class Downloads(private val m: PlayerModel) {
    private val app = m.getApplication<android.app.Application>()
    private val slots = Semaphore(2)
    private val jobs = mutableMapOf<String, Job>()
    private val removing = mutableSetOf<String>()
    private val removingSources = mutableSetOf<String>()
    val items = mutableStateMapOf<String, DownloadState>()
    var show by mutableStateOf(false)

    private fun snapshot(e: Entry): DownloadState {
        val file = offlineFile(app, e)
        val ready = e.size > 0 && file.length() == e.size
        val size = if (ready) e.size else File(offlineDirectory(app, e), "video.part").length()
        return DownloadState(e, size, ready, message = if (ready) "已下载" else "已暂停")
    }

    suspend fun restore() {
        items.putAll(
            withContext(Dispatchers.IO) { m.db.downloads().associate { it.key to snapshot(it) } }
        )
    }

    fun pause(e: Entry) {
        jobs[e.key]?.cancel()
    }

    fun enqueue(e: Entry) {
        if (
            e.key in removing ||
                e.source in removingSources ||
                jobs.containsKey(e.key) ||
                e.folder ||
                e.size <= 0 ||
                m.isPrivate(e)
        )
            return
        val source = m.sources.find { it.id == e.source } ?: return
        if (source.kind == SourceKind.EMBY) return
        val old = items[e.key]
        if (old != null && (!old.item.matchesRemote(e.size, e.modified) || old.ready)) {
            show = true
            return
        }
        items[e.key] = (old ?: DownloadState(e)).copy(running = true, message = "等待下载")
        jobs[e.key] =
            m.viewModelScope.launch {
                var error: String? = null
                try {
                    slots.withPermit {
                        if (m.isPrivate(e)) return@withPermit
                        withContext(Dispatchers.IO) {
                            val dir = offlineDirectory(app, e)
                            check(dir.isDirectory || dir.mkdirs())
                            m.db.registerDownload(e)
                            val part = File(dir, "video.part")
                            Share.connect(source, m.db.password(source)).use { share ->
                                fun checkVersion() {
                                    val current =
                                        share.list(parent(e.path)).find { it.path == e.path }
                                    if (
                                        current == null ||
                                            !current.matchesRemote(e.size, e.modified)
                                    )
                                        throw ChangedFile()
                                }
                                checkVersion()
                                share.open(e.path).use { input ->
                                    if (input.length != e.size) throw ChangedFile()
                                    copyDownload(
                                        part,
                                        e.size,
                                        input::read,
                                        canResume = e.modified > 0,
                                    ) { bytes ->
                                        withContext(Dispatchers.Main) {
                                            if (m.isPrivate(e)) throw CancellationException()
                                            items[e.key] =
                                                DownloadState(
                                                    e,
                                                    bytes,
                                                    running = true,
                                                    message = "下载中",
                                                )
                                        }
                                    }
                                }
                                checkVersion()
                            }
                            ensureActive()
                            // A missing subtitle must not make a complete video unplayable.
                            runCatching { loadSubtitles(dir, m.db, source, e) { !m.tools.isPrivate(source, it) } }
                            ensureActive()
                            check(part.renameTo(offlineFile(app, e)))
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    error =
                        when (ex) {
                            is NoSpace -> "存储空间不足"
                            is ChangedFile -> "文件已变化，请移除任务并刷新目录"
                            else -> "下载中断，点继续重试"
                        }
                } finally {
                    finishDownload(error, { snapshot(e) }) { state ->
                        items[e.key] = state
                        jobs.remove(e.key)
                    }
                }
            }
    }

    fun remove(e: Entry) {
        if (e.source in removingSources || !removing.add(e.key)) return
        m.viewModelScope.launch {
            try {
                jobs[e.key]?.cancelAndJoin()
                val removed =
                    withContext(Dispatchers.IO) {
                        val dir = offlineDirectory(app, e)
                        if (dir.exists() && !dir.deleteRecursively()) return@withContext false
                        m.db.forgetDownload(e)
                        true
                    }
                if (removed) {
                    items.remove(e.key)
                    m.reload()
                } else m.notice = "移除离线文件失败，请重试"
            } finally {
                removing.remove(e.key)
            }
        }
    }

    suspend fun removeSource(source: Source) {
        removingSources.add(source.id)
        val keys = items.values.filter { it.item.source == source.id }.map { it.item.key }
        keys.forEach { jobs[it]?.cancelAndJoin() }
        keys.forEach { items.remove(it) }
        withContext(Dispatchers.IO) {
            File(app.filesDir, "offline/${identifier(source.id)}").deleteRecursively()
        }
    }
}
