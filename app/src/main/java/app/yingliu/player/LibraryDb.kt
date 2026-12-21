package app.yingliu.player

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class KeyUnavailable : Exception()

private object Vault {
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

    private fun context(s: Source) =
        listOf(s.id, s.host, s.port.toString(), s.share, s.user, s.domain)
            .joinToString("\u0000")
            .toByteArray()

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

class LibraryDb(ctx: Context) : SQLiteOpenHelper(ctx, "library.db", null, 1) {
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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun sources() =
        readableDatabase
            .rawQuery(
                "SELECT id,name,host,port,share,root,user,domain FROM sources ORDER BY rowid",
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
                put("secret", Vault.encrypt(source, password))
            }
        val db = writableDatabase
        if (db.update("sources", values, "id=?", arrayOf(source.id)) == 0)
            db.insertOrThrow("sources", null, values)
    }

    fun remove(source: Source) {
        writableDatabase.delete("sources", "id=?", arrayOf(source.id))
    }

    private fun Cursor.item() =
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
            getString(10),
            getString(11),
            getInt(12),
            getInt(13),
            getString(14),
            getString(15),
            getInt(16) != 0,
        )

    fun entries() =
        readableDatabase
            .rawQuery("SELECT * FROM library WHERE hidden=0 OR favorite=1 OR watched>0", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.item()) } }

    fun video(id: String, path: String) =
        readableDatabase
            .rawQuery(
                "SELECT * FROM library WHERE source=? AND path=? AND hidden=0 AND folder=0",
                arrayOf(id, path),
            )
            .use { if (it.moveToFirst()) it.item() else null }

    /** Update only file metadata. Never replace playback state with a stale copy from a scan. */
    fun index(source: Source, directory: String, files: List<Entry>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE library SET hidden=1 WHERE source=? AND parent=?",
                arrayOf(source.id, directory),
            )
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
                    }
                db.execSQL(
                    """UPDATE library SET artwork='',poster='',title='',description='',duration=0,
                    progress=0,watched=0,width=0,height=0 WHERE source=? AND path=? AND (modified<>? OR size<>?)""",
                    arrayOf<Any>(source.id, item.path, item.modified, item.size),
                )
                if (
                    db.update(
                        "library",
                        values,
                        "source=? AND path=?",
                        arrayOf(source.id, item.path),
                    ) == 0
                )
                    db.insertOrThrow("library", null, values)
            }
            // Ignore descendants of removed folders in the library, while retaining watch history.
            db.rawQuery(
                    "SELECT path FROM library WHERE source=? AND parent=? AND folder=1 AND hidden=1",
                    arrayOf(source.id, directory),
                )
                .use { missing ->
                    while (missing.moveToNext()) {
                        val prefix = missing.getString(0) + "/"
                        db.execSQL(
                            "UPDATE library SET hidden=1 WHERE source=? AND instr(path,?)=1",
                            arrayOf(source.id, prefix),
                        )
                    }
                }
            db.execSQL(
                "DELETE FROM library WHERE source=? AND hidden=1 AND watched=0 AND favorite=0",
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
                        if (it.moveToFirst()) it.item() else null
                    } ?: continue
                // Different accounts can have distinct home shares under the same name.
                if (
                    connection.id != origin.id && !indexed.matchesRemote(video.size, video.modified)
                )
                    continue
                db.delete("library", where, args)
                removed.add(indexed)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    fun metadata(e: Entry) {
        val values =
            ContentValues().apply {
                put("title", e.title)
                put("description", e.description)
                put("artwork", e.artwork)
                put("poster", e.poster)
                if (e.duration > 0) put("duration", e.duration)
                put("width", e.width)
                put("height", e.height)
            }
        writableDatabase.update(
            "library",
            values,
            "source=? AND path=? AND modified=? AND size=?",
            arrayOf(e.source, e.path, e.modified.toString(), e.size.toString()),
        )
    }

    fun favorite(e: Entry) {
        writableDatabase.execSQL(
            "UPDATE library SET favorite=1-favorite WHERE source=? AND path=?",
            arrayOf(e.source, e.path),
        )
    }

    fun remember(e: Entry, time: Long, duration: Long) {
        writableDatabase.execSQL(
            """UPDATE library SET progress=?, watched=?, duration=CASE WHEN ?>0 THEN ? ELSE duration END
            WHERE source=? AND path=?""",
            arrayOf<Any>(time, System.currentTimeMillis(), duration, duration, e.source, e.path),
        )
    }

    fun clearHistory() {
        writableDatabase.execSQL("UPDATE library SET progress=0,watched=0")
    }
}
