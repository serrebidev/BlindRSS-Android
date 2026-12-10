package org.blindrss.android

import org.blindrss.android.feed.FullText
import org.blindrss.android.feed.StructuredArticle
import org.blindrss.android.ui.buildAnnotated
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #7 structured reader: the pure model (no Compose UI test needed —
 * TalkBack itself cannot be exercised here, and real hearing cannot be
 * faked). These tests prove the structure the UI is given: nested lists
 * with parent text kept separate, tables with header association, only
 * validated links actionable, and recovered full text keeping its shape.
 * The AnnotatedString test proves the link ranges the UI builds.
 */
class StructuredReaderTest {
    private val base = "https://example.com/news/story.html"
    private val body1 = "The city council voted on Tuesday to approve the new transit plan after a long and detailed public debate about costs, routes and timelines for riders."
    private val body2 = "Residents who spoke at the meeting said the changes would shorten their commutes and make it easier to reach schools, hospitals and workplaces across the region."
    private val body3 = "Officials said construction could begin next spring, with the first new lines opening to passengers within three years if funding stays on schedule this year."

    private fun parts(html: String, p: FullText.Presentation = FullText.Presentation()) =
        StructuredArticle.parse(html, base, p).also { assertNotNull(it) }!!

    // ---- nested lists ----
    @Test fun nestedListKeepsParentTextDepthAndNumbering() {
        val items = parts("<ol start=\"3\"><li>Parent item text<ul><li>Child one</li><li>Child two</li></ul></li>" +
            "<li>Second parent<ol><li>Nested ordered</li></ol></li></ol>")
            .filterIsInstance<StructuredArticle.ListItem>()
        assertEquals(listOf("Parent item text", "Child one", "Child two", "Second parent", "Nested ordered"),
            items.map { StructuredArticle.inlineText(it.inline) })
        assertEquals(listOf(1, 2, 2, 1, 2), items.map { it.depth })
        assertEquals(listOf(true, false, false, true, true), items.map { it.ordered })
        assertEquals(listOf(3, 0, 0, 4, 1), items.map { it.number })
        assertTrue(items.none { it.continuation })
    }
    @Test fun orderedListStartAndValue() {
        val items = parts("<ol start=\"3\"><li>Three</li><li value=\"9\">Nine</li><li>Ten</li></ol>")
            .filterIsInstance<StructuredArticle.ListItem>()
        assertEquals(listOf(3, 9, 10), items.map { it.number })
    }
    @Test fun duplicateAndOneCharItemsKept() {
        val items = parts("<ul><li>Same</li><li>Same</li><li>x</li></ul><p>Trailing paragraph text here.</p>")
            .filterIsInstance<StructuredArticle.ListItem>()
        assertEquals(listOf("Same", "Same", "x"), items.map { StructuredArticle.inlineText(it.inline) })
    }
    @Test fun definitionListIsSimple() {
        val ps = parts("<dl><dt>Term word</dt><dd>Definition text here</dd></dl>")
        assertTrue(ps.filterIsInstance<StructuredArticle.Paragraph>().any { StructuredArticle.inlineText(it.inline) == "Term word" })
        val dd = ps.filterIsInstance<StructuredArticle.ListItem>().single()
        assertEquals("Definition text here", StructuredArticle.inlineText(dd.inline))
        assertTrue(dd.continuation)
    }

    // ---- headings and quotes ----
    @Test fun headingLevelsKept() {
        val hs = parts("<h1>Top</h1><h3>Deep heading</h3><p>Body text follows here.</p>")
            .filterIsInstance<StructuredArticle.Heading>()
        assertEquals(listOf(1, 3), hs.map { it.level })
        assertEquals(listOf("Top", "Deep heading"), hs.map { StructuredArticle.inlineText(it.inline) })
    }
    @Test fun blockquoteLeadInAndQuoteDepth() {
        val ps = parts("<blockquote>Lead in words:<ul><li>Quoted item</li></ul></blockquote>")
        val para = ps.filterIsInstance<StructuredArticle.Paragraph>().single()
        assertEquals("Lead in words:", StructuredArticle.inlineText(para.inline))
        assertEquals(1, para.quoteDepth)
        val li = ps.filterIsInstance<StructuredArticle.ListItem>().single()
        assertEquals(1, li.quoteDepth)
        // The model carries quoteDepth only; the UI adds any "Quote:" prefix.
        assertFalse(StructuredArticle.inlineText(para.inline).startsWith("Quote:"))
    }

    // ---- data table ----
    @Test fun dataTableHeadersSpansEmptyAndDuplicates() {
        val t = parts("<table><caption>Scores by team</caption><thead><tr><th>Team</th><th scope=\"col\">Points</th><th>Notes</th></tr></thead>" +
            "<tbody><tr><th scope=\"row\">Alpha</th><td colspan=\"2\">10</td></tr>" +
            "<tr><th scope=\"row\">Beta</th><td></td><td>x</td></tr></tbody></table>")
            .filterIsInstance<StructuredArticle.Table>().single()
        assertEquals("Scores by team", StructuredArticle.inlineText(t.caption))
        assertEquals(3, t.rowCount); assertEquals(3, t.columnCount)
        val cells = t.rows.flatten()
        assertEquals(2, cells.count { StructuredArticle.inlineText(it.inline) == "10" || StructuredArticle.inlineText(it.inline) == "x" })
        val wide = cells.single { StructuredArticle.inlineText(it.inline) == "10" && it.colSpan == 2 }
        assertEquals(1, wide.row); assertEquals(1, wide.column)
        assertEquals("Points", wide.columnHeader); assertEquals("Alpha", wide.rowHeader)
        assertEquals("Alpha, Points: 10", StructuredArticle.spokenCell(wide))
        val empty = cells.single { StructuredArticle.inlineText(it.inline).isBlank() }
        assertEquals("Beta, Points: blank", StructuredArticle.spokenCell(empty))
        val header = cells.single { StructuredArticle.inlineText(it.inline) == "Points" }
        assertTrue(header.header); assertNull(StructuredArticle.spokenCell(header))
        assertTrue(cells.any { StructuredArticle.inlineText(it.inline) == "x" })
    }

    // ---- links: resolution policy ----
    @Test fun resolveLinkPolicy() {
        assertEquals("https://example.com/other/page", StructuredArticle.resolveLink("/other/page", base))
        assertEquals("https://example.com/news/next.html", StructuredArticle.resolveLink("next.html", base))
        assertEquals("https://cdn.example.com/x", StructuredArticle.resolveLink("//cdn.example.com/x", base))
        assertEquals("mailto:a@b.com", StructuredArticle.resolveLink("mailto:a@b.com", base))
        assertEquals("tel:+15551234", StructuredArticle.resolveLink("tel:+15551234", base))
        // Fragment-only: no link (documented choice), text stays.
        assertNull(StructuredArticle.resolveLink("#frag", base))
        // Fragment with a path resolves against the article URL.
        assertEquals("https://a.com/p#s", StructuredArticle.resolveLink("https://a.com/p#s", base))
        assertNull(StructuredArticle.resolveLink("javascript:alert(1)", base))
        assertNull(StructuredArticle.resolveLink("JaVaScRiPt:alert(1)", base))
        assertNull(StructuredArticle.resolveLink(" java\tscript:alert(1)", base))
        assertNull(StructuredArticle.resolveLink("java\nscript:alert(1)", base))
        assertNull(StructuredArticle.resolveLink("data:text/plain,hi", base))
        assertNull(StructuredArticle.resolveLink("file:///etc/passwd", base))
        assertNull(StructuredArticle.resolveLink("intent://x", base))
        assertNull(StructuredArticle.resolveLink("", base))
        assertNull(StructuredArticle.resolveLink(null, base))
        assertEquals("https://a.com/a%20b", StructuredArticle.resolveLink("https://a.com/a b", base))
        assertNull(StructuredArticle.resolveLink("/relative", "example"))
    }
    @Test fun parsedLinksOnlyValidatedOnesAreAnnotated() {
        val para = parts("<p>See <a href=\"/guide\">the guide</a> and <a href=\"javascript:evil()\">bad link</a> plus " +
            "<a href=\"https://ok.example/x\"><img src=\"i.png\" alt=\"Guide diagram\"></a> done.</p>")
            .filterIsInstance<StructuredArticle.Paragraph>().single()
        assertEquals("https://example.com/guide", para.inline.single { it.text.contains("the guide") }.url)
        assertNull(para.inline.single { it.text.contains("bad link") }.url)
        // Image-only link takes its name from the image alt.
        assertEquals("https://ok.example/x", para.inline.single { it.text.contains("Guide diagram") }.url)
        assertEquals(listOf("https://example.com/guide", "https://ok.example/x"),
            StructuredArticle.linkRanges(para.inline).map { it.third })
    }
    @Test fun unnamedImageLinkGetsNoAnnotation() {
        val para = parts("<p>Words before <a href=\"https://x.example/\"><img src=\"i.png\"></a> words after.</p>")
            .filterIsInstance<StructuredArticle.Paragraph>().single()
        assertTrue(para.inline.none { it.text.contains("x.example") })
        assertTrue(StructuredArticle.linkRanges(para.inline).isEmpty())
    }
    @Test fun linkTargetsAppendedUnannotatedWhenToggled() {
        val para = parts("<p>Read <a href=\"https://e.example/story\">the story</a> today please.</p>",
            FullText.Presentation(linkTargets = true))
            .filterIsInstance<StructuredArticle.Paragraph>().single()
        val text = StructuredArticle.inlineText(para.inline)
        assertTrue(text.contains("the story (https://e.example/story)"))
        assertNull(para.inline.single { it.text.contains("(https://e.example/story)") }.url)
    }
    @Test fun annotatedStringCarriesUrlRanges() {
        val spans = listOf(StructuredArticle.Span("See "), StructuredArticle.Span("guide", "https://e.com/g"), StructuredArticle.Span(" now"))
        val ann = buildAnnotated(spans)
        assertEquals("See guide now", ann.text)
        val links = ann.getLinkAnnotations(0, ann.length)
        assertEquals(1, links.size)
        assertEquals("https://e.com/g", (links[0].item as androidx.compose.ui.text.LinkAnnotation.Url).url)
        assertEquals(4, links[0].start); assertEquals(9, links[0].end)
        assertEquals(listOf(Triple(4, 9, "https://e.com/g")), StructuredArticle.linkRanges(spans))
    }

    // ---- presentation toggles and div/br coverage ----
    @Test fun imageAltToggleAddsImagePartInOrder() {
        val html = "<p>Before image text.</p><img alt=\"A chart of sales\" src=\"c.png\"><p>After image text.</p>"
        val withAlt = parts(html, FullText.Presentation(imageAlt = true))
        val imgAt = withAlt.indexOfFirst { it is StructuredArticle.Image }
        assertTrue(imgAt > 0 && imgAt < withAlt.size - 1)
        assertEquals("A chart of sales", (withAlt[imgAt] as StructuredArticle.Image).alt)
        assertTrue(parts(html).none { it is StructuredArticle.Image })
    }
    @Test fun divAndBrLayoutKeepsText() {
        val paras = parts("<div>Loose text that is long enough to matter here.<br><br>And more loose text after a break.</div>")
            .filterIsInstance<StructuredArticle.Paragraph>()
        assertEquals(listOf("Loose text that is long enough to matter here.", "And more loose text after a break."),
            paras.map { StructuredArticle.inlineText(it.inline) })
    }

    // ---- recovered full text keeps its structure ----
    @Test fun extractPreservesListTableHeadingAndLink() {
        val html = "<html><body><article><h2>Findings</h2><p>$body1</p>" +
            "<ul><li>Parent recovered item<ul><li>Child recovered item</li></ul></li></ul>" +
            "<table><caption>Recovered scores</caption><tr><th>Name</th><th>Score</th></tr><tr><td>Alpha</td><td>42</td></tr></table>" +
            "<p>$body2 <a href=\"/later\">later detail</a> more prose to carry the paragraph well beyond the noise threshold set for extraction today.</p>" +
            "</article></body></html>"
        val url = "https://example.com/story"
        val out = FullText.extract(html, url)
        assertTrue(out.contains("<h2>Findings</h2>"))
        assertTrue(out.contains("Parent recovered item"))
        assertTrue(out.indexOf("Parent recovered item") < out.indexOf("Child recovered item"))
        assertTrue(out.contains("<th>Name</th>")); assertTrue(out.contains("Recovered scores"))
        assertTrue(out.contains("href=\"https://example.com/later\""))
        val ps = StructuredArticle.parse(out, url)!!
        assertTrue(ps.filterIsInstance<StructuredArticle.Heading>().any { StructuredArticle.inlineText(it.inline) == "Findings" })
        val items = ps.filterIsInstance<StructuredArticle.ListItem>()
        assertTrue(items.any { StructuredArticle.inlineText(it.inline) == "Parent recovered item" && it.depth == 1 })
        assertTrue(items.any { StructuredArticle.inlineText(it.inline) == "Child recovered item" && it.depth == 2 })
        val table = ps.filterIsInstance<StructuredArticle.Table>().single()
        assertEquals("Recovered scores", StructuredArticle.inlineText(table.caption))
    }
    @Test fun extractRegisterKeepsStructureDropsKicker() {
        val small = "<article><p>A short sidebar item with barely any text in it at all today.</p></article>"
        val big = "<article><p>Security</p><h2>Register heading</h2><p>$body1</p>" +
            "<ul><li>Register list item with enough text</li></ul><p>$body2</p><p>$body3</p></article>"
        val url = "https://www.theregister.com/story"
        val out = FullText.extract("<html><body>$small$big</body></html>", url)
        assertTrue(out.contains("Register heading")); assertTrue(out.contains("Register list item"))
        assertFalse(out.contains("<p>Security</p>"))
        val ps = StructuredArticle.parse(out, url)!!
        assertTrue(ps.none { StructuredArticle.textOf(it).trim() == "Security" })
    }
    @Test fun extractSanitizesScriptEventsAndBadHrefs() {
        val dirty = "<p><script>alert(1)</script><a href=\"javascript:evil()\" onclick=\"x()\">clickable words here now</a> " +
            "<img src=\"x.png\" onerror=\"evil()\" alt=\"Chart\"> <span style=\"color:red\">styled text continues here for the paragraph.</span></p>"
        val html = "<html><body><article><p>$body1</p>$dirty<p>$body2</p><p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://example.com/story")
        assertFalse(out.contains("<script")); assertFalse(out.contains("alert(1)"))
        assertFalse(out.contains("javascript:")); assertFalse(out.contains("onclick")); assertFalse(out.contains("onerror"))
        assertFalse(out.contains("color:red"))
        assertTrue(out.contains("clickable words here now"))
        assertTrue(out.contains("styled text continues here"))
    }
    @Test fun extractTruncatesAfterTableAtSiteMarker() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p>" +
            "<table><tr><th>Name</th><th>Score</th></tr><tr><td>Alpha</td><td>42</td></tr></table>" +
            "<p>Worth checking out on Amazon: these deals on accessories and chargers</p><p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://9to5mac.com/story")
        assertTrue(out.contains("Alpha"))
        assertFalse(out.contains("Worth checking out")); assertFalse(out.contains("construction could begin"))
    }
    @Test fun androidAuthorityPromoAbsentFromStructuredPaths() {
        val feed = "<p>Real intro text about the phones and their new unlocking rules for owners today.</p>" +
            "<p><strong>Don’t want to miss the best from <em>Android Authority</em>?</strong></p>" +
            "<ul><li>Set us as a preferred source in Google Search to support us and make sure you never miss our latest exclusive reports, expert analysis, and much more.</li></ul>" +
            "<p>Real closing text about the announcement and what it means for owners everywhere.</p>"
        val text = parts(feed).joinToString("\n") { StructuredArticle.textOf(it) }
        assertFalse(text.contains("want to miss the best")); assertFalse(text.contains("preferred source"))
        assertTrue(text.contains("Real intro text")); assertTrue(text.contains("Real closing text"))
        val page = "<html><body><article><p>$body1</p>" +
            "<p><strong>Don’t want to miss the best from <em>Android Authority</em>?</strong></p>" +
            "<ul><li>Set us as a <strong><a href=\"/x/\">preferred source in Google Search</a></strong> to support us and make sure you never miss our latest exclusive reports, expert analysis, and much more.</li></ul>" +
            "<p>$body2</p><p>$body3</p></article></body></html>"
        val url = "https://www.androidauthority.com/story"
        val recovered = StructuredArticle.parse(FullText.extract(page, url), url)!!
        val rtext = recovered.joinToString("\n") { StructuredArticle.textOf(it) }
        assertFalse(rtext.contains("want to miss the best")); assertFalse(rtext.contains("latest exclusive reports"))
        assertTrue(rtext.contains("city council"))
    }

    // ---- image order (audit reader7 #4): an image inside a block is
    // announced after that block, never before it ----
    @Test fun imageInsideParagraphAnnouncedAfterParagraph() {
        val ps = parts("<p>Before <img alt=\"A chart of sales\" src=\"c.png\"> after words here.</p><p>Trailing paragraph text follows here.</p>",
            FullText.Presentation(imageAlt = true))
        val paraAt = ps.indexOfFirst { it is StructuredArticle.Paragraph }
        val imgAt = ps.indexOfFirst { it is StructuredArticle.Image }
        assertTrue(paraAt >= 0 && imgAt > paraAt)
        assertEquals("Before after words here.", StructuredArticle.inlineText((ps[paraAt] as StructuredArticle.Paragraph).inline))
    }
    @Test fun imageInBlankParagraphNotLost() {
        val ps = parts("<p><img alt=\"Solo chart\" src=\"c.png\"></p><p>Real paragraph text that follows here.</p>",
            FullText.Presentation(imageAlt = true))
        assertEquals(listOf("Solo chart"), ps.filterIsInstance<StructuredArticle.Image>().map { it.alt })
    }
    @Test fun imageInsideTableCellAnnouncedAfterTable() {
        val ps = parts("<table><tr><th>Name</th><th>Score</th></tr><tr><td>Alpha <img alt=\"Chart note\" src=\"c.png\"></td><td>42</td></tr></table>",
            FullText.Presentation(imageAlt = true))
        val tableAt = ps.indexOfFirst { it is StructuredArticle.Table }
        val imgAt = ps.indexOfFirst { it is StructuredArticle.Image }
        assertTrue(tableAt >= 0 && imgAt > tableAt)
    }
    @Test fun blankHeaderCellSpeaksBlank() {
        val t = parts("<table><tr><th></th><th>Points</th></tr><tr><th scope=\"row\">Alpha</th><td>10</td></tr></table>")
            .filterIsInstance<StructuredArticle.Table>().single()
        val blankHead = t.rows.flatten().firstOrNull { it.header && StructuredArticle.inlineText(it.inline).isBlank() }
        assertNotNull(blankHead)
        assertEquals("blank", StructuredArticle.spokenCell(blankHead!!))
    }
    @Test fun nestedTableReadsAsFlowNotDataTable() {
        val ps = parts("<table><tr><td>Outer cell text here<table><tr><td>Inner cell text</td></tr></table></td><td>Second outer cell</td></tr></table>")
        assertTrue(ps.none { it is StructuredArticle.Table })
        val text = ps.joinToString(" ") { StructuredArticle.textOf(it) }
        assertTrue(text.contains("Outer cell text here")); assertTrue(text.contains("Inner cell text"))
    }
    @Test fun containerBlankLinesSplitParagraphs() {
        val paras = parts("<div>First loose paragraph text here.\n\nSecond loose paragraph text here.</div>")
            .filterIsInstance<StructuredArticle.Paragraph>()
        assertEquals(listOf("First loose paragraph text here.", "Second loose paragraph text here."),
            paras.map { StructuredArticle.inlineText(it.inline) })
    }

    // ---- link hardening (audit reader7 #9) ----
    @Test fun resolveLinkRejectsPresetMailtoParamsAndBadAuthorities() {
        assertEquals("mailto:a@b.com", StructuredArticle.resolveLink("mailto:a@b.com?to=hidden@x.com&cc=other@x.com&subject=hi", base))
        assertNull(StructuredArticle.resolveLink("mailto:?to=hidden@x.com", base))
        assertNull(StructuredArticle.resolveLink("https://exa mple.com/x", base))
        assertNull(StructuredArticle.resolveLink("https://good.com\\@evil.com/x", base))
        assertNull(StructuredArticle.resolveLink("//exa mple.com/x", base))
        // A space in the path is still encoded, not rejected.
        assertEquals("https://a.com/a%20b", StructuredArticle.resolveLink("https://a.com/a b", base))
    }

    // ---- extract granularity (audit reader7 #5/#6/#7) ----
    @Test fun skyFooterMarkerInsideListTruncatesAtItem() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p>" +
            "<ul><li>More from Sky News</li><li>Headline after the footer marker</li></ul>" +
            "<p>Promo after the list should not survive extraction at all.</p></article></body></html>"
        val out = FullText.extract(html, "https://news.sky.com/story")
        assertTrue(out.contains("city council"))
        assertFalse(out.contains("More from Sky News")); assertFalse(out.contains("Headline after"))
        assertFalse(out.contains("Promo after the list"))
    }
    @Test fun nineToFiveTruncateMarkerSecondListItem() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p>" +
            "<ul><li>First good list item with enough text</li><li>Worth checking out on Amazon deals today</li><li>Third item after the marker</li></ul>" +
            "<p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://9to5mac.com/story")
        assertTrue(out.contains("First good list item"))
        assertFalse(out.contains("Worth checking out")); assertFalse(out.contains("Third item after"))
        assertFalse(out.contains("construction could begin"))
    }
    @Test fun nineToFiveDropPhraseInsideOneListItemKeepsList() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p>" +
            "<ul><li>Useful item one with enough text here</li>" +
            "<li>FTC: We use income earning auto affiliate links. Read more. More.</li>" +
            "<li>Useful item two with enough text here</li></ul>" +
            "<p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://9to5mac.com/story")
        assertTrue(out.contains("Useful item one")); assertTrue(out.contains("Useful item two"))
        assertFalse(out.contains("FTC:"))
    }
    @Test fun extractSuppressesConsecutiveDuplicates() {
        val html = "<html><body><article><p>$body1</p><p>$body1</p><p>$body2</p><p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://example.com/story")
        assertEquals(1, out.split(body1).size - 1)
        assertTrue(out.contains("Residents"))
    }
    @Test fun extractDropsShortNavigationList() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p>" +
            "<ul><li>Home</li><li>News</li></ul><p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://example.com/story")
        assertTrue(out.contains("city council"))
        assertFalse(out.contains("<li>Home</li>"))
    }
    @Test fun extractKeepsFigcaptionAndOrphanListItem() {
        val html = "<html><body><article><p>$body1</p><p>$body2</p>" +
            "<figure><img alt=\"Chart\" src=\"c.png\"><figcaption>Sales rose 12 percent in 2025.</figcaption></figure>" +
            "<div><li>Loose orphan item text that matters here.</li></div>" +
            "<p>$body3</p></article></body></html>"
        val out = FullText.extract(html, "https://example.com/story")
        assertTrue(out.contains("Sales rose 12 percent"))
        assertTrue(out.contains("Loose orphan item text"))
    }

    // ---- plain mode unchanged ----
    @Test fun plainBlocksUnchangedForStructuredFixture() {
        val blocks = FullText.blocks("<h2>Section</h2><p>First paragraph with enough text to read.</p>" +
            "<ul><li>Item one text.</li><li>Item two text.</li></ul><blockquote><p>Quoted line.</p></blockquote>")
        assertEquals(listOf("Section", "First paragraph with enough text to read.", "Item one text.", "Item two text.", "Quoted line."),
            blocks.map { it.text })
        assertEquals(listOf(true, false, false, false, false), blocks.map { it.heading })
        // The quoted line is a <p> inside the blockquote, so its kind is "p".
        assertEquals(listOf("p", "p", "li", "li", "p"), blocks.map { it.kind })
    }
}
