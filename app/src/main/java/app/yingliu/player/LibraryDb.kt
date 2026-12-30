package app.yingliu.player

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.database.sqlite.transaction
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class KeyUnavailable : Exception()

internal object Vault {
    private const val alias = "yingliu.sources.v1"

    @Synchronized
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private fun context(s: Source): ByteArray {
        // Preserve the exact authenticated data used for pre-0.5 SMB credentials.
        val fields = mutableListOf(s.id, s.host, s.port.toString(), s.share, s.user, s.domain)
        if (s.kind != SourceKind.SMB) fields.add(s.kind.name)
        return fields.joinToString("\u0000").toByteArray()
    }

    fun encrypt(s: Source, text: String): ByteArray {
        if (text.isEmpty()) return byteArrayOf()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(context(s))
        val bytes = text.toByteArray()
        return try {
            cipher.iv + cipher.doFinal(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun decrypt(s: Source, data: ByteArray): CharArray {
        if (data.isEmpty()) return charArrayOf()
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
            cipher.updateAAD(context(s))
            val bytes = cipher.doFinal(data, 12, data.size - 12)
            try {
                bytes.toString(Charsets.UTF_8).toCharArray()
            } finally {
                bytes.fill(0)
            }
        } catch (e: Exception) {
            throw KeyUnavailable()
        }
    }
}

class LibraryDb(ctx: Context) : SQLiteOpenHelper(ctx, "library.db", null, 5) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE sources(id TEXT PRIMARY KEY,name TEXT,host TEXT,port INTEGER,
            share TEXT,root TEXT,user TEXT,domain TEXT,secret BLOB)"""
        )
        db.execSQL(
            """CREATE TABLE library(source TEXT REFERENCES sources(id) ON DELETE CASCADE,path TEXT,
            parent TEXT,folder INTEGER,size INTEGER,modified INTEGER,duration INTEGER DEFAULT 0,
            progress INTEGER DEFAULT 0,watched INTEGER DEFAULT 0,favorite INTEGER DEFAULT 0,
            title TEXT DEFAULT '',description TEXT DEFAULT '',width INTEGER DEFAULT 0,height INTEGER DEFAULT 0,
            artwork TEXT DEFAULT '',poster TEXT DEFAULT '',hidden INTEGER DEFAULT 0, PRIMARY KEY(source,path))"""
        )
        db.execSQL("CREATE INDEX folders ON library(source,parent)")
        addVersionTwo(db)
        addVersionThree(db)
        addVersionFour(db)
        addVersionFive(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addVersionTwo(db)
        if (oldVersion < 3) addVersionThree(db)
        if (oldVersion < 4) addVersionFour(db)
        if (oldVersion < 5) addVersionFive(db)
    }

    private fun addVersionFive(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE library ADD COLUMN otherRatings TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE library ADD COLUMN stills TEXT NOT NULL DEFAULT ''")
        // Unchanged NFO files may contain previously discarded secondary ratings.
        db.execSQL("DELETE FROM scans")
    }

    private fun addVersionFour(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE viewing(source TEXT NOT NULL, path TEXT NOT NULL,
            day INTEGER NOT NULL, millis INTEGER NOT NULL, PRIMARY KEY(source,path,day),
            FOREIGN KEY(source,path) REFERENCES library(source,path) ON DELETE CASCADE)"""
        )
        db.execSQL(
            """CREATE TRIGGER reset_viewing AFTER UPDATE OF size,modified ON library
            WHEN OLD.size<>NEW.size OR OLD.modified<>NEW.modified
            BEGIN DELETE FROM viewing WHERE source=OLD.source AND path=OLD.path; END"""
        )
    }

    internal fun addViewing(e: Entry, day: Long, ms: Long) {
        if (ms <= 0L) return
        writableDatabase.transaction {
            execSQL(
                """INSERT OR IGNORE INTO viewing(source,path,day,millis)
                SELECT source,path,?,0 FROM library WHERE source=? AND path=? AND folder=0
                AND hidden=0 AND size=? AND modified=?""",
                arrayOf<Any>(day, e.source, e.path, e.size, e.modified),
            )
            execSQL(
                """UPDATE viewing SET millis=millis+? WHERE source=? AND path=? AND day=?
                AND EXISTS(SELECT 1 FROM library WHERE source=? AND path=? AND size=? AND modified=? AND hidden=0)""",
                arrayOf<Any>(ms, e.source, e.path, day, e.source, e.path, e.size, e.modified),
            )
        }
    }

    internal fun viewingDays(): List<WatchDay> =
        readableDatabase.rawQuery("SELECT source,path,day,millis FROM viewing", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = c.getString(0) + ":" + c.getString(1)
                    add(WatchDay(key, c.getLong(2), c.getLong(3)))
                }
            }
        }

    internal fun clearViewing() {
        writableDatabase.delete("viewing", null, null)
    }

    private fun addVersionTwo(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE sources ADD COLUMN kind TEXT NOT NULL DEFAULT 'SMB'")
        for (column in listOf("progressAt", "favoriteAt")) {
            db.execSQL("ALTER TABLE library ADD COLUMN $column INTEGER NOT NULL DEFAULT 0")
        }
        db.execSQL("UPDATE library SET progressAt=watched, favoriteAt=favorite")
        for (column in listOf("onlineTitle", "onlinePlot", "onlinePoster", "onlineBackdrop")) {
            db.execSQL("ALTER TABLE library ADD COLUMN $column TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL(
            """CREATE TABLE downloads(source TEXT REFERENCES sources(id) ON DELETE CASCADE,
            path TEXT, size INTEGER, modified INTEGER, PRIMARY KEY(source,path))"""
        )
        db.execSQL(
            """CREATE TABLE scans(source TEXT REFERENCES sources(id) ON DELETE CASCADE,
            path TEXT, signature TEXT, PRIMARY KEY(source,path))"""
        )
    }

    private fun addVersionThree(db: SQLiteDatabase) {
        for (col in
            listOf(
                "code",
                "originalTitle",
                "ratingSource",
                "actors",
                "directors",
                "genres",
                "studios",
                "collectionName",
                "onlineFilm",
            )) db.execSQL("ALTER TABLE library ADD COLUMN $col TEXT NOT NULL DEFAULT ''")
        for (col in listOf("releaseYear", "minutes", "subtitleType", "addedAt", "embeddedSubs")) db
            .execSQL("ALTER TABLE library ADD COLUMN $col INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE library ADD COLUMN filmRating REAL NOT NULL DEFAULT 0")
        // Old builds only recorded file modification, not the time a film entered this library.
        // Clear scan fingerprints, never playback or credentials. Next incremental scan backfills.
        db.execSQL("DELETE FROM scans")
    }

    fun sources() =
        readableDatabase
            .rawQuery(
                "SELECT id,name,host,port,share,root,user,domain,kind FROM sources ORDER BY rowid",
                null,
            )
            .use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Source(
                            c.getString(0),
                            c.getString(1),
                            c.getString(2),
                            c.getInt(3),
                            c.getString(4),
                            c.getString(5),
                            c.getString(6),
                            c.getString(7),
                            SourceKind.valueOf(c.getString(8)),
                        )
                    )
                }
            }

    fun password(source: Source): CharArray {
        val bytes =
            readableDatabase
                .rawQuery("SELECT secret FROM sources WHERE id=?", arrayOf(source.id))
                .use {
                    if (!it.moveToFirst()) throw KeyUnavailable()
                    it.getBlob(0)
                }
        return Vault.decrypt(source, bytes)
    }

    fun save(source: Source, password: String) {
        val values =
            ContentValues().apply {
                put("id", source.id)
                put("name", source.name)
                put("host", source.host)
                put("port", source.port)
                put("share", source.share)
                put("root", source.root)
                put("user", source.user)
                put("domain", source.domain)
                put("kind", source.kind.name)
                put("secret", Vault.encrypt(source, password))
            }
        val db = writableDatabase
        if (db.update("sources", values, "id=?", arrayOf(source.id)) == 0)
            db.insertOrThrow("sources", null, values)
    }

    fun remove(source: Source) {
        writableDatabase.delete("sources", "id=?", arrayOf(source.id))
    }

    private fun Cursor.movieInfo(online: Boolean): FilmInfo {
        fun string(column: String) = getString(getColumnIndexOrThrow(column))
        fun many(column: String) = string(column).split('\n').filter { it.isNotBlank() }
        val local =
            FilmInfo(
                code = string("code"),
                original = string("originalTitle"),
                year = getInt(getColumnIndexOrThrow("releaseYear")),
                rating = getDouble(getColumnIndexOrThrow("filmRating")),
                ratingSource = string("ratingSource"),
                minutes = getInt(getColumnIndexOrThrow("minutes")),
                actors = FilmInfo.actors(string("actors")),
                otherRatings = FilmInfo.otherRatings(string("otherRatings")),
                stills = many("stills"),
                directors = many("directors"),
                genres = many("genres"),
                studios = many("studios"),
                collection = string("collectionName"),
                subtitles =
                    Subtitles.entries.getOrNull(getInt(getColumnIndexOrThrow("subtitleType")))
                        ?: Subtitles.UNKNOWN,
            )
        val extra = string("onlineFilm")
        return if (online && extra.isNotEmpty()) local.supplement(FilmInfo.online(extra)) else local
    }

    private fun Cursor.item(online: Boolean = true) =
        Entry(
            getString(0),
            getString(1),
            getInt(3) != 0,
            getLong(4),
            getLong(5),
            getLong(6),
            getLong(7),
            getLong(8),
            getInt(9) != 0,
            getString(10).ifEmpty { if (online) getString(19) else "" },
            getString(11).ifEmpty { if (online) getString(20) else "" },
            getInt(12),
            getInt(13),
            getString(14).let {
                if (online && (it.isEmpty() || it.endsWith("-t.jpg"))) getString(22).ifEmpty { it }
                else it
            },
            getString(15).ifEmpty { if (online) getString(21) else "" },
            getInt(16) != 0,
            movieInfo(online),
            getLong(getColumnIndexOrThrow("addedAt")),
            Subtitles.entries.getOrNull(getInt(getColumnIndexOrThrow("embeddedSubs")))
                ?: Subtitles.UNKNOWN,
        )

    fun entries() =
        readableDatabase
            .rawQuery(
                "SELECT * FROM library WHERE hidden=0 OR favorite=1 OR watched>0 OR $hasDownload",
                null,
            )
            .use { c -> buildList { while (c.moveToNext()) add(c.item()) } }

    fun video(id: String, path: String) =
        readableDatabase
            .rawQuery(
                "SELECT * FROM library WHERE source=? AND path=? AND hidden=0 AND folder=0",
                arrayOf(id, path),
            )
            .use { if (it.moveToFirst()) it.item(online = false) else null }

    private val hasDownload =
        "EXISTS (SELECT 1 FROM downloads d WHERE d.source=library.source AND d.path=library.path)"

    fun registerDownload(e: Entry) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO downloads VALUES(?,?,?,?)",
            arrayOf<Any>(e.source, e.path, e.size, e.modified),
        )
    }

    fun forgetDownload(e: Entry) {
        writableDatabase.delete("downloads", "source=? AND path=?", arrayOf(e.source, e.path))
    }

    fun downloads(): List<Entry> =
        readableDatabase.rawQuery("SELECT source,path,size,modified FROM downloads", null).use { c
            ->
            buildList {
                while (c.moveToNext()) add(
                    Entry(
                        c.getString(0),
                        c.getString(1),
                        size = c.getLong(2),
                        modified = c.getLong(3),
                    )
                )
            }
        }

    fun inspected(source: String, path: String, signature: String): Boolean =
        readableDatabase
            .rawQuery(
                "SELECT 1 FROM scans WHERE source=? AND path=? AND signature=?",
                arrayOf(source, path, signature),
            )
            .use { it.moveToFirst() }

    fun markInspected(source: Source, directory: String, signature: String) {
        // A newer browse may have changed this listing while metadata was being read.
        writableDatabase.execSQL(
            "UPDATE scans SET signature=? WHERE source=? AND path=? AND signature=?",
            arrayOf(signature, source.id, directory, "pending:$signature"),
        )
    }

    fun onlineMetadata(items: List<Entry>, info: OnlineInfo) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (e in items) {
                db.execSQL(
                    """UPDATE library SET onlineTitle=?,onlinePlot=?,onlinePoster=?,onlineBackdrop=?,onlineFilm=?
                  WHERE source=? AND path=? AND modified=? AND size=? AND hidden=0""",
                    arrayOf<Any>(
                        e.episodeInfo()?.let { info.title + " · " + it.label } ?: info.title,
                        info.plot,
                        info.poster,
                        info.backdrop,
                        info.film.onlineData(),
                        e.source,
                        e.path,
                        e.modified,
                        e.size,
                    ),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Update only file metadata. Never replace playback state with a stale copy from a scan. */
    fun index(
        source: Source,
        directory: String,
        files: List<Entry>,
        signature: String = directorySignature(files),
        readAt: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (!inspected(source.id, directory, signature)) {
                db.execSQL(
                    "INSERT OR REPLACE INTO scans VALUES (?,?,?)",
                    arrayOf(source.id, directory, "pending:$signature"),
                )
            }
            db.execSQL(
                "UPDATE library SET hidden=1 WHERE source=? AND parent=?",
                arrayOf(source.id, directory),
            )
            val now = System.currentTimeMillis()
            for (item in files) {
                if (!item.folder && item.name.ext() !in movieExt) continue
                val values =
                    ContentValues().apply {
                        put("source", source.id)
                        put("path", item.path)
                        put("parent", directory)
                        put("folder", item.folder)
                        put("size", item.size)
                        put("modified", item.modified)
                        put("hidden", 0)
                        if (source.kind == SourceKind.EMBY) filmData(item)
                    }
                if (source.kind != SourceKind.EMBY)
                    db.execSQL(
                        """UPDATE library SET artwork='',poster='',title='',description='',duration=0,
                    progress=0,watched=0,progressAt=0,width=0,height=0,
                    code='',originalTitle='',releaseYear=0,minutes=0,filmRating=0,ratingSource='',
                    actors='',directors='',genres='',studios='',collectionName='',onlineFilm='',otherRatings='',stills='',
                    subtitleType=0,embeddedSubs=0,addedAt=?,
                    onlineTitle='',onlinePlot='',onlinePoster='',onlineBackdrop='' WHERE source=? AND path=? AND (modified<>? OR size<>?)""",
                        arrayOf<Any>(now, source.id, item.path, item.modified, item.size),
                    )
                if (
                    db.update(
                        "library",
                        values,
                        "source=? AND path=?",
                        arrayOf(source.id, item.path),
                    ) == 0
                )
                    db.insertOrThrow(
                        "library",
                        null,
                        values.apply { put("addedAt", item.addedAt.takeIf { it > 0 } ?: now) },
                    )
                if (source.kind == SourceKind.EMBY) {
                    // For Emby, positive timestamps are pending writes. A negative timestamp is
                    // the last acknowledgment. Do not apply a page fetched before that write.
                    db.execSQL(
                        "UPDATE library SET watched=?,progress=? WHERE source=? AND path=? AND progressAt<=0 AND -progressAt<?",
                        arrayOf<Any>(item.watched, item.progress, source.id, item.path, readAt),
                    )
                    db.execSQL(
                        "UPDATE library SET favorite=? WHERE source=? AND path=? AND favoriteAt<=0 AND -favoriteAt<?",
                        arrayOf<Any>(if (item.favorite) 1 else 0, source.id, item.path, readAt),
                    )
                }
            }
            // Ignore descendants of removed folders in the library, while retaining watch history.
            db.rawQuery(
                    "SELECT path FROM library WHERE source=? AND parent=? AND folder=1 AND hidden=1",
                    arrayOf(source.id, directory),
                )
                .use { missing ->
                    while (missing.moveToNext()) {
                        val prefix = missing.getString(0) + "/"
                        db.delete(
                            "scans",
                            "source=? AND (path=? OR instr(path,?)=1)",
                            arrayOf(source.id, missing.getString(0), prefix),
                        )
                        db.execSQL(
                            "UPDATE library SET hidden=1 WHERE source=? AND instr(path,?)=1",
                            arrayOf(source.id, prefix),
                        )
                    }
                }
            db.execSQL(
                "DELETE FROM scans WHERE source=? AND path IN (SELECT path FROM library WHERE source=? AND parent=? AND hidden=1)",
                arrayOf(source.id, source.id, directory),
            )
            db.execSQL(
                "DELETE FROM library WHERE source=? AND hidden=1 AND watched=0 AND favorite=0 AND NOT $hasDownload",
                arrayOf(source.id),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** One SMB path can appear in both a direct connection and a server-wide connection. */
    fun deleteVideo(origin: Source, video: Entry): List<Entry> {
        require(origin.canDelete(video))
        val target = origin.remotePath(video.path)
        val removed = mutableListOf<Entry>()
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (connection in sources()) {
                val path = connection.indexPathFor(origin, target) ?: continue
                val args = arrayOf(connection.id, path)
                val where = "source=? AND path=? AND folder=0"
                val indexed =
                    db.rawQuery("SELECT * FROM library WHERE $where", args).use {
                        if (it.moveToFirst()) it.item(online = false) else null
                    } ?: continue
                // Different accounts can have distinct home shares under the same name.
                if (
                    connection.id != origin.id && !indexed.matchesRemote(video.size, video.modified)
                )
                    continue
                // Deleting the server copy never deletes the user's offline copy.
                db.delete("library", "$where AND NOT $hasDownload", args)
                db.execSQL(
                    "UPDATE library SET hidden=1,watched=0,progress=0,favorite=0,progressAt=0,favoriteAt=0 WHERE $where",
                    args,
                )
                db.delete(
                    "scans",
                    "source=? AND path IN (?,?)",
                    arrayOf(connection.id, parent(path), path),
                )
                removed.add(indexed)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    private fun ContentValues.filmData(e: Entry) {
        put("title", e.title)
        put("description", e.description)
        put("artwork", e.artwork)
        put("poster", e.poster)
        if (e.duration > 0) put("duration", e.duration)
        put("width", e.width)
        put("height", e.height)
        put("code", e.film.code)
        put("originalTitle", e.film.original)
        put("releaseYear", e.film.year)
        put("minutes", e.film.minutes)
        put("filmRating", e.film.rating)
        put("ratingSource", e.film.ratingSource)
        put("actors", e.film.actorData())
        put("otherRatings", e.film.ratingsData())
        put("stills", e.film.stills.joinToString("\n"))
        put("directors", e.film.directors.joinToString("\n"))
        put("genres", e.film.genres.joinToString("\n"))
        put("studios", e.film.studios.joinToString("\n"))
        put("collectionName", e.film.collection)
        put("subtitleType", e.film.subtitles.ordinal)
        put("embeddedSubs", e.embeddedSubs.ordinal)
    }

    fun metadata(e: Entry, signature: String) {
        val values = ContentValues().apply { filmData(e) }
        val written =
            writableDatabase.update(
                "library",
                values,
                "source=? AND path=? AND modified=? AND size=? AND hidden=0",
                arrayOf(e.source, e.path, e.modified.toString(), e.size.toString()),
            )
        if (written > 0)
            writableDatabase.execSQL(
                "INSERT OR REPLACE INTO scans VALUES (?,?,?)",
                arrayOf(e.source, e.path, signature),
            )
    }

    fun favorite(e: Entry) {
        writableDatabase.execSQL(
            "UPDATE library SET favorite=1-favorite,favoriteAt=MAX(?,favoriteAt+1) WHERE source=? AND path=?",
            arrayOf<Any>(System.currentTimeMillis(), e.source, e.path),
        )
    }

    fun remember(e: Entry, time: Long, duration: Long) {
        val stamp = System.currentTimeMillis()
        writableDatabase.execSQL(
            """UPDATE library SET progress=?, watched=?, progressAt=MAX(?,progressAt+1), duration=CASE WHEN ?>0 THEN ? ELSE duration END
            WHERE source=? AND path=? AND size=? AND modified=?""",
            arrayOf<Any>(
                time,
                stamp,
                stamp,
                duration,
                duration,
                e.source,
                e.path,
                e.size,
                e.modified,
            ),
        )
    }

    internal data class EmbyUpdate(val item: Entry, val progressAt: Long, val favoriteAt: Long)

    internal fun pendingEmby(source: Source): List<EmbyUpdate> {
        require(source.kind == SourceKind.EMBY)
        return readableDatabase
            .rawQuery(
                "SELECT * FROM library WHERE source=? AND hidden=0 AND (progressAt>0 OR favoriteAt>0)",
                arrayOf(source.id),
            )
            .use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        EmbyUpdate(
                            c.item(),
                            c.getLong(c.getColumnIndexOrThrow("progressAt")),
                            c.getLong(c.getColumnIndexOrThrow("favoriteAt")),
                        )
                    )
                }
            }
    }

    internal fun acknowledge(update: EmbyUpdate, favorite: Boolean) {
        val column = if (favorite) "favoriteAt" else "progressAt"
        val expected = if (favorite) update.favoriteAt else update.progressAt
        writableDatabase.execSQL(
            "UPDATE library SET $column=? WHERE source=? AND path=? AND $column=?",
            arrayOf<Any>(
                -System.currentTimeMillis(),
                update.item.source,
                update.item.path,
                expected,
            ),
        )
    }

    fun clearHistory() {
        clearViewing()
        writableDatabase.execSQL(
            "UPDATE library SET progress=0,watched=0,progressAt=CASE WHEN source IN (SELECT id FROM sources WHERE kind='EMBY') THEN 0 ELSE ? END WHERE watched>0",
            arrayOf(System.currentTimeMillis()),
        )
    }
}
