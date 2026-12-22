package app.yingliu.player

import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class MediaSourcesTest {
    @Test
    fun addressesAndKeysKeepProtocolAndDirectory() {
        val dav = networkSource(SourceKind.DAV, "nas:5006/dav/我的 电影/%23电影/")
        assertEquals("https://nas:5006", dav.endpoint())
        assertEquals("dav/我的 电影/#电影", dav.share)
        assertEquals("/dav/我的 电影/#电影/abc #2.mkv", dav.networkPath("abc #2.mkv"))
        assertTrue(dav.allows("电影: 夏日 ?.mp4"))
        val ftp = networkSource(SourceKind.FTP, "ftp://[fd00::1]/")
        assertEquals("ftp://[fd00::1]:21", ftp.endpoint())
        val nfs = networkSource(SourceKind.NFS, "nfs://nas/volume1")
        assertEquals(2049, nfs.port)
        val smb = sourceFromInput(null, "", "nas:5006/dav", "", "", "")
        for (s in listOf(dav, ftp, nfs, nfs.copy(kind = SourceKind.LOCAL))) {
            assertTrue(s.allows(""))
            assertFalse(s.isServerRoot(""))
            assertFalse(s.allows("../other"))
            assertFalse(s.allows("nested/../other"))
            assertFalse(s.canDelete(Entry(s.id, "电影/海边.mp4")))
            assertNull(s.indexPathFor(smb, smb.remotePath("我的 电影/#电影/片.mp4")))
            assertThrows(IllegalArgumentException::class.java) { s.remotePath("电影.mp4") }
        }
    }

    @Test
    fun invalidOrAmbiguousNetworkPathsAreRejected() {
        for (bad in
            listOf(
                "",
                "ftp://nas/电影",
                "nas:65536",
                "nas:",
                "nas:0",
                "https://guest:p@host",
                "nas/%2e%2e",
                "nas/a%2Fb",
                "nas/a%5cb",
                "nas/a%0D%0A",
                "nas/x?pw",
                "nas/#secret",
                "nas/%",
            )) {
            assertThrows(bad, IllegalArgumentException::class.java) {
                networkSource(SourceKind.DAV, bad)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            networkSource(SourceKind.FTP, "nas", user = "a\nPASS")
        }
        assertThrows(SourceProblem::class.java) { lanAddresses("203.0.113.42") }
        assertTrue(lanAddresses("127.0.0.1").single().isLoopbackAddress)
        assertTrue(lanAddresses("fd00::1").isNotEmpty())
    }

    @Test
    fun subtitleCachesPreserveLanguageWithoutDirectoryComponents() {
        assertEquals("sub-0.zh-Hans.srt", subtitleCacheName("A.mkv", "A.zh-Hans.SRT", 0))
        assertEquals("sub-4.繁体.ass", subtitleCacheName("海边.mp4", "海边-繁体.ass", 4))
        assertEquals("sub-2.ssa", subtitleCacheName("A.mkv", "A.ssa", 2))
        val tricky = subtitleCacheName("A.mkv", "A.../xyz/../\\" + "中".repeat(90) + ".ass", 7)
        assertTrue(validSegment(tricky))
        assertTrue(tricky.length < 64)
        assertThrows(IllegalArgumentException::class.java) {
            subtitleCacheName("A.mkv", "AB.srt", 0)
        }
    }

    private fun props(href: String, value: String = "<d:collection/>") =
        """
        <d:response><d:href>$href</d:href>
          <d:propstat><d:prop><d:resourcetype>$value</d:resourcetype>
            <d:getcontentlength>10</d:getcontentlength>
            <d:getlastmodified>Sun, 06 Nov 1994 08:49:37 GMT</d:getlastmodified></d:prop>
            <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
          <d:propstat><d:prop><d:getcontentlength>123456</d:getcontentlength></d:prop>
            <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
        </d:response>
    """
            .trimIndent()

    @Test
    fun webDavListsOnlyChildrenAndSeeksInOneStreamUntilPositionChanges() {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val dav =
                networkSource(
                    SourceKind.DAV,
                    "http://127.0.0.1:${server.port}/dav",
                    user = "reader",
                )
            val listing =
                """
                <d:multistatus xmlns:d="DAV:">
                  ${props("/dav/")}
                  ${props("/dav/%E5%BD%B1%E7%89%87%20%231%2B.mp4", "")}
                  ${props("/dav/series/")}
                  ${props("https://other.invalid/dav/not-a-child.mp4")}
                  ${props("/dav/out/hidden.mp4")}
                  ${props("/dav/a%2Fb.mp4")}
                  ${props("/dav/%2e%2e/private.mp4")}
                  ${props("/other/movie.mkv")}
                </d:multistatus>
            """
                    .trimIndent()
            server.enqueue(MockResponse().setResponseCode(207).setBody(listing))
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-9/10")
                    .setBody("0123456789")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-9/10")
                    .setBody("89")
            )
            val pass = "secret".toCharArray()
            Share.connect(dav, pass).use { share ->
                assertTrue(pass.all { it == '\u0000' })
                val files = share.list("")
                assertEquals(listOf("影片 #1+.mp4", "series"), files.map { it.path })
                assertEquals(10L, files.first().size)
                assertEquals(784111777000L, files.first().modified)
                assertTrue(files.last().folder)
                assertFalse(files.first().folder)
                assertThrows(SourceProblem::class.java) { share.deleteVideo(files.first()) }
                share.open(files.first().path).use { file ->
                    assertEquals(10L, file.length)
                    val out = ByteArray(6)
                    assertEquals(2, file.read(out, 0, 0, 2))
                    assertEquals(2, file.read(out, 2, 2, 2))
                    assertEquals(2, file.read(out, 8, 4, 2))
                    assertEquals("012389", String(out))
                    assertEquals(0, file.read(out, 10, 0, 1))
                }
            }
            val propfind = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("PROPFIND", propfind.method)
            assertEquals("/dav/", propfind.path)
            assertEquals("1", propfind.getHeader("Depth"))
            assertEquals(Credentials.basic("reader", "secret"), propfind.getHeader("Authorization"))
            val firstGet = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("GET", firstGet.method)
            assertEquals("/dav/%E5%BD%B1%E7%89%87%20%231+.mp4", firstGet.path)
            assertEquals("bytes=0-", firstGet.getHeader("Range"))
            assertEquals("bytes=8-", server.takeRequest(3, TimeUnit.SECONDS)?.getHeader("Range"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun webDavRefusesRedirectsUnsupportedRangeAndXmlDeclarations() {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val dav = networkSource(SourceKind.DAV, "http://127.0.0.1:${server.port}")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/new"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("no range"))
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 5-9/10")
                    .setBody("56789")
            )
            server.enqueue(MockResponse().setResponseCode(207).setBody("<!DOCTYPE d><d/>"))
            Share.connect(dav, charArrayOf()).use { share ->
                assertThrows(SourceProblem::class.java) { share.list("") }
                assertEquals(1, server.requestCount)
                assertThrows(SourceProblem::class.java) { share.open("x.mkv") }
                assertThrows(SourceProblem::class.java) { share.open("x.mkv") }
                assertThrows(IOException::class.java) { share.list("") }
            }
        }
    }
}
