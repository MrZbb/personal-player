package app.yingliu.player

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.net.Proxy
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

private val davHttps =
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

private val davHttp =
    davHttps
        .newBuilder()
        .proxy(Proxy.NO_PROXY)
        .dns(
            object : Dns {
                override fun lookup(hostname: String) = lanAddresses(hostname)
            }
        )
        .build()

private data class DavRange(val response: Response, val end: Long, val length: Long)

private const val REQUEST_PROPS =
    """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/></D:prop></D:propfind>"""

internal class DavShare(private val source: Source, password: CharArray) : Share(source) {
    private val client =
        if (source.domain == "https") davHttps
        else {
            // Check numeric hosts too, even if the HTTP stack skips its DNS callback.
            lanAddresses(source.host)
            davHttp
        }
    private val auth =
        if (source.user.isEmpty()) null
        else Credentials.basic(source.user, String(password), Charsets.UTF_8)

    private fun url(path: String, directory: Boolean = false): HttpUrl {
        val builder = HttpUrl.Builder().scheme(source.domain).host(source.host).port(source.port)
        source
            .networkPath(path)
            .split('/')
            .filter(String::isNotEmpty)
            .forEach(builder::addPathSegment)
        if (directory) builder.addPathSegment("")
        return builder.build()
    }

    private fun request(url: HttpUrl) =
        Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
            if (auth != null) header("Authorization", auth)
        }

    private fun send(request: Request): Response {
        val response = client.newCall(request).execute()
        if (response.isSuccessful) return response
        response.close()
        throw SourceProblem(
            when (response.code) {
                401,
                403 -> "WebDAV 登录失败，请检查账号、应用密码和目录权限"
                404 -> "WebDAV 文件或目录不存在，请检查地址"
                in 300..399 -> "WebDAV 发生重定向，请直接填写最终地址"
                else -> "WebDAV 读取失败（HTTP ${response.code}）"
            }
        )
    }

    override fun listFiles(path: String): List<Entry> {
        val base = url(path, directory = true)
        val body = REQUEST_PROPS.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val request = request(base).header("Depth", "1").method("PROPFIND", body).build()
        return send(request).use { response ->
            if (response.code != 207) throw SourceProblem("服务器未返回 WebDAV 目录，请检查路径和协议")
            val stream = response.body?.byteStream() ?: throw IOException()
            parseDav(source, base, path, stream)
        }
    }

    override fun openFile(path: String): ShareFile {
        val url = url(path)
        fun range(at: Long): DavRange {
            val request = request(url).header("Range", "bytes=$at-").build()
            val reply = send(request)
            val parts =
                CONTENT_RANGE.matchEntire(reply.header("Content-Range").orEmpty())?.groupValues
            val start = parts?.get(1)?.toLongOrNull()
            val end = parts?.get(2)?.toLongOrNull()
            val total = parts?.get(3)?.toLongOrNull()
            if (
                reply.code != 206 ||
                    start != at ||
                    end == null ||
                    total == null ||
                    end !in at until total ||
                    reply.body == null ||
                    reply.header("Content-Encoding", "identity") != "identity"
            ) {
                reply.close()
                throw SourceProblem("WebDAV 服务器不支持按位置读取，请开启 HTTP Range")
            }
            return DavRange(reply, end, total)
        }
        val first = range(0)
        return object : ShareFile(first.length) {
            var response = first.response
            var end = first.end
            var position = 0L

            override fun readAt(buffer: ByteArray, at: Long, offset: Int, size: Int): Int {
                if (at != position || at > end) {
                    response.close()
                    val next = range(at)
                    response = next.response
                    if (next.length != length) {
                        response.close()
                        throw IOException("File changed")
                    }
                    position = at
                    end = next.end
                }
                val count =
                    response.body!!
                        .byteStream()
                        .readBlock(buffer, offset, minOf(size.toLong(), end - at + 1).toInt())
                position += count
                return count
            }

            override fun close() = response.close()
        }
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
    }
}

internal fun InputStream.readBlock(buffer: ByteArray, offset: Int, size: Int): Int {
    var done = 0
    while (done < size) {
        val next = read(buffer, offset + done, size - done)
        if (next <= 0) throw IOException("Unexpected end of file")
        done += next
    }
    return done
}

private data class DavProps(
    var folder: Boolean = false,
    var length: Long? = null,
    var modified: Long? = null,
)

/** Only accept immediate children and successful propstat blocks. Never request returned hrefs. */
internal fun parseDav(
    source: Source,
    base: HttpUrl,
    path: String,
    stream: InputStream,
): List<Entry> {
    val output = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = stream.read(buf)
        if (n < 0) break
        if (output.size() + n > 12 * 1024 * 1024) throw SourceProblem("WebDAV 目录过大，请选择子目录")
        output.write(buf, 0, n)
    }
    val xml = output.toString("UTF-8").removePrefix("\uFEFF")
    if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true))
        throw IOException("Invalid XML")
    val prefix = base.pathSegments.dropLast(1)
    val entries = linkedMapOf<String, Entry>()
    val handler =
        object : DefaultHandler() {
            var depth = 0
            var parentOk = false
            var href = ""
            var status = ""
            var ok = false
            val text = StringBuilder()
            var all = DavProps()
            var block = DavProps()

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                throw IOException("External entities are disabled")

            override fun startElement(
                uri: String,
                name: String,
                qName: String,
                attributes: Attributes,
            ) {
                depth++
                if (depth > 64 || depth == 1 && (uri != "DAV:" || name != "multistatus"))
                    throw IOException("Invalid WebDAV response")
                text.clear()
                if (uri != "DAV:") return
                when (name) {
                    "response" -> {
                        href = ""
                        ok = false
                        all = DavProps()
                    }
                    "propstat" -> {
                        status = ""
                        block = DavProps()
                    }
                    "collection" -> block.folder = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (text.length < 16384) text.append(ch, start, length)
            }

            override fun endElement(uri: String, name: String, qName: String) {
                depth--
                if (uri != "DAV:") return
                when (name) {
                    "href" -> if (depth == 2) href = text.toString().trim()
                    "status" -> status = text.toString().trim()
                    "getcontentlength" ->
                        block.length = text.toString().trim().toLongOrNull()?.coerceAtLeast(0)
                    "getlastmodified" ->
                        block.modified =
                            runCatching {
                                    ZonedDateTime.parse(
                                            text.toString().trim(),
                                            DateTimeFormatter.RFC_1123_DATE_TIME,
                                        )
                                        .toInstant()
                                        .toEpochMilli()
                                }
                                .getOrNull()
                    "propstat" ->
                        if (status.split(' ').getOrNull(1)?.startsWith('2') == true) {
                            ok = true
                            all.folder = all.folder || block.folder
                            all.length = block.length ?: all.length
                            all.modified = block.modified ?: all.modified
                        }
                    "response" ->
                        if (ok && href.isNotEmpty()) {
                            val child = base.resolve(href) ?: return
                            if (
                                child.host != base.host ||
                                    child.port != base.port ||
                                    child.scheme != base.scheme ||
                                    child.username.isNotEmpty() ||
                                    child.password.isNotEmpty() ||
                                    child.query != null ||
                                    child.fragment != null
                            )
                                return
                            val parts = child.pathSegments.dropLastWhile(String::isEmpty)
                            if (parts == prefix) {
                                parentOk = all.folder
                            } else if (
                                parts.size == prefix.size + 1 &&
                                    parts.dropLast(1) == prefix &&
                                    listedName(parts.last())
                            ) {
                                val key = join(path, parts.last())
                                entries[key] =
                                    Entry(
                                        source.id,
                                        key,
                                        all.folder,
                                        all.length ?: 0,
                                        all.modified ?: 0,
                                    )
                            }
                        }
                }
            }
        }
    val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
    parser.parse(InputSource(StringReader(xml)), handler)
    if (!handler.parentOk && entries.isEmpty()) throw SourceProblem("WebDAV 目录不可读，请检查地址和权限")
    return entries.values.toList()
}
