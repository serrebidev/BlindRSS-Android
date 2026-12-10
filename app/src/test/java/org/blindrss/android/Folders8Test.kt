package org.blindrss.android

import org.blindrss.android.data.FeedEntity
import org.blindrss.android.data.FolderNode
import org.blindrss.android.data.FolderPath
import org.blindrss.android.data.FolderTree
import org.blindrss.android.feed.Opml
import org.blindrss.android.feed.OpmlTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Issue #8 pure-JVM contracts: escaped folder paths, tree building and
// nested OPML round-trip. Room-backed branch operations are in
// FolderRoomTest.
class Folders8Test {

    private fun feed(id: Long, category: String) = FeedEntity(id = id, url = "https://example.com/$id", title = "Feed $id", category = category)

    @Test fun legacyPathDecodesAsNestedAndCanonicalIsIdempotent() {
        assertEquals(listOf("News", "Canada"), FolderPath.decode("News / Canada"))
        val once = FolderPath.canonical("News / Canada")
        assertEquals("News / Canada", once)
        assertEquals(once, FolderPath.canonical(once))
        assertEquals(once, FolderPath.canonical(FolderPath.canonical(once)))
        // sloppy legacy spacing migrates to the one canonical spelling
        assertEquals("News / Canada", FolderPath.canonical("  News  /  Canada "))
        assertEquals("Uncategorized", FolderPath.canonical(""))
        assertEquals("Uncategorized", FolderPath.canonical(null))
        assertEquals("Uncategorized", FolderPath.canonical(" / "))
    }

    @Test fun literalSlashInFolderNameRoundTripsAndStaysDistinctFromNested() {
        val literal = FolderPath.encode(listOf("News / Canada"))
        val nested = FolderPath.encode(listOf("News", "Canada"))
        assertEquals("News \\/ Canada", literal)
        assertEquals(listOf("News / Canada"), FolderPath.decode(literal))
        assertEquals(listOf("News", "Canada"), FolderPath.decode(nested))
        assertTrue(literal != nested)
        assertEquals(literal, FolderPath.canonical(literal))
        // backslashes survive too
        val backs = FolderPath.encode(listOf("C:\\Tech"))
        assertEquals(listOf("C:\\Tech"), FolderPath.decode(backs))
        assertEquals(backs, FolderPath.canonical(backs))
    }

    @Test fun remapRewritesBranchPrefixOnly() {
        val old = listOf("News", "Canada")
        assertEquals(listOf("World", "Canada", "Local"), FolderPath.remap(listOf("News", "Canada", "Local"), old, listOf("World", "Canada")))
        assertEquals(listOf("World", "Canada"), FolderPath.remap(old, old, listOf("World", "Canada")))
        assertEquals(null, FolderPath.remap(listOf("News", "Sports"), old, listOf("World")))
        assertEquals(null, FolderPath.remap(listOf("News/Canada"), old, listOf("World")))
    }

    @Test fun treeKeepsDuplicateLeafNamesDistinctAndCountsBranchFeeds() {
        val feeds = listOf(
            feed(1, "News / Canada"),
            feed(2, "Sports / Canada"),
            feed(3, "News / Canada / Local"),
            feed(4, "Uncategorized")
        )
        val roots = FolderTree.build(feeds, listOf(listOf("Empty", "Branch")))
        val byEncoded = FolderTree.flattenAll(roots).associateBy { it.encoded }
        // the two "Canada" leaves are different nodes with different parents
        assertEquals(1, byEncoded["News / Canada"]!!.directFeeds.size)
        assertEquals(2, byEncoded["News / Canada"]!!.branchFeeds.size)
        assertEquals(1, byEncoded["Sports / Canada"]!!.branchFeeds.size)
        assertEquals(2, byEncoded["News"]!!.branchFeeds.size)
        assertEquals(1, byEncoded["Uncategorized"]!!.directFeeds.size)
        val empty = byEncoded["Empty / Branch"]!!
        assertEquals(2, empty.level)
        assertTrue(empty.directFeeds.isEmpty() && empty.branchFeeds.isEmpty())
    }

    @Test fun flattenVisibleHonoursExpandedFolders() {
        val feeds = listOf(feed(1, "News / Canada"), feed(2, "Sports"))
        val roots = FolderTree.build(feeds, emptyList())
        val closed = FolderTree.flattenVisible(roots, emptySet())
        assertTrue(closed.none { it is FeedEntity })
        assertEquals(roots.size, closed.size)
        // Per-folder collapse (Screens CategoryRow derives open/toggle from
        // the node's own membership in expanded): expanding News reveals
        // the Canada row only; its feeds stay hidden until Canada itself
        // is expanded, so no row ever shows Collapsed with feeds visible.
        val openNews = FolderTree.flattenVisible(roots, setOf("News"))
        assertTrue(openNews.any { it is FolderNode && it.encoded == "News / Canada" })
        assertTrue(openNews.none { it is FeedEntity && it.id == 1L })
        assertTrue(openNews.none { it is FeedEntity && it.id == 2L })
        val openCanada = FolderTree.flattenVisible(roots, setOf("News", "News / Canada"))
        assertTrue(openCanada.any { it is FeedEntity && it.id == 1L })
        assertTrue(openCanada.none { it is FeedEntity && it.id == 2L })
        val openAll = FolderTree.flattenVisible(roots, setOf("News", "News / Canada", "Sports"))
        assertEquals(2, openAll.count { it is FeedEntity })
    }

    private val nestedOpml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <opml version="1.0"><head><title>Subs</title></head><body>
          <outline text="Loose" title="Loose" type="rss" xmlUrl="https://example.com/loose.xml"/>
          <outline text="News" title="News">
            <outline text="Canada" title="Canada">
              <outline text="CBC" title="CBC" type="rss" xmlUrl="https://example.com/cbc.xml"/>
            </outline>
            <outline text="News / Canada" title="News / Canada">
              <outline text="Tricky" title="Tricky" type="rss" xmlUrl="https://example.com/tricky.xml"/>
            </outline>
            <outline text="Empty Corner" title="Empty Corner"></outline>
          </outline>
          <outline text="Sports" title="Sports">
            <outline text="Canada" title="Canada">
              <outline text="TSN" title="TSN" type="rss" xmlUrl="https://example.com/tsn.xml"/>
            </outline>
          </outline>
        </body></opml>
    """.trimIndent()

    @Test fun opmlParseNestedDuplicateLeavesLiteralSlashAndEmptyFolders() {
        val entries = Opml.parse(nestedOpml).associateBy { it.xmlUrl }
        assertEquals("Uncategorized", entries["https://example.com/loose.xml"]!!.category)
        assertEquals("News / Canada", entries["https://example.com/cbc.xml"]!!.category)
        assertEquals("Sports / Canada", entries["https://example.com/tsn.xml"]!!.category)
        // literal " / " folder name encodes escaped, distinct from nested
        assertEquals("News / News \\/ Canada", entries["https://example.com/tricky.xml"]!!.category)
        assertEquals(listOf("News", "News / Canada"), FolderPath.decode(entries["https://example.com/tricky.xml"]!!.category))
        val folders = OpmlTree.folderPaths(OpmlTree.parseTree(nestedOpml))
        assertTrue(listOf("News", "Empty Corner") in folders)
        assertTrue(listOf("News", "Canada") in folders)
        assertTrue(listOf("Sports", "Canada") in folders)
    }

    @Test fun opmlOutlineWithUrlAndChildrenKeepsBoth() {
        val xml = """<opml version="1.0"><body>
            <outline text="Both" title="Both" type="rss" xmlUrl="https://example.com/both.xml">
              <outline text="Child" title="Child" type="rss" xmlUrl="https://example.com/child.xml"/>
            </outline></body></opml>"""
        val entries = Opml.parse(xml).associateBy { it.xmlUrl }
        assertEquals("Uncategorized", entries["https://example.com/both.xml"]!!.category)
        assertEquals("Both", entries["https://example.com/child.xml"]!!.category)
    }

    @Test fun opmlBlankFolderTitleContributesNoSegment() {
        val xml = """<opml version="1.0"><body>
            <outline text="" title="">
              <outline text="Feed" title="Feed" type="rss" xmlUrl="https://example.com/f.xml"/>
            </outline></body></opml>"""
        assertEquals("Uncategorized", Opml.parse(xml).single().category)
    }

    @Test fun opmlWriteNestedRoundTripsStructureAndEmptyFolders() {
        val feeds = listOf(
            Triple("Loose", "https://example.com/loose.xml", "Uncategorized"),
            Triple("CBC", "https://example.com/cbc.xml", FolderPath.encode(listOf("News", "Canada"))),
            Triple("Tricky", "https://example.com/tricky.xml", FolderPath.encode(listOf("News", "News / Canada"))),
            Triple("Odd", "https://example.com/odd.xml", FolderPath.encode(listOf("News", "Uncategorized")))
        )
        val written = OpmlTree.writeNested(feeds, listOf(listOf("Empty", "Branch")))
        val back = Opml.parse(written).associateBy { it.xmlUrl }
        assertEquals("Uncategorized", back["https://example.com/loose.xml"]!!.category)
        assertEquals("News / Canada", back["https://example.com/cbc.xml"]!!.category)
        assertEquals(listOf("News", "News / Canada"), FolderPath.decode(back["https://example.com/tricky.xml"]!!.category))
        // a real folder named Uncategorized below News survives (only the
        // single-segment root bucket stays flat)
        assertEquals("News / Uncategorized", back["https://example.com/odd.xml"]!!.category)
        val folders = OpmlTree.folderPaths(OpmlTree.parseTree(written))
        assertTrue(listOf("Empty", "Branch") in folders)
        // flat behaviour: root feeds are top-level outlines, not wrapped
        assertTrue(written.contains("<outline text=\"Loose\""))
    }

    @Test fun opmlWriteEscapesAttributesAndStripsControls() {
        val written = OpmlTree.writeNested(
            listOf(Triple("A & \"B\" <C>\u0001", "https://example.com/x.xml?a=1&b=2", FolderPath.encode(listOf("F & <G>"))))
        )
        assertTrue(!written.contains("\u0001"))
        val back = Opml.parse(written)
        assertEquals(1, back.size)
        assertEquals(listOf("F & <G>"), FolderPath.decode(back[0].category))
    }

    @Test fun opmlParseRefusesDoctypeAndBoundsDepth() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE opml [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <opml version="1.0"><body><outline text="&xxe;" title="&xxe;" type="rss" xmlUrl="https://example.com/f.xml"/></body></opml>"""
        var threw = false
        try { Opml.parse(xxe) } catch (_: Exception) { threw = true }
        assertTrue(threw)
        // 20 nested folders: the feed beyond the depth bound is dropped
        val deep = (0..20).joinToString("") { i -> "<outline text=\"L$i\" title=\"L$i\">" } +
            "<outline text=\"Deep\" title=\"Deep\" type=\"rss\" xmlUrl=\"https://example.com/deep.xml\"/>" +
            "</outline>".repeat(21)
        val entries = Opml.parse("<opml version=\"1.0\"><body>$deep</body></opml>")
        assertTrue(entries.none { it.xmlUrl == "https://example.com/deep.xml" })
    }
}
