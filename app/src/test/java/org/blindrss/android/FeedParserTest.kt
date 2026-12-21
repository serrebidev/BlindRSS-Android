package org.blindrss.android
import org.blindrss.android.feed.FeedDiscovery
import org.blindrss.android.feed.FeedParser
import org.blindrss.android.feed.FullText
import org.blindrss.android.feed.Opml
import org.blindrss.android.feed.PodcastChapters
import org.junit.Assert.*
import org.junit.Test

class FeedParserTest {
    @Test fun rss() { val f = FeedParser.parse("""<rss version="2.0"><channel><title>Example</title><item><title>Hello</title><link>https://e.com/1</link><guid>g1</guid><description>Desc</description><enclosure url="https://e.com/a.mp3" type="audio/mpeg"/></item></channel></rss>""", "https://e.com/feed")
        assertEquals("Example", f.title); assertEquals(1, f.articles.size); assertEquals("Hello", f.articles[0].title); assertEquals("https://e.com/a.mp3", f.articles[0].mediaUrl) }
    @Test fun atom() { val f = FeedParser.parse("""<feed xmlns="http://www.w3.org/2005/Atom"><title>AtomFeed</title><entry><title>Post</title><id>urn:1</id><link href="https://e.com/p"/><summary>Sum</summary></entry></feed>""", "https://e.com/atom")
        assertEquals("AtomFeed", f.title); assertEquals("Post", f.articles[0].title); assertEquals("https://e.com/p", f.articles[0].url) }
    @Test fun rdf() { val f = FeedParser.parse("""<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns="http://purl.org/rss/1.0/"><channel><title>RDF</title></channel><item><title>R1</title><link>https://e.com/r</link></item></rdf:RDF>""", "https://e.com/rdf")
        assertEquals(1, f.articles.size) }
    @Test fun opmlRoundTrip() { val xml = Opml.write(listOf("Feed A" to ("https://e.com/a" to "Tech"), "Feed B" to ("https://e.com/b" to "Uncategorized")))
        val entries = Opml.parse(xml); assertEquals(2, entries.size); assertTrue(entries.any { it.title == "Feed A" && it.category == "Tech" }) }
    @Test fun opmlNested() { val entries = Opml.parse("""<opml><body><outline text="News"><outline text="F1" xmlUrl="https://e.com/1"/></outline></body></opml>"""); assertEquals("News", entries[0].category) }
    @Test fun discovery() { assertEquals("https://www.youtube.com/feeds/videos.xml?channel_id=UCabc", FeedDiscovery.normalizeInput("https://youtube.com/channel/UCabc")); assertTrue(FeedDiscovery.normalizeInput("https://reddit.com/r/kotlin").endsWith("/.rss"))
        val links = FeedDiscovery.findFeedLinks("""<link rel="alternate" type="application/rss+xml" href="/feed.xml"/>""", "https://e.com/blog"); assertEquals(listOf("https://e.com/feed.xml"), links) }
    @Test fun fullText() { val out = FullText.extract("<html><body><nav>x</nav><article><h1>T</h1><p>${"word ".repeat(20)}</p></article></body></html>"); assertTrue(out.contains("word")) }
    @Test fun fullTextWordPressNews() {
        // Mirrors mapleridgenews.com: no <article>/<main>, nav text in giant
        // link-heavy paragraphs, real story in a plain div further down.
        val navLinks = (1..30).joinToString(" ") { "<a href=\"/n$it\">Section $it news</a>" }
        val story = listOf(
            "Police officers arrived on scene and observed the bird, later determined to be an adult male red-tailed hawk, suffering an apparent broken wing near the road.",
            "The Mounties determined to save the raptor, relying on their limited birds of prey expertise, officers carefully captured the hawk and kept it calm.",
            "A pet ambulance volunteer was notified, and soon arrived on scene to transport the hawk to the wildlife rehabilitation centre for treatment and care.").joinToString("") { "<p>$it</p>" }
        val html = "<html><body><div class=\"site-wrap\"><div class=\"nav-menu\"><p>$navLinks Navigation menu with every section listed for browsing the whole site today.</p></div>" +
            "<div class=\"post-wrap\"><h1>Hawk rescued</h1>$story</div><div class=\"footer-links\"><p><a href=\"/about\">About us</a> <a href=\"/contact\">Contact the newsroom</a></p></div></div></body></html>"
        val out = FullText.toPlain(FullText.extract(html))
        assertTrue(out.contains("adult male red-tailed hawk"))
        assertTrue(out.contains("wildlife rehabilitation centre"))
        assertFalse(out.contains("Navigation menu with every section"))
    }
    @Test fun fullTextBlocksAreSeparateParagraphs() {
        val blocks = FullText.blocks("<h2>Section</h2><p>First paragraph with enough text to read.</p><p>Second paragraph follows here.</p>")
        assertEquals(3, blocks.size); assertTrue(blocks[0].heading); assertEquals("First paragraph with enough text to read.", blocks[1].text)
        val plain = FullText.blocks("Plain one.\n\nPlain two.")
        assertEquals(2, plain.size); assertEquals("Plain two.", plain[1].text)
        val nested = FullText.blocks("<ul><li><p>Item one text.</p></li></ul><blockquote><p>Quoted line.</p></blockquote>")
        assertEquals(listOf("Item one text.", "Quoted line."), nested.map { it.text })
        val loose = FullText.blocks("<div>Loose text that is long enough to matter here.<br><br>And more loose text after a break.</div><p>Hi.</p>")
        assertEquals(listOf("Loose text that is long enough to matter here.", "And more loose text after a break.", "Hi."), loose.map { it.text })
        assertEquals("Tom & Jerry.", FullText.blocks("Tom &amp; Jerry.")[0].text)
    }
    @Test fun podcastChapters() { val f = FeedParser.parse("""<rss version="2.0" xmlns:podcast="https://podcastindex.org/namespace/1.0"><channel><title>P</title><item><title>Ep1</title><link>https://e.com/ep1</link><guid>ep1</guid><enclosure url="https://e.com/ep1.mp3" type="audio/mpeg"/><podcast:chapters url="https://e.com/ep1-chapters.json" type="application/json+chapters"/></item></channel></rss>""", "https://e.com/feed")
        assertEquals("https://e.com/ep1-chapters.json", f.articles[0].chaptersUrl)
        val ch = PodcastChapters.parse("""{"version":"1.2.0","chapters":[{"startTime":0,"title":"Intro"},{"startTime":95.5,"title":"Main"}]}""")
        assertEquals(listOf(0L to "Intro", 95500L to "Main"), ch) }
    @Test fun stableIdDeterministic() { assertEquals(FeedParser.stableId("https://e.com/f", "g1"), FeedParser.stableId("https://e.com/f", "g1")) }
}


class NprBoilerplateTest {
    @Test fun removesPodcastFurnitureAndRetainsArticleLinks() {
        val html = """<p>Reporting before.<br><a href="https://example.org/book">Our book</a><br>
            <em>- Our weekly longform </em><a href="/newsletter">Planet Money newsletter</a></p>
            <p><strong>Follow:</strong><br>- Instagram<br>- TikTok<br>- YouTube<br>- Facebook</p>
            <p>Merch:</p><ul><li>NPR Shop</li></ul>
            <p>See pcm.adswizz.com for information about our collection and use of personal data for sponsorship and to manage your podcast sponsorship preferences.<br>NPR Privacy Policy</p>
            <p>Production credits after.</p>"""
        val clean = FullText.stripNprBoilerplate(html, "https://www.npr.org/nx-s1-6084341")
        assertTrue("https://example.org/book" in clean)
        assertTrue("Reporting before." in clean && "Production credits after." in clean)
        for (junk in listOf("newsletter", "Follow:", "Merch:", "Privacy Policy", "adswizz")) {
            assertTrue(junk !in clean)
        }
        assertTrue(FullText.stripNprBoilerplate(html, "https://example.org/story") == html)
    }

    @Test fun removesShortWaveAndIndicatorFurniture() {
        val shortWave = """<p>Two scientists take us through science fiction.</p>
            <p><em>Interested in more science in pop culture? Email us your question at </em><a href="mailto:shortwave@npr.org"><em>shortwave@npr.org</em></a><em>.</em></p>
            <p><em>Support public media with NPR+ and enjoy perks for over 25 podcasts like this one. This show's perks include sponsor-free listening. Learn more at </em><a href="http://plus.npr.org"><em>plus.npr.org</em></a><em>.</em></p>
            <p><em>Listen to Short Wave on </em><a href="https://n.pr/3HOQKeK"><em>Spotify</em></a><em> and </em><a href="https://n.pr/3WA9vqh"><em>Apple Podcasts</em></a><em>.</em></p>
            <p>This episode was produced by Rachel Carlson.</p>"""
        val cleanSw = FullText.stripNprBoilerplate(shortWave, "https://www.npr.org/2026/12/18/nx-s1-6080216/dune")
        assertTrue("Two scientists" in cleanSw && "produced by Rachel Carlson" in cleanSw)
        for (junk in listOf("Interested in more", "shortwave@npr.org", "Support public media", "Listen to Short Wave", "Spotify")) {
            assertTrue(junk !in cleanSw)
        }

        val indicator = """<p>Indicators of the week reporting.<br><br>Fact checking by Leyla Doss<br><br>
            <strong>Connect with The Indicator from Planet Money</strong> <br>
            -<a href="https://npr.org/indicatornewsletter">The Indicator newsletter</a> - a weekly roundup of news, ideas and staff picks <br>
            -<a href="https://www.instagram.com/planetmoney/">Instagram</a>, <a href="https://www.tiktok.com/@planetmoney">TikTok</a> and <a href="https://www.youtube.com/playlist">YouTube</a> <br>
            -Find the <a href="https://lnk.to/book">Planet Money book</a> <br>
            -Find the <a href="https://shopnpr.org/game">Planet Money game, Sell Me A Sasquatch</a>, and other merch at the <a href="https://shopnpr.org/search">NPR Shop</a>!<br><br>
            Support public media by <a href="https://plus.npr.org/planetmoney">subscribing to NPR+</a> and enjoy perks for over 25 podcasts like this one. This show's perks include sponsor-free listening. Learn more at <a href="http://plus.npr.org">plus.npr.org</a>.</p>"""
        val cleanInd = FullText.stripNprBoilerplate(indicator, "https://www.npr.org/2026/12/18/nx-s1-6083959/holiday")
        val hbText = "Skip to content\nSkip to footer\nThe story of modern American life is a story of stuff.\nHe taped a Skip to content sign to the door."
        val cleanHb = FullText.stripSkipLinkLines(hbText)
        assertTrue("The story of modern American life" in cleanHb)
        assertTrue("He taped a Skip to content sign to the door." in cleanHb)
        assertTrue(cleanHb.lines().none { it.trim() == "Skip to content" || it.trim() == "Skip to footer" })
        val hbHtml = """<div id="page"><a class="skip-link visually-hidden-focusable" href="#primary">Skip to content</a><a class="skip-link visually-hidden-focusable" href="#footer">Skip to footer</a><article><p>The story of modern American life is a story of stuff, and our houses are bigger than ever today.</p></article></div>"""
        val extracted = FullText.extract(hbHtml, "https://hiddenbrain.org/")
        assertTrue("Skip to content" !in extracted && "Skip to footer" !in extracted)
        assertTrue("Indicators of the week" in cleanInd && "Fact checking by Leyla Doss" in cleanInd)
        for (junk in listOf("Connect with The Indicator", "Indicator newsletter", "Sell Me A Sasquatch", "Support public media", "sponsor-free")) {
            assertTrue(junk !in cleanInd)
        }
    }
}


class ThisAmericanLifeBoilerplateTest {
    @Test fun removesSubscriptionPitchAndSignOff() {
        // Episode 904's show notes, shaped exactly as the podcast feed ships
        // them: a subscription pitch as the second paragraph and a
        // transcripts/privacy sign-off as the last one.
        val html = """<p>The chaos, or the magic, that can come from a single word.</p>
            <p><p>Become a <a href="https://thisamericanlife.supercast.com/?&utm_source=rss">This American Life Partner</a> to listen ad-free and receive regular bonus episodes. A subscription also <a href="https://thisamericanlife.supercast.com/gifts/new">makes a great holiday gift!</a></p></p>
            <p>(00:00:00) Prologue: Guest host Tobin Low talks to producer Valerie Kipnis.</p>
            <p>(00:06:49) Act One: Sabrina Wu was their grandmother's imperfect translator.</p>
            <p>Transcripts are available at <a href="https://www.thisamericanlife.org/904/transcript">thisamericanlife.org</a> / This American Life <a href='https://www.thisamericanlife.org/page/privacy-policy'>privacy policy</a>.  / Learn more about <a href='https://podcastchoices.com/adchoices'>sponsor message choices</a>.</p>"""
        val url = "https://www.thisamericanlife.org/904/theres-a-word-for-that"
        val clean = FullText.stripNprBoilerplate(html, url)
        for (junk in listOf("Become a This American Life Partner", "listen ad-free",
                "holiday gift", "Transcripts are available", "privacy policy",
                "sponsor message choices")) {
            assertTrue(junk !in clean)
        }
        assertTrue("The chaos, or the magic" in clean)
        assertTrue("Prologue: Guest host Tobin Low" in clean)
        assertTrue("Act One: Sabrina Wu" in clean)
        // The pitch without its seasonal tail goes too.
        val noTail = """<p>Episode intro.</p>
            <p>Become a <a href="https://thisamericanlife.supercast.com/">This American Life Partner</a> to listen ad-free and receive regular bonus episodes.</p>
            <p>Act One: reporting.</p>"""
        val cleanNoTail = FullText.stripNprBoilerplate(noTail, url)
        assertTrue("This American Life Partner" !in cleanNoTail)
        assertTrue("Act One: reporting." in cleanNoTail)
        // Other hosts keep the same words: they can be real prose elsewhere.
        assertTrue(FullText.stripNprBoilerplate(html, "https://example.org/story") == html)
    }
}
