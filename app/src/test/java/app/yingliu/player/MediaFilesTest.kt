package app.yingliu.player

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MediaFilesTest {
    @Test
    fun incrementalChecksAreOrderIndependent() {
        val movie = Entry("a", "片.mkv", size = 245, modified = 14)
        val poster = Entry("a", "片.jpg", size = 564, modified = 140)
        val original = directorySignature(listOf(movie, poster))
        assertEquals(original, directorySignature(listOf(poster, movie)))
        assertNotEquals(original, directorySignature(listOf(movie, poster.copy(modified = 141))))
        assertNotEquals(original, directorySignature(listOf(movie.copy(size = 246), poster)))
        assertNotEquals(original, directorySignature(listOf(movie)))
        assertNotEquals(original, directorySignature(listOf(movie.copy(path = "别名.mkv"), poster)))
    }

    @Test
    fun rootSelectionAvoidsRepeatingChildren() {
        val before = setOf("a:剧集/第一季", "b:剧集", "a:剧集2")
        val roots = addScanRoot(before, "a", "剧集")
        assertEquals(setOf("a:剧集", "b:剧集", "a:剧集2"), roots)
        assertEquals(roots, addScanRoot(roots, "a", "剧集/第二季"))
        assertEquals(setOf("a:", "b:剧集"), addScanRoot(roots, "a", ""))
        assertEquals(setOf("a:纪录:", "a:纪录:续"), addScanRoot(setOf("a:纪录:"), "a", "纪录:续"))
    }

    @Test
    fun onlyChangesToTheVideoOrSelectedArtworkInvalidateItsMetadata() {
        val movie = Entry("a", "片.mkv", size = 50, modified = 1)
        val poster = Entry("a", "片-poster.jpg", size = 10, modified = 2)
        val generic = Entry("a", "movie.nfo", size = 2, modified = 5)
        fun stamp(single: Boolean, vararg neighbors: Entry) =
            movie.artFiles(neighbors.associateBy { it.name }, single).signature(movie)
        val original = stamp(false, poster)
        assertEquals(original, stamp(false, poster, generic, movie.copy(path = "片二.mkv")))
        assertNotEquals(original, stamp(true, poster, generic))
        assertNotEquals(original, stamp(false, poster.copy(modified = 3)))
        assertNotEquals(original, stamp(false, poster, generic.copy(path = "片.nfo")))
        assertNotEquals(original, stamp(false))
    }

    @Test
    fun unknownModificationTimeStartsFresh() {
        val part = File.createTempFile("offline", ".part")
        try {
            part.writeText("old")
            runBlocking {
                copyDownload(
                    part,
                    3,
                    { data, pos, off, size ->
                        assertEquals(0L, pos)
                        "new".toByteArray().copyInto(data, off)
                        size
                    },
                    canResume = false,
                ) {}
            }
            assertEquals("new", part.readText())
        } finally {
            part.delete()
        }
    }

    @Test
    fun pausePublishesDiskProgressOnTheOriginalThreadBeforeJoin() = runBlocking {
        val owner = Thread.currentThread()
        val item = Entry("dav", "Video4K.mp4", size = 37_944_498)
        var state = DownloadState(item, bytes = 6_815_744, running = true, message = "下载中")
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                finishDownload(null, { DownloadState(item, bytes = 7_864_320) }) {
                    assertSame(owner, Thread.currentThread())
                    state = it
                }
            }
        }
        job.cancelAndJoin()
        assertFalse(state.running)
        assertFalse(state.ready)
        assertEquals("已暂停", state.message)
        assertEquals(7_864_320L, state.bytes)
    }

    @Test
    fun interruptedDownloadResumesWithExactBytes() {
        val data = ByteArray(1024 * 1030) { (it % 71).toByte() }
        val part = File.createTempFile("offline", ".part")
        try {
            fun read(dst: ByteArray, pos: Long, off: Int, len: Int): Int {
                val n = minOf(60_000, len)
                data.copyInto(dst, off, pos.toInt(), pos.toInt() + n)
                return n
            }
            assertThrows(IOException::class.java) {
                runBlocking {
                    copyDownload(
                        part,
                        data.size.toLong(),
                        { dst, at, off, max -> if (at > 500_000L) -1 else read(dst, at, off, max) },
                    ) {}
                }
            }
            val firstPart = part.length()
            assertTrue(firstPart in 1 until data.size.toLong())
            var firstRead = -1L
            runBlocking {
                copyDownload(
                    part,
                    data.size.toLong(),
                    { dst, at, off, max ->
                        if (firstRead < 0) firstRead = at
                        read(dst, at, off, max)
                    },
                ) {}
            }
            assertEquals(firstPart, firstRead)
            assertArrayEquals(data, part.readBytes())
        } finally {
            part.delete()
        }
    }

    @Test
    fun catalogRequiresAnUnambiguousMatch() {
        val movie = catalogQuery(Entry("a", "海边.2020.1080p.WEB-DL.mkv"))
        assertEquals("海边", movie.title)
        assertEquals("2020", movie.year)
        val options = listOf(CatalogMatch(1, "海边", "", "2020"), CatalogMatch(2, "海边", "", "1999"))
        assertEquals(1L, movie.best(options)?.id)
        assertNull(movie.copy(year = "").best(options))
        assertNull(movie.best(options.takeLast(1)))
        val show = catalogQuery(Entry("a", "电视剧/远方.S01E03.2160p.mkv"))
        assertTrue(show.tv)
        assertEquals("远方", show.title)
    }
}
