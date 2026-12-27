package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class CinemaTest {
    @Test fun creditsAreExactPublicUniqueAndOrdered() {
        val a = Entry("source","a.mp4",film=FilmInfo(year=2020,actors=listOf(Performer("海"))))
        val b = a.copy(path="b.mp4",film=a.film.copy(year=2025))
        val films = listOf(a,b,a,a.copy(hidden=true,path="c.mp4"),a.copy(folder=true,path="d"),
            a.copy(path="e.mp4",film=FilmInfo(actors=listOf(Performer("海风")))))
        assertEquals(listOf(b,a),actorCredits(films,"海"))
        assertTrue(actorCredits(films,"未知").isEmpty())
    }
}
