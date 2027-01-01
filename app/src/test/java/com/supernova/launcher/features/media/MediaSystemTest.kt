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

    // -- Broadened routing: bare play / app asks and pictures ----------

    @Test
    fun `a bare play ask is a media ask`() {
        assertTrue(MediaSearch.looksMedia("play Frank Sinatra New York New York"))
        assertTrue(MediaSearch.looksMedia("play New York New York by Frank Sinatra"))
        assertTrue(MediaSearch.looksMedia("put on some jazz"))
        assertFalse(MediaSearch.looksMedia("play chess with me"))
        assertFalse(MediaSearch.looksMedia("let's play a game of poker"))
    }

    @Test
    fun `a download an app ask is a media ask`() {
        assertTrue(MediaSearch.looksMedia("get me a chess app"))
        assertTrue(MediaSearch.looksMedia("download the lichess app"))
        assertTrue(MediaSearch.looksMedia("find an open source podcast app"))
    }

    @Test
    fun `picture asks parse query and count`() {
        assertEquals("Eiffel Tower" to 1, MediaSearch.pictureAsk("show me a picture of the Eiffel Tower"))
        assertEquals("cats" to 3, MediaSearch.pictureAsk("photos of cats"))
        assertEquals("mountains at sunset" to 5, MediaSearch.pictureAsk("show me 5 photos of mountains at sunset"))
        assertEquals("platypus" to 1, MediaSearch.pictureAsk("what does a platypus look like"))
        assertEquals("dogs" to 6, MediaSearch.pictureAsk("show me six pictures of dogs"))
        assertEquals(null, MediaSearch.pictureAsk("tell me about cats"))
    }

    // -- Fake cards in model replies ------------------------------------------------

    @Test
    fun `fake app and media markers are recognised`() {
        val appReply = "Here are the top options:\n" +
            "```\nAPP_CARD_JSON: {\"packageName\": \"org.lichess.mobileapp\", \"source\": \"github\"}\n```\n" +
            "```\nAPP_CARD_JSON: {\"packageName\": \"com.chess\", \"source\": \"fdroid\"}\n```"
        assertTrue(MediaSearch.hasFakeReplyMarkers(appReply))
        assertEquals(listOf("lichess", "chess"), MediaSearch.fakeAppQueries(appReply))
        val songReply = "{\"type\": \"media\", \"query\": \"New York New York Frank Sinatra\"}"
        assertTrue(MediaSearch.hasFakeReplyMarkers(songReply))
        assertEquals(
            listOf("New York New York Frank Sinatra"),
            MediaSearch.fakeMediaQueries(songReply)
        )
        assertFalse(
            MediaSearch.hasFakeReplyMarkers(
                "Playing it.\nMEDIA_CARD_JSON: {\"type\":\"media_card\",\"mediaType\":\"audio\",\"title\":\"X\"}"
            )
        )
        assertFalse(MediaSearch.hasFakeReplyMarkers("A perfectly ordinary reply."))
    }

    @Test
    fun `fake markers strip cleanly and real cards survive`() {
        val appReply = "Options:\n```json\n" +
            "APP_CARD_JSON: {\"packageName\": \"org.lichess.mobileapp\"}\n```\n" +
            "MEDIA_CARD_JSON: {\"type\":\"media_card\",\"mediaType\":\"apk\",\"title\":\"Lichess\"}"
        val stripped = MediaSearch.stripFakeReplyMarkers(appReply)
        assertFalse("APP_CARD_JSON" in stripped)
        assertFalse("```" in stripped)
        assertTrue("MEDIA_CARD_JSON" in stripped)
        assertEquals("lichess", MediaSearch.appQueryFromFakePackage("org.lichess.mobileapp"))
        assertEquals("chess", MediaSearch.appQueryFromFakePackage("com.chess"))
    }

    @Test
    fun `image heads are recognised`() {
        assertTrue(MediaFetchers.isImageHead(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(MediaFetchers.isImageHead(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertTrue(MediaFetchers.isImageHead("RIFFxxxxWEBP".toByteArray(Charsets.US_ASCII)))
        assertTrue(MediaFetchers.isImageHead("GIF89a".toByteArray(Charsets.US_ASCII)))
        assertFalse(MediaFetchers.isImageHead("<html>404".toByteArray(Charsets.US_ASCII)))
        assertFalse(MediaFetchers.isImageHead(byteArrayOf(1, 2)))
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
