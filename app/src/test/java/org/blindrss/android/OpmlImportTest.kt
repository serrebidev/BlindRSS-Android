package org.blindrss.android

import org.blindrss.android.feed.Opml
import org.blindrss.android.feed.OpmlTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

// Issue #17: .opml has no registered Android MIME type, so a text/* picker
// filter greyed desktop exports out on Android 13/14. The picker now accepts
// every file and the content is judged on read.
class OpmlImportTest {

    private val opml = """<?xml version="1.0" encoding="UTF-8"?>
        <opml version="1.0"><head><title>BlindRSS Subscriptions</title></head><body>
        <outline text="News" title="News"><outline text="Example" title="Example" type="rss" xmlUrl="https://example.com/feed.xml"/></outline>
        </body></opml>"""

    @Test fun pickerAcceptsEveryFileType() {
        assertEquals("*/*", OpmlTree.PICKER_MIME_TYPE)
    }

    @Test fun desktopExportReadsAndParses() {
        val xml = OpmlTree.readImport(ByteArrayInputStream(opml.toByteArray(Charsets.UTF_8)))
        val entries = Opml.parse(xml)
        assertEquals(1, entries.size)
        assertEquals("https://example.com/feed.xml", entries[0].xmlUrl)
        assertEquals("News", entries[0].category)
    }

    // Shape of a real desktop export (issue #17 device file): one line, no
    // XML declaration, version 2.0, text-only outlines (no title attribute),
    // nested categories, http and https feeds, standard entities in titles.
    private val desktopExport = "<opml version=\"2.0\"><head><title>Subscriptions</title></head><body>" +
        "<outline text=\"News\">" +
        "<outline text=\"Alpha &apos;One&apos;\" type=\"rss\" xmlUrl=\"https://example.com/a.xml\"/>" +
        "<outline text=\"Beta &gt; Two\" type=\"rss\" xmlUrl=\"http://example.net/b.xml\"/>" +
        "</outline>" +
        "<outline text=\"Tech\">" +
        "<outline text=\"Gamma\" type=\"rss\" xmlUrl=\"https://example.org/c.xml\"/>" +
        "</outline></body></opml>"

    @Test fun desktopExportSingleLineTextOnlyParses() {
        assertTrue(!desktopExport.contains("\n") && !desktopExport.startsWith("<?xml"))
        val xml = OpmlTree.readImport(ByteArrayInputStream(desktopExport.toByteArray(Charsets.UTF_8)))
        val entries = Opml.parse(xml)
        assertEquals(3, entries.size)
        assertEquals(listOf("Alpha 'One'", "Beta > Two", "Gamma"), entries.map { it.title })
        assertEquals(listOf("https://example.com/a.xml", "http://example.net/b.xml", "https://example.org/c.xml"), entries.map { it.xmlUrl })
        assertEquals(listOf("News", "News", "Tech"), entries.map { it.category })
        assertEquals(2, OpmlTree.folderPaths(OpmlTree.parseTree(xml)).size)
        assertEquals(3, entries.map { it.xmlUrl }.distinct().size)
    }

    @Test fun utf8BomIsStripped() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + opml.toByteArray(Charsets.UTF_8)
        assertEquals(1, Opml.parse(OpmlTree.readImport(ByteArrayInputStream(bytes))).size)
    }

    @Test fun nonOpmlXmlIsRefusedByName() {
        try {
            Opml.parse("<rss version=\"2.0\"><channel><title>x</title></channel></rss>")
            fail("an RSS feed must not import as OPML")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not an OPML file"))
        }
    }

    @Test fun oversizeFileIsRefusedBeforeParsing() {
        try {
            OpmlTree.readImport(ByteArrayInputStream(ByteArray(2048)), maxBytes = 1024)
            fail("oversize import must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("too big"))
        }
    }
}
