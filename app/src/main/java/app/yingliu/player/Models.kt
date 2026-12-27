package app.yingliu.player

import java.net.URI
import java.util.Locale
import java.util.UUID

enum class SourceKind(val label: String) {
    SMB("SMB"),
    DAV("WebDAV"),
    EMBY("Emby"),
    LOCAL("本地 / U 盘"),
    FTP("FTP"),
    NFS("NFS"),
}

data class Source(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 445,
    val share: String,
    val root: String = "",
    val user: String = "",
    val domain: String = "",
    val kind: SourceKind = SourceKind.SMB,
)

fun Source.endpoint() =
    when (kind) {
        SourceKind.SMB -> smbEndpoint(host, port)
        SourceKind.LOCAL -> kind.label
        else -> "$domain://${if (':' in host) "[$host]" else host}:$port"
    }

internal fun smbEndpoint(host: String, port: Int): String {
    val address = if (':' in host) "[$host]" else host
    return if (port == 445) address else "$address:$port"
}

fun sourceFromInput(
    id: String?,
    label: String,
    address: String,
    path: String,
    user: String,
    domain: String,
    port: String = "",
): Source {
    val url =
        address
            .trim()
            .replace('\\', '/')
            .removePrefix("//")
            .replaceFirst(Regex("^smb://", RegexOption.IGNORE_CASE), "")
    val authority = url.substringBefore('/')
    require(!authority.endsWith(':') && "://" !in url) { "请使用 SMB 地址，例如 smb://192.168.1.20/Media" }
    val uri = runCatching { URI("smb://$authority") }.getOrNull()
    require(
        uri?.host != null &&
            uri.rawUserInfo == null &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    ) {
        "请填写 IP 或主机名，账号请在下方单独填写"
    }
    val host = uri!!.host.removeSurrounding("[", "]")
    val customPort = port.trim()
    require(customPort.isEmpty() || uri.port == -1) { "地址已包含端口，请清空高级设置中的端口" }
    val resolvedPort =
        when {
            customPort.isNotEmpty() -> customPort.toIntOrNull() ?: 0
            uri.port != -1 -> uri.port
            else -> 445
        }
    require(resolvedPort in 1..65535) { "端口应在 1 到 65535 之间" }
    val parts =
        (url.substringAfter('/', "") + "/" + path.trim().replace('\\', '/')).split('/').filter {
            it.isNotBlank()
        }
    require(parts.all(::validSegment)) { "共享路径包含无效目录" }
    val share = parts.firstOrNull().orEmpty()
    val account = user.trim().substringAfterLast('\\')
    return Source(
        id ?: UUID.randomUUID().toString(),
        label.trim().ifEmpty { if (share.isEmpty()) host else "$host · $share" },
        host,
        resolvedPort,
        share,
        parts.drop(1).joinToString("/"),
        account,
        if (account.isEmpty()) ""
        else domain.trim().ifEmpty { user.trim().substringBeforeLast('\\', "") },
    )
}

val movieExt =
    setOf(
        "mp4",
        "mkv",
        "m4v",
        "avi",
        "mov",
        "webm",
        "ts",
        "m2ts",
        "mts",
        "wmv",
        "flv",
        "mpg",
        "mpeg",
        "vob",
        "rmvb",
        "3gp",
        "asf",
        "iso",
        "ogv",
        "mxf",
    )
val subExt = setOf("ass", "srt", "ssa", "vtt")

fun String.ext() = substringAfterLast('.', "").lowercase(Locale.ROOT)

fun String.stem() = substringBeforeLast('.', this)

fun join(folder: String, name: String) = if (folder.isBlank()) name else "$folder/$name"

fun parent(path: String) = path.substringBeforeLast('/', "")

internal fun validSegment(name: String) =
    name.isNotBlank() &&
        name != "." &&
        name != ".." &&
        name.none { it.isISOControl() || it in "/\\:*?\"<>|" }

internal fun validMediaSegment(name: String) =
    name.isNotBlank() &&
        name != "." &&
        name != ".." &&
        name.none { it.isISOControl() || it in "/\\" }

fun Source.allows(path: String) =
    (root.isEmpty() || path == root || path.startsWith("$root/")) &&
        (path.isEmpty() ||
            path.split('/').all {
                if (kind == SourceKind.SMB) validSegment(it) else validMediaSegment(it)
            })

fun Source.isServerRoot(path: String) = kind == SourceKind.SMB && share.isEmpty() && path.isEmpty()

// A server-wide connection stores the share in the first path segment. A direct
// connection keeps its existing share-relative keys, including any start folder.
data class RemotePath(val share: String, val relative: String) {
    val fullPath
        get() = if (relative.isEmpty()) share else join(share, relative)

    val smbPath
        get() = relative.replace('/', '\\')
}

fun Source.remotePath(path: String): RemotePath {
    require(kind == SourceKind.SMB && allows(path) && !isServerRoot(path))
    val remote =
        if (share.isEmpty()) RemotePath(path.substringBefore('/'), path.substringAfter('/', ""))
        else RemotePath(share, path)
    require(validSegment(remote.share))
    return remote
}

internal fun visibleShares(items: List<Pair<String, Int>>) =
    items
        .filter { (name, type) -> type == 0 && validSegment(name) && !name.endsWith('$') }
        .map { it.first }
        .distinctBy { it.lowercase(Locale.ROOT) }

internal fun Source.canDelete(video: Entry): Boolean =
    kind == SourceKind.SMB &&
        video.source == id &&
        !video.folder &&
        !video.hidden &&
        video.name.ext() in movieExt &&
        allows(video.path) &&
        video.path != root &&
        (share.isNotEmpty() || '/' in video.path) &&
        join(share, video.path).split('/').all { segment ->
            validSegment(segment) &&
                !segment.endsWith(' ') &&
                !segment.endsWith('.') &&
                segment.none { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        }

internal fun Entry.matchesRemote(size: Long, modified: Long) =
    this.size == size && this.modified == modified

internal fun Source.indexPathFor(origin: Source, remote: RemotePath): String? {
    if (kind != SourceKind.SMB || origin.kind != SourceKind.SMB) return null
    if (!host.equals(origin.host, ignoreCase = true) || port != origin.port) return null
    val key =
        when {
            share.isEmpty() -> remote.fullPath
            share.equals(remote.share, ignoreCase = true) -> remote.relative
            else -> return null
        }
    return key.takeIf { allows(it) }
}

fun isSidecar(video: String, name: String): Boolean {
    val prefix = video.stem().lowercase(Locale.ROOT)
    val sub = name.stem().lowercase(Locale.ROOT)
    return name.ext() in subExt &&
        (prefix == sub || listOf(".", "_", "-", " ").any { sub.startsWith(prefix + it) })
}

data class Entry(
    val source: String,
    val path: String,
    val folder: Boolean = false,
    val size: Long = 0,
    val modified: Long = 0,
    val duration: Long = 0,
    val progress: Long = 0,
    val watched: Long = 0,
    val favorite: Boolean = false,
    val title: String = "",
    val description: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val artwork: String = "",
    val poster: String = "",
    val hidden: Boolean = false,
    val film: FilmInfo = FilmInfo(),
    val addedAt: Long = 0,
    val embeddedSubs: Subtitles = Subtitles.UNKNOWN,
) {
    val name
        get() = path.substringAfterLast('/')

    val key
        get() = "$source:$path"

    val display
        get() =
            title.ifEmpty {
                if (folder) name
                else
                    name
                        .stem()
                        .replace(
                            Regex(
                                """(?i)[. _-]+(2160p|1080p|720p|UHD|BluRay|WEB-DL|x26[45])\b.*"""
                            ),
                            "",
                        )
                        .replace('.', ' ')
            }

    val completed
        get() = duration > 0 && progress >= duration

    val fraction
        get() = if (duration > 0) (progress.toFloat() / duration).coerceIn(0f, 1f) else 0f

    val resolution
        get() =
            when {
                width >= 3800 || height >= 2100 -> "4K"
                width >= 2500 || height >= 1400 -> "2K"
                width >= 1900 || height >= 1060 -> "1080P"
                width >= 1250 || height >= 700 -> "720P"
                height > 0 -> "${height}P"
                else -> name.ext().uppercase(Locale.ROOT)
            }

    internal val parsedEpisode: EpisodeInfo? by
        lazy(LazyThreadSafetyMode.PUBLICATION) { parseEpisodeInfo() }

    val series
        get() = parsedEpisode != null || "剧集" in path || "电视剧" in path
}

fun clock(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600)
        String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
    else String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
}

fun sizeText(size: Long) =
    when {
        size >= 1073741824L -> String.format(Locale.ROOT, "%.1f GB", size / 1073741824.0)
        size >= 1048576 -> String.format(Locale.ROOT, "%.1f MB", size / 1048576.0)
        else -> "${size/1024} KB"
    }

enum class Sort(val label: String) {
    Name("名称"),
    Newest("最近更新"),
    Large("文件大小"),
    Longest("视频时长"),
}

fun List<Entry>.ordered(sort: Sort, byTitle: Boolean = false): List<Entry> {
    val number = Regex("""\d+""")
    val keys = HashMap<Entry, String>()
    val byName =
        compareBy<Entry> { item ->
            keys.getOrPut(item) {
                (if (byTitle) item.display else item.name).lowercase(Locale.ROOT).replace(number) { n -> n.value.padStart(12, '0') }
            }
        }
    val order =
        when (sort) {
            Sort.Name -> byName
            Sort.Newest -> compareByDescending<Entry> { it.modified }.then(byName)
            Sort.Large -> compareByDescending<Entry> { it.size }.then(byName)
            Sort.Longest -> compareByDescending<Entry> { it.duration }.then(byName)
        }
    return sortedWith(compareByDescending<Entry> { it.folder }.then(order))
}
