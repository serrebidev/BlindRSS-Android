package org.blindrss.android.feed

import org.blindrss.android.data.FolderPath
import org.w3c.dom.Element
import java.io.InputStream
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

// Nested OPML (issue #8), kept out of FeedParser.kt (another slice owns its
// FullText part): a real outline tree instead of flat "Parent / Child"
// strings. Opml.parse/write in FeedParser.kt delegate here. Hardened parser:
// DOCTYPE/external entities refused where the platform allows, outline
// depth and count bounded. An outline with both xmlUrl and children keeps
// both (the old code dropped the children). Blank folder titles contribute
// no path segment; folder paths are returned as encoded FolderPath strings
// (see data/FolderTree.kt), so a literal " / " in a name round-trips.
object OpmlTree {
    const val MAX_DEPTH = 16
    const val MAX_OUTLINES = 10000
    const val MAX_IMPORT_BYTES = 16 * 1024 * 1024
    // Android has no registered MIME type for .opml: providers report it as
    // application/octet-stream or nothing at all, so any text/* or XML
    // filter greys the file out in the picker (issue #17). Accept every
    // file and judge the content instead: readImport bounds the size and
    // parseTree refuses anything whose root element is not <opml>.
    const val PICKER_MIME_TYPE = "*/*"

    fun readImport(input: InputStream, maxBytes: Int = MAX_IMPORT_BYTES): String {
        val bytes = ByteArray(maxBytes + 1)
        var n = 0
        while (n < bytes.size) { val k = input.read(bytes, n, bytes.size - n); if (k < 0) break; n += k }
        require(n <= maxBytes) { "file is larger than ${maxBytes / (1024 * 1024)} MB, too big for an OPML subscription list" }
        return String(bytes, 0, n, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    data class Node(val title: String, val xmlUrl: String?, val children: List<Node>)

    private fun hardenedFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            // No isXIncludeAware = false: it is the default, and Android's setter
            // throws UnsupportedOperationException, which broke every OPML import.
            setExpandEntityReferences(false)
            fun feature(name: String, value: Boolean) {
                try { setFeature(name, value) } catch (_: Exception) { }
            }
            feature("http://apache.org/xml/features/disallow-doctype-decl", true)
            feature("http://xml.org/sax/features/external-general-entities", false)
            feature("http://xml.org/sax/features/external-parameter-entities", false)
            feature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }

    fun parseTree(xml: String): Node {
        val doc = hardenedFactory().newDocumentBuilder().parse(InputSource(StringReader(xml)))
        require(doc.documentElement?.tagName.equals("opml", ignoreCase = true)) { "not an OPML file" }
        var count = 0
        fun walk(e: Element, depth: Int): List<Node> {
            if (depth > MAX_DEPTH) return emptyList()
            val out = mutableListOf<Node>()
            val kids = e.childNodes
            for (i in 0 until kids.length) {
                if (++count > MAX_OUTLINES) break
                val n = kids.item(i)
                if (n is Element && n.tagName == "outline") {
                    val title = n.getAttribute("title").ifEmpty { n.getAttribute("text") }
                    val url = n.getAttribute("xmlUrl").ifEmpty { null }
                    out += Node(title, url, walk(n, depth + 1))
                }
            }
            return out
        }
        val bodies = doc.getElementsByTagName("body")
        val top = if (bodies.length > 0) walk(bodies.item(0) as Element, 0) else emptyList()
        return Node("", null, top)
    }

    // Every feed in document order, with its folder path encoded. root below
    // the synthetic root node; pass a parseTree result.
    fun flatten(root: Node): List<Opml.Entry> {
        val out = mutableListOf<Opml.Entry>()
        fun walk(node: Node, path: List<String>) {
            val here = FolderPath.clean(path + node.title)
            node.xmlUrl?.let { url -> out += Opml.Entry(node.title, url, FolderPath.encode(path)) }
            node.children.forEach { walk(it, here) }
        }
        root.children.forEach { walk(it, emptyList()) }
        return out
    }

    // Paths of all folder outlines (nodes without a feed URL), including
    // empty folders, for import so they survive in the category registry.
    fun folderPaths(root: Node): List<List<String>> {
        val out = mutableListOf<List<String>>()
        fun walk(node: Node, path: List<String>) {
            val here = FolderPath.clean(path + node.title)
            if (node.xmlUrl == null && here.isNotEmpty()) out += here
            node.children.forEach { walk(it, here) }
        }
        root.children.forEach { walk(it, emptyList()) }
        return out
    }

    private class MNode(val title: String) {
        var xmlUrl: String? = null
        val children = LinkedHashMap<String, MNode>()
    }

    private fun escAttr(s: String): String {
        val stripped = s.map { if (it.code < 0x20 || it.code == 0x7F) ' ' else it }.joinToString("")
        return stripped.replace("&", "&amp;").replace("\"", "&quot;")
            .replace("<", "&lt;").replace(">", "&gt;")
    }

    // Nested write. feeds are (title, xmlUrl, encodedCategoryPath); the root
    // bucket (single "Uncategorized" segment) writes flat at top level, as
    // legacy exporters did. emptyFolderPaths (segment lists) keep folders
    // with no feeds in the output so they round-trip.
    fun writeNested(
        feeds: List<Triple<String, String, String>>,
        emptyFolderPaths: List<List<String>> = emptyList()
    ): String {
        val top = LinkedHashMap<String, MNode>()
        fun ensurePath(segs: List<String>): MNode {
            var level = top
            var node: MNode? = null
            for (seg in segs) { node = level.getOrPut(seg) { MNode(seg) }; level = node.children }
            return node ?: MNode("")
        }
        for (p in emptyFolderPaths) {
            val segs = FolderPath.clean(p)
            if (segs.isEmpty() || FolderPath.isRoot(segs)) continue
            ensurePath(segs)
        }
        for ((title, url, cat) in feeds) {
            val segs = FolderPath.decode(cat)
            if (FolderPath.isRoot(segs)) {
                val key = "\u0000feed\u0000$url\u0000$title"
                top.getOrPut(key) { MNode(title).apply { xmlUrl = url } }
            } else {
                val folder = ensurePath(segs)
                val key = "\u0000feed\u0000$url\u0000$title"
                folder.children.getOrPut(key) { MNode(title).apply { xmlUrl = url } }
            }
        }
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"1.0\"><head><title>BlindRSS Subscriptions</title></head><body>\n")
        fun render(node: MNode, indent: String) {
            val t = escAttr(node.title)
            if (node.xmlUrl != null && node.children.isEmpty()) {
                sb.append(indent).append("<outline text=\"").append(t).append("\" title=\"").append(t)
                    .append("\" type=\"rss\" xmlUrl=\"").append(escAttr(node.xmlUrl ?: "")).append("\"/>\n")
            } else {
                sb.append(indent).append("<outline text=\"").append(t).append("\" title=\"").append(t).append("\">\n")
                node.xmlUrl?.let { url ->
                    sb.append(indent).append("  <outline text=\"").append(t).append("\" title=\"").append(t)
                        .append("\" type=\"rss\" xmlUrl=\"").append(escAttr(url)).append("\"/>\n")
                }
                node.children.values.forEach { render(it, indent + "  ") }
                sb.append(indent).append("</outline>\n")
            }
        }
        top.values.forEach { render(it, "") }
        return sb.append("</body></opml>").toString()
    }
}
