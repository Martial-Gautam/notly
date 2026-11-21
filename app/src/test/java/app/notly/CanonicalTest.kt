package app.notly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Acceptance #3: the same Reel or video in any URL form maps to one key. */
class CanonicalTest {
    private fun key(u: String) = Canonical.forUrl(u).key

    @Test fun youtubeForms() {
        listOf(
            "https://youtu.be/dQw4w9WgXcQ?si=abc123",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=30&list=PL1",
            "https://m.youtube.com/watch?feature=share&v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/shorts/dQw4w9WgXcQ?feature=share",
            "https://www.youtube.com/live/dQw4w9WgXcQ",
            "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
        ).forEach { assertEquals(it, "yt:dQw4w9WgXcQ", key(it)) }
        assertEquals("youtube", Canonical.forUrl("https://youtu.be/dQw4w9WgXcQ").platform)
        // A channel page is not a video.
        assertEquals("web", Canonical.forUrl("https://www.youtube.com/@somechannel").platform)
    }

    @Test fun instagramForms() {
        listOf(
            "https://www.instagram.com/reel/C1a2B3c4D5e/?igsh=MWQ1ZGUxMzBkMA==",
            "https://instagram.com/reels/C1a2B3c4D5e/",
            "https://www.instagram.com/p/C1a2B3c4D5e/?utm_source=ig_web_copy_link",
            "https://www.instagram.com/tv/C1a2B3c4D5e",
            "https://www.instagram.com/someuser/reel/C1a2B3c4D5e/?igshid=x",
        ).forEach { assertEquals(it, "ig:C1a2B3c4D5e", key(it)) }
        assertEquals("web", Canonical.forUrl("https://evilinstagram.com/reel/C1a2B3c4D5e/").platform)
    }

    @Test fun webForms() {
        val k = "web:example.com/article/42"
        listOf(
            "https://www.example.com/article/42?utm_source=x&utm_medium=y",
            "http://example.com/article/42/",
            "https://EXAMPLE.com/article/42#comments",
            "https://example.com/article/42?fbclid=abc&gclid=def",
        ).forEach { assertEquals(it, k, key(it)) }
        assertNotEquals(key("https://news.ycombinator.com/item?id=1"), key("https://news.ycombinator.com/item?id=2"))
        assertEquals(key("https://x.com/a?b=2&a=1"), key("https://x.com/a?a=1&b=2"))
    }

    @Test fun extractUrls() {
        val urls = Canonical.extractUrls("Look (https://youtu.be/dQw4w9WgXcQ). Also https://example.com/a, and https://example.com/a")
        assertEquals(listOf("https://youtu.be/dQw4w9WgXcQ", "https://example.com/a"), urls)
        assertEquals(emptyList<String>(), Canonical.extractUrls("just a note"))
    }

    @Test fun textKeyIgnoresSurroundingSpace() {
        assertEquals(Canonical.forText("hello").key, Canonical.forText("  hello\n").key)
    }
}
