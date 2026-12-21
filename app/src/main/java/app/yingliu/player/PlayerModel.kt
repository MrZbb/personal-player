package app.yingliu.player

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC

enum class Page(val label: String) {
    Home("首页"),
    Library("影视库"),
    Files("文件"),
    Favorites("收藏"),
    Settings("设置"),
    History("播放记录"),
    Search("搜索"),
}

data class Location(val source: Source, val path: String)

data class VideoDeletion(val source: Source, val video: Entry)

data class PlayRequest(
    val item: Entry,
    val source: Source,
    val queue: List<Entry>,
    val start: Long,
    val token: String = UUID.randomUUID().toString(),
)

class PlayerModel(app: Application) : AndroidViewModel(app) {
    val db = LibraryDb(app)
    private val art = Art(app)
    private val prefs = app.getSharedPreferences("settings", 0)
    private val writer = Dispatchers.IO.limitedParallelism(1)
    var page by mutableStateOf(Page.Home)
    var prior = Page.Home
    var initialized by mutableStateOf(false)
    var sources by mutableStateOf(emptyList<Source>())
    var entries by mutableStateOf(emptyList<Entry>())
    var location by mutableStateOf<Location?>(null)
    var detailId by mutableStateOf<String?>(null)
    var playing by mutableStateOf<PlayRequest?>(null)
    var pendingDeletion by mutableStateOf<VideoDeletion?>(null)
        private set

    var deleting by mutableStateOf(false)
        private set

    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var addDialog by mutableStateOf(false)
    var editing by mutableStateOf<Source?>(null)
    var lan by mutableStateOf(LanState())
    var discoveryRequest by mutableIntStateOf(0)
        private set

    var pickingDevice by mutableStateOf(false)
    var suggestedDevice by mutableStateOf<LanDevice?>(null)
        private set

    var connecting by mutableStateOf(false)
    var formError by mutableStateOf<String?>(null)
    var needsSharePath by mutableStateOf(false)
        private set

    var scanning by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var online by mutableStateOf(emptySet<String>())
    var grid by mutableStateOf(prefs.getBoolean("grid", true))
    var sort by
        mutableStateOf(
            Sort.entries.firstOrNull { it.name == prefs.getString("sort", "Name") } ?: Sort.Name
        )
    var resume by mutableStateOf(prefs.getBoolean("resume", true))
    var auto by mutableStateOf(prefs.getBoolean("auto", true))
    var hw by mutableStateOf(prefs.getBoolean("hw", true))
    var times by mutableStateOf(prefs.getBoolean("times", true))
    var subSize by mutableIntStateOf(prefs.getInt("subSize", 1))
    var category by mutableIntStateOf(0)
    var query by mutableStateOf("")
    private var browseJob: Job? = null
    private var scanJob: Job? = null
    private var connectJob: Job? = null
    private var thumbJob: Job? = null
    private var rev = 0
    private var lastIndex = 0
    // Discover CJK fonts off the UI thread while the user sets up their first share.
    private val prepareFonts =
        viewModelScope.launch(Dispatchers.IO) {
            if (prefs.getInt("fontCache", 0) != LibVLC.FONT_CONFIG_VERSION)
                runCatching {
                    val lib = LibVLC(app)
                    try {
                        if (lib.buildFontCache())
                            prefs.edit().putInt("fontCache", LibVLC.FONT_CONFIG_VERSION).apply()
                    } finally {
                        lib.release()
                    }
                }
        }
    val preparingFonts
        get() = prepareFonts.isActive

    suspend fun awaitFonts() = prepareFonts.join()

    init {
        viewModelScope.launch {
            reload(true)
            initialized = true
            withContext(Dispatchers.IO) { art.trim() }
        }
    }

    fun saveSettings() {
        prefs
            .edit()
            .putBoolean("grid", grid)
            .putString("sort", sort.name)
            .putBoolean("resume", resume)
            .putBoolean("auto", auto)
            .putBoolean("hw", hw)
            .putBoolean("times", times)
            .putInt("subSize", subSize)
            .apply()
    }

    private suspend fun reload(all: Boolean = false) {
        val ticket = ++rev
        val (devices, items) =
            withContext(writer) { (if (all) db.sources() else null) to db.entries() }
        if (devices != null) sources = devices
        if (ticket > lastIndex) {
            entries = items
            lastIndex = ticket
        }
    }

    fun nav(next: Page) {
        detailId = null
        if (next in listOf(Page.Search, Page.History) && page !in listOf(Page.Search, Page.History))
            prior = page
        if (next == Page.Search) query = ""
        page = next
        if (next == Page.Files && location == null && sources.isNotEmpty()) open(sources.first())
    }

    fun back() {
        when {
            playing != null -> exitPlayer()
            detailId != null -> detailId = null
            page == Page.Files && location?.let { it.path != it.source.root } == true ->
                location?.let { open(it.source, parent(it.path)) }
            page == Page.Search || page == Page.History -> page = prior
            else -> page = Page.Home
        }
    }

    fun refreshDevices() {
        lan = LanState()
        discoveryRequest++
    }

    fun showForm(old: Source? = null, device: LanDevice? = null, manual: Boolean = false) {
        needsSharePath = false
        editing = old
        suggestedDevice = device
        pickingDevice = old == null && device == null && !manual
        if (pickingDevice && (page != Page.Files || !lan.searching)) refreshDevices()
        formError = null
        addDialog = true
    }

    fun dismissForm() {
        connectJob?.cancel()
        connecting = false
        addDialog = false
        suggestedDevice = null
        pickingDevice = false
        formError = null
    }

    fun connect(
        label: String,
        address: String,
        path: String,
        user: String,
        password: String,
        domain: String,
        port: String,
    ) {
        if (connecting) return
        needsSharePath = false
        if (user.isBlank() && password.isNotEmpty()) {
            formError = "填写密码时也请提供用户名"
            return
        }
        val old = editing
        formError = null
        val target =
            try {
                sourceFromInput(old?.id, label, address, path, user, domain, port)
            } catch (e: IllegalArgumentException) {
                formError = e.message
                return
            }
        val same =
            old != null &&
                old.host == target.host &&
                old.port == target.port &&
                old.share == target.share &&
                old.root == target.root &&
                old.user == target.user &&
                old.domain == target.domain
        if (
            old == null &&
                sources.any {
                    it.host.equals(target.host, true) &&
                        it.port == target.port &&
                        it.share.equals(target.share, true) &&
                        it.root == target.root &&
                        it.user == target.user &&
                        it.domain == target.domain
                }
        ) {
            formError = "此连接已添加，可以在设置中管理"
            return
        }
        if (old != null && !same) {
            formError = "更换地址、路径或账号请新建连接，以保留原有记录"
            return
        }
        connecting = true
        connectJob =
            viewModelScope.launch {
                try {
                    val files =
                        withContext(Dispatchers.IO) {
                            val pass =
                                when {
                                    target.user.isEmpty() -> ""
                                    same && password.isEmpty() -> String(db.password(old!!))
                                    else -> password
                                }
                            val files =
                                Share.connect(target, pass.toCharArray()).use {
                                    it.list(target.root)
                                }
                            ensureActive()
                            db.save(target, pass)
                            db.index(target, target.root, files)
                            files
                        }
                    reload(true)
                    addDialog = false
                    suggestedDevice = null
                    browseJob?.cancel()
                    thumbJob?.cancel()
                    online = online + target.id
                    detailId = null
                    page = Page.Files
                    location = Location(target, target.root)
                    error = null
                    loading = false
                    if (scanning == null)
                        thumbJob = viewModelScope.launch { thumbnails(target, files) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    needsSharePath = e is ShareListUnavailable && old == null
                    formError =
                        if (e is ShareListUnavailable && old != null)
                            "服务器未提供共享列表，请新建连接并在高级设置中填写共享名称"
                        else errorText(e)
                } finally {
                    connecting = false
                }
            }
    }

    fun remove(source: Source) {
        browseJob?.cancel()
        thumbJob?.cancel()
        stopScan()
        loading = false
        error = null
        online = online - source.id
        viewModelScope.launch {
            withContext(writer) {
                db.remove(source)
                art.remove(source.id)
            }
            reload(true)
            location = null
            if (sources.isNotEmpty() && page == Page.Files) open(sources.first())
        }
    }

    fun open(source: Source, path: String = source.root) {
        if (!source.allows(path)) return
        detailId = null
        page = Page.Files
        location = Location(source, path)
        loading = true
        error = null
        browseJob?.cancel()
        thumbJob?.cancel()
        browseJob =
            viewModelScope.launch {
                try {
                    val files =
                        withContext(Dispatchers.IO) {
                            val files =
                                Share.connect(source, db.password(source)).use { it.list(path) }
                            ensureActive()
                            db.index(source, path, files)
                            files
                        }
                    reload()
                    online = online + source.id
                    loading = false
                    if (playing == null && scanning == null)
                        thumbJob = viewModelScope.launch { thumbnails(source, files) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    online = online - source.id
                    error =
                        if (e is ShareListUnavailable) "已登录，但服务器未提供共享列表。点「+」新建连接，在高级设置中填写共享名称"
                        else errorText(e)
                    loading = false
                }
            }
    }

    fun openDirectory(e: Entry) {
        sources
            .firstOrNull { it.id == e.source }
            ?.let { open(it, if (e.folder) e.path else parent(e.path)) }
    }

    fun scan(source: Source, path: String = source.root) {
        if (scanning != null || !source.allows(path) || source.isServerRoot(path)) return
        thumbJob?.cancel()
        scanning = "正在扫描 ${source.name}"
        scanJob =
            viewModelScope.launch {
                var count = 0
                var skipped = 0
                try {
                    val pending = ArrayDeque<String>()
                    pending.add(path)
                    val folders = mutableListOf<List<Entry>>()
                    withContext(Dispatchers.IO) {
                        Share.connect(source, db.password(source)).use { share ->
                            while (pending.isNotEmpty()) {
                                ensureActive()
                                val next = pending.removeFirst()
                                val files =
                                    try {
                                        share.list(next)
                                    } catch (e: Exception) {
                                        if (next == path) throw e
                                        skipped++
                                        continue
                                    }
                                ensureActive()
                                db.index(source, next, files)
                                files
                                    .filter { it.folder }
                                    .forEach {
                                        if (it.path.count { c -> c == '/' } < 96)
                                            pending.addLast(it.path)
                                        else skipped++
                                    }
                                val videos = files.count { !it.folder && it.name.ext() in movieExt }
                                if (videos > 0)
                                    folders.add(
                                        files.filter {
                                            !it.folder &&
                                                (it.name.ext() in movieExt ||
                                                    it.name.ext() in
                                                        setOf("jpg", "jpeg", "png", "webp", "nfo"))
                                        }
                                    )
                                count += videos
                                withContext(Dispatchers.Main) { scanning = "扫描中 · $count 个视频" }
                            }
                        }
                    }
                    reload()
                    online = online + source.id
                    if (folders.isNotEmpty())
                        withContext(Dispatchers.IO) {
                            Share.connect(source, db.password(source)).use { share ->
                                var processed = 0
                                for ((i, files) in folders.withIndex()) {
                                    ensureActive()
                                    withContext(Dispatchers.Main) {
                                        scanning = "整理封面 · ${i+1}/${folders.size}"
                                    }
                                    inspectFolder(share, files, refresh = true) {
                                        processed++
                                        if (processed == 1 || processed % 15 == 0)
                                            withContext(Dispatchers.Main) { reload() }
                                    }
                                }
                            }
                        }
                    reload()
                    withContext(Dispatchers.IO) { art.trim() }
                    notice = "已索引 $count 个视频" + if (skipped > 0) "，跳过 $skipped 个不可读目录" else ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notice = errorText(e)
                } finally {
                    scanning = null
                    if (!isActive) viewModelScope.launch { reload() }
                }
            }
    }

    fun stopScan() {
        scanJob?.cancel()
    }

    private fun needsImage(e: Entry) =
        !art.cached(e.artwork) || (e.poster.isNotEmpty() && !art.cached(e.poster))

    private suspend fun inspectFolder(
        share: Share,
        files: List<Entry>,
        refresh: Boolean,
        updated: suspend () -> Unit,
    ) {
        val siblings = files.filterNot { it.folder }.associateBy { it.name.lowercase() }
        val videos = files.filter { !it.folder && it.name.ext() in movieExt }
        for (video in videos) {
            currentCoroutineContext().ensureActive()
            val item = db.video(video.source, video.path) ?: continue
            if (!refresh && !needsImage(item)) continue
            val result = art.inspect(share, item, siblings, videos.size == 1)
            currentCoroutineContext().ensureActive()
            db.metadata(result)
            updated()
        }
    }

    private suspend fun thumbnails(source: Source, files: List<Entry>) {
        if (files.none { !it.folder && it.name.ext() in movieExt }) return
        val snapshot = entries
        try {
            withContext(Dispatchers.IO) {
                val keys = files.mapTo(hashSetOf()) { it.key }
                if (snapshot.none { it.key in keys && !it.folder && needsImage(it) })
                    return@withContext
                Share.connect(source, db.password(source)).use { share ->
                    var count = 0
                    inspectFolder(share, files, refresh = false) {
                        count++
                        if (count == 1 || count % 10 == 0)
                            withContext(Dispatchers.Main) { reload() }
                    }
                }
            }
            reload()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            /* Missing artwork never prevents playback. */
        }
    }

    fun requestDeletion(e: Entry) {
        if (pendingDeletion != null || playing != null || detailId != e.key) return
        val source = sources.firstOrNull { it.id == e.source } ?: return
        if (source.canDelete(e)) pendingDeletion = VideoDeletion(source, e)
    }

    fun cancelDeletion() {
        if (!deleting) pendingDeletion = null
    }

    fun confirmDeletion() {
        val (source, video) = pendingDeletion ?: return
        if (deleting || playing != null) return
        deleting = true
        viewModelScope.launch {
            var removed = false
            try {
                // Don't let a browse or scan completion reinsert the removed file.
                browseJob?.cancelAndJoin()
                loading = false
                thumbJob?.cancelAndJoin()
                scanJob?.cancelAndJoin()
                withContext(Dispatchers.IO) {
                    Share.connect(source, db.password(source)).use { share ->
                        ensureActive()
                        share.deleteVideo(video)
                        removed = true
                        withContext(NonCancellable + writer) {
                            db.deleteVideo(source, video).forEach { art.remove(it) }
                        }
                    }
                }
                detailId = null
                reload()
                notice = "已删除服务器上的视频原文件"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (removed) {
                    detailId = null
                    notice = "服务器原文件已删除，请刷新目录检查本地记录"
                } else {
                    notice = deleteErrorText(e)
                }
            } finally {
                deleting = false
                pendingDeletion = null
            }
        }
    }

    fun favorite(e: Entry) {
        viewModelScope.launch {
            withContext(writer) { db.favorite(e) }
            reload()
        }
    }

    fun play(e: Entry, fromStart: Boolean = false) {
        if (pendingDeletion != null) return
        val source = sources.firstOrNull { it.id == e.source } ?: return
        thumbJob?.cancel()
        stopScan()
        val queue =
            entries
                .filter {
                    !it.folder &&
                        it.source == e.source &&
                        parent(it.path) == parent(e.path) &&
                        !it.hidden
                }
                .ordered(sort)
        val start = if (resume && !fromStart && !e.completed) e.progress else 0
        playing = PlayRequest(e, source, queue, start)
    }

    fun remember(item: Entry, time: Long, length: Long) {
        if (time <= 0 && length <= 0) return
        viewModelScope.launch {
            withContext(writer) { db.remember(item, time.coerceAtLeast(0), length) }
            if (playing?.item?.key != item.key) reload()
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            withContext(writer) { db.clearHistory() }
            reload()
        }
    }

    fun exitPlayer() {
        playing = null
        // A suspended player has already saved and closed in ON_STOP.
        viewModelScope.launch { reload() }
    }
}
