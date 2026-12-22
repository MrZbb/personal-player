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
 * fd.
 */
class RemoteVideo
private constructor(
    val fd: ParcelFileDescriptor,
    private val handler: Handler,
    private val thread: HandlerThread,
    private val closeShare: () -> Unit,
) : Closeable {
    companion object {
        fun open(
            ctx: Context,
            db: LibraryDb,
            source: Source,
            item: Entry,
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
            try {
                var file = share.open(item.path).also { opened = it }
                val length = file.length
                check(length > 0)
                val cache =
                    ReadWindow(length, 1024 * 1024) { at, buffer, n ->
                        try {
                            file.read(buffer, at, 0, n)
                        } catch (e: Exception) {
                            release()
                            share = connect()
                            file = share.open(item.path).also { opened = it }
                            if (file.length != length) throw IOException("File changed")
                            file.read(buffer, at, 0, n)
                        }
                    }
                worker.start()
                val handler = Handler(worker.looper)
                val callback =
                    object : ProxyFileDescriptorCallback() {
                        private var broken = false

                        override fun onGetSize() = length

                        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                            if (broken) throw ErrnoException("read", OsConstants.EIO)
                            return try {
                                cache.read(offset, data, 0, size)
                            } catch (e: Exception) {
                                broken = true
                                failed()
                                throw ErrnoException("read", OsConstants.EIO)
                            }
                        }

                        override fun onRelease() = Unit
                    }
                val fd =
                    ctx.getSystemService(StorageManager::class.java)
                        .openProxyFileDescriptor(
                            ParcelFileDescriptor.MODE_READ_ONLY,
                            callback,
                            handler,
                        )
                return RemoteVideo(fd, handler, worker, ::release)
            } catch (e: Throwable) {
                if (worker.isAlive) worker.quitSafely()
                release()
                throw e
            }
        }
    }

    override fun close() {
        runCatching { fd.close() }
        handler.post {
            try {
                closeShare()
            } finally {
                thread.quitSafely()
            }
        }
    }
}

internal fun subtitleCacheName(video: String, sub: String, index: Int): String {
    require(index in 0..7 && isSidecar(video, sub))
    val tag =
        sub.stem()
            .drop(video.stem().length)
            .take(48)
            .filter { it.isLetterOrDigit() || it in ".-_" }
            .trim('.', '-', '_')
    return "sub-$index" + (if (tag.isEmpty()) "" else ".$tag") + ".${sub.ext()}"
}

fun loadSubtitles(dir: File, db: LibraryDb, source: Source, item: Entry): List<File> {
    if (item.name.ext() == "iso") return emptyList()
    return Share.connect(source, db.password(source)).use { share ->
        val files =
            share
                .list(parent(item.path))
                .filter { !it.folder && it.size in 0..8_388_608 && isSidecar(item.name, it.name) }
                .sortedBy { it.name }
                .take(8)
        files.mapIndexedNotNull { i, sub ->
            runCatching {
                    val out = File(dir, subtitleCacheName(item.name, sub.name, i))
                    out.writeBytes(share.small(sub, 8_388_608))
                    out
                }
                .getOrNull()
        }
    }
}
