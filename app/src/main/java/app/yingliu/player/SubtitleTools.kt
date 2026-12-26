package app.yingliu.player

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

enum class SubtitleEncoding(val id: String, val label: String, val vlcName: String?) {
    AUTO("auto", "自动识别", null),
    UTF8("utf8", "UTF-8", "UTF-8"),
    GB18030("gb18030", "GB18030（简体）", "GB18030"),
    BIG5("big5", "Big5（繁体）", "Big5"),
    SHIFT_JIS("sjis", "Shift-JIS（日文）", "Shift_JIS"),
    EUC_KR("euckr", "EUC-KR（韩文）", "EUC-KR");

    companion object {
        fun fromId(id: String?): SubtitleEncoding =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

private val subtitleSubdirNames = setOf("subs", "subtitles", "sub", "subtitle", "字幕")

internal fun isSubtitleSubdir(name: String): Boolean =
    name.trim().lowercase(Locale.ROOT) in subtitleSubdirNames

internal fun isValidUtf8(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Boolean {
    if (length <= 0) return true
    val decoder =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching {
        decoder.decode(ByteBuffer.wrap(bytes, offset, length))
        true
    }.getOrDefault(false)
}

/**
 * Normalize text subtitle bytes to UTF-8 so LibVLC renders GBK/GB18030/Big5/UTF-16 files
 * cleanly without mojibake.
 */
internal fun decodeSubtitleBytes(
    bytes: ByteArray,
    encoding: SubtitleEncoding = SubtitleEncoding.AUTO,
): ByteArray {
    if (bytes.isEmpty()) return bytes
    // UTF-8 BOM
    if (
        bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
    ) {
        return if (encoding == SubtitleEncoding.AUTO || encoding == SubtitleEncoding.UTF8) {
            if (isValidUtf8(bytes, 3, bytes.size - 3)) bytes.copyOfRange(3, bytes.size) else bytes
        } else {
            transcode(bytes.copyOfRange(3, bytes.size), encoding.vlcName)
        }
    }
    // UTF-16 LE / BE BOM
    if (bytes.size >= 2) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFE) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE).toByteArray(Charsets.UTF_8)
        }
        if (b0 == 0xFE && b1 == 0xFF) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE).toByteArray(Charsets.UTF_8)
        }
    }
    if (encoding != SubtitleEncoding.AUTO) {
        return transcode(bytes, encoding.vlcName)
    }
    if (isValidUtf8(bytes)) return bytes
    // Fallback to GB18030 (superset of GBK/GB2312) for non-UTF8 Chinese subtitles.
    return transcode(bytes, "GB18030")
}

private fun transcode(bytes: ByteArray, charsetName: String?): ByteArray {
    if (charsetName == null || charsetName.equals("UTF-8", ignoreCase = true)) return bytes
    val charset = runCatching { Charset.forName(charsetName) }.getOrNull() ?: return bytes
    return String(bytes, charset).toByteArray(Charsets.UTF_8)
}

internal fun subtitleCacheNameFromPath(video: String, subName: String, index: Int): String {
    require(index in 0..15 && subName.ext() in subExt)
    val baseStem = video.stem()
    val subStem = subName.stem()
    val rawTag =
        if (subStem.lowercase(Locale.ROOT).startsWith(baseStem.lowercase(Locale.ROOT))) {
            subStem.drop(baseStem.length)
        } else {
            subStem
        }
    val tag =
        rawTag
            .take(48)
            .filter { it.isLetterOrDigit() || it in ".-_" || it.code > 127 }
            .trim('.', '-', '_')
    return "sub-$index" + (if (tag.isEmpty()) "" else ".$tag") + ".${subName.ext()}"
}
