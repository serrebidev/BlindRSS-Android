package org.blindrss.android.feed

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

// Structured reader model (issue #7). Sits beside FullText.Block, which stays
// the plain reader: this keeps headings with their level, list items with
// depth and numbering, tables as cells with header association, and links as
// validated, absolute URLs. Pure Jsoup, no Android or Compose, so the JVM
// tests can prove the structure TalkBack will be given.
//
// Link policy: only http, https, mailto and tel are ever actionable. Relative
// and protocol-relative hrefs resolve against the article URL. A fragment-only
// href (#section) gets no link, its text stays: the reader has no in-page
// anchors and sending a reader to the website for one would surprise them.
// Anything else (javascript:, data:, file:, intent:, unknown schemes, control
// characters) keeps its text and loses the link.
object StructuredArticle {
    data class Span(val text: String, val url: String? = null)

    sealed class Part
    data class Heading(val level: Int, val inline: List<Span>) : Part()
    data class Paragraph(val inline: List<Span>, val quoteDepth: Int = 0) : Part()
    // depth 1 is a top-level list. continuation: further content of the same
    // item (a second paragraph, text after a nested list), shown without a marker.
    data class ListItem(val inline: List<Span>, val depth: Int, val ordered: Boolean, val number: Int, val continuation: Boolean = false, val quoteDepth: Int = 0) : Part()
    // One whole table is one Part, so the UI can give it a single collection container.
    data class Table(val caption: List<Span>, val rows: List<List<Cell>>, val rowCount: Int, val columnCount: Int) : Part()
    data class Preformatted(val text: String) : Part()
    data class Image(val alt: String) : Part()
    // row/column are grid positions after colspan and rowspan occupancy.
    data class Cell(val inline: List<Span>, val header: Boolean, val row: Int, val column: Int, val rowSpan: Int, val colSpan: Int, val columnHeader: String, val rowHeader: String)

    fun inlineText(spans: List<Span>): String = spans.joinToString("") { it.text }
    fun textOf(p: Part): String = when (p) {
        is Heading -> inlineText(p.inline)
        is Paragraph -> inlineText(p.inline)
        is ListItem -> inlineText(p.inline)
        is Table -> inlineText(p.caption) + " " + p.rows.joinToString(" ") { r -> r.joinToString(" ") { inlineText(it.inline) } }
        is Preformatted -> p.text
        is Image -> p.alt
    }

    // Spoken fallback for a cell without links: "Row header, Column header: value".
    // null means the cell's own text is read as it is. Empty cells say "blank".
    fun spokenCell(c: Cell): String? {
        val value = inlineText(c.inline).trim()
        val labels = listOf(c.rowHeader, c.columnHeader).map { it.trim() }.filter { it.isNotEmpty() && it != value }
        if (value.isEmpty()) return if (labels.isEmpty()) "blank" else labels.joinToString(", ") + ": blank"
        if (c.header || labels.isEmpty()) return null
        return labels.joinToString(", ") + ": " + value
    }

    // Link ranges for the UI's AnnotatedString: (start, end, url) in the text
    // inlineText(prefix + spans) would produce. Only validated URLs reach Span.url.
    fun linkRanges(spans: List<Span>, prefixLength: Int = 0): List<Triple<Int, Int, String>> {
        val out = mutableListOf<Triple<Int, Int, String>>()
        var pos = prefixLength
        for (s in spans) { val u = s.url; if (u != null && s.text.isNotEmpty()) out += Triple(pos, pos + s.text.length, u); pos += s.text.length }
        return out
    }

    // ---------------------------------------------------------------- links

    private val schemeRe = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

    fun resolveLink(href: String?, base: String): String? {
        if (href == null) return null
        // Browsers strip leading/trailing C0 controls and spaces and drop tab and
        // newline anywhere before reading the scheme; mirror that so
        // "java\tscript:" or " javascript:" cannot pass as a relative link.
        val h = href.trim { it <= ' ' }.filterNot { it == '\t' || it == '\n' || it == '\r' }
        if (h.isEmpty() || h.any { it < ' ' || it == '\u007F' }) return null
        if (h.startsWith("#")) return null
        val m = schemeRe.find(h)
        if (m != null) return when (m.groupValues[1].lowercase()) {
            // Backslash in the authority reads as a delimiter to browsers and
            // Android Uri but not to hasHost, so the opened host could differ
            // from the validated one. Whitespace in the authority must be
            // rejected before spaces become %20 and hide it.
            "http", "https" -> if ('\\' in h || authorityHasWhitespace(h)) null
                else h.replace(" ", "%20").takeIf { hasHost(it) }
            // mailto query presets (to/cc/bcc/subject) are invisible to a
            // reader who only hears the link text: keep the address only.
            "mailto" -> {
                val addr = h.substring(m.value.length).substringBefore('?')
                if (addr.isNotEmpty() && addr.none { it.isWhitespace() } && '\\' !in addr) "mailto:$addr" else null
            }
            "tel" -> h.takeIf { it.length > m.value.length && it.none { c -> c.isWhitespace() } && '\\' !in it }
            else -> null
        }
        val b = baseUri(base)
        if (h.startsWith("//")) {
            if ('\\' in h) return null
            val scheme = b?.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: "https"
            val url = "$scheme:$h"
            return if (authorityHasWhitespace(url)) null else url.replace(" ", "%20").takeIf { hasHost(it) }
        }
        if (b == null) return null
        return try {
            val r = b.resolve(h.replace(" ", "%20")).toString()
            r.takeIf { (it.startsWith("http://", true) || it.startsWith("https://", true)) && hasHost(it) }
        } catch (_: Exception) { null }
    }

    private fun baseUri(base: String): java.net.URI? = try {
        val u = java.net.URI(base.trim())
        val s = u.scheme?.lowercase()
        if ((s != "http" && s != "https") || u.rawAuthority.isNullOrBlank()) null
        // URI.resolve against "https://host" (no path) glues the names together.
        else if (u.rawPath.isNullOrEmpty()) java.net.URI("$s://${u.rawAuthority}/") else u
    } catch (_: Exception) { null }

    private fun authorityHasWhitespace(u: String): Boolean {
        val i = u.indexOf("://"); if (i < 0) return false
        val auth = u.substring(i + 3).takeWhile { it != '/' && it != '?' && it != '#' && it != '\\' }
        return auth.any { it.isWhitespace() }
    }

    private fun hasHost(u: String): Boolean {
        val i = u.indexOf("://"); if (i < 0) return false
        val auth = u.substring(i + 3).takeWhile { it != '/' && it != '?' && it != '#' }
        val host = auth.substringAfterLast('@').substringBefore(':')
        return host.isNotBlank() && host.none { it.isWhitespace() }
    }

    // ---------------------------------------------------------------- parse

    private const val MAX_DEPTH = 100
    private const val MAX_TABLE_ROWS = 300
    private const val MAX_TABLE_COLS = 30
    private const val MAX_SPAN = 50

    internal val skipTags = setOf("script", "style", "noscript", "template", "iframe", "object", "embed", "svg", "math", "canvas",
        "video", "audio", "button", "select", "option", "textarea", "input", "head", "title", "meta", "link", "base")
    private val headingTags = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val containerTags = setOf("div", "section", "article", "main", "header", "footer", "aside", "nav", "figure", "figcaption",
        "details", "summary", "center", "address", "fieldset", "form", "hgroup", "body", "html", "p")
    private val blockTags = containerTags + headingTags + setOf("ul", "ol", "menu", "dl", "dt", "dd", "li", "table", "caption",
        "thead", "tbody", "tfoot", "tr", "td", "th", "blockquote", "pre", "hr")
    private val blockSelector = blockTags.joinToString(", ")
    private val blankLine = Regex("\\r?\\n[ \\t\\u00A0]*\\r?\\n")

    // null: the structure misses too much of the text (div/br layouts the walk
    // could not place); the caller shows the plain reader instead.
    fun parse(html: String, baseUrl: String, p: FullText.Presentation = FullText.Presentation()): List<Part>? {
        if (html.isBlank()) return emptyList()
        return try {
            val doc = Jsoup.parseBodyFragment(FullText.stripNprBoilerplate(html, baseUrl))
            // Drop the Android Authority promo before the coverage check,
            // or a promo-heavy article would count as "too much text lost"
            // and fall back to plain for no structural reason.
            FullText.stripAndroidAuthorityPromo(doc)
            doc.select(".skip-link, a.skiplink").remove()
            val body = doc.body()
            body.select(skipTags.joinToString(", ")).remove()
            val w = Walker(baseUrl, p)
            w.flow(body, Ctx(), splitBlankLines = true)
            w.flushImages()
            val total = body.text().length
            if (w.out.sumOf { textOf(it).length } < total / 2) null else w.out
        } catch (_: Exception) { null } catch (_: StackOverflowError) { null }
    }

    private class Slot(val depth: Int, val ordered: Boolean, val number: Int, var used: Boolean)
    private data class Ctx(val quote: Int = 0, val listDepth: Int = 0, val slot: Slot? = null, val depth: Int = 0) {
        fun deeper() = copy(depth = depth + 1)
    }
    private class Buf { val spans = mutableListOf<Span>(); var brPending = false }

    private class Walker(val base: String, val p: FullText.Presentation) {
        val out = mutableListOf<Part>()
        private val images = mutableListOf<String>()

        fun flushImages() { images.forEach { out += Image(it) }; images.clear() }

        private fun flushPara(buf: Buf, ctx: Ctx) {
            val inl = normalize(buf.spans); buf.spans.clear(); buf.brPending = false
            val text = inlineText(inl)
            // Blank/promo text emits no part, but an image queued inside the
            // block must not be lost with it.
            if (text.isBlank() || FullText.isAndroidAuthorityPromo(text)) { flushImages(); return }
            val slot = ctx.slot
            if (slot != null) { out += ListItem(inl, slot.depth, slot.ordered, slot.number, slot.used, ctx.quote); slot.used = true }
            // Quote depth only: the UI adds any "Quote:" prefix, so the model
            // text stays the article's own words.
            else out += Paragraph(inl, ctx.quote)
            // After the part: an image inside this paragraph is announced
            // after its own paragraph, not before it.
            flushImages()
        }

        fun flow(el: Element, ctx: Ctx, splitBlankLines: Boolean = false) {
            if (ctx.depth > MAX_DEPTH) { val b = Buf(); b.spans += Span(el.text()); flushPara(b, ctx); return }
            val buf = Buf()
            for (child in el.childNodes()) {
                when (child) {
                    is TextNode -> {
                        val parts = if (splitBlankLines) child.wholeText.split(blankLine) else listOf(child.wholeText)
                        parts.forEachIndexed { i, s ->
                            if (i > 0) flushPara(buf, ctx)
                            buf.spans += Span(s); if (s.isNotBlank()) buf.brPending = false
                        }
                    }
                    is Element -> handle(child, buf, ctx)
                }
            }
            flushPara(buf, ctx)
        }

        private fun handle(e: Element, buf: Buf, ctx: Ctx) {
            val tag = e.normalName()
            if (tag in skipTags) return
            if (ctx.depth > MAX_DEPTH) { buf.spans += Span(" " + e.text() + " "); return }
            when {
                tag == "br" -> if (buf.brPending) flushPara(buf, ctx) else { buf.spans += Span("\n"); buf.brPending = true }
                tag == "img" -> imageAlt(e)?.let { if (p.imageAlt) images += it }
                tag in headingTags -> {
                    flushPara(buf, ctx)
                    val inl = inline(e, ctx.depth + 1); val t = inlineText(inl)
                    if (t.isNotBlank() && !FullText.isAndroidAuthorityPromo(t)) out += Heading(tag[1] - '0', inl)
                    flushImages()
                }
                tag == "blockquote" -> { flushPara(buf, ctx); flow(e, ctx.copy(quote = ctx.quote + 1, slot = null, depth = ctx.depth + 1)) }
                tag == "ul" || tag == "ol" || tag == "menu" -> { flushPara(buf, ctx); list(e, ctx.deeper()) }
                tag == "li" -> { flushPara(buf, ctx); item(e, ctx.deeper(), false, 0, ctx.listDepth + 1) }
                tag == "dl" -> { flushPara(buf, ctx); dl(e, ctx.deeper()) }
                tag == "table" -> { flushPara(buf, ctx); table(e, ctx.deeper()) }
                tag == "pre" -> { flushPara(buf, ctx); val t = preText(e).trimEnd().trimStart('\n', '\r'); if (t.isNotBlank()) out += Preformatted(t) }
                tag == "hr" -> flushPara(buf, ctx)
                tag in blockTags -> { flushPara(buf, ctx); flow(e, ctx.deeper(), splitBlankLines = true) }
                // Inline wrapper (span, font) around real blocks: walk it as a container.
                tag != "a" && e.select(blockSelector).isNotEmpty() -> { flushPara(buf, ctx); flow(e, ctx.deeper()) }
                else -> { collect(e, buf.spans, null, false, ctx.depth + 1); if (e.text().isNotBlank()) buf.brPending = false }
            }
        }

        private fun list(e: Element, ctx: Ctx) {
            val ordered = e.normalName() == "ol"
            var n = if (ordered) e.attr("start").trim().toIntOrNull()?.coerceIn(-999_999, 999_999) ?: 1 else 0
            val depth = ctx.listDepth + 1
            val loose = Buf(); val plain = ctx.copy(slot = null)
            for (child in e.childNodes()) {
                if (child is Element && child.normalName() == "li") {
                    flushPara(loose, plain)
                    if (ordered) child.attr("value").trim().toIntOrNull()?.let { n = it.coerceIn(-999_999, 999_999) }
                    item(child, ctx, ordered, n, depth)
                    if (ordered) n++
                } else if (child is Element && child.normalName().let { it == "ul" || it == "ol" }) {
                    // A list directly inside a list: one level deeper.
                    flushPara(loose, plain); list(child, plain.copy(listDepth = depth, depth = ctx.depth + 1))
                } else if (child is Element) handle(child, loose, plain)
                else if (child is TextNode) loose.spans += Span(child.wholeText)
            }
            flushPara(loose, plain)
        }

        private fun item(li: Element, ctx: Ctx, ordered: Boolean, number: Int, depth: Int) {
            flow(li, Ctx(ctx.quote, depth, Slot(depth, ordered, number, false), ctx.depth + 1))
        }

        private fun dl(e: Element, ctx: Ctx) {
            val loose = Buf(); val plain = ctx.copy(slot = null)
            for (child in e.childNodes()) {
                if (child !is Element) { if (child is TextNode) loose.spans += Span(child.wholeText); continue }
                when (child.normalName()) {
                    "dt" -> { flushPara(loose, plain); flow(child, plain.deeper()) }
                    "dd" -> { flushPara(loose, plain); val d = ctx.listDepth + 1; flow(child, ctx.copy(listDepth = d, slot = Slot(d, false, 0, true), depth = ctx.depth + 1)) }
                    "div" -> { flushPara(loose, plain); if (ctx.depth < MAX_DEPTH) dl(child, ctx.deeper()) else flow(child, plain.deeper()) }
                    else -> handle(child, loose, plain)
                }
            }
            flushPara(loose, plain)
        }

        // Inline content of one block, links validated, nested blocks as line breaks.
        fun inline(e: Element, depth: Int): List<Span> {
            val raw = mutableListOf<Span>()
            for (c in e.childNodes()) collect(c, raw, null, false, depth)
            return normalize(raw)
        }

        private fun collect(n: org.jsoup.nodes.Node, buf: MutableList<Span>, link: String?, inAnchor: Boolean, depth: Int) {
            when (n) {
                is TextNode -> buf += Span(n.wholeText, link)
                is Element -> {
                    val tag = n.normalName()
                    if (tag in skipTags) return
                    if (depth > MAX_DEPTH) { buf += Span(" " + n.text() + " ", link); return }
                    when {
                        tag == "br" -> buf += Span("\n", link)
                        tag == "img" -> if (!inAnchor && p.imageAlt) imageAlt(n)?.let { images += it }
                        tag == "a" && !inAnchor -> {
                            val url = resolveLink(n.attr("href"), base)
                            val start = buf.size
                            for (c in n.childNodes()) collect(c, buf, url, true, depth + 1)
                            val own = buf.subList(start, buf.size).joinToString("") { it.text }
                            if (own.isBlank()) {
                                // Image-only or empty link: name it from alt, aria-label or title, or not at all.
                                val name = n.select("img").firstNotNullOfOrNull { imageAlt(it) }
                                    ?: n.attr("aria-label").trim().ifEmpty { null } ?: n.attr("title").trim().ifEmpty { null }
                                if (name != null && url != null) { buf += Span(" "); buf += Span(name, url); buf += Span(" ") }
                            }
                            if (url != null && p.linkTargets && (own.isNotBlank() || buf.size > start)) buf += Span(" ($url)")
                        }
                        tag in blockTags -> { buf += Span("\n", link); for (c in n.childNodes()) collect(c, buf, link, inAnchor, depth + 1); buf += Span("\n", link) }
                        else -> for (c in n.childNodes()) collect(c, buf, link, inAnchor, depth + 1)
                    }
                }
            }
        }

        private fun table(t: Element, ctx: Ctx) {
            val heads = mutableListOf<Element>(); val bodies = mutableListOf<Element>(); val foots = mutableListOf<Element>()
            for (c in t.children()) when (c.normalName()) {
                "thead" -> heads += c.children().filter { it.normalName() == "tr" }
                "tbody" -> bodies += c.children().filter { it.normalName() == "tr" }
                "tfoot" -> foots += c.children().filter { it.normalName() == "tr" }
                "tr" -> bodies.add(c) // not +=: jsoup Element is Iterable, which makes += ambiguous
            }
            val rows = heads + bodies + foots
            val captionEl = t.children().firstOrNull { it.normalName() == "caption" }
            val cellEls = rows.map { r -> r.children().filter { it.normalName() == "td" || it.normalName() == "th" } }
            val role = t.attr("role").trim().lowercase()
            // Layout tables (presentation role, nested tables, a single column,
            // headings in cells) read as ordinary flow, cell by cell.
            // jsoup select() includes the element itself when it matches, so
            // a nested table is any match other than t itself.
            val layout = rows.isEmpty() || role == "presentation" || role == "none" || t.select("table").any { it !== t } ||
                cellEls.all { it.size <= 1 } || cellEls.any { r -> r.any { it.select("h1, h2, h3, h4, h5, h6").isNotEmpty() } }
            if (layout) {
                captionEl?.let { flow(it, ctx.copy(slot = null)) }
                for (r in cellEls) for (c in r) flow(c, ctx.copy(slot = null, depth = ctx.depth + 1))
                return
            }
            class Raw(val inline: List<Span>, val header: Boolean, val row: Int, val col: Int, val rowSpan: Int, val colSpan: Int, val scope: String)
            val raws = mutableListOf<Raw>()
            val occ = List(rows.size) { HashMap<Int, Int>() }
            var oversized = rows.size > MAX_TABLE_ROWS
            if (!oversized) loop@ for (r in rows.indices) {
                var col = 0
                for (ce in cellEls[r]) {
                    while (occ[r].containsKey(col)) col++
                    val cs = ce.attr("colspan").trim().toIntOrNull()?.coerceIn(1, MAX_SPAN) ?: 1
                    var rs = ce.attr("rowspan").trim().toIntOrNull() ?: 1
                    if (rs == 0) rs = rows.size - r
                    rs = rs.coerceIn(1, minOf(MAX_SPAN, rows.size - r))
                    if (col + cs > MAX_TABLE_COLS) { oversized = true; break@loop }
                    val idx = raws.size
                    raws += Raw(inline(ce, ctx.depth + 1), ce.normalName() == "th", r, col, rs, cs, ce.attr("scope").trim().lowercase())
                    for (rr in r until r + rs) for (cc in col until col + cs) occ[rr][cc] = idx
                    col += cs
                }
            }
            if (oversized) {
                // Too big for one on-screen grid: one paragraph per row, cells comma-joined, links kept.
                captionEl?.let { flow(it, ctx.copy(slot = null)) }
                for (r in cellEls) {
                    val spans = mutableListOf<Span>()
                    r.forEachIndexed { i, c -> if (i > 0) spans += Span(", "); spans += inline(c, ctx.depth + 1) }
                    val inl = normalize(spans)
                    if (inlineText(inl).isNotBlank()) out += Paragraph(inl, ctx.quote)
                    flushImages()
                }
                return
            }
            val caption = captionEl?.let { inline(it, ctx.depth + 1) } ?: emptyList()
            if (raws.all { inlineText(it.inline).isBlank() } && inlineText(caption).isBlank()) return
            val headerRow = BooleanArray(rows.size) { r -> r < heads.size || (cellEls[r].isNotEmpty() && cellEls[r].all { it.normalName() == "th" }) }
            fun colHeader(x: Raw) = x.header && x.scope != "row" && x.scope != "rowgroup" && (headerRow[x.row] || x.scope == "col" || x.scope == "colgroup")
            fun rowHeader(x: Raw) = x.header && !colHeader(x)
            val columnCount = occ.maxOf { m -> (m.keys.maxOrNull() ?: -1) + 1 }
            val grid = List(rows.size) { mutableListOf<Cell>() }
            raws.forEachIndexed { i, x ->
                val ch = (0 until x.row).mapNotNull { rr -> occ[rr][x.col]?.takeIf { it != i && colHeader(raws[it]) } }.distinct()
                    .joinToString(" ") { inlineText(raws[it].inline).trim() }.trim()
                val rh = (0 until x.col).mapNotNull { cc -> occ[x.row][cc]?.takeIf { it != i && rowHeader(raws[it]) } }.distinct()
                    .joinToString(" ") { inlineText(raws[it].inline).trim() }.trim()
                grid[x.row] += Cell(x.inline, x.header, x.row, x.col, x.rowSpan, x.colSpan, ch, rh)
            }
            out += Table(caption, grid, rows.size, columnCount)
            flushImages()
        }
    }

    private fun imageAlt(img: Element): String? =
        img.attr("alt").ifBlank { img.attr("title") }.replace(Regex("\\s+"), " ").trim().takeIf { it.length >= 2 }

    private fun preText(e: Element): String {
        val sb = StringBuilder()
        fun walk(n: org.jsoup.nodes.Node, d: Int) {
            when (n) {
                is TextNode -> sb.append(n.wholeText)
                is Element -> if (n.normalName() == "br") sb.append('\n') else if (n.normalName() !in skipTags) {
                    if (d > MAX_DEPTH) sb.append(n.text()) else n.childNodes().forEach { walk(it, d + 1) }
                }
            }
        }
        e.childNodes().forEach { walk(it, 0) }
        return sb.toString()
    }

    // Collapse whitespace across span boundaries (keeping one space between a
    // link and its neighbours), keep single line breaks, trim the ends, and
    // move spaces at a link's edges outside the link.
    internal fun normalize(raw: List<Span>): List<Span> {
        val chars = StringBuilder(); val urls = ArrayList<String?>()
        for (s in raw) for (ch0 in s.text) {
            val ch = when (ch0) { '\n' -> '\n'; '\r' -> ' '; '\u00A0' -> ' '; else -> if (ch0.isWhitespace()) ' ' else ch0 }
            if (ch == ' ') {
                if (chars.isEmpty() || chars.last() == ' ' || chars.last() == '\n') continue
            } else if (ch == '\n') {
                while (chars.isNotEmpty() && chars.last() == ' ') { chars.setLength(chars.length - 1); urls.removeAt(urls.size - 1) }
                if (chars.isEmpty() || chars.last() == '\n') continue
            }
            chars.append(ch); urls.add(s.url)
        }
        while (chars.isNotEmpty() && (chars.last() == ' ' || chars.last() == '\n')) { chars.setLength(chars.length - 1); urls.removeAt(urls.size - 1) }
        for (i in urls.indices) if (urls[i] != null && chars[i].isWhitespace()) {
            val atStart = i == 0 || urls[i - 1] != urls[i]
            if (atStart) urls[i] = null
        }
        for (i in urls.indices.reversed()) if (urls[i] != null && chars[i].isWhitespace()) {
            val atEnd = i == urls.size - 1 || urls[i + 1] != urls[i]
            if (atEnd) urls[i] = null
        }
        val out = mutableListOf<Span>()
        var i = 0
        while (i < chars.length) {
            var j = i + 1
            while (j < chars.length && urls[j] == urls[i]) j++
            out += Span(chars.substring(i, j), urls[i])
            i = j
        }
        return out
    }

    // ------------------------------------------------------------ sanitize

    // Structural HTML for recovered full text: only reader tags, only safe
    // attributes, links resolved through resolveLink (dropped otherwise, text
    // kept), images reduced to their alt text. Inline runs beside blocks in
    // li/blockquote/dd are wrapped in <p> so the plain reader keeps them too.
    private val keepTags = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "dl", "dt", "dd", "table", "caption",
        "thead", "tbody", "tfoot", "tr", "th", "td", "blockquote", "pre", "code", "strong", "b", "em", "i", "sub", "sup", "figure", "figcaption", "div")
    private val divLike = setOf("section", "article", "main", "header", "footer", "aside", "nav", "details", "summary", "center", "address", "fieldset", "form", "hgroup")
    private val blockish = setOf("p", "div", "ul", "ol", "dl", "table", "blockquote", "pre", "figure", "h1", "h2", "h3", "h4", "h5", "h6") + divLike
    private val lineAfter = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "dl", "dt", "dd", "table", "caption",
        "thead", "tbody", "tfoot", "tr", "th", "td", "blockquote", "pre", "figure", "figcaption", "div")

    fun sanitize(el: Element, base: String): String { val sb = StringBuilder(); write(el, sb, base, 0, false); return sb.toString() }

    private fun write(n: org.jsoup.nodes.Node, sb: StringBuilder, base: String, depth: Int, inPre: Boolean) {
        when (n) {
            // wholeText, not text(): normalizing per node would trim the space
            // between a text run and a neighbouring link or emphasis element.
            is TextNode -> sb.append(esc(n.wholeText))
            is Element -> {
                val tag0 = n.normalName()
                if (tag0 in skipTags) return
                if (depth > MAX_DEPTH) { sb.append(esc(n.text())); return }
                val tag = when (tag0) { in divLike -> "div"; "kbd", "samp", "tt" -> "code"; "menu" -> "ul"; else -> tag0 }
                when {
                    tag == "br" -> sb.append("<br>")
                    tag == "img" -> imageAlt(n)?.let { sb.append("<img alt=\"").append(escAttr(it)).append("\">") }
                    tag == "a" -> {
                        val url = resolveLink(n.attr("href"), base)
                        if (url != null) sb.append("<a href=\"").append(escAttr(url)).append("\">")
                        n.childNodes().forEach { write(it, sb, base, depth + 1, inPre) }
                        if (url != null && n.text().isBlank() && n.select("img").none { imageAlt(it) != null }) {
                            val name = n.attr("aria-label").trim().ifEmpty { n.attr("title").trim() }
                            sb.append(esc(name))
                        }
                        if (url != null) sb.append("</a>")
                    }
                    tag in keepTags -> {
                        sb.append('<').append(tag)
                        when (tag) {
                            "ol" -> n.attr("start").trim().toIntOrNull()?.let { sb.append(" start=\"").append(it.coerceIn(-999_999, 999_999)).append('"') }
                            "li" -> n.attr("value").trim().toIntOrNull()?.let { sb.append(" value=\"").append(it.coerceIn(-999_999, 999_999)).append('"') }
                            "td", "th" -> {
                                n.attr("colspan").trim().toIntOrNull()?.let { sb.append(" colspan=\"").append(it.coerceIn(1, MAX_SPAN)).append('"') }
                                n.attr("rowspan").trim().toIntOrNull()?.let { sb.append(" rowspan=\"").append(it.coerceIn(0, MAX_SPAN)).append('"') }
                                n.attr("scope").trim().lowercase().takeIf { it in setOf("row", "col", "rowgroup", "colgroup") }?.let { sb.append(" scope=\"").append(it).append('"') }
                            }
                            "table" -> n.attr("role").trim().lowercase().takeIf { it == "presentation" || it == "none" }?.let { sb.append(" role=\"").append(it).append('"') }
                        }
                        sb.append('>')
                        val pre = inPre || tag == "pre"
                        if ((tag == "li" || tag == "blockquote" || tag == "dd") && n.children().any { it.normalName() in blockish }) {
                            val run = StringBuilder()
                            fun flushRun() {
                                val s = run.toString()
                                if (s.contains("<img") || s.replace(Regex("<[^>]*>"), "").isNotBlank()) sb.append("<p>").append(s.trim()).append("</p>\n")
                                run.setLength(0)
                            }
                            for (c in n.childNodes()) {
                                if (c is Element && c.normalName() in blockish) { flushRun(); write(c, sb, base, depth + 1, pre) } else write(c, run, base, depth + 1, pre)
                            }
                            flushRun()
                        } else n.childNodes().forEach { write(it, sb, base, depth + 1, pre) }
                        sb.append("</").append(tag).append('>')
                        if (tag in lineAfter) sb.append('\n')
                    }
                    else -> n.childNodes().forEach { write(it, sb, base, depth + 1, inPre) }
                }
            }
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun escAttr(s: String) = esc(s).replace("\"", "&quot;")
}
