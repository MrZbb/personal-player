package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class WatchFeaturesTest {
    @Test
    fun oneProfilePerShowAndSource() {
        val first = Entry("a", "电视剧/人间/Season 1/人间.S01E02.mkv")
        assertEquals(
            first.preferenceKey,
            first.copy(path = "电视剧/人间/Season 2/人间.S02E01.mkv").preferenceKey,
        )
        assertNotEquals(first.preferenceKey, first.copy(source = "b").preferenceKey)
        assertNotEquals(
            first.preferenceKey,
            first.copy(path = "电视剧/荒野/Season 1/荒野.S01E02.mkv").preferenceKey,
        )
        assertEquals(Entry("a", "电影/海边.mkv").preferenceKey, Entry("a", "电影/渔村.mp4").preferenceKey)
        assertNotEquals(
            Entry("a", "电影/海边.mkv").preferenceKey,
            Entry("a", "纪录片/海边.mkv").preferenceKey,
        )
    }

    @Test
    fun audioMatchesLanguageAcrossStreamReordering() {
        val desired = trackChoice(1, "Track 2 - Japanese", "jpn")
        val choices = listOf(trackChoice(0, "日语", "ja"), trackChoice(1, "英语", "eng"))
        assertEquals(choices[0], desired.match(choices))
        assertNull(desired.match(choices.drop(1)))
        assertNull(TrackChoice("", "", -1).match(choices))
    }

    @Test
    fun subtitleMatchesSuffixEvenWhenOrderChanges() {
        val desired = trackChoice(0, "sub-0.zh-Hans.srt")
        val choices =
            listOf(trackChoice(0, "sub-0.zh-Hant.srt"), trackChoice(1, "sub-1.zh-Hans.srt"))
        assertEquals("zh", desired.language)
        assertEquals(choices[1], desired.match(choices))
        val unknown = trackChoice(1, "轨道 2")
        assertEquals(1, unknown.match(listOf(trackChoice(0, null), trackChoice(1, null)))?.index)
        assertNull(unknown.match(choices))
    }

    @Test
    fun introOnlyAtStartAndWithEnoughRuntime() {
        val skip = SkipTimes(90, 120)
        assertTrue(skip.shouldSkipIntro(0, 100, 1_200_000))
        assertFalse(skip.shouldSkipIntro(9000, 9000, 1_200_000))
        assertFalse(skip.shouldSkipIntro(0, 90_000, 1_200_000))
        assertFalse(skip.shouldSkipIntro(0, 0, 210_000))
        assertFalse(skip.shouldSkipIntro(0, 0, 0))
        assertFalse(SkipTimes(2000, 1).validFor(4_000_000))
        assertFalse(SkipTimes(-1, 0).validFor(4_000_000))
    }

    @Test
    fun creditsCountdownUsesPlaybackRate() {
        val skip = SkipTimes(20, 5)
        assertFalse(skip.nearCredits(85_000, 100_000, 1f))
        assertTrue(skip.nearCredits(85_000, 100_000, 2f))
        assertTrue(skip.nearCredits(90_000, 100_000, 1f))
        assertFalse(SkipTimes().nearCredits(99_000, 100_000, 1f))
        assertFalse(skip.nearCredits(9_000, 10_000, 1f))
    }

    @Test
    fun timerPreventsAutoplayAcrossQueue() {
        assertTrue(SleepTimer().allowsNext(500))
        assertFalse(SleepTimer(endOfEpisode = true).allowsNext(500))
        val timer = SleepTimer(deadline = 10_000)
        assertTrue(timer.allowsNext(9_999))
        assertFalse(timer.allowsNext(10_000))
        assertTrue(timer.expired(10_001))
    }

    @Test
    fun manualSubtitleRequiresNonemptyBoundedData() {
        val bytes = "海边".toByteArray()
        assertArrayEquals(bytes, readSubtitle(bytes.inputStream(), bytes.size))
        assertThrows(IllegalArgumentException::class.java) {
            readSubtitle(bytes.inputStream(), bytes.size - 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readSubtitle(byteArrayOf().inputStream())
        }
    }
}
