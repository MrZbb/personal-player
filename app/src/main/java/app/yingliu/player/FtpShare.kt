package app.yingliu.player

import java.io.IOException
import java.io.InputStream
import java.time.Duration
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply

/** Each stream owns its control connection. An interrupted RETR can leave multiple replies. */
internal class FtpShare(private val source: Source, password: CharArray) : Share(source) {
    private val address = lanAddresses(source.host).first()
    private val secret: CharArray

    init {
        if (password.any { it.isISOControl() } || source.user.any { it.isISOControl() })
            throw SourceProblem("FTP 账号和密码不能包含控制字符")
        secret = password.copyOf()
    }

    private fun session(): FTPClient {
        val client = FTPClient()
        try {
            client.controlEncoding = "UTF-8"
            client.connectTimeout = 10_000
            client.defaultTimeout = 20_000
            client.setDataTimeout(Duration.ofSeconds(25))
            client.setIpAddressFromPasvResponse(false)
            client.connect(address, source.port)
            if (!FTPReply.isPositiveCompletion(client.replyCode)) throw IOException()
            if (
                !client.login(
                    source.user.ifEmpty { "anonymous" },
                    if (source.user.isEmpty()) "anonymous@" else String(secret),
                )
            ) {
                throw SourceProblem("FTP 登录失败，请检查账号和密码")
            }
            client.enterLocalPassiveMode()
            if (!client.setFileType(FTP.BINARY_FILE_TYPE)) throw IOException()
            return client
        } catch (e: Throwable) {
            runCatching { client.disconnect() }
            throw e
        }
    }

    override fun listFiles(path: String): List<Entry> {
        val ftp = session()
        try {
            val dir = source.networkPath(path)
            var files = ftp.mlistDir(dir)
            if (!FTPReply.isPositiveCompletion(ftp.replyCode)) files = ftp.listFiles(dir)
            if (!FTPReply.isPositiveCompletion(ftp.replyCode))
                throw SourceProblem("FTP 目录无法读取，请检查路径和权限")
            return files.mapNotNull {
                val name = it.name ?: return@mapNotNull null
                if (it.isSymbolicLink || !(it.isFile || it.isDirectory) || !listedName(name)) null
                else
                    Entry(
                        source.id,
                        join(path, name),
                        it.isDirectory,
                        it.size.coerceAtLeast(0),
                        it.timestamp?.timeInMillis ?: 0L,
                    )
            }
        } finally {
            runCatching { ftp.disconnect() }
        }
    }

    override fun openFile(path: String): ShareFile {
        val remote = source.networkPath(path)
        val first = session()
        val length =
            try {
                first.getSize(remote)?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
                    ?: first.mlistFile(remote)?.size?.takeIf { it >= 0 }
                    ?: throw SourceProblem("FTP 无法读取文件长度，请确认服务器支持 SIZE")
            } catch (e: Throwable) {
                runCatching { first.disconnect() }
                throw e
            }
        return object : ShareFile(length) {
            private var ftp = first
            private var stream: InputStream? = null
            private var position = 0L

            override fun readAt(buffer: ByteArray, at: Long, offset: Int, size: Int): Int {
                if (at != position && stream != null) {
                    close()
                    ftp = session()
                }
                if (stream == null) {
                    ftp.restartOffset = at
                    stream =
                        ftp.retrieveFileStream(remote)
                            ?: throw SourceProblem("FTP 无法读取视频，请检查读取权限和 REST 支持")
                    position = at
                }
                val count = checkNotNull(stream).readBlock(buffer, offset, size)
                position += count
                return count
            }

            override fun close() {
                runCatching { stream?.close() }
                stream = null
                runCatching { ftp.disconnect() }
            }
        }
    }

    override fun close() = secret.fill('\u0000')
}
