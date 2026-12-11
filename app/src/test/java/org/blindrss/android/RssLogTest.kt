package org.blindrss.android

import org.blindrss.android.feed.HttpStatusException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files

// The RSS log store and its privacy rule: credentials, cookies and signed
// query strings never reach the file. Synthetic URLs only.
class RssLogTest {

    private fun tempFile(): File = File(Files.createTempDirectory("rsslog").toFile(), "rss-log.jsonl")

    private fun entry(ts: Long, cat: RssLogCategory = RssLogCategory.IMPORT, ok: Boolean = true,
                      title: String = "Example", url: String = "https://example.com/feed.xml",
                      msg: String = "Imported") = RssLogEntry(ts, cat, title, url, msg, ok)

    // ---- URL sanitization ----

    @Test fun userinfoIsStripped() {
        assertEquals("https://example.com/feed.xml", RssLog.sanitizeUrl("https://user:pass@example.com/feed.xml"))
        assertEquals("https://example.com/feed.xml", RssLog.sanitizeUrl("https://user@example.com/feed.xml"))
    }

    @Test fun sensitiveParamsDroppedOrdinaryKept() {
        val out = RssLog.sanitizeUrl("https://example.com/feed?token=abc&format=rss&api_key=xyz&page=2&password=hunter2&lang=en")
        assertEquals("https://example.com/feed?format=rss&page=2&lang=en", out)
    }

    @Test fun sensitiveNamesMatchCaseInsensitively() {
        val raw = "https://example.com/f?TOKEN=a&Api_Key=b&APIKEY=c&Password=d&PASS=e&Auth=f&SIG=g&Signature=h&Secret=i&Session=j&Cookie=k&Access_Token=l&client_secret=m"
        assertEquals("https://example.com/f", RssLog.sanitizeUrl(raw))
    }

    @Test fun similarNamesStayScannable() {
        // The reused ArchiveRecovery helper keeps "keyword"/"author" public.
        val out = RssLog.sanitizeUrl("https://example.com/f?keyword=news&author=jo&format=rss")
        assertEquals("https://example.com/f?keyword=news&author=jo&format=rss", out)
    }

    @Test fun fragmentIsDropped() {
        assertEquals("https://example.com/f?a=1", RssLog.sanitizeUrl("https://example.com/f?a=1#token=x"))
    }

    @Test fun embeddedUrlInMessageIsSanitized() {
        val msg = RssLog.sanitizeText("HTTP 403 for https://user:pw@example.com/feed?sig=abc123&x=1 (blocked)")
        assertFalse(msg.contains("pw@"))
        assertFalse(msg.contains("abc123"))
        assertTrue(msg.contains("https://example.com/feed?x=1"))
        assertTrue(msg.contains("blocked"))
    }

    @Test fun displayTitleFallsBackToHost() {
        assertEquals("example.com", RssLog.displayTitle("", "https://user:pw@example.com/feed?token=x"))
        assertEquals("My Feed", RssLog.displayTitle("My Feed", "https://example.com/feed"))
    }

    // ---- reason mapping ----

    @Test fun httpStatusReason() {
        assertEquals("HTTP 404 (not found)", RssLog.reasonFor(HttpStatusException(404, "HTTP 404 for https://e.com/f?token=zz")))
        assertEquals("HTTP 503 (server error)", RssLog.reasonFor(HttpStatusException(503, "x")))
    }

    @Test fun timeoutAndHostReasons() {
        assertTrue(RssLog.reasonFor(SocketTimeoutException("Read timed out")).startsWith("Timed out"))
        assertTrue(RssLog.reasonFor(UnknownHostException("nope")).startsWith("Server not found"))
        assertEquals("not an OPML file", RssLog.reasonFor(IllegalArgumentException("not an OPML file")))
    }

    @Test fun reasonNeverCarriesToken() {
        val r = RssLog.reasonFor(java.io.IOException("HTTP 500 for https://example.com/f?access_token=TOPSECRET"))
        assertFalse(r.contains("TOPSECRET"))
    }

    // ---- store bounds ----

    @Test fun roundTripPreservesEntries() {
        val f = tempFile(); val now = System.currentTimeMillis()
        RssLog.appendTo(f, entry(now)); RssLog.appendTo(f, entry(now + 1, RssLogCategory.FETCH, false, "B", "https://b.example/f", "HTTP 404 (not found)"))
        val read = RssLog.readFrom(f, now + 2)
        assertEquals(2, read.size)
        assertEquals("B", read[1].feedTitle)
        assertEquals(RssLogCategory.FETCH, read[1].category)
        assertFalse(read[1].success)
    }

    @Test fun boundKeepsLast500() {
        val f = tempFile(); val now = System.currentTimeMillis()
        for (i in 0 until 505) RssLog.appendTo(f, entry(now + i, title = "Feed $i"))
        val read = RssLog.readFrom(f, now + 600)
        assertEquals(500, read.size)
        assertEquals("Feed 5", read.first().feedTitle)
        assertEquals("Feed 504", read.last().feedTitle)
    }

    @Test fun thirtyDayPruneOnWriteAndRead() {
        val f = tempFile(); val now = System.currentTimeMillis()
        RssLog.appendTo(f, entry(now - 31L * 86_400_000L, title = "Old"))
        RssLog.appendTo(f, entry(now, title = "New"))
        val read = RssLog.readFrom(f, now)
        assertEquals(listOf("New"), read.map { it.feedTitle })
    }

    @Test fun corruptLinesSkipped() {
        val f = tempFile(); val now = System.currentTimeMillis()
        f.writeText("not json\n\n{\"t\":${now.shr(0)},\"c\":\"IMPORT\",\"title\":\"Ok\",\"url\":\"https://e.com/f\",\"msg\":\"Imported\",\"ok\":1}\n{\"bogus\":true}\n")
        val read = RssLog.readFrom(f, now + 1000)
        assertEquals(1, read.size)
        assertEquals("Ok", read[0].feedTitle)
    }

    @Test fun clearEmptiesStore() {
        val f = tempFile(); val now = System.currentTimeMillis()
        RssLog.appendTo(f, entry(now))
        assertEquals(1, RssLog.readFrom(f, now).size)
        f.delete()
        assertTrue(RssLog.readFrom(f, now).isEmpty())
    }

    @Test fun repeatedFetchFailureWithinHourStoredOnce() {
        val f = tempFile(); val now = System.currentTimeMillis()
        val e1 = entry(now, RssLogCategory.FETCH, false, msg = "HTTP 404 (not found)")
        RssLog.appendTo(f, e1)
        RssLog.appendTo(f, e1.copy(timestampMs = now + 60_000))
        assertEquals(1, RssLog.readFrom(f, now + 120_000).size)
    }

    @Test fun concurrentAppendsStayParseableAndBounded() {
        val f = tempFile(); val now = System.currentTimeMillis()
        val threads = (0 until 4).map { t -> Thread { for (i in 0 until 40) RssLog.appendTo(f, entry(now + i, title = "T$t-$i")) } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        val read = RssLog.readFrom(f, now + 10_000)
        assertTrue(read.size in 1..160)
        assertEquals(read.size, read.map { it.feedTitle }.distinct().size)
    }

    // ---- presentation and import counts ----

    @Test fun spokenLabelOrder() {
        val label = RssLog.spokenLabel(entry(0, RssLogCategory.IMPORT, false, "Example News", "https://example.com/f", "HTTP 404 (not found)"), "12 December 2026, 14:03")
        assertEquals("12 December 2026, 14:03. Import failed. Example News. https://example.com/f. HTTP 404 (not found)", label)
    }

    @Test fun categoryFilter() {
        val list = listOf(entry(1), entry(2, RssLogCategory.FETCH, false), entry(3, RssLogCategory.FULL_TEXT, false))
        assertEquals(3, RssLog.filtered(list, null).size)
        assertEquals(listOf(list[1]), RssLog.filtered(list, RssLogCategory.FETCH))
    }

    @Test fun exportTextNewestLines() {
        val text = RssLog.exportText(listOf(entry(2, title = "Newest"), entry(1, title = "Older"))) { "t$it" }
        assertTrue(text.startsWith("t2. Import succeeded. Newest."))
        assertTrue(text.contains("\nt1. Import succeeded. Older"))
    }

    @Test fun importCompletionCounts() {
        assertEquals("3 feeds imported from OPML, 1 already subscribed, 2 failed. See the RSS Log in Settings, under About, for details.",
            ImportCounts(3, 1, 2).completionMessage())
        assertEquals("1 feed imported from OPML. Details are in the RSS Log in Settings, under About.",
            ImportCounts(1, 0, 0).completionMessage())
        assertEquals("0 feeds imported from OPML, 4 failed. See the RSS Log in Settings, under About, for details.",
            ImportCounts(0, 0, 4).completionMessage())
    }
}
