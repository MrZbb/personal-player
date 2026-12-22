package app.yingliu.player

import android.content.Context
import androidx.compose.runtime.*
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia

/** Store a selection by language and label, never by LibVLC's per-file stream id. */
internal data class TrackChoice(val language: String, val name: String, val index: Int)

private val numberedTrack = Regex("""(?i)(?:\btrack\s*\d+|轨道\s*\d+|sub-\d+)[\s.:-]*""")
private val languages =
    mapOf(
        "zh" to Regex("""中文|简体|繁体|简中|繁中|普通话|国语|chinese|\b(?:zho|chi|zh|cmn|chs|cht)\b"""),
        "ja" to Regex("""日语|日文|日本語|japanese|\b(?:ja|jpn)\b"""),
        "en" to Regex("""英文|英语|english|\b(?:en|eng)\b"""),
        "ko" to Regex("""韩语|韩文|korean|\b(?:ko|kor)\b"""),
        "yue" to Regex("""粤语|廣東話|cantonese|\byue\b"""),
        "fr" to Regex("""法语|french|\b(?:fr|fre|fra)\b"""),
        "de" to Regex("""德语|german|\b(?:de|deu|ger)\b"""),
        "es" to Regex("""西班牙语|spanish|\b(?:es|spa)\b"""),
    )

internal fun trackChoice(index: Int, name: String?, tag: String? = null): TrackChoice {
    val title = name.orEmpty().lowercase(Locale.ROOT).replace(numberedTrack, "").trim()
    val code = tag.orEmpty().lowercase(Locale.ROOT).takeUnless { it == "und" }.orEmpty()
    val language =
        languages.entries.find { it.value.containsMatchIn(code) }?.key
            ?: code.ifEmpty {
                languages.entries.find { it.value.containsMatchIn(title) }?.key.orEmpty()
            }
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
            val language = metadata[track.id]?.language
            val title = track.name?.takeIf { it.isNotBlank() } ?: "轨道 ${i+1}"
            PlayerTrack(track.id, title, trackChoice(i, title, language))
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

internal data class WatchPrefs(
    val skip: SkipTimes = SkipTimes(),
    val speed: Float = 1f,
    val audio: TrackChoice? = null,
    val subtitle: TrackChoice? = null,
    val audioDelayMs: Long = 0,
    val subtitleDelayMs: Long = 0,
)

internal val captionColors = listOf(0xffffff, 0xffdf74, 0x91efff, 0x88f4bb)

internal data class CaptionStyle(
    val color: Int = 0,
    val background: Boolean = false,
    val outline: Boolean = true,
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
            store.getFloat("$key.speed", 1f),
            choice("audio"),
            choice("sub"),
            store.getLong("$key.audioDelay", 0),
            store.getLong("$key.subDelay", 0),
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
            .apply()
    }
}

internal data class SleepTimer(val deadline: Long = 0, val endOfEpisode: Boolean = false) {
    fun expired(elapsed: Long) = deadline > 0 && elapsed >= deadline

    fun allowsNext(elapsed: Long) = !endOfEpisode && !expired(elapsed)
}
