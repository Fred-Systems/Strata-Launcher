package com.supernova.launcher.features.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The decision logic added with the on-device converter and the unified
// open-video search: which conversion an attached file is being asked
// for, how duration words read, and how candidates from every provider
// are filtered, de-duplicated and ranked. The encoding and the network
// calls themselves are exercised on a device.
class ConverterAndVideosTest {

    // -- ConverterIntent ---------------------------------------------------------

    @Test
    fun `turn into audio extracts`() {
        val parsed = ConverterIntent.parse("turn this into audio", "video/mp4", "clip.mp4")
        assertEquals(ConverterIntent.Op.EXTRACT_AUDIO, parsed?.op)
    }

    @Test
    fun `extract audio phrases extract`() {
        val parsed = ConverterIntent.parse("extract the audio only", "video/mp4", "clip.mp4")
        assertEquals(ConverterIntent.Op.EXTRACT_AUDIO, parsed?.op)
    }

    @Test
    fun `compress to a height downscales`() {
        val parsed = ConverterIntent.parse("compress to 480p", "video/mp4", "clip.mp4")
        assertEquals(ConverterIntent.Op.CHANGE_QUALITY, parsed?.op)
        assertEquals(480, parsed?.targetHeight)
        val bare = ConverterIntent.parse("compress this video please", "video/mp4", "clip.mp4")
        assertEquals(480, bare?.targetHeight)
    }

    @Test
    fun `trim first seconds keeps the head`() {
        val parsed = ConverterIntent.parse("trim the first 10 seconds", "video/mp4", "clip.mp4")
        assertEquals(ConverterIntent.Op.TRIM, parsed?.op)
        assertEquals(0L, parsed?.startMs)
        assertEquals(10_000L, parsed?.endMs)
    }

    @Test
    fun `cut off the first seconds keeps the tail`() {
        val parsed = ConverterIntent.parse("cut off the first 5 seconds", "video/mp4", "clip.mp4")
        assertEquals(ConverterIntent.Op.TRIM, parsed?.op)
        assertEquals(5_000L, parsed?.startMs)
        assertEquals(-1L, parsed?.endMs)
    }

    @Test
    fun `trim last seconds asks for the tail`() {
        val parsed = ConverterIntent.parse("trim the last 30 seconds", "video/mp4", "clip.mp4")
        assertEquals(30, parsed?.tailSeconds)
    }

    @Test
    fun `trim between timestamps`() {
        val parsed = ConverterIntent.parse("trim from 0:10 to 0:30", "video/mp4", "clip.mp4")
        assertEquals(ConverterIntent.Op.TRIM, parsed?.op)
        assertEquals(10_000L, parsed?.startMs)
        assertEquals(30_000L, parsed?.endMs)
    }

    @Test
    fun `image asks convert format or pdf`() {
        val webp = ConverterIntent.parse("convert to webp 70%", "image/jpeg", "photo.jpg")
        assertEquals(ConverterIntent.Op.CONVERT_IMAGE, webp?.op)
        assertEquals("webp", webp?.targetFormat)
        assertEquals(70, webp?.quality)
        val pdf = ConverterIntent.parse("make a pdf of this", "image/png", "scan.png")
        assertEquals(ConverterIntent.Op.TO_PDF, pdf?.op)
    }

    @Test
    fun `a plain question about a video converts nothing`() {
        assertNull(ConverterIntent.parse("what is this video about", "video/mp4", "clip.mp4"))
        assertNull(ConverterIntent.parse("describe this picture", "image/jpeg", "photo.jpg"))
        assertNull(ConverterIntent.parse("turn this into a summary", "text/plain", "notes.txt"))
    }

    // -- Duration words ------------------------------------------------------------

    @Test
    fun `duration words read movie short any`() {
        assertEquals(VideoDurationType.MOVIE, VideoDurationType.fromText("watch a full movie"))
        assertEquals(VideoDurationType.SHORT, VideoDurationType.fromText("a short clip of it"))
        assertEquals(VideoDurationType.ANY, VideoDurationType.fromText("a video of the launch"))
    }

    // -- Unified ranking -------------------------------------------------------------

    private fun candidate(
        title: String,
        durationSec: Int? = null,
        artwork: String = "",
        popularity: Double = 0.0,
        url: String = "https://example.com/$title.mp4"
    ) = VideoCandidate(
        title = title, source = "Test", artworkUrl = artwork, url = url,
        ext = "mp4", durationSec = durationSec, popularity = popularity
    )

    @Test
    fun `movie keeps hour-plus and unknown, drops trailers`() {
        val ranked = UnifiedVideos.rank(
            listOf(
                candidate("Trailer", durationSec = 120),
                candidate("Feature", durationSec = 5400),
                candidate("Unknown Length")
            ),
            VideoDurationType.MOVIE
        )
        assertEquals(listOf("Feature", "Unknown Length"), ranked.map { it.title })
    }

    @Test
    fun `short keeps under twenty minutes only`() {
        val ranked = UnifiedVideos.rank(
            listOf(
                candidate("Clip", durationSec = 300),
                candidate("Feature", durationSec = 5400)
            ),
            VideoDurationType.SHORT
        )
        assertEquals(listOf("Clip"), ranked.map { it.title })
    }

    @Test
    fun `same video from two providers dedupes to the richer card`() {
        val ranked = UnifiedVideos.rank(
            listOf(
                candidate("Apollo 11!", popularity = 5.0),
                candidate("apollo 11", artwork = "https://example.com/a.jpg", popularity = 9.0)
            ),
            VideoDurationType.ANY
        )
        assertEquals(1, ranked.size)
        assertTrue(ranked[0].artworkUrl.isNotBlank())
    }

    @Test
    fun `direct file with artwork outranks a bare link`() {
        val ranked = UnifiedVideos.rank(
            listOf(
                candidate("Bare", url = "https://example.com/watch"),
                candidate("Rich", artwork = "https://example.com/a.jpg")
            ),
            VideoDurationType.ANY
        )
        assertEquals("Rich", ranked[0].title)
    }

    @Test
    fun `the asked-for video beats a popular unrelated one`() {
        val ranked = UnifiedVideos.rank(
            listOf(
                candidate(
                    "Funny cats compilation weekly",
                    artwork = "https://example.com/a.jpg", popularity = 1_000_000.0
                ),
                candidate("Kingda Ka roller coaster on ride")
            ),
            VideoDurationType.ANY,
            "Kingda Ka roller coaster video"
        )
        assertEquals("Kingda Ka roller coaster on ride", ranked[0].title)
    }

    @Test
    fun `query tokens drop filler words`() {
        assertEquals(
            setOf("kingda", "roller", "coaster"),
            UnifiedVideos.queryTokens("show me a video of the Kingda Ka roller coaster please")
        )
    }

    @Test
    fun `normalizeTitle folds case and punctuation`() {
        assertEquals("apollo 11 the film", UnifiedVideos.normalizeTitle("Apollo 11: The Film!"))
    }

    // -- Archive URL rewriting --------------------------------------------------------

    @Test
    fun `pinned archive hosts rewrite to the download redirector`() {
        assertEquals(
            "https://archive.org/download/mr-beast-video/Mr%20Beast%20video.mp4",
            MediaCard.rewriteArchiveUrl(
                "https://ia904706.us.archive.org/15/items/mr-beast-video/Mr%20Beast%20video.mp4"
            )
        )
        assertEquals(
            "https://archive.org/download/ddt-wrestle/DDT%20Show.mp4",
            MediaCard.rewriteArchiveUrl(
                "https://dn721601.ca.archive.org/0/items/ddt-wrestle/DDT%20Show.mp4"
            )
        )
    }

    @Test
    fun `other urls are left alone`() {
        val download = "https://archive.org/download/some-item/file.mp3"
        assertEquals(download, MediaCard.rewriteArchiveUrl(download))
        val other = "https://example.com/items/thing/file.mp4"
        assertEquals(other, MediaCard.rewriteArchiveUrl(other))
    }
}
