package com.supernova.launcher.features.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// The unified image search's pure ranking: the exact person/thing
// asked for first, then resolution, a known license, and the
// landscape preference — with URL and near-identical-title dedupe.
// The providers and the probe are exercised on a device.
class UnifiedImagesTest {

    private fun candidate(
        title: String,
        url: String = "https://img.example/$title.jpg",
        width: Int = 0,
        height: Int = 0,
        license: String = ""
    ) = ImageCandidate(
        url = url,
        thumbnailUrl = url,
        title = title,
        source = "Wikipedia",
        width = width,
        height = height,
        license = license
    )

    @Test
    fun `the exact title wins over a related one`() {
        val exact = candidate("Frank Sinatra")
        val related = candidate("Best of Frank Sinatra songs", width = 3000, height = 2000)
        val ranked = UnifiedImages.rank(listOf(related, exact), "Frank Sinatra")
        assertEquals(exact, ranked.first())
    }

    @Test
    fun `higher resolution wins at equal relevance`() {
        val small = candidate("Eiffel Tower from below", width = 320, height = 240)
        val large = candidate("Eiffel Tower at night", width = 2400, height = 1800)
        val ranked = UnifiedImages.rank(listOf(small, large), "Eiffel Tower")
        assertEquals(large, ranked.first())
    }

    @Test
    fun `a known license beats an unknown one`() {
        val unknown = candidate("Red panda watching", width = 1200, height = 800)
        val licensed = candidate(
            "Red panda portrait", width = 1200, height = 800, license = "CC BY-SA 4.0"
        )
        val ranked = UnifiedImages.rank(listOf(unknown, licensed), "red panda")
        assertEquals(licensed, ranked.first())
    }

    @Test
    fun `landscape preference picks the wide shot`() {
        val portrait = candidate("Mountain peak", width = 800, height = 1600)
        val landscape = candidate("Mountain valley", width = 1600, height = 800)
        val ranked = UnifiedImages.rank(
            listOf(portrait, landscape), "mountain", preferLandscape = true
        )
        assertEquals(landscape, ranked.first())
    }

    @Test
    fun `duplicates collapse by url and by title`() {
        val one = candidate("A cat", url = "https://img.example/a.jpg")
        val sameUrl = candidate("Different title", url = "https://img.example/a.jpg")
        val sameTitle = candidate("a  cat!", url = "https://img.example/b.jpg")
        val ranked = UnifiedImages.rank(listOf(one, sameUrl, sameTitle), "cat")
        assertEquals(1, ranked.size)
    }

    @Test
    fun `non http urls never rank`() {
        val ranked = UnifiedImages.rank(
            listOf(candidate("Cat", url = "file:///sdcard/cat.jpg")), "cat"
        )
        assertTrue(ranked.isEmpty())
    }

    @Test
    fun `extension comes off the url`() {
        assertEquals("png", candidate("x", url = "https://a/b.PNG?w=1").ext)
        assertEquals("webp", candidate("x", url = "https://a/b.webp").ext)
        assertEquals("jpg", candidate("x", url = "https://a/b").ext)
    }
}
