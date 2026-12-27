package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class PicksTest {
    private val seed = Entry("s","a.mp4",favorite=true,progress=500,duration=600,
        film=FilmInfo(actors=listOf(Performer("小舟")),genres=listOf("自然"),collection="湖泊"))
    private val match = Entry("s","b.mp4",film=FilmInfo(actors=listOf(Performer("小舟"))))
    private val high = Entry("s","c.mp4",film=FilmInfo(rating=4.8))
    private val catalog = listOf(high, match, seed, match.copy(hidden=true,path="private.mp4"),
        match.copy(folder=true,path="folder"), match)
    @Test fun knownTasteAndColdStart() {
        assertEquals(listOf(match,high),picks(catalog).map { it.film })
        assertEquals(high, picks(catalog,personalized=false).first().film)
        assertEquals(high,picks(listOf(match,high)).first().film)
        assertTrue(picks(listOf(seed)).isEmpty())
    }
    @Test fun similarNeverRecommendsSelfOrUnrelatedFilms() {
        assertEquals(listOf(match),picks(catalog,seed).map { it.film })
        assertTrue(picks(listOf(match),seed).isEmpty())
        assertTrue(picks(catalog,high).isEmpty())
        assertTrue(picks(catalog,seed).single().reason.contains("小舟"))
    }
    @Test fun surpriseStaysWithinFilterAndDoesNotRepeat() {
        assertEquals(match,surprise(listOf(high,match),high.key))
        assertEquals(high,surprise(listOf(high),high.key))
        assertNull(surprise(catalog.filter { it.folder || it.hidden },null))
    }
}
