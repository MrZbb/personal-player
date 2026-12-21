package app.yingliu.player

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class PlayerTest {
    private fun source(host: String, path: String = "", user: String = "", domain: String = "") =
        sourceFromInput("abc", "", host, path, user, domain)

    @Test
    fun pasteAddressOrUnc() {
        val s = source("smb://192.168.1.22:1445/Media/我的视频/")
        assertEquals("192.168.1.22", s.host)
        assertEquals(1445, s.port)
        assertEquals("Media", s.share)
        assertEquals("我的视频", s.root)
        val other = source("""\\MyNAS\电影\4K""", user = """WORKGROUP\viewer""")
        assertEquals(445, other.port)
        assertEquals("4K", other.root)
        assertEquals("WORKGROUP", other.domain)
        assertEquals("viewer", other.user)
        assertEquals("NAS", source("NAS", "video").host)
        assertEquals("NAS", source("SMB://NAS/video").host)
        assertEquals("fd00::1", source("smb://[fd00::1]:445/Media").host)
    }

    @Test
    fun invalidConnectionIsRejected() {
        for (bad in
            listOf(
                "",
                "smb://x:y@localhost/Media",
                "nas:65536/Media",
                "nas:0/Media",
                "nas/media/..",
                "https://example.com/Media",
                "nas/../bad",
                "nas/media\\a\\..",
            )) {
            assertThrows(bad, IllegalArgumentException::class.java) { source(bad) }
        }
    }

    @Test
    fun loginNeedsNoShareOrDomain() {
        val server = source("smb://server/", user = "viewer")
        assertEquals("server", server.name)
        assertEquals("viewer", server.user)
        assertEquals("", server.domain)
        assertEquals("", server.share)
        assertTrue(server.isServerRoot(""))
        assertFalse(server.isServerRoot("电影"))
        assertEquals("server", source("server").host)
        assertEquals("", source("server", domain = "DOMAIN").domain)
        assertEquals("NAS", source("server", user = "viewer", domain = "NAS").domain)
        assertThrows(IllegalArgumentException::class.java) { server.remotePath("") }
    }

    @Test
    fun customPortOrInlinePort() {
        fun custom(address: String, port: String) =
            sourceFromInput(null, "", address, "", "viewer", "", port)
        assertEquals("nas:1445", custom("nas", "1445").endpoint())
        assertEquals("[fd00::2]:4455", custom("[fd00::2]", "4455").endpoint())
        assertEquals("nas", custom("nas", " ").endpoint())
        for (bad in listOf("0", "-3", "six", "65536")) {
            assertThrows(IllegalArgumentException::class.java) { custom("nas", bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { custom("nas:1445", "2445") }
    }

    @Test
    fun sharedFolderAndDirectPathReachTheSameFile() {
        val server = source("nas:1445")
        val direct = source("nas:1445/电影/家庭")
        val remote = server.remotePath("电影/家庭/片 1.mp4")
        assertEquals("电影", remote.share)
        assertEquals("家庭\\片 1.mp4", remote.smbPath)
        assertEquals("电影/家庭/片 1.mp4", remote.fullPath)
        assertEquals(remote, direct.remotePath("家庭/片 1.mp4"))
        assertEquals("", server.remotePath("电影").smbPath)
        assertEquals("", source("nas/电影").remotePath("").smbPath)
        assertFalse(source("nas/电影").isServerRoot(""))
        assertNotEquals(remote, server.remotePath("动画/家庭/片 1.mp4"))
        assertThrows(IllegalArgumentException::class.java) { direct.remotePath("其他/片 1.mp4") }
        assertThrows(IllegalArgumentException::class.java) { server.remotePath("电影//片 1.mp4") }
    }

    @Test
    fun onlyNormalDiskSharesAreOffered() {
        val names =
            visibleShares(
                listOf(
                    "Media" to 0,
                    "MEDIA" to 0,
                    "电影" to 0,
                    "IPC$" to 3,
                    "Secret$" to 0,
                    "Printer" to 1,
                    "Service" to Int.MIN_VALUE,
                    "other" to 3,
                    ".." to 0,
                    "nested/share" to 0,
                    "nested\\share" to 0,
                    "" to 0,
                    "  " to 0,
                )
            )
        assertEquals(listOf("Media", "电影"), names)
        assertEquals("Secret$", source("nas/Secret$").share)
        assertTrue(errorText(ShareListUnavailable()).contains("已登录"))
    }

    @Test
    fun deletionIsLimitedToOneVisibleVideoFile() {
        val server = source("nas")
        val direct = source("nas/Media/电影")
        val e = Entry("abc", "Media/电影/小样.mp4", size = 1024, modified = 1234)
        assertTrue(server.canDelete(e))
        assertTrue(direct.canDelete(e.copy(path = "电影/小样.mp4")))
        assertFalse(direct.canDelete(e.copy(path = "电影2/小样.mp4")))
        assertFalse(server.canDelete(e.copy(folder = true)))
        assertFalse(server.canDelete(e.copy(hidden = true)))
        assertFalse(server.canDelete(e.copy(source = "xyz")))
        for (path in
            listOf(
                "视频.mp4",
                "",
                "/片.mp4",
                "Media/../片.mp4",
                "Media/.. /片.mp4",
                "Media//片.mp4",
                "Media/片.srt",
                "Media/片.jpg",
                "Media/片.nfo",
                "Media/a\\b.mp4",
                "Media/片.mp4:stream.mp4",
                "Media/*.mp4",
                "Media/\u202e片.mp4",
            )) {
            assertFalse(path, server.canDelete(e.copy(path = path)))
        }
        assertTrue(e.matchesRemote(1024, 1234))
        assertFalse(e.matchesRemote(1025, 1234))
        assertFalse(e.matchesRemote(1024, 1235))
    }

    @Test
    fun cleanupTargetsOnlyMatchingLocation() {
        val server = source("nas")
        val direct = source("NAS/影片/剧集")
        val remote = server.remotePath("影片/剧集/小样.mp4")
        assertEquals("剧集/小样.mp4", direct.indexPathFor(server, remote))
        assertEquals("影片/剧集/小样.mp4", server.indexPathFor(direct, remote))
        for (other in listOf("nas/影片/电影", "nas/共享", "other/影片", "nas:1445/影片")) {
            assertNull(source(other).indexPathFor(server, remote))
        }
    }

    @Test
    fun pathsStayInsideConfiguredFolder() {
        val s = source("nas", "Share/家庭")
        assertTrue(s.allows("家庭"))
        assertTrue(s.allows("家庭/电影/1.mkv"))
        assertFalse(s.allows(""))
        assertFalse(s.allows("家庭2"))
        assertFalse(s.allows("家庭/../电影"))
        assertFalse(s.allows("家庭/abc\\..\\.."))
        assertEquals("家庭", parent(join("家庭", "旅行")))
        assertEquals("", parent("电影"))
    }

    @Test
    fun separateEpisodesAndLanguageSuffixes() {
        val v = "电影.E1.MKV"
        assertTrue(isSidecar(v, "电影.e1.srt"))
        assertTrue(isSidecar(v, "电影.E1.zh-Hans.ASS"))
        assertTrue(isSidecar(v, "电影.E1_繁体.vtt"))
        assertFalse(isSidecar(v, "电影.E12.srt"))
        assertFalse(isSidecar(v, "电影.E1.nfo"))
    }

    @Test
    fun foldersFirstAndNaturalOrder() {
        val items =
            listOf(
                Entry("x", "E10.mkv", size = 3),
                Entry("x", "E2.mkv", size = 1),
                Entry("x", "Z", true),
            )
        assertEquals(listOf("Z", "E2.mkv", "E10.mkv"), items.ordered(Sort.Name).map { it.name })
        assertEquals("E10.mkv", items.ordered(Sort.Large)[1].name)
        assertTrue(items.first().series)
        assertNotEquals(items.first().key, items.first().copy(source = "y").key)
    }

    @Test
    fun progressAndLabels() {
        val video =
            Entry(
                "x",
                "深空.2160p.HEVC.mkv",
                width = 3840,
                height = 1600,
                progress = 130,
                duration = 100,
            )
        assertEquals("深空", video.display)
        assertEquals("4K", video.resolution)
        assertEquals(1f, video.fraction, 0f)
        assertTrue(video.completed)
        assertFalse(video.copy(duration = 0).completed)
        assertEquals("1:04:03", clock(3843000))
        assertEquals("00:00", clock(-1))
        assertEquals("5.0 GB", sizeText(5368709120))
    }

    @Test
    fun shortReadsSeekAndEof() {
        val original = ByteArray(150) { it.toByte() }
        var calls = 0
        val window =
            ReadWindow(150, 32) { at, buf, size ->
                calls++
                val n = minOf(8, size)
                original.copyInto(buf, 0, at.toInt(), at.toInt() + n)
                n
            }
        val out = ByteArray(64)
        assertEquals(4, window.read(0, out, 0, 4))
        assertEquals(3, window.read(1, out, 1, 3))
        assertEquals(1, calls)
        assertEquals(58, window.read(27, out, 3, 58))
        assertArrayEquals(original.copyOfRange(27, 85), out.copyOfRange(3, 61))
        assertEquals(8, window.read(142, out, 0, 40))
        assertEquals(0, window.read(150, out, 0, 10))
        assertEquals(50, window.read(3, out, 0, 50))
        assertArrayEquals(original.copyOfRange(3, 53), out.copyOf(50))
        assertThrows(IllegalArgumentException::class.java) { window.read(7, out, 13, 52) }
    }

    @Test
    fun positionsOverFourGiB() {
        val end = 6L * 1024 * 1024 * 1024 + 1
        val window =
            ReadWindow(end, 32) { at, buf, n ->
                for (i in 0 until n) buf[i] = ((at + i) % 239).toByte()
                n
            }
        val out = ByteArray(96)
        assertEquals(81, window.read(end - 81, out, 0, 96))
        assertEquals(((end - 1) % 239).toByte(), out[80])
    }

    @Test
    fun prematureEndIsAnError() {
        val window = ReadWindow(100, 32) { _, _, _ -> 0 }
        assertThrows(IOException::class.java) { window.read(0, ByteArray(1), 0, 1) }
    }
}
