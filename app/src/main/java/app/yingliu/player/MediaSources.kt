package app.yingliu.player

import android.content.ContentResolver
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.net.toUri
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer

internal fun networkSource(
    kind: SourceKind,
    address: String,
    name: String = "",
    user: String = "",
): Source {
    val defaultScheme =
        when (kind) {
            SourceKind.DAV,
            SourceKind.EMBY -> "https"
            SourceKind.FTP -> "ftp"
            SourceKind.NFS -> "nfs"
            else -> throw IllegalArgumentException("不支持此来源")
        }
    val raw = address.trim().replace(" ", "%20")
    val uri = runCatching { URI(if ("://" in raw) raw else "$defaultScheme://$raw") }.getOrNull()
    require(
        uri != null &&
            uri.host != null &&
            !uri.rawAuthority.endsWith(':') &&
            uri.rawUserInfo == null &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    ) {
        "请填写服务器地址和目录，账号密码需单独输入"
    }
    val scheme = uri.scheme.lowercase()
    require(
        scheme == defaultScheme ||
            (kind in setOf(SourceKind.DAV, SourceKind.EMBY) && scheme == "http")
    ) {
        "地址协议与所选来源不符"
    }
    val host = uri.host.removeSurrounding("[", "]")
    val port =
        when {
            uri.port != -1 -> uri.port
            scheme == "ftp" -> 21
            scheme == "http" -> 80
            scheme == "https" -> 443
            else -> 2049
        }
    require(port in 1..65535) { "端口应在 1 到 65535 之间" }
    require(!Regex("(?i)%2f|%5c").containsMatchIn(uri.rawPath)) { "不能使用转义的目录分隔符" }
    val path =
        uri.path.trim('/').let {
            if (kind == SourceKind.EMBY) {
                require(user.isNotBlank()) { "请填写 Emby 用户名" }
                require(it.substringAfterLast('/') !in listOf("web", "index.html")) {
                    "请填写 Emby 服务器地址，去掉网页路径"
                }
                if (it.substringAfterLast('/').equals("emby", true)) it.substringBeforeLast('/', "")
                else it
            } else it
        }
    require(path.isEmpty() || path.split('/').all(::validMediaSegment)) { "目录名称无效" }
    require(user.none { it.isISOControl() || it == ':' }) { "用户名无效" }
    require(kind != SourceKind.NFS || user.isEmpty()) { "NFS 使用匿名读取" }
    return Source(
        name =
            name.trim().ifBlank {
                if (kind == SourceKind.EMBY) "Emby · $host"
                else path.substringAfterLast('/').ifBlank { host }
            },
        host = host,
        port = port,
        share = path,
        user = user.trim(),
        domain = scheme,
        kind = kind,
    )
}

internal fun Source.networkPath(path: String) =
    "/" + listOf(share, path).filter(String::isNotEmpty).joinToString("/")

internal fun listedName(name: String): Boolean =
    validMediaSegment(name) &&
        !name.startsWith('.') &&
        name !in listOf("@eaDir", "#recycle", "System Volume Information", "\$RECYCLE.BIN")

internal fun lanAddresses(host: String): List<InetAddress> {
    val addresses =
        InetAddress.getAllByName(host).filter {
            it.isLoopbackAddress ||
                it.isSiteLocalAddress ||
                it.isLinkLocalAddress ||
                (it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc)
        }
    if (addresses.isEmpty()) throw SourceProblem("未加密连接仅支持局域网地址，外网请使用 HTTPS")
    return addresses
}

/** Resolve names below the selected tree. SAF document IDs are opaque, not filesystem paths. */
internal class LocalShare(private val resolver: ContentResolver, private val source: Source) :
    Share(source) {
    private val tree = source.host.toUri()
    private val ids = mutableMapOf("" to DocumentsContract.getTreeDocumentId(tree))

    companion object {
        fun access(resolver: ContentResolver, source: Source, persist: Boolean) {
            val uri = source.host.toUri()
            val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
            try {
                if (persist) resolver.takePersistableUriPermission(uri, read)
                else resolver.releasePersistableUriPermission(uri, read)
            } catch (e: SecurityException) {
                throw SourceProblem("该目录不支持保存读取权限，请重新选择本地文件夹", e)
            }
        }
    }

    private fun resolve(path: String): String {
        if (path in ids) return ids.getValue(path)
        var current = ""
        for (name in path.split('/')) {
            val next = join(current, name)
            if (next !in ids) listFiles(current)
            if (next !in ids) throw SourceProblem("文件或文件夹已移动，请刷新目录")
            current = next
        }
        return ids.getValue(path)
    }

    override fun listFiles(path: String): List<Entry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, resolve(path))
        val columns =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        val result = mutableListOf<Entry>()
        val unique = mutableSetOf<String>()
        val cursor = resolver.query(children, columns, null, null, null) ?: throw IOException()
        cursor.use {
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) {
                throw SourceProblem("目录仍在加载，请稍后刷新")
            }
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (!listedName(name)) continue
                if (!unique.add(name)) throw SourceProblem("目录中有重名项目，请重命名后再打开")
                val child = join(path, name)
                ids[child] = it.getString(0) ?: throw IOException()
                val isDirectory = it.getString(2) == Document.MIME_TYPE_DIR
                result.add(
                    Entry(
                        source.id,
                        child,
                        isDirectory,
                        it.getLong(3).coerceAtLeast(0),
                        it.getLong(4),
                    )
                )
            }
        }
        return result
    }

    override fun openFile(path: String): ShareFile {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, resolve(path))
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw IOException()
        val stream = ParcelFileDescriptor.AutoCloseInputStream(fd)
        try {
            val channel = stream.channel
            val length = channel.size()
            if (length <= 0) throw SourceProblem("此文件为空或存储设备不支持随机读取")
            return object : ShareFile(length) {
                override fun readAt(buffer: ByteArray, at: Long, offset: Int, size: Int) =
                    channel.read(ByteBuffer.wrap(buffer, offset, size), at)

                override fun close() = stream.close()
            }
        } catch (e: Throwable) {
            stream.close()
            throw e
        }
    }
}
