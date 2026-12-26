package app.yingliu.player

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal const val DLNA_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
internal const val DLNA_RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"

data class DlnaDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val avTransportUrl: String,
    val renderingControlUrl: String?,
)

private val dlnaHttp by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .dns(
            object : Dns {
                override fun lookup(hostname: String) = lanAddresses(hostname)
            }
        )
        .build()
}

internal fun parseSsdpLocation(packet: String): String? {
    for (line in packet.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.startsWith("LOCATION:", ignoreCase = true)) {
            return trimmed.substringAfter(':').trim().takeIf { it.isNotBlank() }
        }
    }
    return null
}

internal fun parseDlnaDeviceXml(baseUrl: HttpUrl, xml: String): DlnaDevice? {
    val clean = xml.removePrefix("\uFEFF")
    if (clean.contains("<!DOCTYPE", true) || clean.contains("<!ENTITY", true)) {
        throw IOException("Unsafe XML")
    }
    var friendlyName = ""
    var udn = ""
    var inService = false
    var serviceType = ""
    var controlUrl = ""
    var avControl: String? = null
    var renderControl: String? = null
    val text = StringBuilder()
    var depth = 0
    val handler =
        object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                throw IOException("External entities disabled")

            override fun startElement(
                uri: String,
                localName: String,
                qName: String,
                attributes: Attributes,
            ) {
                depth++
                if (depth > 48) throw IOException("XML too deep")
                text.clear()
                if (localName.equals("service", true)) {
                    inService = true
                    serviceType = ""
                    controlUrl = ""
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (text.length < 4096) text.append(ch, start, length)
            }

            override fun endElement(uri: String, localName: String, qName: String) {
                depth--
                val value = text.toString().trim()
                when {
                    localName.equals("friendlyName", true) && friendlyName.isEmpty() ->
                        friendlyName = value
                    localName.equals("UDN", true) && udn.isEmpty() -> udn = value
                    inService && localName.equals("serviceType", true) -> serviceType = value
                    inService && localName.equals("controlURL", true) -> controlUrl = value
                    inService && localName.equals("service", true) -> {
                        val resolved = resolveSameOrigin(baseUrl, controlUrl)
                        if (resolved != null) {
                            when {
                                serviceType.startsWith("urn:schemas-upnp-org:service:AVTransport:", true) ->
                                    avControl = resolved
                                serviceType.startsWith(
                                    "urn:schemas-upnp-org:service:RenderingControl:",
                                    true,
                                ) -> renderControl = resolved
                            }
                        }
                        inService = false
                    }
                }
            }
        }
    val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
    parser.parse(InputSource(StringReader(clean)), handler)
    val av = avControl ?: return null
    val id = udn.ifBlank { "${baseUrl.host}:${baseUrl.port}" }
    return DlnaDevice(
        id = id,
        name = friendlyName.ifBlank { baseUrl.host },
        host = baseUrl.host,
        port = baseUrl.port,
        avTransportUrl = av,
        renderingControlUrl = renderControl,
    )
}

private fun resolveSameOrigin(base: HttpUrl, relative: String): String? {
    if (relative.isBlank()) return null
    val resolved = base.resolve(relative) ?: return null
    if (
        resolved.scheme != base.scheme ||
            !resolved.host.equals(base.host, ignoreCase = true) ||
            resolved.port != base.port ||
            resolved.username.isNotEmpty() ||
            resolved.password.isNotEmpty()
    ) {
        return null
    }
    return resolved.toString()
}

internal suspend fun discoverDlnaDevices(onFound: (DlnaDevice) -> Unit) {
    val locations = linkedSetOf<String>()
    val seenIds = linkedSetOf<String>()
    val multicast = InetAddress.getByName("239.255.255.250")
    val targets =
        listOf(
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1",
        )
    DatagramSocket().use { socket ->
        socket.soTimeout = 450
        for (st in targets) {
            val payload =
                ("M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: $st\r\n\r\n")
                    .toByteArray(Charsets.UTF_8)
            runCatching { socket.send(DatagramPacket(payload, payload.size, multicast, 1900)) }
        }
        val buf = ByteArray(4096)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            val packet = DatagramPacket(buf, buf.size)
            val received =
                try {
                    socket.receive(packet)
                    true
                } catch (_: IOException) {
                    false
                }
            if (!received) continue
            val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
            val loc = parseSsdpLocation(text) ?: continue
            if (!locations.add(loc)) continue
            val url = loc.toHttpUrlOrNull() ?: continue
            if (url.scheme != "http") continue
            val device =
                runCatching {
                    lanAddresses(url.host)
                    val req = Request.Builder().url(url).build()
                    dlnaHttp.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val xml = resp.limitedBytes(256 * 1024L).toString(Charsets.UTF_8)
                        parseDlnaDeviceXml(url, xml)
                    }
                }.getOrNull() ?: continue
            if (seenIds.add(device.id)) onFound(device)
        }
    }
}

internal fun xmlEscape(value: String): String =
    buildString(value.length + 16) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

internal fun formatDlnaTime(ms: Long): String {
    val total = ms.coerceAtLeast(0L) / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
}

internal fun parseDlnaTime(raw: String?): Long {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty() || text.equals("NOT_IMPLEMENTED", true)) return -1L
    val parts = text.substringBefore('.').split(':')
    if (parts.size != 3) return -1L
    val h = parts[0].toLongOrNull() ?: return -1L
    val m = parts[1].toLongOrNull() ?: return -1L
    val s = parts[2].toLongOrNull() ?: return -1L
    if (h < 0 || m !in 0..59 || s !in 0..59) return -1L
    return (h * 3600L + m * 60L + s) * 1000L
}

internal fun videoMimeForExtension(ext: String): String =
    when (ext.lowercase(Locale.ROOT)) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "wmv", "asf" -> "video/x-ms-wmv"
        "mpg", "mpeg", "vob" -> "video/mpeg"
        "3gp" -> "video/3gpp"
        else -> "video/mp4"
    }

internal fun buildDidlLite(
    title: String,
    videoUrl: String,
    mime: String,
    size: Long,
    durationMs: Long,
    subtitleUrl: String? = null,
    subtitleExt: String? = null,
): String {
    val durAttr = if (durationMs > 0L) " duration=\"${formatDlnaTime(durationMs)}\"" else ""
    val sizeAttr = if (size > 0L) " size=\"$size\"" else ""
    val subAttr =
        if (!subtitleUrl.isNullOrBlank() && !subtitleExt.isNullOrBlank())
            " pv:subtitleFileUri=\"${xmlEscape(subtitleUrl)}\" pv:subtitleFileType=\"${xmlEscape(subtitleExt.uppercase(Locale.ROOT))}\""
        else ""
    val captionTag =
        if (!subtitleUrl.isNullOrBlank() && !subtitleExt.isNullOrBlank())
            "<sec:CaptionInfoEx sec:type=\"${xmlEscape(subtitleExt.lowercase(Locale.ROOT))}\">${xmlEscape(subtitleUrl)}</sec:CaptionInfoEx>"
        else ""
    return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
        "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
        "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
        "xmlns:sec=\"http://www.sec.co.kr/\" " +
        "xmlns:pv=\"http://www.pv.com/pvns/\">" +
        "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
        "<dc:title>${xmlEscape(title)}</dc:title>" +
        "<upnp:class>object.item.videoItem</upnp:class>" +
        "<res protocolInfo=\"http-get:*:${xmlEscape(mime)}:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\"$sizeAttr$durAttr$subAttr>${xmlEscape(videoUrl)}</res>" +
        captionTag +
        "</item></DIDL-Lite>"
}

internal fun buildSoapEnvelope(
    serviceType: String,
    action: String,
    params: List<Pair<String, String>>,
): String =
    buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append(
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
        )
        append("<s:Body><u:").append(action).append(" xmlns:u=\"").append(serviceType).append("\">")
        for ((k, v) in params) {
            append('<').append(k).append('>').append(xmlEscape(v)).append("</").append(k).append('>')
        }
        append("</u:").append(action).append("></s:Body></s:Envelope>")
    }

internal fun extractXmlTag(xml: String, tag: String): String? {
    val regex = Regex("""<(?:[A-Za-z0-9_.-]+:)?$tag(?:\s[^>]*)?>([^<]*)</(?:[A-Za-z0-9_.-]+:)?$tag>""")
    return regex.find(xml)?.groupValues?.get(1)?.trim()
}

internal class DlnaController(private val device: DlnaDevice) {
    private fun soap(
        url: String,
        serviceType: String,
        action: String,
        params: List<Pair<String, String>>,
    ): String {
        val body =
            buildSoapEnvelope(serviceType, action, params)
                .toRequestBody("text/xml; charset=\"utf-8\"".toMediaType())
        val req =
            Request.Builder()
                .url(url)
                .header("SOAPACTION", "\"$serviceType#$action\"")
                .post(body)
                .build()
        return dlnaHttp.newCall(req).execute().use { resp ->
            val text = resp.limitedBytes(256 * 1024L).toString(Charsets.UTF_8)
            if (!resp.isSuccessful) throw IOException("DLNA $action failed (${resp.code})")
            text
        }
    }

    fun setUriAndPlay(
        videoUrl: String,
        title: String,
        mime: String,
        size: Long,
        durationMs: Long,
        subtitleUrl: String?,
        subtitleExt: String?,
    ) {
        runCatching { stop() }
        val meta = buildDidlLite(title, videoUrl, mime, size, durationMs, subtitleUrl, subtitleExt)
        soap(
            device.avTransportUrl,
            DLNA_AV_TRANSPORT,
            "SetAVTransportURI",
            listOf(
                "InstanceID" to "0",
                "CurrentURI" to videoUrl,
                "CurrentURIMetaData" to meta,
            ),
        )
        play()
    }

    fun play() {
        soap(
            device.avTransportUrl,
            DLNA_AV_TRANSPORT,
            "Play",
            listOf("InstanceID" to "0", "Speed" to "1"),
        )
    }

    fun pause() {
        soap(device.avTransportUrl, DLNA_AV_TRANSPORT, "Pause", listOf("InstanceID" to "0"))
    }

    fun stop() {
        soap(device.avTransportUrl, DLNA_AV_TRANSPORT, "Stop", listOf("InstanceID" to "0"))
    }

    fun seek(positionMs: Long) {
        soap(
            device.avTransportUrl,
            DLNA_AV_TRANSPORT,
            "Seek",
            listOf(
                "InstanceID" to "0",
                "Unit" to "REL_TIME",
                "Target" to formatDlnaTime(positionMs),
            ),
        )
    }

    fun positionInfo(): Pair<Long, Long>? {
        val xml =
            soap(
                device.avTransportUrl,
                DLNA_AV_TRANSPORT,
                "GetPositionInfo",
                listOf("InstanceID" to "0"),
            )
        val rel = parseDlnaTime(extractXmlTag(xml, "RelTime"))
        val dur = parseDlnaTime(extractXmlTag(xml, "TrackDuration"))
        if (rel < 0L && dur < 0L) return null
        return rel to dur
    }

    fun transportState(): String? {
        val xml =
            soap(
                device.avTransportUrl,
                DLNA_AV_TRANSPORT,
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            )
        return extractXmlTag(xml, "CurrentTransportState")
    }

    val supportsVolume: Boolean
        get() = !device.renderingControlUrl.isNullOrBlank()

    fun getVolume(): Int? {
        val url = device.renderingControlUrl ?: return null
        val xml =
            soap(
                url,
                DLNA_RENDERING_CONTROL,
                "GetVolume",
                listOf("InstanceID" to "0", "Channel" to "Master"),
            )
        return extractXmlTag(xml, "CurrentVolume")?.toIntOrNull()?.coerceIn(0, 100)
    }

    fun setVolume(level: Int) {
        val url = device.renderingControlUrl ?: return
        soap(
            url,
            DLNA_RENDERING_CONTROL,
            "SetVolume",
            listOf(
                "InstanceID" to "0",
                "Channel" to "Master",
                "DesiredVolume" to level.coerceIn(0, 100).toString(),
            ),
        )
    }
}

internal data class HttpByteRange(val start: Long, val end: Long)

internal fun parseHttpRange(header: String?, totalLength: Long): HttpByteRange? {
    if (header.isNullOrBlank() || totalLength <= 0L) return null
    val spec = header.trim()
    if (!spec.startsWith("bytes=", ignoreCase = true)) return null
    val firstRange = spec.substring(6).substringBefore(',').trim()
    val dash = firstRange.indexOf('-')
    if (dash < 0) return null
    val startText = firstRange.substring(0, dash).trim()
    val endText = firstRange.substring(dash + 1).trim()
    if (startText.isEmpty()) {
        val suffix = endText.toLongOrNull() ?: return null
        if (suffix <= 0L) return null
        val start = (totalLength - suffix).coerceAtLeast(0L)
        return HttpByteRange(start, totalLength - 1L)
    }
    val start = startText.toLongOrNull() ?: return null
    if (start !in 0 until totalLength) return null
    val end =
        if (endText.isEmpty()) totalLength - 1L
        else (endText.toLongOrNull() ?: return null).coerceAtMost(totalLength - 1L)
    if (end < start) return null
    return HttpByteRange(start, end)
}

internal fun pickLocalLanIp(remoteHost: String): String {
    // Route lookup via unconnected UDP connect finds the exact interface facing the TV.
    runCatching {
        DatagramSocket().use { probe ->
            probe.connect(InetAddress.getByName(remoteHost), 1900)
            val addr = probe.localAddress
            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress) {
                return addr.hostAddress.orEmpty()
            }
        }
    }
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
    while (interfaces != null && interfaces.hasMoreElements()) {
        val nif = interfaces.nextElement()
        if (!nif.isUp || nif.isLoopback) continue
        val addrs = nif.inetAddresses
        while (addrs.hasMoreElements()) {
            val addr = addrs.nextElement()
            if (addr is Inet4Address && addr.isSiteLocalAddress) {
                return addr.hostAddress.orEmpty()
            }
        }
    }
    throw IOException("未找到局域网 IP 地址，请确认设备已连接同一 Wi-Fi")
}

internal fun randomCastToken(): String {
    val bytes = ByteArray(16)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

/**
 * Ephemeral LAN-only HTTP Range server exposing a single playback descriptor under an
 * unguessable per-session token. Never reveals NAS/WebDAV credentials.
 */
internal class LocalCastServer(
    private val length: Long,
    private val videoExt: String,
    private val readAt: (Long, ByteArray, Int, Int) -> Int,
    private val subtitleBytes: ByteArray? = null,
    private val subtitleExt: String? = null,
    private val bindAddress: InetAddress? = null,
) : Closeable {
    val token = randomCastToken()
    private val server =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, 0))
        }
    val port: Int = server.localPort
    private val videoPath = "/$token/video.${videoExt.ifBlank { "mp4" }}"
    private val subtitlePath =
        if (subtitleBytes != null && !subtitleExt.isNullOrBlank()) "/$token/sub.$subtitleExt"
        else null
    private val clients = CopyOnWriteArraySet<Socket>()
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var closed = false

    private val acceptThread =
        Thread({ acceptLoop() }, "yingliu-cast-http").apply {
            isDaemon = true
            start()
        }

    fun videoUrl(host: String): String = "http://$host:$port$videoPath"

    fun subtitleUrl(host: String): String? = subtitlePath?.let { "http://$host:$port$it" }

    private fun isAllowedClient(addr: InetAddress?): Boolean {
        if (addr == null) return false
        return addr.isLoopbackAddress ||
            addr.isSiteLocalAddress ||
            addr.isLinkLocalAddress ||
            (addr.address.size == 16 && (addr.address[0].toInt() and 0xfe) == 0xfc)
    }

    private fun acceptLoop() {
        while (!closed) {
            val socket =
                try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
            if (closed || !isAllowedClient(socket.inetAddress)) {
                runCatching { socket.close() }
                continue
            }
            clients.add(socket)
            pool.execute {
                try {
                    handleClient(socket)
                } catch (_: Exception) {
                } finally {
                    clients.remove(socket)
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 15_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase(Locale.ROOT)
        val path = parts[1].substringBefore('?')
        var rangeHeader: String? = null
        var lines = 0
        while (lines++ < 64) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) {
                rangeHeader = line.substringAfter(':').trim()
            }
        }
        val out = socket.getOutputStream()
        if (method != "GET" && method != "HEAD") {
            sendSimple(out, "405 Method Not Allowed")
            return
        }
        if (subtitlePath != null && path == subtitlePath && subtitleBytes != null) {
            serveBytes(out, subtitleBytes, "text/plain; charset=utf-8", method == "HEAD")
            return
        }
        if (path != videoPath) {
            sendSimple(out, "404 Not Found")
            return
        }
        val mime = videoMimeForExtension(videoExt)
        val headOnly = method == "HEAD"
        if (rangeHeader != null) {
            val range = parseHttpRange(rangeHeader, length)
            if (range == null) {
                out.write(
                    ("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */$length\r\n" +
                            "Connection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                out.flush()
                return
            }
            val count = range.end - range.start + 1L
            out.write(
                ("HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Type: $mime\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Content-Range: bytes ${range.start}-${range.end}/$length\r\n" +
                        "Content-Length: $count\r\n" +
                        "transferMode.dlna.org: Streaming\r\n" +
                        "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                        "Connection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            out.flush()
            if (!headOnly) streamRange(out, range.start, count)
        } else {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: $mime\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Content-Length: $length\r\n" +
                        "transferMode.dlna.org: Streaming\r\n" +
                        "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                        "Connection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            out.flush()
            if (!headOnly) streamRange(out, 0L, length)
        }
    }

    private fun serveBytes(out: OutputStream, data: ByteArray, mime: String, headOnly: Boolean) {
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $mime\r\n" +
                    "Content-Length: ${data.size}\r\n" +
                    "Connection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII)
        )
        if (!headOnly) out.write(data)
        out.flush()
    }

    private fun sendSimple(out: OutputStream, status: String) {
        out.write(
            ("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII)
        )
        out.flush()
    }

    private fun streamRange(out: OutputStream, start: Long, count: Long) {
        val buf = ByteArray(128 * 1024)
        var pos = start
        var remaining = count
        while (!closed && remaining > 0L) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = readAt(pos, buf, 0, want)
            if (n <= 0) break
            out.write(buf, 0, n)
            pos += n
            remaining -= n
        }
        out.flush()
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        pool.shutdownNow()
        acceptThread.interrupt()
    }
}

internal fun pfdPositionalReader(fd: ParcelFileDescriptor): (Long, ByteArray, Int, Int) -> Int {
    val fileDesc = fd.fileDescriptor
    return { offset, buf, dstOff, size ->
        Os.pread(fileDesc, buf, dstOff, size, offset)
    }
}
