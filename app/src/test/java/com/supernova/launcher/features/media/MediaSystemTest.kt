package com.supernova.launcher.features.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The media system's decision logic, off the phone: the arithmetic and
// unit evaluator, the podcast episode picker, and the intent gate that
// decides which asks the media system answers itself. The fetchers'
// network sides and the cards' views are exercised on a device; everything
// that can be wrong without one is checked here.
class MediaSystemTest {

    // -- Arithmetic ----------------------------------------------------------------

    @Test
    fun `arithmetic follows precedence and parentheses`() {
        assertEquals(104.0, MediaMath.evalArithmetic("12*8 + 40/5")!!, 0.0001)
        assertEquals(49.0, MediaMath.evalArithmetic("(3+4)^2")!!, 0.0001)
        assertEquals(2.0, MediaMath.evalArithmetic("2*3 - 4")!!, 0.0001)
        assertEquals(-5.0, MediaMath.evalArithmetic("-5 + 0")!!, 0.0001)
        assertEquals(512.0, MediaMath.evalArithmetic("2^9")!!, 0.0001)
        assertEquals(2.0, MediaMath.evalArithmetic("7 % 3 - 3 % 3 + 1")!!, 0.0001)
    }

    @Test
    fun `nonsense and division by zero come back null`() {
        assertNull(MediaMath.evalArithmetic("hello world"))
        assertNull(MediaMath.evalArithmetic("1/0"))
        assertNull(MediaMath.evalArithmetic("(3+4"))
        assertNull(MediaMath.evalArithmetic("3+*4"))
        assertNull(MediaMath.evalArithmetic(""))
    }

    @Test
    fun `solve covers units and bare expressions`() {
        val km = MediaMath.solve("5 km to miles")
        assertEquals(3.106855, km?.value!!, 0.001)
        val temp = MediaMath.solve("30 c to f")
        assertEquals(86.0, temp?.value!!, 0.001)
        val plain = MediaMath.solve("12*8")
        assertEquals(96.0, plain?.value!!, 0.001)
        assertNull(MediaMath.solve("what is your name"))
    }

    // -- Podcast episode selection ---------------------------------------------------

    private fun episode(title: String, number: Int) =
        MediaFetchers.RssEpisode(title, "https://example.com/$number.mp3", "", number, "30:00", "")

    @Test
    fun `latest and empty pick the newest episode`() {
        val episodes = listOf(episode("Newest", 10), episode("Older", 9))
        assertEquals("Newest", MediaFetchers.pickEpisode(episodes, null)?.title)
        assertEquals("Newest", MediaFetchers.pickEpisode(episodes, "latest")?.title)
        assertEquals("Newest", MediaFetchers.pickEpisode(episodes, "  ")?.title)
    }

    @Test
    fun `a number picks the matching episode`() {
        val episodes = listOf(episode("Newest", 10), episode("The One", 5), episode("Older", 4))
        assertEquals("The One", MediaFetchers.pickEpisode(episodes, "5")?.title)
        assertEquals("The One", MediaFetchers.pickEpisode(episodes, "episode 5")?.title)
    }

    @Test
    fun `a keyword picks the matching title, falling back to the newest`() {
        val episodes = listOf(episode("Newest", 10), episode("Cooking with Fire", 5))
        assertEquals("Cooking with Fire", MediaFetchers.pickEpisode(episodes, "fire")?.title)
        assertEquals("Newest", MediaFetchers.pickEpisode(episodes, "nonexistent topic")?.title)
        assertNull(MediaFetchers.pickEpisode(emptyList(), "5"))
    }

    // -- The intent gate ------------------------------------------------------------------

    @Test
    fun `media asks are recognised`() {
        assertTrue(MediaSearch.looksMedia("play some music"))
        assertTrue(MediaSearch.looksMedia("play the Joe Rogan podcast"))
        assertTrue(MediaSearch.looksMedia("find me a radio station for jazz"))
        assertTrue(MediaSearch.looksMedia("what is the weather in Paris"))
        assertTrue(MediaSearch.looksMedia("100 USD to EUR"))
        assertTrue(MediaSearch.looksMedia("12*8 + 4"))
        assertTrue(MediaSearch.looksMedia("find an apk for NewPipe"))
        assertTrue(MediaSearch.looksMedia("set a wallpaper of mountains"))
        assertTrue(MediaSearch.looksMedia("turn on the flashlight"))
        assertTrue(MediaSearch.looksMedia("set a timer for 10 minutes"))
        assertTrue(MediaSearch.looksMedia("recipe for pancakes"))
        assertTrue(MediaSearch.looksMedia("download the book by Andy Weir"))
        assertTrue(MediaSearch.looksMedia("lower the volume"))
        assertTrue(MediaSearch.looksMedia("volume up please"))
        assertTrue(MediaSearch.looksMedia("set the volume to 50%"))
        assertTrue(MediaSearch.looksMedia("mute the sound"))
    }

    // -- Raw tool-call blobs -----------------------------------------------------------

    @Test
    fun `a raw tool-call blob is a media query`() {
        assertEquals(
            "Frank Sinatra New York New York",
            MediaSearch.mediaQueryFromToolJson(
                "{\"query\": \"Frank Sinatra New York New York\"}"
            )
        )
        assertEquals(
            "Frank Sinatra New York New York",
            MediaSearch.mediaQueryFromToolJson(
                "```json\n{\"query\": \"Frank Sinatra New York New York\"}\n```"
            )
        )
        assertTrue(MediaSearch.looksMedia("{\"query\": \"playlist\"}"))
    }

    @Test
    fun `non-media JSON does not carry a query`() {
        assertNull(MediaSearch.mediaQueryFromToolJson("{\"other\": 1}"))
        assertNull(MediaSearch.mediaQueryFromToolJson("not json at all"))
        assertNull(MediaSearch.mediaQueryFromToolJson("{\"query\": \"\"}"))
    }

    // -- Launcher ops (Strata changing itself) --------------------------------------------

    @Test
    fun `launcher ops are recognised`() {
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("add a clock widget"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("add the weather widget to my home screen"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("move WhatsApp to page 2"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("put Spotify in the dock"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("remove Chrome from my home screen"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("add Spotify to my home screen"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("make the grid 4x6"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("make widgets rounded"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("change accent color to teal"))
        assertTrue(com.supernova.launcher.features.LauncherOps.looksLike("turn off code highlighting"))
        assertFalse(com.supernova.launcher.features.LauncherOps.looksLike("what is the weather"))
        assertFalse(com.supernova.launcher.features.LauncherOps.looksLike("tell me a story"))
    }

    @Test
    fun `grid asks parse columns and rows`() {
        assertEquals(4 to 6, com.supernova.launcher.features.LauncherOps.parseGrid("make the grid 4x6"))
        assertEquals(5 to null, com.supernova.launcher.features.LauncherOps.parseGrid("use 5 columns"))
        assertEquals(null to 7, com.supernova.launcher.features.LauncherOps.parseGrid("7 rows please"))
        assertEquals(null to null, com.supernova.launcher.features.LauncherOps.parseGrid("add a widget"))
    }

    @Test
    fun `ordinary chat is left alone`() {
        assertFalse(MediaSearch.looksMedia("tell me a joke"))
        assertFalse(MediaSearch.looksMedia("what is the capital of France"))
        assertFalse(MediaSearch.looksMedia("write me a poem about the sea"))
        assertFalse(MediaSearch.looksMedia("how are you"))
        assertFalse(MediaSearch.looksMedia("explain quantum physics"))
    }
}
