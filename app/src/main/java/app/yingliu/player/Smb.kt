package app.yingliu.player

import android.content.ContentResolver
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private class UnexpectedGuest : IOException()

internal class ShareListUnavailable(cause: Throwable? = null) : IOException(cause)

private class VideoChanged : IOException()

private class DeleteUnconfirmed : IOException()

internal fun deleteErrorText(error: Throwable): String {
    if (error is VideoChanged) return "视频已变更，未删除。请刷新目录后重新确认"
    val smb =
        generateSequence(error) { it.cause }
            .take(8)
            .filterIsInstance<SMBApiException>()
            .firstOrNull()
    return when (smb?.status) {
        NtStatus.STATUS_LOGON_FAILURE -> errorText(error)
        NtStatus.STATUS_ACCESS_DENIED,
        NtStatus.STATUS_CANNOT_DELETE -> "没有删除权限，请检查账号权限或共享是否只读"
        NtStatus.STATUS_SHARING_VIOLATION,
        NtStatus.STATUS_DELETE_PENDING -> "视频正在使用或等待删除，请稍后刷新目录"
        NtStatus.STATUS_FILE_IS_A_DIRECTORY,
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        NtStatus.STATUS_FILE_DELETED,
        NtStatus.STATUS_NO_SUCH_FILE -> "原视频已移动或不存在，请刷新目录"
        else ->
            if (error is UnexpectedGuest || error is KeyUnavailable) errorText(error)
            else "无法确认删除结果，请检查网络并刷新目录"
    }
}

fun errorText(error: Throwable): String {
    if (error is ShareListUnavailable) return "已登录，但无法获取共享列表。请在高级设置中填写共享名称"
    if (error is UnexpectedGuest) return "服务器仅允许访客访问，请核对账号或留空使用访客模式"
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    causes.filterIsInstance<SourceProblem>().firstOrNull()?.let {
        return it.hint
    }
    if (causes.any { it is UnknownHostException }) return "找不到主机，请核对 IP 地址或主机名"
    if (causes.any { it is KeyUnavailable }) return "已保存的密码无法读取，请编辑连接并重新输入密码"
    return when (causes.filterIsInstance<SMBApiException>().firstOrNull()?.status) {
        NtStatus.STATUS_LOGON_FAILURE -> "登录失败，请检查用户名和密码"
        NtStatus.STATUS_ACCESS_DENIED -> "没有读取权限，请检查共享权限和登录账号"
        NtStatus.STATUS_BAD_NETWORK_NAME -> "找不到该共享，请核对共享名称"
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND -> "文件或文件夹已移动，请刷新目录"
        else -> "无法读取共享，请检查网络、地址、端口和 SMB 2/3 设置"
    }
}

/** All backends provide positional, bounded reads with 64-bit offsets. */
abstract class ShareFile(val length: Long) : Closeable {
    init {
        require(length >= 0)
    }

    fun read(buffer: ByteArray, at: Long, offset: Int, size: Int): Int {
        require(at >= 0 && offset >= 0 && size >= 0 && offset <= buffer.size - size)
        if (at >= length || size == 0) return 0
        val want = minOf(length - at, size.toLong()).toInt()
        val read = readAt(buffer, at, offset, want)
        if (read !in 1..want) throw IOException("Unexpected file length")
        return read
    }

    protected abstract fun readAt(buffer: ByteArray, at: Long, offset: Int, size: Int): Int

    override fun close() = Unit
}

internal class SourceProblem(val hint: String, cause: Throwable? = null) : IOException(hint, cause)

abstract class Share(private val location: Source) : Closeable {
    companion object {
        private lateinit var resolver: ContentResolver

        fun initialize(context: Context) {
            resolver = context.applicationContext.contentResolver
        }

        fun persistAccess(source: Source) {
            if (source.kind == SourceKind.LOCAL) LocalShare.access(resolver, source, true)
        }

        fun releaseAccess(source: Source) {
            if (source.kind == SourceKind.LOCAL)
                runCatching { LocalShare.access(resolver, source, false) }
        }

        fun connect(source: Source, password: CharArray): Share =
            try {
                source.reading {
                    when (source.kind) {
                        SourceKind.SMB -> SmbShare.connect(source, password)
                        SourceKind.DAV -> DavShare(source, password)
                        SourceKind.EMBY -> EmbyShare(source, password)
                        SourceKind.FTP -> FtpShare(source, password)
                        SourceKind.NFS -> NfsShare(source)
                        SourceKind.LOCAL -> LocalShare(resolver, source)
                    }
                }
            } finally {
                password.fill('\u0000')
            }
    }

    fun list(path: String): List<Entry> {
        require(location.allows(path))
        return location.reading { listFiles(path) }
    }

    fun open(path: String): ShareFile {
        require(path.isNotEmpty() && location.allows(path))
        return location.reading { openFile(path) }
    }

    protected abstract fun listFiles(path: String): List<Entry>

    protected abstract fun openFile(path: String): ShareFile

    open fun deleteVideo(video: Entry) {
        throw SourceProblem("此来源仅支持读取")
    }

    fun small(item: Entry, maxBytes: Int): ByteArray {
        require(item.source == location.id && !item.folder)
        require(item.size in 0L..maxBytes.toLong())
        open(item.path).use { file ->
            require(file.length in 1L..maxBytes.toLong())
            val bytes = ByteArray(file.length.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val n = file.read(bytes, offset.toLong(), offset, bytes.size - offset)
                if (n <= 0) throw IOException("Short read")
                offset += n
            }
            return bytes
        }
    }

    override fun close() = Unit
}

private inline fun <T> Source.reading(read: () -> T): T =
    try {
        read()
    } catch (e: Exception) {
        if (
            kind == SourceKind.SMB ||
                e is SourceProblem ||
                e is UnknownHostException ||
                e is java.util.concurrent.CancellationException
        )
            throw e
        val hint =
            when {
                e is javax.net.ssl.SSLException -> "证书验证失败，请检查服务器证书和地址"
                kind == SourceKind.LOCAL -> "无法读取目录，请确认存储设备已连接并重新授权"
                kind == SourceKind.NFS -> "无法读取 NFS，请核对导出路径、NFSv3 和客户端端口权限"
                else -> "无法读取 ${kind.label}，请检查网络、服务器地址和读取权限"
            }
        throw SourceProblem(hint, e)
    }

private class SmbShare(
    private val source: Source,
    private val client: SMBClient,
    private val session: Session,
) : Share(source) {
    companion object {
        fun connect(source: Source, password: CharArray): Share {
            val client =
                SMBClient(
                    SmbConfig.builder()
                        .withReadBufferSize(1024 * 1024)
                        .withTimeout(12, TimeUnit.SECONDS)
                        .withSoTimeout(30, TimeUnit.SECONDS)
                        .build()
                )
            try {
                val connection = client.connect(source.host, source.port)
                val auth =
                    if (source.user.isEmpty()) AuthenticationContext.guest()
                    else AuthenticationContext(source.user, password, source.domain)
                val session = connection.authenticate(auth)
                if (source.user.isNotBlank() && (session.isGuest || session.isAnonymous))
                    throw UnexpectedGuest()
                return SmbShare(source, client, session)
            } catch (e: Throwable) {
                client.close()
                throw e
            }
        }
    }

    private fun disk(path: RemotePath): DiskShare =
        session.connectShare(path.share) as? DiskShare ?: throw IOException("Not a disk share")

    private fun shares(): List<Entry> {
        val names =
            try {
                val service = ServerService(SMBTransportFactories.SRVSVC.getTransport(session))
                visibleShares(service.shares1.map { it.netName to it.type })
            } catch (e: Exception) {
                throw ShareListUnavailable(e)
            }
        if (names.isEmpty()) throw ShareListUnavailable()
        return names.map { Entry(source.id, it, folder = true) }
    }

    override fun listFiles(path: String): List<Entry> {
        if (source.isServerRoot(path)) return shares()
        val remote = source.remotePath(path)
        return disk(remote).list(remote.smbPath).mapNotNull { file ->
            val name = file.fileName
            if (
                file.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L ||
                    !validSegment(name) ||
                    !listedName(name)
            )
                null
            else
                Entry(
                    source.id,
                    join(path, name),
                    file.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
                    file.endOfFile,
                    file.lastWriteTime.toEpochMillis(),
                )
        }
    }

    override fun openFile(path: String): ShareFile {
        val remote = source.remotePath(path)
        require(remote.relative.isNotEmpty())
        val handle =
            disk(remote)
                .openFile(
                    remote.smbPath,
                    setOf(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
        return try {
            val length = handle.getFileInformation(FileStandardInformation::class.java).endOfFile
            object : ShareFile(length) {
                override fun readAt(buffer: ByteArray, at: Long, offset: Int, size: Int) =
                    handle.read(buffer, at, offset, size)

                override fun close() = handle.close()
            }
        } catch (e: Throwable) {
            runCatching { handle.close() }
            throw e
        }
    }

    override fun deleteVideo(video: Entry) {
        require(source.canDelete(video))
        val remote = source.remotePath(video.path)
        val disk = disk(remote)
        // Verify and mark the same open, non-directory handle. Never retry a delete by name.
        disk
            .openFile(
                remote.smbPath,
                setOf(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
                null,
                setOf(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                setOf(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT),
            )
            .use { file ->
                val basic = file.getFileInformation(FileBasicInformation::class.java)
                val info = file.getFileInformation(FileStandardInformation::class.java)
                if (
                    file.diskShare !== disk ||
                        file.path != remote.smbPath ||
                        info.isDirectory ||
                        info.isDeletePending ||
                        basic.fileAttributes and
                            FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L ||
                        !video.matchesRemote(info.endOfFile, basic.lastWriteTime.toEpochMillis())
                )
                    throw VideoChanged()
                file.deleteOnClose()
            }
        if (disk.fileExists(remote.smbPath)) throw DeleteUnconfirmed()
    }

    override fun close() = client.close()
}

/** Buffer preset for network streaming prefetch and LibVLC caching. */
enum class BufferPreset(
    val id: Int,
    val label: String,
    val detail: String,
    val cacheMs: Int,
    val maxBlocks: Int,
    val aheadBlocks: Int,
) {
    STANDARD(0, "标准（8 MB）", "省内存，适合局域网常规片源", 1500, 16, 8),
    SMOOTH(1, "流畅（16 MB）", "推荐，兼顾起播速度与拖动流畅度", 3000, 32, 16),
    ENHANCED_4K(2, "4K 增强（32 MB）", "更大异步预读，适合高码率 4K 原盘或公网 WebDAV", 5000, 64, 32);

    companion object {
        fun fromId(id: Int): BufferPreset = entries.firstOrNull { it.id == id } ?: SMOOTH
    }
}

internal fun effectivePrefetchBlocks(
    requestedBlocks: Int,
    blockSize: Int,
    maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
): Int {
    val safeMaxBytes =
        if (maxHeapBytes > 0L) (maxHeapBytes / 7L).coerceAtLeast(4L * 1024 * 1024)
        else requestedBlocks.toLong() * blockSize
    val byHeap = (safeMaxBytes / blockSize.coerceAtLeast(1)).toInt().coerceAtLeast(8)
    return minOf(requestedBlocks.coerceAtLeast(8), byHeap)
}

/**
 * Multi-block LRU + sequential background read-ahead window.
 * Keeps LibVLC's positional reads non-blocking while streaming 4K/high-bitrate media over
 * SMB/WebDAV/FTP/NFS, and tracks live read throughput and ahead buffered bytes.
 */
internal class AsyncPrefetchWindow(
    val length: Long,
    private val blockSize: Int = 512 * 1024,
    maxBlocks: Int = 32,
    aheadBlocks: Int = 16,
    private val fetch: (Long, ByteArray, Int, Int) -> Int,
) : Closeable {
    private class Block(val index: Long, val data: ByteArray, val size: Int)

    private val maxCachedBlocks = effectivePrefetchBlocks(maxBlocks, blockSize)
    private val maxAheadBlocks = minOf(aheadBlocks, (maxCachedBlocks / 2).coerceAtLeast(2))
    private val cacheLock = Object()
    private val ioLock = Any()
    private val blocks = LinkedHashMap<Long, Block>(maxCachedBlocks + 4, 0.75f, true)
    private var inFlightBlock = -1L
    @Volatile private var urgentBlock = -1L
    @Volatile private var readCursor = 0L
    @Volatile private var closed = false
    @Volatile private var prefetchDisabled = false

    // Sliding throughput tracker (bytes per second).
    private val speedLock = Any()
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var sampleBytes = 0L

    private val worker =
        Thread(
            { prefetchLoop() },
            "yingliu-prefetch",
        )
            .apply {
                isDaemon = true
                start()
            }

    private val totalBlocks: Long
        get() = if (length <= 0L) 0L else (length + blockSize - 1) / blockSize

    private fun recordThroughput(bytes: Int) {
        if (bytes <= 0) return
        val now = System.nanoTime()
        val cutoff = now - 2_000_000_000L
        synchronized(speedLock) {
            samples.addLast(now to bytes.toLong())
            sampleBytes += bytes
            while (samples.isNotEmpty() && samples.first().first < cutoff) {
                sampleBytes -= samples.removeFirst().second
            }
        }
    }

    fun bytesPerSecond(): Long {
        val now = System.nanoTime()
        val cutoff = now - 2_000_000_000L
        synchronized(speedLock) {
            while (samples.isNotEmpty() && samples.first().first < cutoff) {
                sampleBytes -= samples.removeFirst().second
            }
            if (samples.isEmpty()) return 0L
            val spanNs = (now - samples.first().first).coerceAtLeast(350_000_000L)
            return (sampleBytes * 1_000_000_000L) / spanNs
        }
    }

    fun readPosition(): Long = readCursor

    fun bufferedAheadBytes(): Long {
        val cursor = readCursor.coerceIn(0L, length)
        if (cursor >= length) return 0L
        var idx = cursor / blockSize
        var offsetInBlock = (cursor % blockSize).toInt()
        var total = 0L
        synchronized(cacheLock) {
            while (idx < totalBlocks) {
                val block = blocks[idx] ?: break
                val avail = (block.size - offsetInBlock).coerceAtLeast(0)
                total += avail
                if (block.size < blockSize) break
                idx++
                offsetInBlock = 0
            }
        }
        return total
    }

    fun read(position: Long, target: ByteArray, offset: Int, size: Int): Int {
        require(position >= 0 && offset >= 0 && size >= 0 && offset <= target.size - size)
        if (closed) throw IOException("Window closed")
        if (position >= length || size == 0) return 0
        var done = 0
        val total = minOf(size.toLong(), length - position).toInt()
        while (done < total) {
            if (closed) throw IOException("Window closed")
            val at = position + done
            readCursor = at
            val idx = at / blockSize
            val block = getOrFetch(idx)
            val from = (at - idx * blockSize).toInt()
            if (from >= block.size) throw IOException("Unexpected end of remote file")
            val take = minOf(block.size - from, total - done)
            block.data.copyInto(target, offset + done, from, from + take)
            done += take
            readCursor = position + done
        }
        synchronized(cacheLock) { cacheLock.notifyAll() }
        return done
    }

    private fun getOrFetch(idx: Long): Block {
        synchronized(cacheLock) {
            blocks[idx]?.let { return it }
            urgentBlock = idx
            cacheLock.notifyAll()
        }
        return try {
            loadBlock(idx)
        } finally {
            synchronized(cacheLock) {
                if (urgentBlock == idx) urgentBlock = -1L
                cacheLock.notifyAll()
            }
        }
    }

    private fun loadBlock(idx: Long): Block {
        synchronized(ioLock) {
            if (closed) throw IOException("Window closed")
            synchronized(cacheLock) {
                blocks[idx]?.let { return it }
                inFlightBlock = idx
            }
            try {
                val start = idx * blockSize
                val expected = minOf(blockSize.toLong(), length - start).toInt()
                val buf = ByteArray(expected)
                var filled = 0
                while (filled < expected) {
                    if (closed) throw IOException("Window closed")
                    val n = fetch(start + filled, buf, filled, expected - filled)
                    if (n <= 0) throw IOException("Unexpected end of remote file")
                    recordThroughput(n)
                    filled += n
                    // Yield early if a seek wants another block and we already filled a chunk,
                    // except when this block itself is the urgent foreground read.
                    if (urgentBlock >= 0L && urgentBlock != idx && filled > 0) break
                }
                val block = Block(idx, buf, filled)
                // Only cache full blocks (or EOF tail block) while window is still open.
                if (filled == expected && !closed) {
                    synchronized(cacheLock) {
                        if (!closed) {
                            blocks[idx] = block
                            while (blocks.size > maxCachedBlocks) {
                                val oldest = blocks.entries.iterator().next().key
                                if (oldest == idx) break
                                blocks.remove(oldest)
                            }
                        }
                    }
                }
                return block
            } finally {
                synchronized(cacheLock) {
                    if (inFlightBlock == idx) inFlightBlock = -1L
                    cacheLock.notifyAll()
                }
            }
        }
    }

    internal fun cachedBlockCount(): Int = synchronized(cacheLock) { blocks.size }

    private fun nextPrefetchBlock(): Long {
        if (prefetchDisabled || closed) return -1L
        val currentIdx = readCursor / blockSize
        val limit = minOf(totalBlocks, currentIdx + maxAheadBlocks + 1)
        synchronized(cacheLock) {
            for (i in (currentIdx + 1) until limit) {
                if (i !in blocks && i != inFlightBlock) return i
            }
        }
        return -1L
    }

    private fun prefetchLoop() {
        try {
            while (!closed) {
                val target =
                    synchronized(cacheLock) {
                        while (!closed && (urgentBlock >= 0L || nextPrefetchBlock() < 0L)) {
                            try {
                                cacheLock.wait(250)
                            } catch (_: InterruptedException) {
                                if (closed) return
                            }
                        }
                        if (closed) -1L else nextPrefetchBlock()
                    }
                if (target < 0L || closed) continue
                try {
                    loadBlock(target)
                } catch (_: OutOfMemoryError) {
                    prefetchDisabled = true
                    synchronized(cacheLock) { blocks.clear() }
                    return
                } catch (_: Exception) {
                    if (closed) return
                    // Transient prefetch errors must not kill playback; foreground read retries.
                    synchronized(cacheLock) {
                        try {
                            cacheLock.wait(250)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
            }
        } finally {
            synchronized(cacheLock) { blocks.clear() }
        }
    }

    fun cancel() {
        closed = true
        synchronized(cacheLock) {
            blocks.clear()
            cacheLock.notifyAll()
        }
        worker.interrupt()
    }

    override fun close() {
        cancel()
        runCatching { worker.join(1500) }
        synchronized(cacheLock) { blocks.clear() }
    }
}

/** A seekable window. SMB servers may cap a request below our chosen block size. */
internal class ReadWindow(
    val length: Long,
    capacity: Int = 512 * 1024,
    private val fetch: (Long, ByteArray, Int) -> Int,
) {
    private val bytes = ByteArray(capacity)
    private var start = -1L
    private var valid = 0

    @Synchronized
    fun read(position: Long, target: ByteArray, offset: Int, size: Int): Int {
        require(position >= 0 && offset >= 0 && size >= 0 && offset <= target.size - size)
        if (position >= length || size == 0) return 0
        var done = 0
        val total = minOf(size.toLong(), length - position).toInt()
        while (done < total) {
            val at = position + done
            if (at < start || at >= start + valid) {
                valid = 0
                val n = fetch(at, bytes, minOf(bytes.size.toLong(), length - at).toInt())
                if (n <= 0) throw IOException("Unexpected end of remote file")
                start = at
                valid = n
            }
            val from = (at - start).toInt()
            val take = minOf(valid - from, total - done)
            bytes.copyInto(target, offset + done, from, from + take)
            done += take
        }
        return done
    }
}

/**
 * Keep SMB credentials out of URIs, logs and local HTTP endpoints. VLC sees a read-only seekable
 * fd backed by an async read-ahead buffer.
 */
class RemoteVideo
private constructor(
    val fd: ParcelFileDescriptor,
    val length: Long,
    private val window: AsyncPrefetchWindow,
    private val detachCallback: () -> Unit,
    private val handler: Handler,
    private val thread: HandlerThread,
    private val closeShare: () -> Unit,
) : Closeable {
    fun bytesPerSecond(): Long = window.bytesPerSecond()

    fun bufferedAheadBytes(): Long = window.bufferedAheadBytes()

    fun readPosition(): Long = window.readPosition()

    /** Immediately stop background prefetching and drop all cached blocks before teardown. */
    fun cancelPrefetch() {
        detachCallback()
        window.cancel()
    }

    companion object {
        fun open(
            ctx: Context,
            db: LibraryDb,
            source: Source,
            item: Entry,
            preset: BufferPreset = BufferPreset.SMOOTH,
            failed: () -> Unit,
        ): RemoteVideo {
            fun connect() = Share.connect(source, db.password(source))
            var share = connect()
            val worker = HandlerThread("Video input")
            var opened: ShareFile? = null
            fun release() {
                runCatching { opened?.close() }
                runCatching { share.close() }
            }
            var cache: AsyncPrefetchWindow? = null
            try {
                var file = share.open(item.path).also { opened = it }
                val length = file.length
                check(length > 0)
                val prefetch =
                    AsyncPrefetchWindow(
                        length = length,
                        blockSize = 512 * 1024,
                        maxBlocks = preset.maxBlocks,
                        aheadBlocks = preset.aheadBlocks,
                    ) { at, buffer, offset, n ->
                        try {
                            file.read(buffer, at, offset, n)
                        } catch (e: Exception) {
                            release()
                            share = connect()
                            file = share.open(item.path).also { opened = it }
                            if (file.length != length) throw IOException("File changed")
                            file.read(buffer, at, offset, n)
                        }
                    }
                cache = prefetch
                worker.start()
                val handler = Handler(worker.looper)
                val activeWindow = AtomicReference<AsyncPrefetchWindow?>(prefetch)
                val callback =
                    object : ProxyFileDescriptorCallback() {
                        private var broken = false

                        override fun onGetSize() = length

                        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                            val currentWindow = activeWindow.get()
                            if (broken || currentWindow == null)
                                throw ErrnoException("read", OsConstants.EIO)
                            return try {
                                currentWindow.read(offset, data, 0, size)
                            } catch (e: Exception) {
                                broken = true
                                failed()
                                throw ErrnoException("read", OsConstants.EIO)
                            }
                        }

                        override fun onRelease() {
                            activeWindow.set(null)
                        }
                    }
                val fd =
                    ctx.getSystemService(StorageManager::class.java)
                        .openProxyFileDescriptor(
                            ParcelFileDescriptor.MODE_READ_ONLY,
                            callback,
                            handler,
                        )
                return RemoteVideo(
                    fd = fd,
                    length = length,
                    window = prefetch,
                    detachCallback = { activeWindow.set(null) },
                    handler = handler,
                    thread = worker,
                    closeShare = ::release,
                )
            } catch (e: Throwable) {
                runCatching { cache?.close() }
                if (worker.isAlive) worker.quitSafely()
                release()
                throw e
            }
        }
    }

    override fun close() {
        cancelPrefetch()
        runCatching { fd.close() }
        handler.post {
            try {
                // Close underlying socket/share first so any blocked read aborts immediately.
                closeShare()
                window.close()
            } finally {
                thread.quitSafely()
            }
        }
    }
}

internal fun subtitleCacheName(video: String, sub: String, index: Int): String {
    require(index in 0..15 && isSidecar(video, sub))
    return subtitleCacheNameFromPath(video, sub, index)
}

/** Build once per folder. Only traverse the permitted subtitle directories. */
internal class SubtitleIndex(
    siblings: List<Entry>, only: Entry? = null, list: (Entry) -> List<Entry>
) {
    private val videos = siblings.filter { !it.folder && it.name.ext() in movieExt }
    private val local = subtitles(siblings)
    private val shared = mutableListOf<Entry>()
    private val byStem = mutableMapOf<String,MutableList<Entry>>()

    init {
        val stems = if (only!=null) setOf(only.name.stem().lowercase()) else videos.mapTo(hashSetOf()) { it.name.stem().lowercase() }
        siblings.filter { it.folder && isSubtitleSubdir(it.name) }.sortedBy { it.name }.forEach { dir ->
            val children=list(dir)
            shared.addAll(subtitles(children))
            for (child in children) {
                if (!child.folder || child.name.lowercase() !in stems) continue
                byStem.getOrPut(child.name.lowercase()) { mutableListOf() }.addAll(subtitles(list(child)))
            }
        }
    }

    private fun subtitles(entries:List<Entry>) = entries.filter { !it.folder && it.size in 1..8_388_608 && it.name.ext() in subExt }.sortedBy {it.name}

    fun forVideo(video: Entry) = (local.filter {isSidecar(video.name,it.name)} +
        shared.filter {videos.size<=1 || isSidecar(video.name,it.name)} +
        byStem[video.name.stem().lowercase()].orEmpty()).distinctBy {it.path}.take(12)
}

fun loadSubtitles(
    dir: File,
    db: LibraryDb,
    source: Source,
    item: Entry,
    encoding: SubtitleEncoding = SubtitleEncoding.AUTO,
    allowFolder: (String) -> Boolean,
): List<File> {
    if (item.name.ext() == "iso") return emptyList()
    return Share.connect(source, db.password(source)).use { share ->
        if (share is EmbyShare) return@use share.subtitles(item,dir,encoding)
        val folder = parent(item.path)
        val siblings = share.list(folder)
        SubtitleIndex(siblings, item) { dir ->
            if (allowFolder(dir.path)) runCatching { share.list(dir.path) }.getOrDefault(emptyList())
            else emptyList()
        }.forVideo(item)
            .mapIndexedNotNull { i, sub ->
                runCatching {
                        val raw = share.small(sub, 8_388_608)
                        val normalized = decodeSubtitleBytes(raw, encoding)
                        val out = File(dir, subtitleCacheNameFromPath(item.name, sub.name, i))
                        out.writeBytes(normalized)
                        out
                    }
                    .getOrNull()
            }
    }
}
