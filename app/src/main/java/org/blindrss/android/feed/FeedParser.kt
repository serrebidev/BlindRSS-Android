package org.blindrss.android.feed
import org.w3c.dom.Element
import java.io.StringReader
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

data class ParsedArticle(val guid: String, val title: String, val url: String, val content: String, val description: String, val date: Long, val author: String, val mediaUrl: String?, val mediaType: String?, val chaptersUrl: String? = null)
data class ParsedFeed(val title: String, val articles: List<ParsedArticle>, val description: String = "")

object FeedParser {
    fun stableId(feedUrl: String, guid: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest("$feedUrl|$guid".toByteArray())
        return d.joinToString("") { "%02x".format(it) }.take(32)
    }
    fun parse(xml: String, feedUrl: String): ParsedFeed {
        val t = xml.trim()
        if (t.startsWith("{")) return parseJsonFeed(t, feedUrl)
        val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = f.newDocumentBuilder().parse(InputSource(StringReader(t)))
        val root = doc.documentElement
        return when (root.localName ?: root.tagName) {
            "feed" -> parseAtom(doc, feedUrl)
            "RDF", "rdf" -> parseRss(doc, feedUrl, true)
            else -> parseRss(doc, feedUrl, false)
        }
    }
    private fun text(e: Element, vararg names: String): String {
        for (n in names) { val nl = e.getElementsByTagNameNS("*", n); if (nl.length > 0) return nl.item(0).textContent.trim() }
        return ""
    }
    // Direct children only: a channel's own description, not an item's.
    private fun childText(e: Element, vararg names: String): String {
        val kids = e.childNodes
        for (i in 0 until kids.length) { val n = kids.item(i); if (n is Element && (n.localName ?: n.tagName) in names) return n.textContent.trim() }
        return ""
    }
    private fun attrLink(e: Element): String {
        val nl = e.getElementsByTagNameNS("*", "link")
        var alt = ""
        for (i in 0 until nl.length) { val el = nl.item(i) as Element; val href = el.getAttribute("href"); val rel = el.getAttribute("rel")
            if (href.isNotEmpty() && (rel.isEmpty() || rel == "alternate")) return href; if (href.isNotEmpty()) alt = href }
        if (nl.length > 0) { val c = nl.item(0).textContent.trim(); if (c.isNotEmpty()) return c }
        return alt
    }
    private fun parseDate(s: String): Long {
        if (s.isBlank()) return System.currentTimeMillis()
        val pats = listOf("EEE, dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm:ss zzz", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd HH:mm:ss")
        for (p in pats) { try { return SimpleDateFormat(p, Locale.US).parse(s.trim())!!.time } catch (_: Exception) {} }
        return System.currentTimeMillis()
    }
    private fun parseRss(doc: org.w3c.dom.Document, feedUrl: String, rdf: Boolean): ParsedFeed {
        val ch = doc.getElementsByTagNameNS("*", "channel").let { if (it.length > 0) it.item(0) as Element else null }
        val title = if (ch != null) text(ch, "title") else "Feed"
        val feedDesc = if (ch != null) childText(ch, "description", "subtitle") else ""
        val items = doc.getElementsByTagNameNS("*", "item")
        val out = mutableListOf<ParsedArticle>()
        for (i in 0 until items.length) { val e = items.item(i) as Element
            val link = text(e, "link").ifEmpty { attrLink(e) }
            val guid = text(e, "guid", "id").ifEmpty { link.ifEmpty { text(e, "title") + i } }
            var media: String? = null; var mtype: String? = null
            val enc = e.getElementsByTagNameNS("*", "enclosure")
            if (enc.length > 0) { val el = enc.item(0) as Element; media = el.getAttribute("url").ifEmpty { null }; mtype = el.getAttribute("type").ifEmpty { null } }
            if (media == null) { val mc = e.getElementsByTagNameNS("*", "content"); if (mc.length > 0) { val el = mc.item(0) as Element; media = el.getAttribute("url").ifEmpty { null }; mtype = el.getAttribute("type").ifEmpty { null } } }
            val chNodes = e.getElementsByTagNameNS("*", "chapters")
            val chaptersUrl = if (chNodes.length > 0) (chNodes.item(0) as Element).getAttribute("url").ifEmpty { null } else null
            out += ParsedArticle(guid, text(e, "title").ifEmpty { "(untitled)" }, link, text(e, "encoded", "content").ifEmpty { text(e, "description") }, text(e, "description"), parseDate(text(e, "pubDate", "date", "published", "updated")), text(e, "creator", "author", "name"), media, mtype, chaptersUrl)
        }
        return ParsedFeed(title.ifEmpty { "Feed" }, out, feedDesc)
    }
    private fun parseAtom(doc: org.w3c.dom.Document, feedUrl: String): ParsedFeed {
        val title = text(doc.documentElement, "title").ifEmpty { "Feed" }
        val feedDesc = childText(doc.documentElement, "subtitle")
        val entries = doc.getElementsByTagNameNS("*", "entry")
        val out = mutableListOf<ParsedArticle>()
        for (i in 0 until entries.length) { val e = entries.item(i) as Element
            val link = attrLink(e)
            val guid = text(e, "id").ifEmpty { link.ifEmpty { text(e, "title") + i } }
            var media: String? = null; var mtype: String? = null
            val links = e.getElementsByTagNameNS("*", "link")
            for (j in 0 until links.length) { val el = links.item(j) as Element; if (el.getAttribute("rel") == "enclosure") { media = el.getAttribute("href"); mtype = el.getAttribute("type") } }
            out += ParsedArticle(guid, text(e, "title").ifEmpty { "(untitled)" }, link, text(e, "content").ifEmpty { text(e, "summary") }, text(e, "summary"), parseDate(text(e, "published", "updated")), text(e, "name", "author"), media, mtype)
        }
        return ParsedFeed(title, out, feedDesc)
    }
    private fun parseJsonFeed(json: String, feedUrl: String): ParsedFeed {
        val title = Regex("\"title\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1) ?: "Feed"
        val items = Regex("\"items\"\\s*:\\s*\\[(.*)\\]\\s*}", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1) ?: return ParsedFeed(title, emptyList())
        val out = mutableListOf<ParsedArticle>()
        for (m in Regex("\\{([^}]*)\\}").findAll(items)) { val b = m.groupValues[1]
            fun g(k: String) = Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"").find(b)?.groupValues?.get(1) ?: ""
            val url = g("url").ifEmpty { g("external_url") }
            out += ParsedArticle(g("id").ifEmpty { url }, g("title").ifEmpty { "(untitled)" }, url, g("content_html").ifEmpty { g("content_text") }, g("summary"), parseDate(g("date_published")), "", null, null)
        }
        return ParsedFeed(title, out)
    }
}

// Nested OPML lives in OpmlTree.kt (issue #8; this file's FullText part is
// owned by another slice). Entry.category is the encoded folder path (see
// data/FolderTree.kt): "Uncategorized" at the root, "News / Canada" nested.
object Opml {
    data class Entry(val title: String, val xmlUrl: String, val category: String)
    fun parse(xml: String): List<Entry> = OpmlTree.flatten(OpmlTree.parseTree(xml))
    fun write(feeds: List<Pair<String, Pair<String, String>>>): String =
        OpmlTree.writeNested(feeds.map { Triple(it.first, it.second.first, it.second.second) })
}

object FeedDiscovery {
    fun normalizeInput(raw: String): String {
        val t = raw.trim()
        // YouTube / Reddit / Lemmy conveniences
        Regex("youtube\\.com/channel/(UC[\\w-]+)").find(t)?.let { return "https://www.youtube.com/feeds/videos.xml?channel_id=${it.groupValues[1]}" }
        Regex("youtube\\.com/@([\\w.-]+)").find(t)?.let { return "https://www.youtube.com/feeds/videos.xml?user=${it.groupValues[1]}" }
        if (t.contains("reddit.com/r/") && !t.endsWith(".rss")) return t.trimEnd('/') + "/.rss"
        Regex("^(https?://[^/]+)/c/([\\w.-]+)").find(t)?.let { return "${it.groupValues[1]}/feeds/c/${it.groupValues[2]}.xml?sort=Active" }
        Regex("^(https?://[^/]+)/u/([\\w.-]+)").find(t)?.let { if (!t.contains("/feeds/")) return "${it.groupValues[1]}/feeds/u/${it.groupValues[2]}.xml?sort=New" }
        // YouTube playlist page -> playlist feed.
        Regex("youtube\\.com/playlist\\?[^#]*list=([\\w-]+)").find(t)?.let { return "https://www.youtube.com/feeds/videos.xml?playlist_id=${it.groupValues[1]}" }
        // Bluesky profile -> profile RSS (bsky.app/profile/<handle>/rss).
        Regex("^(https?://bsky\\.app/profile/[\\w.-]+)/?$").find(t)?.let { return "${it.groupValues[1]}/rss" }
        // GitHub repository -> its releases feed.
        Regex("^(https?://github\\.com/[\\w.-]+/[\\w.-]+)/?$").find(t)?.let { return "${it.groupValues[1]}/releases.atom" }
        // Mastodon profile and tag pages serve RSS at the same address + .rss.
        // Any host: Mastodon-compatible servers (incl. PieFed/Fediverse mirrors) share the /@user and /tags/ shapes.
        Regex("^(https?://[^/]+/@[\\w.@-]+)/?$").find(t)?.let { if (!t.endsWith(".rss")) return "${it.groupValues[1]}.rss" }
        Regex("^(https?://[^/]+/tags/[\\w-]+)/?$").find(t)?.let { return "${it.groupValues[1]}.rss" }
        // Groups.io group pages subscribe through the group's native RSS.
        GroupsIo.groupFeedUrl(t)?.let { return it }
        if (!t.startsWith("http")) return "https://$t"
        return t
    }
    fun findFeedLinks(html: String, base: String): List<String> {
        val out = mutableListOf<String>()
        for (m in Regex("<link[^>]+>", RegexOption.IGNORE_CASE).findAll(html)) {
            val tag = m.value
            if (tag.contains("alternate", true) && (tag.contains("rss", true) || tag.contains("atom", true))) {
                Regex("href\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)?.let { href ->
                    out += if (href.startsWith("http")) href else java.net.URI(base).resolve(href).toString()
                }
            }
        }
        return out.distinct()
    }
}

// Podcasting 2.0 chapters JSON: {"chapters":[{"startTime":0,"title":"Intro"}, ...]}
object PodcastChapters {
    fun parse(json: String): List<Pair<Long, String>> {
        val starts = Regex("\"startTime\"\\s*:\\s*([0-9.]+)").findAll(json).map { (it.groupValues[1].toDouble() * 1000).toLong() }.toList()
        val titles = Regex("\"title\"\\s*:\\s*\"([^\"]*)\"").findAll(json).map { it.groupValues[1] }.toList()
        if (starts.isEmpty()) return emptyList()
        return starts.mapIndexed { i, ms -> ms to (titles.getOrNull(i) ?: "Chapter ${i + 1}") }.sortedBy { it.first }
    }
}

object FullText {
    fun hostOf(url: String): String = try { java.net.URI(url.trim()).host?.lowercase() ?: "" } catch (_: Exception) { "" }
    fun hostIs(host: String, vararg domains: String) = domains.any { host == it || host.endsWith(".$it") }
    private val registerKickers = setOf("security", "ai + ml", "ai and ml", "software", "systems", "networks", "storage", "devops", "personal tech", "science", "offbeat", "on-prem", "off-prem", "special features", "bootnotes", "emergent tech", "public sector", "legal", "cso", "spotlight")
    // CSS quizzes (How-To Geek div.vq): a block of radio inputs spanning 3+
    // question names is a quiz, not article text. Group by immediate parent;
    // a parent holding 3+ distinct names goes, unless it is (or wraps) the
    // article body itself. Fewer than 3 distinct names page-wide: a poll, keep.

    // Android Authority preferred-source promo (BlindRSS-Rust v0.1.138
    // c98d6cc is the reference; cross-edition tracking issue #60). The promo
    // is ordinary prose and a list item with generated classes and a link
    // split across several inline elements, so the exact wording is the
    // only stable signal. Matching is exact after whitespace normalization.
    fun isAndroidAuthorityPromo(text: String): Boolean {
        val t = text.replace('\u00A0', ' ').split(Regex("\\s+")).joinToString(" ").trim()
            .replace(" ?", "?")
        return t == "Don\u2019t want to miss the best from Android Authority?" ||
            t == "Don't want to miss the best from Android Authority?" ||
            t == "Set us as a preferred source in Google Search to support us and make sure you never miss our latest exclusive reports, expert analysis, and much more."
    }

    // Remove the promo heading/body elements from a parsed page. Only short
    // p/li/heading blocks whose whole text is the promo go, and never a
    // block holding media or a table (the promo container also wraps a real
    // chart image, which must survive).
    fun stripAndroidAuthorityPromo(doc: org.jsoup.nodes.Document) {
        val html = doc.html()
        if (!html.contains("want to miss the best from") || !html.contains("Set us as a")) return
        val doomed = doc.select("p, li, h1, h2, h3, h4, h5, h6").filter { el ->
            el.html().length <= 1600 &&
                el.select("img, iframe, video, audio, table").isEmpty() &&
                isAndroidAuthorityPromo(el.text())
        }
        doomed.forEach { it.remove() }
    }

    // Drop standalone accessibility skip-link labels (hiddenbrain.org's
    // "Skip to content" / "Skip to footer") from flattened page text.
    // Standalone lines only: the same words inside a sentence stay.
    fun stripSkipLinkLines(text: String): String =
        text.lines().filterNot {
            it.trim().equals("Skip to content", ignoreCase = true) ||
                it.trim().equals("Skip to footer", ignoreCase = true)
        }.joinToString("\n")

    // Drop promo lines from plain text (reader-proxy fallbacks); host-scoped.
    fun stripAndroidAuthorityPromoText(text: String, url: String): String {
        if (!hostIs(hostOf(url), "androidauthority.com")) return text
        return text.lines().filterNot { isAndroidAuthorityPromo(it.trimStart(' ', '\t', '*', '-', '\u2022')) }
            .joinToString("\n")
    }

    private val nprBreak = Regex("""</?(?:p|div|ul|ol|li|br|section|h[1-6])\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val nprInline = Regex("<[^>]+>")
    private val nprSpace = Regex("""[\s\p{Z}]+""")
    private val nprAdsWizz = "See pcm.adswizz.com for information about our collection and use of personal data for sponsorship and to manage your podcast sponsorship preferences."
    private val nprGroups = mapOf(
        "Follow:" to listOf("Instagram", "TikTok", "YouTube", "Facebook"),
        "Merch:" to listOf("NPR Shop"),
        nprAdsWizz to listOf("NPR Privacy Policy"),
    )
    private val nprPromo = Regex(
        """Find more of our programs online\. Listen to 1A sponsor-free by signing up for 1A\+ at\s*plus\.npr\.org/the1a\.""" +
        """|Our weekly (?:longform Planet Money newsletter|Indicator round-up newsletter)""" +
        """|Support public media (?:with NPR\+|by subscribing to NPR\+) and enjoy perks for over \d+ podcasts like this one\. This show['’]s perks include (?:bonus episodes and )?sponsor-free listening\. Learn more at\s*plus\.npr\.org\.""" +
        """|Interested in more .+\? Email us your question at\s*\S+@npr\.org\.""" +
        """|Listen to .+ on Spotify and Apple Podcasts\.""" +
        """|Connect with The Indicator from Planet Money""" +
        """|The Indicator newsletter\s*[-—–]\s*a weekly roundup of news, ideas and staff picks""" +
        """|Instagram, TikTok and YouTube""" +
        """|Find the Planet Money book""" +
        """|Find the Planet Money game, Sell Me A Sasquatch, and other merch at the NPR Shop!"""
    )

    // This American Life's podcast feed wraps every episode's show notes in
    // two pieces of furniture: a subscription pitch as the second paragraph
    // ("Become a This American Life Partner to listen ad-free and receive
    // regular bonus episodes." plus a seasonal tail - a holiday-gift sentence
    // in December) and a sign-off line ("Transcripts are available at
    // thisamericanlife.org / This American Life privacy policy. / Learn more
    // about sponsor message choices."). Match the stable openings and drop
    // the whole block each time; the wording after the opening changes.
    private val talPromo = Regex(
        """Become a This American Life Partner to listen ad-free.*""" +
        """|Transcripts are available at thisamericanlife\.org.*""",
        RegexOption.DOT_MATCHES_ALL
    )

    fun stripNprBoilerplate(html: String, url: String): String {
        val host = hostOf(url)
        if (hostIs(host, "thisamericanlife.org")) return stripTalBoilerplate(html)
        if (!hostIs(host, "npr.org")) return html
        val body = if ("credit-caption" in html) {
            org.jsoup.Jsoup.parse(html).apply { outputSettings().prettyPrint(false); select(".credit-caption").remove() }.outerHtml()
        } else html
        if (listOf("Find more of our programs", "pcm.adswizz.com", "Our weekly",
                "Support public media", "Interested in more", "Spotify and Apple Podcasts",
                "Connect with The Indicator", "Indicator newsletter", "Follow:", "Merch:").none { it in body }) return body
        val breaks = if (nprBreak.containsMatchIn(body)) nprBreak else Regex("""\r?\n""")
        var start = 0
        val chunks = (breaks.findAll(body).map { it.range.first to it.range.last + 1 } +
            sequenceOf(body.length to body.length)).mapNotNull { (end, next) ->
            val range = start until end
            start = next
            val label = org.jsoup.parser.Parser.unescapeEntities(nprInline.replace(body.substring(range), ""), false)
                .replace(nprSpace, " ").trim(' ', '-', '•', '–', '—')
            if (label.isEmpty()) null else range to label
        }.toList()
        val labels = chunks.map { it.second }
        val drop = mutableSetOf<Int>()
        for ((index, label) in labels.withIndex()) {
            val group = nprGroups[label]
            if (group != null && labels.drop(index + 1).take(group.size) == group) {
                drop.addAll(index..index + group.size)
            } else if (label == nprAdsWizz || nprPromo.matches(label)) {
                drop.add(index)
            }
        }
        if (drop.isEmpty()) return body
        val cleaned = StringBuilder(body)
        for (index in drop.sortedDescending()) {
            val range = chunks[index].first
            cleaned.delete(range.first, range.last + 1)
        }
        return cleaned.toString().replace(Regex("""<li\b[^>]*>\s*</li>""", RegexOption.IGNORE_CASE), "")
    }

    private fun stripTalBoilerplate(html: String): String {
        if (listOf("This American Life Partner", "Transcripts are available at").none { it in html }) return html
        val breaks = if (nprBreak.containsMatchIn(html)) nprBreak else Regex("""\r?\n""")
        var start = 0
        val chunks = (breaks.findAll(html).map { it.range.first to it.range.last + 1 } +
            sequenceOf(html.length to html.length)).mapNotNull { (end, next) ->
            val range = start until end
            start = next
            val label = org.jsoup.parser.Parser.unescapeEntities(nprInline.replace(html.substring(range), ""), false)
                .replace(nprSpace, " ").trim(' ', '-', '\u2022', '\u2013', '\u2014')
            if (label.isEmpty()) null else range to label
        }.toList()
        val drop = chunks.indices.filter { talPromo.matches(chunks[it].second) }.toSet()
        if (drop.isEmpty()) return html
        val cleaned = StringBuilder(html)
        for (index in drop.sortedDescending()) {
            val range = chunks[index].first
            cleaned.delete(range.first, range.last + 1)
        }
        return cleaned.toString().replace(Regex("""<li\b[^>]*>\s*</li>""", RegexOption.IGNORE_CASE), "")
    }

    private fun stripQuizzes(doc: org.jsoup.nodes.Document) {
        val radios = doc.select("input").filter { it.attr("type").equals("radio", true) && it.attr("name").isNotBlank() }
        if (radios.map { it.attr("name") }.distinct().size < 3) return
        for ((parent, group) in radios.groupBy { it.parent() }) {
            if (parent == null || group.map { it.attr("name") }.distinct().size < 3) continue
            if (parent.tagName().lowercase() in setOf("html", "body", "main", "article", "form")) continue
            if (parent.select("article, main").isNotEmpty()) continue
            parent.remove()
        }
    }
    private val boilerRe = Regex("outdated browser|swipe or click|sign up|subscribe to|all rights reserved|cookie", RegexOption.IGNORE_CASE)
    // li/menu/figure/figcaption: a whole ul/ol/menu/figure is taken before
    // the walk can descend into it, so an li reached here is always an
    // orphan (parent is not ul/ol/menu) and a figcaption reached here is
    // outside any figure candidate. Both used to lose their text.
    private val structuralTags = setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "ul", "ol", "menu", "li", "table", "blockquote", "pre", "dl", "figure", "figcaption")
    private data class Cand(val el: org.jsoup.nodes.Element, val tag: String, val text: String, val noise: Boolean)
    // Top-level structural candidates in document order: a structural element
    // is taken whole (never descended into, so a nested list, table or quote
    // stays one candidate); containers are descended. Noise is decided here
    // (short p, boilerplate p/heading) but applied only after the site strips
    // have seen every candidate, exactly as the old text path did.
    private fun structuralCandidates(root: org.jsoup.nodes.Element): List<Cand> {
        val out = mutableListOf<Cand>()
        fun walk(el: org.jsoup.nodes.Element, depth: Int) {
            if (depth > 100) return
            for (ch in el.children()) {
                val t = ch.normalName()
                when {
                    t in StructuredArticle.skipTags -> {}
                    t in structuralTags -> {
                        val txt = ch.text().trim()
                        if (txt.isNotEmpty()) {
                            val noise = when {
                                t == "p" -> txt.length < 25 || boilerRe.containsMatchIn(txt)
                                t == "li" -> txt.length < 20 || boilerRe.containsMatchIn(txt)
                                t == "ul" || t == "ol" || t == "menu" -> {
                                    // Navigation-shaped list: every direct
                                    // item short or boilerplate (the old
                                    // per-li noise rule dropped these items).
                                    val items = ch.children().filter { it.normalName() == "li" }.map { it.text().trim() }
                                    items.isNotEmpty() && items.all { it.length < 20 || boilerRe.containsMatchIn(it) }
                                }
                                t.startsWith("h") -> boilerRe.containsMatchIn(txt)
                                else -> false
                            }
                            out += Cand(ch, t, txt, noise)
                        }
                    }
                    else -> walk(ch, depth + 1)
                }
            }
        }
        walk(root, 0)
        return out
    }
    // One strip-decision unit: a whole candidate, or one direct li/row
    // child of a list/table candidate. Site strips used to run per block
    // (per li), so a marker inside a ul dropped/truncated at that li; run
    // on whole-candidate text a "^"-anchored truncate never matches and a
    // drop phrase inside one li loses the whole list. Units restore the
    // old granularity: stripIndices over unit texts drops only the
    // matching child and truncates at the matching child (and after it).
    private data class StripUnit(val candIdx: Int, val el: org.jsoup.nodes.Element, val text: String, val child: Boolean)
    private fun candUnits(cands: List<Cand>): List<StripUnit> = cands.flatMapIndexed { idx, c ->
        val kids = when (c.tag) {
            "ul", "ol", "menu" -> c.el.children().filter { it.normalName() == "li" }
            "table" -> c.el.select("tr")
            else -> emptyList()
        }
        if (kids.isEmpty()) listOf(StripUnit(idx, c.el, c.text, false))
        else kids.map { StripUnit(idx, it, it.text().trim(), true) }
    }
    // Candidate indices surviving the site strips, decided per unit.
    private fun keptCandIdx(cands: List<Cand>, host: String): Set<Int> {
        val units = candUnits(cands)
        val kept = stripIndices(units.map { it.text }, host).toSet()
        return units.filterIndexed { i, u -> i in kept }.map { it.candIdx }.toSet()
    }
    // Sanitized structural HTML for the candidates the site strips keep.
    // Stripped-out child units are removed from their candidate element
    // before sanitize, so a kept list/table loses only the marked item.
    // Consecutive duplicates are suppressed (the old block path did this;
    // mobile/desktop clones in one container must not read twice).
    private fun emitStructured(cands: List<Cand>, host: String, url: String, dropNoise: Boolean): String {
        val units = candUnits(cands)
        val keptUnits = stripIndices(units.map { it.text }, host).toSet()
        units.filterIndexed { i, u -> i !in keptUnits && u.child }.forEach { it.el.remove() }
        val keptCands = units.filterIndexed { i, u -> i in keptUnits }.map { it.candIdx }.toSet()
        val sb = StringBuilder()
        var prevText: String? = null
        for ((i, c) in cands.withIndex()) {
            if (i !in keptCands || (dropNoise && c.noise) || c.text == prevText) continue
            sb.append(StructuredArticle.sanitize(c.el, url))
            prevText = c.text
        }
        return sb.toString()
    }
    // The Register: the real story is the <article> with the most paragraph
    // text; emit its structural candidates, dropping a section-name kicker.
    private fun registerExtract(doc: org.jsoup.nodes.Document, url: String, host: String): String? {
        val article = doc.select("article").maxByOrNull { a -> a.select("p").sumOf { it.text().trim().length } } ?: return null
        val cands = structuralCandidates(article).toMutableList()
        val firstP = cands.indexOfFirst { it.tag == "p" }
        if (firstP >= 0 && cands[firstP].text.lowercase() in registerKickers) cands.removeAt(firstP)
        return if (cands.sumOf { it.text.length } >= 300) emitStructured(cands, host, url, dropNoise = false) else null
    }
    // Site text strips on the extracted blocks (desktop site rules). A drop
    // regex removes any block it matches; a truncate regex removes its block
    // and every block after it. Never empties the article: if stripping would
    // leave nothing, the unstripped blocks win.
    private fun stripBlocks(blocks: List<Pair<String, String>>, host: String): List<Pair<String, String>> =
        stripIndices(blocks.map { it.second }, host).map { blocks[it] }
    // Index-preserving form of the site strips below: returns the positions
    // that survive, so duplicate texts at different positions are kept or
    // dropped by position (the old toSet() on texts lost that). Never empties
    // a non-empty list.
    private fun stripIndices(texts: List<String>, host: String): List<Int> {
        if (host.isEmpty()) return texts.indices.toList()
        val drops = mutableListOf<Regex>(); val truncs = mutableListOf<Regex>()
        fun drop(p: String, dotAll: Boolean = false) { drops += if (dotAll) Regex(p, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)) else Regex(p, RegexOption.IGNORE_CASE) }
        fun trunc(p: String) { truncs += Regex(p, RegexOption.IGNORE_CASE) }
        when {
            hostIs(host, "9to5mac.com") -> {
                drop("FTC:\\s*We\\s+use\\s+income\\s+earning\\s+auto\\s+affiliate\\s+links\\..*?More\\.")
                drop("You(?:’|')re\\s+reading\\s+9to5Mac\\s*(?:—|-).*?(?:loop\\.|channel)", dotAll = true)
                drop("Check\\s+out\\s+our\\s+exclusive\\s+stories,.*?(?:channel|loop\\.)", dotAll = true)
                trunc("^Worth\\s+checking\\s+out\\s+on\\s+Amazon\\b")
                trunc("^Follow\\s+[A-Z][^:\\n]{0,60}:\\s*(?:Threads|Bluesky|Instagram|Mastodon)\\b")
            }
            hostIs(host, "9to5google.com") -> trunc("^Join\\s+9to5Google\\s+Pro\\s+to\\s+get\\s+more\\b")
            hostIs(host, "9to5toys.com") -> trunc("^You(?:’|')re\\s+reading\\s+9to5Toys\\s*(?:—|-)")
            hostIs(host, "thepostmillennial.com") -> trunc("^Join\\s+and\\s+support\\s+independent\\s+free\\s+thinkers!")
            hostIs(host, "news.sky.com") -> {
                // Inline related-stories widget flattened to one line; a prose
                // sentence mentioning the label mid-sentence does not match ^.
                val inline = Regex("^\\s*more\\s+from\\s+sky\\s+news(?:\\s+entertainment)?\\s*[:–—-]\\s*\\S", RegexOption.IGNORE_CASE)
                val kept = texts.indices.filterNot { inline.containsMatchIn(texts[it]) }
                var out = if (kept.isNotEmpty()) kept else texts.indices.toList()
                val footer = Regex("^\\s*more\\s+from\\s+sky\\s+news(?:\\s+entertainment)?\\s*[:–—-]?\\s*$", RegexOption.IGNORE_CASE)
                val at = out.indexOfFirst { footer.matches(texts[it]) }
                if (at > 0) out = out.subList(0, at)
                return if (out.isEmpty()) texts.indices.toList() else out
            }
            else -> return texts.indices.toList()
        }
        var out = texts.indices.filterNot { i -> drops.any { it.containsMatchIn(texts[i]) } }
        val at = out.indexOfFirst { i -> truncs.any { it.containsMatchIn(texts[i]) } }
        if (at >= 0) out = out.subList(0, at)
        return if (out.isEmpty()) texts.indices.toList() else out
    }
    // Readability-style extraction: score containers by real paragraph text,
    // penalize link-heavy boilerplate, then emit headings/paragraphs in order.
    fun extract(html: String): String = extract(html, "")
    fun extract(html: String, url: String): String {
        val host = hostOf(url)
        val doc = org.jsoup.Jsoup.parse(stripNprBoilerplate(html, url))
        stripQuizzes(doc)
        stripAndroidAuthorityPromo(doc)
        if (hostIs(host, "rebelnews.com")) doc.select("section.posts-profile").remove()
        if (hostIs(host, "thepostmillennial.com")) doc.select("section.contributions-container").remove()
        doc.select("script, style, nav, header, footer, aside, form, iframe, noscript, button, select, textarea").remove()
        doc.select(".skip-link, a.skiplink").remove()
        if (hostIs(host, "theregister.com", "theregister.co.uk")) registerExtract(doc, url, host)?.let { return it }
        val candidates = doc.select("article, main, div, section")
        val scores = mutableMapOf<org.jsoup.nodes.Element, Double>()
        for (c in candidates) {
            val paras = c.select("p")
            if (paras.isEmpty()) continue
            var score = 0.0; var textLen = 0
            for (p in paras) { val t = p.text().trim(); if (t.length >= 40) { score += t.length + t.count { it == ',' } * 10.0; textLen += t.length } }
            if (textLen == 0) continue
            val linkText = c.select("a").sumOf { it.text().length }
            val density = linkText.toDouble() / maxOf(1, c.text().length)
            score *= (1.0 - density)
            val cls = (c.className() + " " + c.id()).lowercase()
            if (Regex("article|entry|post|story|content|main|text").containsMatchIn(cls)) score *= 1.5
            if (Regex("nav|menu|sidebar|footer|header|promo|related|comment|share|social|advert|cookie|popup").containsMatchIn(cls)) score *= 0.25
            scores[c] = score
        }
        var best: org.jsoup.nodes.Element? = null; var bestScore = -1.0
        for ((c, s) in scores) if (s > bestScore) { bestScore = s; best = c }
        // Prefer the tightest inner container that holds most of the winning text.
        if (best != null) {
            val inner = scores.entries.filter { (c, s) -> c != best && s >= bestScore * 0.5 && c.parents().contains(best) }
                .minByOrNull { it.key.text().length }
            if (inner != null) best = inner.key
        }
        val root: org.jsoup.nodes.Element = best ?: doc.body()
        // Structural candidates (headings, paragraphs, whole lists, tables,
        // quotes) are sanitized to structural HTML so the structured reader
        // keeps the shape. Short and boilerplate lines are still collected
        // first and only dropped after the site strips have seen them: a
        // site's promo or related-stories marker ("More from Sky News") must
        // reach stripIndices to truncate there. emitStructured applies the
        // strips (by index, so duplicates survive by position) then noise.
        val cands = structuralCandidates(root)
        val keptN = keptCandIdx(cands, host)
        val keptText = cands.filterIndexed { i, c -> i in keptN && !c.noise }.sumOf { it.text.length }
        // If the winning container still hid the text, fall back to every decent paragraph.
        if (keptText < 200) {
            val fallback = doc.select("p").mapNotNull { p ->
                val t = p.text().trim(); if (t.length >= 80) Cand(p, "p", t, false) else null }
            return emitStructured(fallback, host, url, dropNoise = false)
        }
        return emitStructured(cands, host, url, dropNoise = true)
    }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    // kind: "p" paragraph, "li" list item, "quote" blockquote.
    data class Block(val heading: Boolean, val text: String, val kind: String = "p")

    // Reader presentation (desktop/iOS reader toggles, all off by default):
    // list bullets, quote markers, link targets spoken after link text, and
    // image alt text as its own line. With every toggle off this is blocks().
    data class Presentation(val bullets: Boolean = false, val quotes: Boolean = false, val linkTargets: Boolean = false, val imageAlt: Boolean = false) {
        val any get() = bullets || quotes || linkTargets || imageAlt
    }
    fun blocksStyled(html: String, p: Presentation): List<Block> {
        if (!p.any) return blocks(html)
        val out = mutableListOf<Block>()
        try {
            val sel = "h1, h2, h3, h4, h5, h6, p, li, blockquote"
            val body = org.jsoup.Jsoup.parseBodyFragment(html).body()
            for (el in body.select(sel)) {
                if (el.select(sel).size > 1) continue
                val kind = when (el.tagName()) { "li" -> "li"; "blockquote" -> "quote"; else -> "p" }
                var t = styledText(el, p)
                if (isAndroidAuthorityPromo(t)) continue
                if (p.imageAlt) for (img in el.select("img")) { val alt = img.attr("alt").trim(); if (alt.length >= 2) out += Block(false, "Image: $alt") }
                if (t.length < 2) continue
                if (kind == "li" && p.bullets) t = "• $t"
                if (kind == "quote" && p.quotes) t = "Quote: $t"
                if (out.lastOrNull()?.text == t) continue
                out += Block(el.tagName().startsWith("h"), t, kind)
            }
            if (out.sumOf { it.text.length } < body.text().length / 2) return blocks(html).map { b ->
                if (b.kind == "li" && p.bullets) b.copy(text = "• ${b.text}") else if (b.kind == "quote" && p.quotes) b.copy(text = "Quote: ${b.text}") else b }
        } catch (_: Exception) { return blocks(html) }
        return out
    }
    // Element text with link targets appended after each link's own text.
    private fun styledText(el: org.jsoup.nodes.Element, p: Presentation): String {
        if (!p.linkTargets) return el.text().trim()
        val sb = StringBuilder()
        fun walk(n: org.jsoup.nodes.Node) {
            when (n) {
                is org.jsoup.nodes.TextNode -> sb.append(n.text())
                is org.jsoup.nodes.Element -> {
                    if (n.tagName() == "img") return
                    n.childNodes().forEach { walk(it) }
                    if (n.tagName() == "a") { val href = n.attr("href").trim(); if (href.startsWith("http")) sb.append(" ($href)") }
                }
            }
        }
        el.childNodes().forEach { walk(it) }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }
    // Split article HTML into readable blocks so each paragraph is its own
    // TalkBack stop in the reader. Never wrap body text in a contentDescription.
    fun blocks(html: String): List<Block> {
        val out = mutableListOf<Block>()
        try {
            val sel = "h1, h2, h3, h4, h5, h6, p, li, blockquote"
            val body = org.jsoup.Jsoup.parseBodyFragment(html).body()
            for (el in body.select(sel)) {
                // select() includes el itself: >1 means a nested block (li > p) will be read on its own.
                if (el.select(sel).size > 1) continue
                val t = el.text().trim(); if (t.length < 2) continue
                if (out.lastOrNull()?.text == t) continue
                out += Block(el.tagName().startsWith("h"), t, when (el.tagName()) { "li" -> "li"; "blockquote" -> "quote"; else -> "p" })
            }
            // Text sitting outside block tags (div/br layouts) would be lost: fall back to plain splitting.
            if (out.sumOf { it.text.length } < body.text().length / 2) out.clear()
        } catch (_: Exception) { out.clear() }
        if (out.isEmpty()) {
            // Split on blank lines, <br> and block ends before stripping: strip() collapses newlines.
            for (para in html.split(Regex("\\r?\\n\\s*\\r?\\n|(?i)<br\\s*/?>|(?i)</(div|p|li|h[1-6]|blockquote|tr|section|article)>"))) {
                val p = try { org.jsoup.Jsoup.parseBodyFragment(para).text().trim() } catch (_: Exception) { strip(para) }; if (p.length < 2) continue
                if (p.length <= 900) out += Block(false, p) else {
                    var rest = p
                    while (rest.length > 900) { val cut = rest.lastIndexOf(". ", 900).takeIf { it > 300 } ?: 900; out += Block(false, rest.substring(0, cut + 1).trim()); rest = rest.substring(cut + 1).trim() }
                    if (rest.isNotEmpty()) out += Block(false, rest)
                }
            }
        }
        return out.filterNot { isAndroidAuthorityPromo(it.text) }
    }
    fun plainLength(html: String) = toPlain(html).length
    fun strip(s: String) = try { org.jsoup.Jsoup.clean(s, "", org.jsoup.safety.Safelist.none()) } catch (_: Exception) { s.replace(Regex("<[^>]+>"), " ") }
        .replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()
    fun toPlain(html: String) = strip(html)
}
