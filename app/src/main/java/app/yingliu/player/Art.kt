package app.yingliu.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.util.Xml
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.xmlpull.v1.XmlPullParser

fun readBitmap(bytes: ByteArray, max: Int = 1080): Bitmap? {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
    if (info.outWidth <= 0 || info.outHeight <= 0) return null
    val options = BitmapFactory.Options()
    while (maxOf(info.outWidth, info.outHeight) / options.inSampleSize > max * 1.5) options
        .inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

internal data class ArtFiles(val nfo: Entry?, val poster: Entry?, val backdrop: Entry?) {
    fun signature(item: Entry) = directorySignature(listOfNotNull(item, nfo, poster, backdrop))
}

internal fun Entry.artFiles(siblings: Map<String, Entry>, single: Boolean): ArtFiles {
    val stem = name.stem().lowercase()
    fun picture(vararg names: String): Entry? =
        names.firstNotNullOfOrNull { name ->
            listOf("jpg", "jpeg", "png", "webp").firstNotNullOfOrNull { siblings["$name.$it"] }
        }
    return ArtFiles(
        siblings["$stem.nfo"] ?: if (single) siblings["movie.nfo"] else null,
        picture("$stem-poster", stem) ?: if (single) picture("poster", "folder") else null,
        picture("$stem-fanart", "$stem-thumb")
            ?: if (single) picture("fanart", "backdrop") else null,
    )
}

class Art(private val ctx: Context) {
    private val dir = File(ctx.cacheDir, "covers").apply { mkdirs() }

    fun cached(path: String) = path.isNotEmpty() && File(dir, path).isFile

    fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var size = files.sumOf { it.length() }
        for (f in files) {
            if (size < 180L * 1024 * 1024) break
            val len = f.length()
            if (f.delete()) size -= len
        }
    }

    fun remove(id: String) {
        dir.listFiles()?.filter { it.name.startsWith("$id-") }?.forEach { it.delete() }
    }

    fun remove(item: Entry) {
        for (name in listOf(item.artwork, item.poster)) {
            if (name.startsWith("${item.source}-") && validSegment(name)) File(dir, name).delete()
        }
    }

    private fun store(item: Entry, kind: String, bitmap: Bitmap): String {
        val suffix =
            MessageDigest.getInstance("SHA-256")
                .digest("${item.path}:${item.modified}:${item.size}".toByteArray())
                .take(12)
                .joinToString("") { "%02x".format(it) }
        val file = File(dir, "${item.source}-$suffix-$kind.jpg")
        val tmp = File.createTempFile("cover", ".tmp", dir)
        try {
            tmp.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it)) }
            check(tmp.renameTo(file))
        } finally {
            tmp.delete()
            bitmap.recycle()
        }
        return file.name
    }

    internal fun inspect(share: Share, item: Entry, files: ArtFiles): Entry {
        val meta =
            files.nfo?.let { runCatching { parseNfo(share.small(it, 1024 * 1024)) }.getOrNull() }
        fun cover(entry: Entry?, kind: String) =
            entry?.let {
                runCatching {
                        readBitmap(share.small(it, 10 * 1024 * 1024))?.let { bmp ->
                            store(item, kind, bmp)
                        }
                    }
                    .getOrNull()
            }
        val poster = cover(files.poster, "p")
        var backdrop = cover(files.backdrop, "b")
        var duration = item.duration
        var width = item.width
        var height = item.height
        // Leave unchanged video data alone on rescans, even when an NFO/poster was added.
        if (backdrop == null && item.artwork.endsWith("-t.jpg") && cached(item.artwork))
            backdrop = item.artwork
        if (duration == 0L || width == 0 || backdrop == null)
            runCatching {
                share.open(item.path).use { file ->
                    var remaining = 12 * 1024 * 1024
                    val window =
                        ReadWindow(file.length, 256 * 1024) { at, buffer, size ->
                            if (remaining <= 0) throw IOException("Thumbnail budget")
                            file.read(buffer, at, 0, minOf(size, remaining)).also {
                                remaining -= it
                            }
                        }
                    val data =
                        object : MediaDataSource() {
                            override fun close() = Unit

                            override fun getSize() = file.length

                            override fun readAt(
                                position: Long,
                                buffer: ByteArray,
                                offset: Int,
                                size: Int,
                            ): Int {
                                if (position >= file.length || position < 0) return -1
                                return try {
                                    window.read(position, buffer, offset, size)
                                } catch (e: Exception) {
                                    -1
                                }
                            }
                        }
                    val reader = MediaMetadataRetriever()
                    try {
                        reader.setDataSource(data)
                        duration =
                            reader
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                ?.toLongOrNull() ?: duration
                        width =
                            reader
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                                ?.toIntOrNull() ?: width
                        height =
                            reader
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                                ?.toIntOrNull() ?: height
                        if (backdrop == null && width > 0 && height > 0) {
                            val w = width.coerceAtMost(960)
                            val h = (w.toLong() * height / width).coerceIn(1, 1280).toInt()
                            val frame =
                                reader.getScaledFrameAtTime(
                                    minOf(20_000L, duration / 8) * 1000,
                                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                    w,
                                    h,
                                )
                            if (frame != null) backdrop = store(item, "t", frame)
                        }
                    } finally {
                        reader.release()
                    }
                }
            }
        return item.copy(
            duration = duration,
            width = width,
            height = height,
            artwork = backdrop ?: poster.orEmpty(),
            poster = poster.orEmpty(),
            title = meta?.first.orEmpty(),
            description = meta?.second.orEmpty(),
        )
    }

    private fun parseNfo(bytes: ByteArray): Pair<String, String> {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        p.setInput(bytes.inputStream(), null)
        var title = ""
        var plot = ""
        while (p.eventType != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG)
                when (p.name.lowercase()) {
                    "title" -> title = p.nextText().trim().take(160)
                    "plot" -> plot = p.nextText().trim().take(1500)
                }
            p.next()
        }
        return title to plot
    }
}
