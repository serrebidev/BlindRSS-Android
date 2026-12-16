package org.blindrss.android
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.Repository
import org.junit.Assert.*
import org.junit.Test

// Which list rows fetch their full text when Save full text is on.
class RowFullTextTest {
    private fun art(url: String, labels: String = "", media: String? = null, type: String? = null) =
        ArticleEntity("1", 1, "t", url, labels = labels, mediaUrl = media, mediaType = type)

    @Test fun summaryOnlyNewsArticleFetches() {
        assertTrue(Repository.wantsSavedFullText(art("https://www.manoramaonline.com/news/just-in/2026/12/16/a.html")))
        assertTrue(Repository.wantsSavedFullText(art("https://www.mathrubhumi.com/news/kerala/b", labels = "mine")))
    }
    @Test fun thumbnailEnclosureStillFetches() {
        assertTrue(Repository.wantsSavedFullText(art("https://example.com/a", media = "https://img.example.com/x.jpg")))
        assertTrue(Repository.wantsSavedFullText(art("https://example.com/a", media = "https://img.example.com/x", type = "image/webp")))
    }
    @Test fun triedPodcastYoutubeAndNonWebSkip() {
        assertFalse(Repository.wantsSavedFullText(art("https://example.com/a", labels = Repository.OFFLINE)))
        assertFalse(Repository.wantsSavedFullText(art("https://example.com/a", labels = "x,${Repository.OFFLINE_FAILED}")))
        assertFalse(Repository.wantsSavedFullText(art("https://example.com/ep", media = "https://cdn.example.com/ep.mp3", type = "audio/mpeg")))
        assertFalse(Repository.wantsSavedFullText(art("https://www.youtube.com/watch?v=abc")))
        assertFalse(Repository.wantsSavedFullText(art("")))
    }
}
