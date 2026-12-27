package app.yingliu.player

import android.app.Application
import android.os.CancellationSignal
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.net.URI
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * The same directory can be mounted through a server, a share or a nested root. Use the complete
 * remote path, not the local connection id or login.
 */
internal fun Source.privacyKey(path: String): String {
    val address =
        when (kind) {
            SourceKind.LOCAL -> {
                // Standard Android storage trees use e.g. primary:Movies/Family as document ids.
                val uri = runCatching { URI(host) }.getOrNull()
                val tree = uri?.path?.substringAfter("/tree/", "")
                if (uri?.authority == null || tree.isNullOrBlank()) host
                else "${uri.authority}/${tree.replaceFirst(":", "/")}"
            }
            SourceKind.SMB -> "$host:$port"
            else -> "$domain/$host:$port"
        }
    val full =
        listOf(kind.name, address, share, path)
            .filter { it.isNotBlank() }
            .joinToString("/")
            .split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/")
    return Normalizer.normalize(full, Normalizer.Form.NFC).lowercase(Locale.ROOT)
}

internal fun String.underPrivacyRule(rule: String) =
    rule.isEmpty() || this == rule || startsWith("$rule/")

internal data class PrivateDirectory(
    val key: String,
    val sourceId: String,
    val path: String,
    val title: String,
)

internal fun readPrivacyRule(raw: String): PrivateDirectory =
    runCatching {
            val row = JSONObject(raw)
            val key = row.getString("key")
            require(key.isNotBlank())
            PrivateDirectory(
                key,
                row.getString("source"),
                row.getString("path"),
                row.getString("title"),
            )
        }
        .getOrElse {
            // Keep the library hidden until the device owner can remove a damaged rule.
            PrivateDirectory("", "", "", "保护记录损坏，已隐藏全部来源")
        }

internal data class Playlist(
    val id: String,
    val name: String,
    val keys: List<String> = emptyList(),
) {
    fun toggle(key: String) = copy(keys = if (key in keys) keys - key else keys + key)

    fun items(index: Map<String, Entry>) =
        keys.mapNotNull { index[it] }.filter { !it.folder && !it.hidden }
}

class LibraryTools(val m: PlayerModel) {
    private val preferences =
        m.getApplication<Application>().getSharedPreferences("library-tools", 0)
    private val savedRules = preferences.getStringSet("private", emptySet()).orEmpty()
    internal var rules by mutableStateOf(savedRules.map(::readPrivacyRule).distinctBy { it.key })
        private set

    internal var unlocked by mutableStateOf(false)
        private set

    internal var authRequested by mutableStateOf(false)
    internal var authenticating by mutableStateOf(false)
    internal var authSignal: CancellationSignal? = null
    internal var pendingProtection by mutableStateOf<PrivateDirectory?>(null)
        private set

    internal var showPrivate by mutableStateOf(false)

    private val sourceIndex by derivedStateOf { m.sources.associateBy { it.id } }
    val publicLibrary by derivedStateOf { publicEntries(m.allEntries) }
    internal val browsingLibrary by derivedStateOf { preferEmby(publicLibrary, sourceIndex) }

    fun isPrivate(source: Source, path: String): Boolean {
        if (rules.isEmpty()) return false
        val key = source.privacyKey(path)
        return rules.any { key.underPrivacyRule(it.key) }
    }

    fun isPrivate(e: Entry): Boolean {
        if (rules.isEmpty()) return false
        val source = sourceIndex[e.source] ?: return true
        return isPrivate(source, e.path)
    }

    fun isLocked(source: Source, path: String) = !unlocked && isPrivate(source, path)

    fun publicEntries(entries: List<Entry>): List<Entry> =
        if (rules.isEmpty()) entries else entries.filterNot(::isPrivate)

    fun visible(entries: List<Entry>) = if (unlocked) entries else publicEntries(entries)

    internal fun requestUnlock() {
        if (unlocked) showPrivate = true
        else if (!authenticating) {
            pendingProtection = null
            authRequested = true
        }
    }

    internal fun protect(source: Source, path: String) {
        if (authenticating || isPrivate(source, path) || source.isServerRoot(path)) return
        val title =
            listOf(source.name, source.share, path).filter { it.isNotBlank() }.joinToString(" / ")
        pendingProtection = PrivateDirectory(source.privacyKey(path), source.id, path, title)
        if (unlocked) authenticated(true) else authRequested = true
    }

    internal fun authenticated(success: Boolean) {
        authSignal = null
        authenticating = false
        authRequested = false
        val directory = pendingProtection
        pendingProtection = null
        if (!success) return
        if (directory == null) {
            unlocked = true
            showPrivate = true
        } else {
            saveRules(rules + directory)
            lock()
            m.notice = "已保护文件夹，在设置中验证身份后可查看"
        }
    }

    internal fun removeProtection(directory: PrivateDirectory) {
        if (!unlocked) return
        saveRules(rules - directory)
        if (rules.isEmpty()) lock()
    }

    private fun saveRules(updated: List<PrivateDirectory>) {
        val data =
            updated.mapTo(linkedSetOf()) { rule ->
                JSONObject()
                    .put("key", rule.key)
                    .put("source", rule.sourceId)
                    .put("path", rule.path)
                    .put("title", rule.title)
                    .toString()
            }
        preferences.edit { putStringSet("private", data) }
        rules = updated
        m.discovery.open()
    }

    /**
     * The credential confirmation activity on Android 9–10 temporarily stops this activity. Its
     * result may unlock the app after returning. Do not discard a pending confirmation here.
     */
    fun lock() {
        authSignal?.cancel()
        unlocked = false
        showPrivate = false
        if (rules.isEmpty()) return
        if (m.playing?.item?.let(::isPrivate) == true) m.exitPlayer()
        if (m.pendingDeletion?.video?.let(::isPrivate) == true) m.cancelDeletion()
        m.detailId?.let { id ->
            if (m.allEntries.firstOrNull { it.key == id }?.let(::isPrivate) != false)
                m.detailId = null
        }
        m.location?.let { loc ->
            if (isPrivate(loc.source, loc.path)) {
                m.location = null
                m.error = null
            }
        }
        if (m.editing?.let { isPrivate(it, it.root) } == true) m.dismissForm()
        m.query = ""
    }

    internal var playlists by
        mutableStateOf(
            runCatching {
                    val array = JSONArray(preferences.getString("playlists", "[]"))
                    List(array.length()) { i ->
                        val row = array.getJSONObject(i)
                        val keys = row.getJSONArray("items")
                        Playlist(
                            row.getString("id"),
                            row.getString("name"),
                            List(keys.length()) { keys.getString(it) },
                        )
                    }
                }
                .getOrDefault(emptyList())
        )
        private set

    internal var managing by mutableStateOf(false)
    internal var addingKey by mutableStateOf<String?>(null)
    internal val publicIndex by derivedStateOf { publicLibrary.associateBy { it.key } }
    private var playingList: String? = null

    private fun save(updated: List<Playlist>) {
        if (playlists == updated) return
        val data = JSONArray()
        updated.forEach { list ->
            data.put(
                JSONObject()
                    .put("id", list.id)
                    .put("name", list.name)
                    .put("items", JSONArray(list.keys))
            )
        }
        preferences.edit { putString("playlists", data.toString()) }
        playlists = updated
    }

    internal fun upsert(id: String?, name: String, firstKey: String? = null) {
        val clean = name.trim()
        if (clean.isEmpty() || playlists.any { it.id != id && it.name.equals(clean, true) }) return
        if (id == null) {
            val keys = listOfNotNull(firstKey?.takeIf { it in publicIndex })
            save(playlists + Playlist(UUID.randomUUID().toString(), clean, keys))
        } else save(playlists.map { if (it.id == id) it.copy(name = clean) else it })
    }

    internal fun removeList(id: String) = save(playlists.filterNot { it.id == id })

    internal fun toggle(list: Playlist, key: String) {
        if (key !in publicIndex) return
        save(playlists.map { if (it.id == list.id) it.toggle(key) else it })
    }

    fun forgetSource(id: String) =
        save(
            playlists.map { list ->
                list.copy(keys = list.keys.filterNot { it.startsWith("$id:") })
            }
        )

    fun forgetVideo(e: Entry) = save(playlists.map { it.copy(keys = it.keys - e.key) })

    internal fun playPlaylist(id: String, e: Entry) {
        if (m.pendingDeletion != null || isPrivate(e) || e.hidden || e.folder) return
        managing = false
        playingList = id
        m.play(e)
    }

    fun queueFor(e: Entry): List<Entry>? {
        val id = playingList ?: return null
        val queue = playlists.find { it.id == id }?.items(publicIndex)
        if (queue != null && queue.any { it.key == e.key }) return queue
        endPlaylist()
        return null
    }

    fun endPlaylist() {
        playingList = null
    }
}
