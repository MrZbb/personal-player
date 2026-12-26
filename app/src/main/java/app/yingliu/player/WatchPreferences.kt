package app.yingliu.player

import android.content.Context
import androidx.compose.runtime.*
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia

enum class PlayMode(val id: String, val label: String) {
    NEXT("next", "自动连播"),
    PAUSE("pause", "播完停止"),
    LOOP_ONE("loop_one", "单集循环"),
    LOOP_ALL("loop_all", "列表循环");

    companion object {
        fun fromId(id: String?, autoFallback: Boolean = true): PlayMode =
            entries.firstOrNull { it.id == id } ?: if (autoFallback) NEXT else PAUSE
    }
}

enum class AudioEqMode(val id: String, val label: String) {
    ORIGINAL("original", "原始音效"),
    VOICE_BOOST("voice", "人声增强（夜间）"),
    BASS_BOOST("bass", "低音增强");

    companion object {
        fun fromId(id: String?): AudioEqMode = entries.firstOrNull { it.id == id } ?: ORIGINAL
    }
}

internal val playbackRates = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 3.5f, 4f, 5f)
internal val boostRates = listOf(2f, 3f, 4f, 5f)
internal val seekSteps = listOf(5, 10, 15, 30)

internal val preferredSubLangOptions =
    listOf(
        "zh" to "中文优先",
        "en" to "英语优先",
        "ja" to "日语优先",
        "" to "跟随视频默认",
        "off" to "默认关闭",
    )

internal val preferredAudioLangOptions =
    listOf(
        "" to "跟随视频默认",
        "zh" to "中文 / 国语",
        "yue" to "粤语",
        "ja" to "日语",
        "en" to "英语",
    )

internal fun rateText(rate: Float): String {
    val rounded = rate.toInt()
    return if (abs(rate - rounded) < 0.001f) "${rounded}×"
    else String.format(Locale.ROOT, "%.2f", rate).trimEnd('0').trimEnd('.') + "×"
}

/** Store a selection by language and label, never by LibVLC's per-file stream id. */
internal data class TrackChoice(val language: String, val name: String, val index: Int)

private val numberedTrack = Regex("""(?i)(?:\btrack\s*\d+|轨道\s*\d+|sub-\d+)[\s.:-]*""")
private val languages =
    mapOf(
        "zh" to
            Regex(
                """中文|简体|繁体|简中|繁中|简英|繁英|中英|双语|普通话|国语|chinese|\b(?:zho|chi|zh|cmn|chs|cht|hans|hant|sc|tc|gb|big5)\b"""
            ),
        "ja" to Regex("""日语|日文|日本語|japanese|\b(?:ja|jpn)\b"""),
        "en" to Regex("""英文|英语|english|\b(?:en|eng)\b"""),
        "ko" to Regex("""韩语|韩文|korean|\b(?:ko|kor)\b"""),
        "yue" to Regex("""粤语|廣東話|cantonese|\byue\b"""),
        "fr" to Regex("""法语|french|\b(?:fr|fre|fra)\b"""),
        "de" to Regex("""德语|german|\b(?:de|deu|ger)\b"""),
        "es" to Regex("""西班牙语|spanish|\b(?:es|spa)\b"""),
    )

private val simplifiedZh =
    Regex("""(?i)简体|简中|简英|简日|简繁|\b(?:zh[-_]?hans|zh[-_]?cn|hans|chs|sc|gb)\b""")
private val traditionalZh =
    Regex("""(?i)繁体|繁中|繁英|繁日|\b(?:zh[-_]?hant|zh[-_]?tw|zh[-_]?hk|hant|cht|tc|big5)\b""")
private val bilingualZh = Regex("""(?i)双语|中英|简英|繁英|bilingual|chs\s*[&+_.-]\s*eng""")

internal fun trackChoice(index: Int, name: String?, tag: String? = null): TrackChoice {
    val title = name.orEmpty().lowercase(Locale.ROOT).replace(numberedTrack, "").trim()
    val code = tag.orEmpty().lowercase(Locale.ROOT).takeUnless { it == "und" }.orEmpty()
    val language =
        languages.entries.find { it.value.containsMatchIn(code) }?.key
            ?: languages.entries.find { it.value.containsMatchIn(title) }?.key
            ?: code
    return TrackChoice(language, title, index)
}

internal fun TrackChoice.match(available: List<TrackChoice>): TrackChoice? {
    if (index < 0) return null
    val matches =
        if (language.isBlank()) available else available.filter { it.language == language }
    if (name.isNotEmpty())
        matches
            .filter { it.name == name }
            .minByOrNull { abs(it.index - index) }
            ?.let {
                return it
            }
    // An unknown or missing language must not silently select a different known language.
    return if (language.isNotBlank()) matches.minByOrNull { abs(it.index - index) }
    else available.find { it.index == index && it.language.isEmpty() }
}

internal fun chineseTrackScore(choice: TrackChoice): Int {
    if (choice.language != "zh") return -1
    var score = 10
    val text = choice.name
    if (simplifiedZh.containsMatchIn(text)) score += 20
    else if (traditionalZh.containsMatchIn(text)) score -= 4
    if (bilingualZh.containsMatchIn(text)) score += 5
    return score
}

/** Pick the best matching track for a global preferred language (e.g. Simplified Chinese first). */
internal fun pickPreferredTrack(
    available: List<TrackChoice>,
    preferredLang: String,
): TrackChoice? {
    if (preferredLang.isBlank() || preferredLang == "off") return null
    val matches = available.filter { it.language == preferredLang }
    if (matches.isEmpty()) return null
    if (preferredLang == "zh") {
        return matches.maxWithOrNull(
            compareBy<TrackChoice> { chineseTrackScore(it) }.thenByDescending { -it.index }
        )
    }
    return matches.first()
}

/** Select the initial external sidecar subtitle index (-1 means do not auto-select). */
internal fun pickPreferredSidecarIndex(
    fileNames: List<String>,
    saved: TrackChoice?,
    preferredLang: String,
): Int {
    if (fileNames.isEmpty()) return -1
    val choices = fileNames.mapIndexed { i, name -> trackChoice(i, name) }
    if (saved != null) {
        if (saved.index < 0) return -1
        saved.match(choices)?.let { return it.index }
    }
    if (preferredLang == "off") return -1
    if (preferredLang.isNotBlank()) {
        pickPreferredTrack(choices, preferredLang)?.let { return it.index }
    }
    return 0
}

internal data class PlayerTrack(val id: Int, val title: String, val choice: TrackChoice)

internal fun MediaPlayer.tracks(subtitles: Boolean): List<PlayerTrack> {
    val media = media
    val kind = if (subtitles) IMedia.Track.Type.Text else IMedia.Track.Type.Audio
    val metadata =
        try {
            if (media == null) emptyMap()
            else
                (0 until media.trackCount)
                    .mapNotNull { media.getTrack(it) }
                    .filter { it.type == kind }
                    .associateBy { it.id }
        } finally {
            media?.release()
        }
    return (if (subtitles) spuTracks else audioTracks)
        .orEmpty()
        .filter { it.id >= 0 }
        .mapIndexed { i, track ->
            val meta = metadata[track.id]
            val language = meta?.language
            val desc = meta?.description?.takeIf { it.isNotBlank() }
            val title =
                track.name?.takeIf { it.isNotBlank() }
                    ?: desc
                    ?: "轨道 ${i + 1}"
            val labelForChoice = listOfNotNull(title, desc).joinToString(" ")
            PlayerTrack(track.id, title, trackChoice(i, labelForChoice, language))
        }
}

internal data class SkipTimes(val intro: Int = 0, val outro: Int = 0) {
    fun validFor(lengthMs: Long) =
        intro in 0..1800 && outro in 0..1800 && (intro + outro) * 1000L < lengthMs

    fun shouldSkipIntro(start: Long, position: Long, lengthMs: Long) =
        intro > 0 && start == 0L && position < intro * 1000L && validFor(lengthMs)

    fun nearCredits(position: Long, lengthMs: Long, rate: Float) =
        outro > 0 &&
            validFor(lengthMs) &&
            position >= intro * 1000L &&
            lengthMs - position <= outro * 1000L + (5000 * rate).toLong()
}

internal data class AbLoop(val startMs: Long = -1L, val endMs: Long = -1L) {
    val hasStart
        get() = startMs >= 0L

    val active
        get() = startMs >= 0L && endMs > startMs + 500L

    fun shouldJump(positionMs: Long) = active && positionMs >= endMs
}

internal data class VideoChapter(val index: Int, val name: String, val startMs: Long, val durationMs: Long)

internal data class WatchPrefs(
    val skip: SkipTimes = SkipTimes(),
    val speed: Float = 1f,
    val audio: TrackChoice? = null,
    val subtitle: TrackChoice? = null,
    val audioDelayMs: Long = 0,
    val subtitleDelayMs: Long = 0,
    val audioEq: AudioEqMode = AudioEqMode.ORIGINAL,
)

internal val captionColors = listOf(0xffffff, 0xffdf74, 0x91efff, 0x88f4bb)
internal val captionMargins = listOf(10, 40, 85, 140)
internal val captionMarginLabels = listOf("贴底", "默认", "偏高", "高")

internal data class CaptionStyle(
    val color: Int = 0,
    val background: Boolean = false,
    val outline: Boolean = true,
    val margin: Int = 1,
    val encoding: SubtitleEncoding = SubtitleEncoding.AUTO,
)

internal val Entry.preferenceKey: String
    get() {
        val group = episodeInfo()?.let { "series:${it.groupKey}" } ?: "folder:${parent(path)}"
        return UUID.nameUUIDFromBytes("$source/$group".toByteArray()).toString()
    }

/** Remembered across fresh players in a queue. Private profiles never reach disk. */
internal class WatchSession(context: Context) {
    private val store = context.getSharedPreferences("watch", Context.MODE_PRIVATE)
    private val temporary = mutableMapOf<String, WatchPrefs>()
    var sleep by mutableStateOf(SleepTimer())
    var remaining by mutableLongStateOf(0L)
    var captionStyle by
        mutableStateOf(
            CaptionStyle(
                store.getInt("color", 0).coerceIn(captionColors.indices),
                store.getBoolean("background", false),
                store.getBoolean("outline", true),
                store.getInt("margin", 1).coerceIn(captionMargins.indices),
                SubtitleEncoding.fromId(store.getString("encoding", null)),
            )
        )
        private set

    fun setStyle(style: CaptionStyle) {
        captionStyle = style
        store
            .edit()
            .putInt("color", style.color)
            .putBoolean("background", style.background)
            .putBoolean("outline", style.outline)
            .putInt("margin", style.margin)
            .putString("encoding", style.encoding.id)
            .apply()
    }

    fun read(key: String, sensitive: Boolean): WatchPrefs {
        if (sensitive) return temporary[key] ?: WatchPrefs()
        fun choice(tag: String): TrackChoice? =
            if (!store.contains("$key.$tag")) null
            else
                TrackChoice(
                    store.getString("$key.$tag.lang", null).orEmpty(),
                    store.getString("$key.$tag.name", null).orEmpty(),
                    store.getInt("$key.$tag", -1),
                )
        return WatchPrefs(
            SkipTimes(store.getInt("$key.intro", 0), store.getInt("$key.outro", 0)),
            store.getFloat("$key.speed", 1f).coerceIn(0.5f, 5f),
            choice("audio"),
            choice("sub"),
            store.getLong("$key.audioDelay", 0),
            store.getLong("$key.subDelay", 0),
            AudioEqMode.fromId(store.getString("$key.eq", null)),
        )
    }

    fun write(key: String, sensitive: Boolean, prefs: WatchPrefs) {
        if (sensitive) {
            temporary[key] = prefs
            return
        }
        val editor = store.edit()
        fun choice(tag: String, choice: TrackChoice?) {
            if (choice == null)
                editor.remove("$key.$tag").remove("$key.$tag.lang").remove("$key.$tag.name")
            else
                editor
                    .putInt("$key.$tag", choice.index)
                    .putString("$key.$tag.lang", choice.language)
                    .putString("$key.$tag.name", choice.name.take(160))
        }
        choice("audio", prefs.audio)
        choice("sub", prefs.subtitle)
        editor
            .putInt("$key.intro", prefs.skip.intro)
            .putInt("$key.outro", prefs.skip.outro)
            .putFloat("$key.speed", prefs.speed)
            .putLong("$key.audioDelay", prefs.audioDelayMs)
            .putLong("$key.subDelay", prefs.subtitleDelayMs)
            .putString("$key.eq", prefs.audioEq.id)
            .apply()
    }
}

internal data class SleepTimer(val deadline: Long = 0, val endOfEpisode: Boolean = false) {
    fun expired(elapsed: Long) = deadline > 0 && elapsed >= deadline

    fun allowsNext(elapsed: Long) = !endOfEpisode && !expired(elapsed)
}
