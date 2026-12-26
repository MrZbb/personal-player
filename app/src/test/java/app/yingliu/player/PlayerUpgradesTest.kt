package app.yingliu.player

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class PlayerUpgradesTest {
    @Test
    fun preferredChineseTrackPrioritizesSimplifiedAndBilingual() {
        val tracks =
            listOf(
                trackChoice(0, "English", "eng"),
                trackChoice(1, "繁體中文", "zh-Hant"),
                trackChoice(2, "中文", "zho"),
                trackChoice(3, "简体双语", "zh-Hans"),
            )
        val picked = pickPreferredTrack(tracks, "zh")
        assertNotNull(picked)
        assertEquals(3, picked!!.index)
        assertEquals(0, pickPreferredTrack(tracks, "en")!!.index)
        assertNull(pickPreferredTrack(tracks, "ja"))
        assertNull(pickPreferredTrack(tracks, "off"))
        assertNull(pickPreferredTrack(tracks, ""))
    }

    @Test
    fun preferredSidecarSelectsChineseOverAlphabeticalEnglish() {
        val files = listOf("sub-0.en.srt", "sub-1.zh-Hant.srt", "sub-2.zh-Hans.ass")
        assertEquals(2, pickPreferredSidecarIndex(files, null, "zh"))
        assertEquals(0, pickPreferredSidecarIndex(files, null, "en"))
        assertEquals(-1, pickPreferredSidecarIndex(files, null, "off"))
        assertEquals(-1, pickPreferredSidecarIndex(files, TrackChoice("", "", -1), "zh"))
        assertEquals(
            1,
            pickPreferredSidecarIndex(files, trackChoice(0, "sub-0.zh-Hant.srt"), "zh"),
        )
        assertEquals(-1, pickPreferredSidecarIndex(emptyList(), null, "zh"))
    }

    @Test
    fun rateFormattingPlayModeAndAbLoop() {
        assertEquals("0.5×", rateText(0.5f))
        assertEquals("1×", rateText(1f))
        assertEquals("1.25×", rateText(1.25f))
        assertEquals("5×", rateText(5f))
        assertTrue(playbackRates.contains(5f))
        assertEquals(PlayMode.NEXT, PlayMode.fromId(null, autoFallback = true))
        assertEquals(PlayMode.PAUSE, PlayMode.fromId(null, autoFallback = false))
        assertEquals(PlayMode.LOOP_ONE, PlayMode.fromId("loop_one", autoFallback = false))
        assertEquals(PlayMode.LOOP_ALL, PlayMode.fromId("loop_all", autoFallback = true))

        val idle = AbLoop()
        assertFalse(idle.hasStart)
        assertFalse(idle.active)
        val startOnly = AbLoop(startMs = 10_000L)
        assertTrue(startOnly.hasStart)
        assertFalse(startOnly.active)
        assertFalse(startOnly.shouldJump(20_000L))
        val active = AbLoop(startMs = 10_000L, endMs = 25_000L)
        assertTrue(active.active)
        assertFalse(active.shouldJump(24_999L))
        assertTrue(active.shouldJump(25_000L))
    }

    @Test
    fun subtitleEncodingAutoDetectsUtf8BomUtf16AndGb18030() {
        val text = "1\n00:00:01,000 --> 00:00:03,000\n你好，光影世界！\n"
        val utf8 = text.toByteArray(Charsets.UTF_8)
        assertArrayEquals(utf8, decodeSubtitleBytes(utf8, SubtitleEncoding.AUTO))

        val bomUtf8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8
        assertEquals(text, decodeSubtitleBytes(bomUtf8, SubtitleEncoding.AUTO).toString(Charsets.UTF_8))

        val utf16Le =
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertEquals(text, decodeSubtitleBytes(utf16Le, SubtitleEncoding.AUTO).toString(Charsets.UTF_8))

        val gbBytes = text.toByteArray(Charset.forName("GB18030"))
        assertFalse(isValidUtf8(gbBytes))
        assertEquals(text, decodeSubtitleBytes(gbBytes, SubtitleEncoding.AUTO).toString(Charsets.UTF_8))

        val big5Text = "繁體字幕測試"
        val big5Bytes = big5Text.toByteArray(Charset.forName("Big5"))
        assertEquals(
            big5Text,
            decodeSubtitleBytes(big5Bytes, SubtitleEncoding.BIG5).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun subtitleSubdirAndCacheNaming() {
        assertTrue(isSubtitleSubdir("Subs"))
        assertTrue(isSubtitleSubdir("Subtitles"))
        assertTrue(isSubtitleSubdir("字幕"))
        assertFalse(isSubtitleSubdir("Extras"))
        assertEquals("sub-0.zh-Hans.srt", subtitleCacheNameFromPath("海边.mkv", "海边.zh-Hans.srt", 0))
        assertEquals("sub-1.2_Chinese.ass", subtitleCacheNameFromPath("海边.mkv", "2_Chinese.ass", 1))
    }

    @Test
    fun asyncPrefetchWindowReadsSeeksPrefetchesAndHandlesLargeOffsets() {
        val data = ByteArray(1024) { ((it * 31) % 251).toByte() }
        AsyncPrefetchWindow(
            length = data.size.toLong(),
            blockSize = 64,
            maxBlocks = 8,
            aheadBlocks = 4,
        ) { at, buf, off, size ->
            val n = minOf(24, size)
            data.copyInto(buf, off, at.toInt(), at.toInt() + n)
            n
        }.use { win ->
            val out = ByteArray(100)
            assertEquals(50, win.read(0, out, 0, 50))
            assertArrayEquals(data.copyOfRange(0, 50), out.copyOfRange(0, 50))
            // Give background prefetcher a moment to fill ahead blocks.
            Thread.sleep(80)
            assertTrue(win.bufferedAheadBytes() > 0L)
            assertTrue(win.bytesPerSecond() > 0L)
            // Seek near the end across block boundaries.
            assertEquals(74, win.read(950, out, 10, 90))
            assertArrayEquals(data.copyOfRange(950, 1024), out.copyOfRange(10, 84))
            assertEquals(0, win.read(1024, out, 0, 10))
        }

        // Verify 64-bit offsets > 4 GiB.
        val over4G = 5L * 1024 * 1024 * 1024 + 17
        AsyncPrefetchWindow(
            length = over4G,
            blockSize = 64,
            maxBlocks = 4,
            aheadBlocks = 2,
        ) { at, buf, off, size ->
            for (i in 0 until size) buf[off + i] = ((at + i) % 199).toByte()
            size
        }.use { win ->
            val out = ByteArray(40)
            assertEquals(40, win.read(over4G - 40, out, 0, 40))
            assertEquals(((over4G - 1) % 199).toByte(), out[39])
        }
    }

    @Test
    fun assrtParsingAndZipExtraction() {
        val searchJson =
            """{"status":0,"sub":{"subs":[{"id":998,"native_name":"流浪地球","videoname":"Wandering.Earth.2019.mkv","lang":{"desc":"简英双语"},"subtype":"ass","vote_score":9.2}]}}"""
        val matches = parseAssrtSearch(searchJson)
        assertEquals(1, matches.size)
        assertEquals(998L, matches[0].id)
        assertEquals("ASS", matches[0].format)
        assertEquals("简英双语", matches[0].language)

        val detailJson =
            """{"status":0,"sub":{"subs":[{"id":998,"filelist":[{"f":"movie.en.srt","url":"https://file.assrt.net/1.srt"},{"f":"movie.chs.ass","url":"https://file.assrt.net/2.ass"}]}]}}"""
        val files = parseAssrtDetail(detailJson)
        assertEquals(2, files.size)
        assertEquals("movie.chs.ass", pickBestSubtitleCandidate(files, "zh")?.filename)

        val zipBytes =
            ByteArrayOutputStream().use { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("__MACOSX/._bad.srt"))
                    zos.write("junk".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("../evil.srt"))
                    zos.write("bad".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("folder/english.srt"))
                    zos.write("hello".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("folder/简体双语.ass"))
                    zos.write("你好".toByteArray())
                    zos.closeEntry()
                }
                bos.toByteArray()
            }
        val extracted = extractSubtitleFromZip(zipBytes, "zh")
        assertNotNull(extracted)
        assertEquals("ass", extracted!!.extension)
        assertEquals("你好", extracted.bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun dlnaSsdpXmlSoapAndTimeHelpers() {
        val ssdp =
            "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nLOCATION: http://192.168.1.50:49152/desc.xml\r\n\r\n"
        assertEquals("http://192.168.1.50:49152/desc.xml", parseSsdpLocation(ssdp))

        val base = "http://192.168.1.50:49152/desc.xml".toHttpUrl()
        val xml =
            """<?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>客厅小米电视</friendlyName>
                <UDN>uuid:tv-001</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/upnp/control/AVTransport1</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/RenderingControl1</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>"""
        val device = parseDlnaDeviceXml(base, xml)
        assertNotNull(device)
        assertEquals("客厅小米电视", device!!.name)
        assertEquals("http://192.168.1.50:49152/upnp/control/AVTransport1", device.avTransportUrl)
        assertEquals(
            "http://192.168.1.50:49152/upnp/control/RenderingControl1",
            device.renderingControlUrl,
        )

        // Reject cross-origin controlURL (SSRF defense).
        val evilXml = xml.replace("/upnp/control/AVTransport1", "http://169.254.169.254/latest")
        assertNull(parseDlnaDeviceXml(base, evilXml))

        // Reject XXE / DOCTYPE.
        assertThrows(IOException::class.java) {
            parseDlnaDeviceXml(base, "<!DOCTYPE x><root/>")
        }

        assertEquals("01:02:03", formatDlnaTime(3_723_000L))
        assertEquals(3_723_000L, parseDlnaTime("1:02:03.450"))
        assertEquals(-1L, parseDlnaTime("NOT_IMPLEMENTED"))

        val didl =
            buildDidlLite(
                "A & B <4K>",
                "http://192.168.1.10:8080/tok/video.mkv",
                "video/x-matroska",
                12345L,
                60_000L,
                "http://192.168.1.10:8080/tok/sub.srt",
                "srt",
            )
        assertTrue(didl.contains("A &amp; B &lt;4K&gt;"))
        assertTrue(didl.contains("CaptionInfoEx"))
        assertTrue(didl.contains("pv:subtitleFileUri"))

        val soap = buildSoapEnvelope(DLNA_AV_TRANSPORT, "Play", listOf("InstanceID" to "0", "Speed" to "1"))
        assertTrue(soap.contains("<u:Play xmlns:u=\"$DLNA_AV_TRANSPORT\">"))
        assertEquals("PLAYING", extractXmlTag("<s:Body><CurrentTransportState>PLAYING</CurrentTransportState></s:Body>", "CurrentTransportState"))
    }

    @Test
    fun httpRangeAndLocalCastServerServeRangeAndEnforceToken() {
        assertEquals(HttpByteRange(0, 9), parseHttpRange("bytes=0-9", 100))
        assertEquals(HttpByteRange(50, 99), parseHttpRange("bytes=50-", 100))
        assertEquals(HttpByteRange(80, 99), parseHttpRange("bytes=-20", 100))
        assertEquals(HttpByteRange(90, 99), parseHttpRange("bytes=90-500", 100))
        assertNull(parseHttpRange("bytes=100-120", 100))
        assertNull(parseHttpRange("items=0-5", 100))

        val payload = ByteArray(256) { it.toByte() }
        val subtitle = "1\n00:00:00,000 --> 00:00:02,000\n测试字幕\n".toByteArray(Charsets.UTF_8)
        val client = OkHttpClient()
        LocalCastServer(
            length = payload.size.toLong(),
            videoExt = "mkv",
            readAt = { at, buf, off, size ->
                val n = minOf(size, payload.size - at.toInt())
                payload.copyInto(buf, off, at.toInt(), at.toInt() + n)
                n
            },
            subtitleBytes = subtitle,
            subtitleExt = "srt",
            bindAddress = InetAddress.getLoopbackAddress(),
        ).use { server ->
            val host = "127.0.0.1"
            // Wrong token rejected.
            client.newCall(Request.Builder().url("http://$host:${server.port}/bad/video.mkv").build())
                .execute()
                .use { assertEquals(404, it.code) }

            // HEAD returns metadata.
            client.newCall(Request.Builder().url(server.videoUrl(host)).head().build())
                .execute()
                .use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("bytes", resp.header("Accept-Ranges"))
                    assertEquals("256", resp.header("Content-Length"))
                    assertEquals("video/x-matroska", resp.header("Content-Type"))
                }

            // Byte range returns 206 + exact slice.
            client.newCall(
                Request.Builder().url(server.videoUrl(host)).header("Range", "bytes=10-29").build()
            )
                .execute()
                .use { resp ->
                    assertEquals(206, resp.code)
                    assertEquals("bytes 10-29/256", resp.header("Content-Range"))
                    assertArrayEquals(payload.copyOfRange(10, 30), resp.body!!.bytes())
                }

            // Out-of-bounds range returns 416.
            client.newCall(
                Request.Builder().url(server.videoUrl(host)).header("Range", "bytes=500-600").build()
            )
                .execute()
                .use { assertEquals(416, it.code) }

            // Subtitle endpoint returns UTF-8 text.
            client.newCall(Request.Builder().url(server.subtitleUrl(host)!!).build())
                .execute()
                .use { resp ->
                    assertEquals(200, resp.code)
                    assertArrayEquals(subtitle, resp.body!!.bytes())
                }
        }
    }

    @Test
    fun techInfoFormattingHelpers() {
        assertEquals("HEVC (H.265)", friendlyCodec("hevc"))
        assertEquals("Dolby Digital+ (EAC3)", friendlyCodec("eac3"))
        assertEquals("5.1 环绕声", channelText(6))
        assertEquals("杜比视界 (Dolby Vision)", detectHdrHint("Movie.2160p.DV.HDR.mkv", "hevc", 2))
        assertEquals("HDR10", detectHdrHint("Movie.2160p.HDR10.mkv", "hevc", 2))
        assertEquals("10-bit (Main 10)", detectHdrHint("Movie.mkv", "hevc", 2))
        assertEquals("2.0 MB/s", speedText(2L * 1024 * 1024))
    }

    @Test
    fun prefetchWindowClearsCacheImmediatelyAndBoundsByHeap() {
        val data = ByteArray(1024) { (it % 127).toByte() }
        val win =
            AsyncPrefetchWindow(
                length = data.size.toLong(),
                blockSize = 64,
                maxBlocks = 16,
                aheadBlocks = 8,
            ) { at, buf, off, size ->
                val n = minOf(size, data.size - at.toInt())
                data.copyInto(buf, off, at.toInt(), at.toInt() + n)
                n
            }
        val out = ByteArray(64)
        assertEquals(64, win.read(0, out, 0, 64))
        Thread.sleep(60)
        assertTrue(win.cachedBlockCount() > 0)
        win.cancel()
        assertEquals(0, win.cachedBlockCount())
        assertEquals(0L, win.bufferedAheadBytes())
        win.close()
        assertEquals(0, win.cachedBlockCount())

        // On 192 MiB heap, 64x512KB (32 MiB) is capped safely (~27 MiB = 54 blocks).
        assertEquals(54, effectivePrefetchBlocks(64, 512 * 1024, 192L * 1024 * 1024))
        // On 512 MiB tablet heap, full 64 blocks (32 MiB) is preserved.
        assertEquals(64, effectivePrefetchBlocks(64, 512 * 1024, 512L * 1024 * 1024))
    }

    @Test
    fun seekClampLanguageHintsAndTransformDimensions() {
        assertEquals(0L, clampSeekTarget(-5000L, 180_000L))
        assertEquals(179_000L, clampSeekTarget(185_000L, 180_000L))
        assertEquals(179_000L, clampSeekTarget(179_999L, 180_000L))
        assertEquals(120_000L, clampSeekTarget(120_000L, 180_000L))
        assertEquals(1499L, clampSeekTarget(5000L, 1500L))

        assertTrue(vlcLanguageHint("zh")!!.contains("zh-Hans"))
        assertEquals("en,eng", vlcLanguageHint("en"))
        assertNull(vlcLanguageHint("off"))
        assertNull(vlcLanguageHint(""))

        assertEquals(1600 to 1000, transformedDimensions(1600, 1000, 0))
        assertEquals(1000 to 1600, transformedDimensions(1600, 1000, 90))
        assertEquals(1600 to 1000, transformedDimensions(1600, 1000, 180))
        assertEquals(1000 to 1600, transformedDimensions(1600, 1000, 270))
    }
}
