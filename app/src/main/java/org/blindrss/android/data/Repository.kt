package org.blindrss.android.data
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.blindrss.android.feed.*
import org.blindrss.android.providers.*
import org.blindrss.android.settings.ProviderType
import org.blindrss.android.settings.SettingsStore

class Repository(val ctx: Context) {
    // One database and one HTTP cache per process: the background worker builds its own Repository, and two Room
    // instances do not see each other's writes (lists would not update), two caches on one folder corrupt it.
    val db: AppDatabase = shared(ctx).first
    val feeds = db.feedDao(); val articles = db.articleDao(); val misc = db.miscDao()
    val settings = SettingsStore(ctx)
    private val http: OkHttpClient = shared(ctx).second

    suspend fun fetchText(url: String): String = fetchFeed(url, ifChanged = false)!!
    // web.archive.org (CDX index and snapshots): never any stored cookie.
    private suspend fun fetchArchive(url: String): String = fetchFeed(url, ifChanged = false, archive = true)!!
    // The identity every feed/page fetch presents (Settings > Fetching): a
    // browser user-agent preset plus optional clearance cookies for sites
    // behind bot protection. Provider API clients use their own auth.
    private suspend fun identity(): Pair<String, String> =
        org.blindrss.android.settings.FetchIdentity.userAgent(settings.feedUaPreset.first()) to settings.siteCookies()
    private fun Request.Builder.identity(url: String, ua: String, cookies: String, archive: Boolean = false): Request.Builder {
        for ((k, v) in org.blindrss.android.settings.FetchIdentity.requestHeaders(url, ua, cookies, archive)) header(k, v); return this
    }
    // Revalidates against the HTTP cache (ETag / Last-Modified). ifChanged: null when the server answered 304.
    private suspend fun fetchFeed(url: String, ifChanged: Boolean = true, archive: Boolean = false): String? = withContext(Dispatchers.IO) {
        val (ua, cookies) = identity()
        http.newCall(Request.Builder().url(url).identity(url, ua, cookies, archive).cacheControl(CacheControl.Builder().noCache().build()).build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpStatusException(r.code, "HTTP ${r.code} for $url")
            if (ifChanged && r.networkResponse?.code == 304) null else r.body?.let { b -> decode(b.bytes(), b.contentType()?.charset()) } ?: "" }
    }
    suspend fun resolveFeedUrl(input: String): String {
        val normalized = FeedDiscovery.normalizeInput(input)
        // Listing feeds (SoundCloud/Mixcloud pages, Google Groups, YouTube
        // search pages) keep their page address: it is enumerated, not parsed.
        if (MediaSites.listingKind(normalized) != null) return normalized
        val body = try { fetchText(normalized) } catch (_: Exception) { return normalized }
        if (looksLikeFeed(body)) return normalized
        val links = FeedDiscovery.findFeedLinks(body, normalized)
        return links.firstOrNull() ?: normalized
    }
    // Enumerate a listing feed into a ParsedFeed. SoundCloud uses its public
    // API (yt-dlp flat listing as fallback); Mixcloud its public API; Google
    // Groups and YouTube listings are enumerated from the page / by yt-dlp,
    // the same mechanisms as the desktop.
    private suspend fun fetchListingFeed(url: String): ParsedFeed {
        val kind = MediaSites.listingKind(url) ?: throw java.io.IOException("Not a listing feed: $url")
        val (title, items) = when (kind) {
            ListingKind.SOUNDCLOUD -> try { SoundCloudApi.fetchListing(url) }
                catch (e: Exception) { ytdlpListing(url) ?: throw e }
            ListingKind.MIXCLOUD -> MixcloudApi.fetchListing(url)
            ListingKind.GOOGLE_GROUPS -> { val html = fetchText(url + if ("?" in url) "&hl=en" else "?hl=en")
                if (GoogleGroups.permissionDenied(html)) throw java.io.IOException("This Google Group requires sign-in; only public groups can be read.")
                GoogleGroups.parseGroupItems(html) }
            ListingKind.YOUTUBE -> ytdlpListing(url) ?: throw java.io.IOException("Video listing feeds need yt-dlp support (ARM64 device, Android 10 or newer).")
        }
        if (items.isEmpty()) throw java.io.IOException("No items found at $url")
        val now = System.currentTimeMillis()
        return ParsedFeed(title.ifEmpty { url }, items.map { ParsedArticle(it.url, it.title, it.url, "", "", if (it.dateMs > 0) it.dateMs else now, it.author, null, null) })
    }
    private suspend fun ytdlpListing(url: String): Pair<String, List<ListingItem>>? {
        if (!org.blindrss.android.playback.Ytdl.supported()) return null
        val json = withContext(Dispatchers.IO) { org.blindrss.android.playback.Ytdl.flatJsonBlocking(ctx, url, 80) }
        val items = VideoSearch.entriesToListingItems(json)
        return if (items.isEmpty()) null else VideoSearch.flatTitle(json).ifEmpty { url } to items
    }
    // With a provider signed in, the feed is subscribed on the server; Fever (no subscribe API) stays local.
    suspend fun addFeed(urlInput: String, categoryInput: String = "Uncategorized", syncAfter: Boolean = true, localOnly: Boolean = false): FeedEntity = withContext(Dispatchers.IO) {
        val category = categoryInput.trim().ifEmpty { "Uncategorized" }
        val url = resolveFeedUrl(urlInput)
        feeds.byUrl(url)?.let { existing ->
            if (syncAfter && category != "Uncategorized" && !existing.category.equals(category, ignoreCase = true)) {
                updateFeed(existing, existing.title, category, existing.url)
                return@withContext feeds.byId(existing.id) ?: throw java.io.IOException("This feed no longer exists")
            }
            return@withContext existing
        }
        val listing = MediaSites.listingKind(url) != null
        if (!listing && !localOnly) buildProvider()?.let { p ->
            val remote = if (p is MinifluxProvider) p.createOrFindFeed(url, category, moveExisting = syncAfter) else p.addFeed(url, category)
            remote?.let { rf ->
            if (syncAfter) syncWith(p) else feeds.insert(FeedEntity(url = rf.url.ifEmpty { url }, title = rf.title.ifEmpty { url }, category = rf.category, remoteId = rf.remoteId))
            (feeds.byRemoteId(rf.remoteId) ?: feeds.byUrl(url))?.let { return@withContext it } } }
        val parsed = if (listing) fetchListingFeed(url) else FeedParser.parse(fetchText(url), url)
        val id = feeds.insert(FeedEntity(url = url, title = parsed.title, category = category, description = parsed.description, siteTitle = parsed.title))
        val feed = feeds.byId(id)!!
        saveArticles(feed, parsed.articles); feed
    }
    suspend fun refreshFeed(feed: FeedEntity): Int = withContext(Dispatchers.IO) {
        // The YouTube recommendations feed is refreshed from the signed-in
        // account, never by fetching its reserved address.
        if (YouTubeAccountSync.isRecFeed(feed.url)) return@withContext refreshRecFeed()
        try { val parsed = if (MediaSites.listingKind(feed.url) != null) fetchListingFeed(feed.url) else {
                val xml = fetchFeed(feed.url) ?: run { feeds.markSuccess(feed.id, System.currentTimeMillis(), ""); return@withContext 0 }
                val p = try { FeedParser.parse(xml, feed.url) } catch (_: Exception) { null }
                // Feed lineage for archive recovery: addresses this document names as its own.
                if (p != null) try { ArchiveRecovery.lineageUrls(xml, feed.url).takeIf { it.isNotEmpty() }?.let { rememberLineage(feed, it) } } catch (_: Exception) { }
                // Not a feed after all: a listing page yt-dlp can enumerate
                // (Vimeo/Dailymotion channel pages and the like).
                if (p != null && (p.articles.isNotEmpty() || looksLikeFeed(xml))) p
                else ytdlpListing(feed.url)?.let { (t, items) -> ParsedFeed(t, items.map { ParsedArticle(it.url, it.title, it.url, "", "", if (it.dateMs > 0) it.dateMs else System.currentTimeMillis(), it.author, null, null) }) } ?: (p ?: FeedParser.parse(xml, feed.url))
            }
            val n = saveArticles(feed, parsed.articles)
            feeds.markSuccess(feed.id, System.currentTimeMillis(), parsed.title)
            feeds.updateMeta(feed.id, parsed.title, parsed.description); n
        } catch (e: Exception) { feeds.markFailure(feed.id, e.message, System.currentTimeMillis()); throw e }
    }
    // Feed properties. Provider feeds are renamed and moved on the server first, so the next sync keeps the change;
    // their address belongs to the server. A local feed's new address must answer with a feed before anything is saved.
    suspend fun updateFeed(f: FeedEntity, titleInput: String, categoryInput: String, urlInput: String) = withContext(Dispatchers.IO) {
        val title = titleInput.trim(); val category = categoryInput.trim().ifEmpty { "Uncategorized" }
        if (title.isEmpty()) throw java.io.IOException("Title is required")
        val cur = feeds.byId(f.id) ?: throw java.io.IOException("This feed no longer exists")
        // The account feed's address is managed by the YouTube sign-in;
        // only its title and category can be edited here.
        if (YouTubeAccountSync.isRecFeed(cur.url)) {
            if (urlInput.trim() != cur.url) throw java.io.IOException("The YouTube recommendations feed address cannot be changed")
            feeds.update(cur.copy(title = title, category = category)); return@withContext
        }
        cur.remoteId?.let { remote ->
            if (title != cur.title || category != cur.category) (buildProvider() ?: throw java.io.IOException("No provider signed in")).updateFeed(remote, cur.title, title, cur.category, category)
            feeds.update(cur.copy(title = title, category = category)); return@withContext
        }
        val typed = urlInput.trim(); if (typed.isEmpty()) throw java.io.IOException("Feed address is required")
        if (typed == cur.url) { feeds.update(cur.copy(title = title, category = category)); return@withContext }
        val url = resolveFeedUrl(typed)
        feeds.byUrl(url)?.takeIf { it.id != cur.id }?.let { throw java.io.IOException("Already subscribed at that address: ${it.title}") }
        val parsed = if (MediaSites.listingKind(url) != null) fetchListingFeed(url) else {
            val body = fetchText(url); if (!looksLikeFeed(body)) throw java.io.IOException("No feed found at $url"); FeedParser.parse(body, url) }
        db.withTransaction { adoptArticles(cur.id, url, parsed.articles)
            feeds.update(cur.copy(url = url, title = title, category = category, lastError = null, lastSuccessAt = System.currentTimeMillis(), consecutiveFailures = 0)) }
        saveArticles(feeds.byId(cur.id)!!, parsed.articles)
    }
    // Article ids hash the feed address, so a moved feed would come back as all new. Articles (and deleted ones) that
    // the new address still lists keep their read, favorite, download, resume and chapter state under the new ids.
    // ponytail: the saved Up next queue keeps old ids; a moved episode drops out of it at the next launch.
    private suspend fun adoptArticles(feedId: Long, newUrl: String, parsed: List<ParsedArticle>) {
        val incoming = parsed.map { Keyed(FeedParser.stableId(newUrl, it.guid), it.url, it.mediaUrl) }
        for ((from, to) in rekeyPlan(articles.byFeed(feedId).map { Keyed(it.id, it.url, it.mediaUrl) }, incoming)) {
            articles.rekey(from, to); misc.rekeyDownload(from, to); misc.rekeyPlayback(from, to); misc.rekeyChapters(from, to) }
        for ((from, to) in rekeyPlan(misc.deletedByFeed(feedId).map { Keyed(it.id, it.url, it.mediaUrl) }, incoming)) misc.rekeyDeleted(from, to)
    }
    data class RefreshResult(val newArticles: Int, val toNotify: Int, val failedFeeds: Int, val localFeeds: Int, val providerError: String?, val nothingWorked: Boolean)
    // One refresh for the Refresh button and the background worker: local feeds 8 at a time, then the provider.
    // Provider-owned feeds (remoteId set) come only from the provider, never fetched directly, so nothing doubles.
    // manual: also asks the provider's server to fetch its feeds first (Miniflux), so new items appear on the next sync.
    suspend fun refreshAll(manual: Boolean = false): RefreshResult = withContext(Dispatchers.IO) {
        val local = feeds.all().filter { it.remoteId == null && !YouTubeAccountSync.isRecFeed(it.url) }; val gate = Semaphore(8)
        val counts = coroutineScope { local.map { f -> async { gate.withPermit { try { refreshFeed(f) to f.muted } catch (_: Exception) { null } } } }.awaitAll() }
        var total = counts.sumOf { it?.first ?: 0 }; var notify = counts.sumOf { if (it == null || it.second) 0 else it.first }
        val p0 = buildProvider()
        if (manual) try { p0?.refreshServer() } catch (_: Exception) {}
        val err = p0?.let { p -> try { val (_, n, quiet) = syncWith(p); total += n; notify += n - quiet; null } catch (e: Exception) { e.message ?: e.javaClass.simpleName } }
        // Optional periodic YouTube account refresh (opt-in setting):
        // recommendations, plus subscription import when that is enabled.
        // Failures are recorded for the account screen and never fail the
        // whole refresh; an expired sign-in is flagged once for the worker.
        if (settings.ytPeriodicSync.first() && settings.youtubeRefreshToken().isNotBlank()) {
            try { val r = syncYouTubeAccount(settings.ytImportEnabled.first()); total += r.recommendationsNew }
            catch (e: Exception) { recordYtFailure(e) } }
        automaticArchiveRecovery()
        trimFeeds()
        saveOfflineText()
        val failed = counts.count { it == null }
        RefreshResult(total, notify, failed, local.size, err, failed == local.size && (p0 == null || err != null) && (local.isNotEmpty() || p0 != null))
    }
    // Settings > Sync > Keep per feed: drop the oldest beyond the limit, favorites always kept.
    // Retention by age (Settings > Sync) drops non-favorites older than the cutoff.
    private suspend fun trimFeeds() { val keep = settings.maxPerFeed.first(); if (keep > 0) for (f in feeds.all()) if (!YouTubeAccountSync.isRecFeed(f.url)) articles.trimFeed(f.id, keep)
        val days = settings.retentionDays.first(); if (days > 0) articles.deleteOlderThan(System.currentTimeMillis() - days * 86_400_000L) }
    private suspend fun saveArticles(feed: FeedEntity, all: List<ParsedArticle>, recovered: Boolean = false): Int {
        // With a per-feed limit, a long feed only contributes its newest items, so trimmed ones never return as new.
        // Recovered archive episodes skip the limit and the retention cutoff:
        // the back catalog is the point, and the trim queries exempt __archive.
        val keep = settings.maxPerFeed.first(); var parsed = if (keep > 0 && !recovered) all.sortedByDescending { it.date }.take(keep) else all
        // Retention insert cutoff: articles already older than the window are
        // not inserted, so a refresh cannot resurrect what retention removed.
        val days = settings.retentionDays.first(); if (days > 0 && !recovered) { val cutoff = System.currentTimeMillis() - days * 86_400_000L; parsed = parsed.filter { it.date <= 0 || it.date >= cutoff } }
        val rules = misc.enabledRules()
        // Skip articles the user deleted, and ones a provider already synced into this feed (same link, provider id).
        // Recovered episodes were already deduplicated enclosure-first, so the
        // link-only synced filter (which drops shared-link podcasts) is skipped.
        val deleted = misc.deletedIds().toHashSet(); val synced = if (recovered) emptySet() else articles.syncedUrls(feed.id).filter { it.isNotEmpty() }.toHashSet()
        val entities = parsed.filter { p -> FeedParser.stableId(feed.url, p.guid) !in deleted && p.url !in synced }.mapNotNull { p ->
            applyRules(ArticleEntity(FeedParser.stableId(feed.url, p.guid), feed.id, p.title, p.url, p.content, p.description, p.date, p.author, mediaUrl = p.mediaUrl, mediaType = p.mediaType, chaptersUrl = p.chaptersUrl), rules)?.let { a ->
                // Quiet insertion: years of history must not alert as brand-new
                // episodes. Filter rules still ran first, delete rules included.
                if (!recovered) a else ArchiveRecovery.markRecovered(a) } }
        val rows = articles.insertAll(entities)
        return if (recovered) rows.count { it != -1L }
            else entities.zip(rows).count { (a, row) -> row != -1L && "__no_notify" !in a.labels.split(",") }
    }
    // Filter rules run on every arriving article, from feeds and providers alike; null means "delete".
    // A rule's action may be an ordered comma-separated pipeline (desktop
    // semantics); a rule with stop set ends processing after it applies.
    private fun applyRules(start: ArticleEntity, rules: List<FilterRuleEntity>): ArticleEntity? {
        var a = start
        for (r in rules) { if (!ruleMatches(r, a)) continue
            for (act in r.action.split(",").map { it.trim() }.filter { it.isNotEmpty() }) { when (act) {
                "mark_read" -> a = a.copy(isRead = true); "mark_favorite" -> a = a.copy(isFavorite = true); "delete" -> return null
                "move" -> a = a.copy(folder = r.target?.takeIf { it.isNotBlank() })
                "label" -> r.target?.takeIf { it.isNotBlank() }?.let { t -> a = a.copy(labels = (a.labels.split(",") + t).map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")) }
                "skip_notification" -> a = a.copy(labels = (a.labels.split(",") + "__no_notify").filter { it.isNotBlank() }.distinct().joinToString(","))
            } }
            if (r.stop) break
        }
        return a
    }
    fun ruleMatches(r: FilterRuleEntity, a: ArticleEntity): Boolean {
        val fieldVal = when (r.field) { "title" -> a.title; "content" -> a.content; "author" -> a.author; "url" -> a.url; else -> a.title }
        return when (r.op) { "contains" -> fieldVal.contains(r.value, true); "not_contains" -> !fieldVal.contains(r.value, true); "equals" -> fieldVal.equals(r.value, true); "starts_with" -> fieldVal.startsWith(r.value, true); else -> fieldVal.contains(r.value, true) }
    }
    // Delete behaviour setting: TOMBSTONE keeps a restorable copy in Deleted
    // Articles (default); PERMANENT keeps only a blank-title id marker in the
    // tombstone table — invisible in Deleted Articles (its query skips blank
    // titles) but still blocking resurrection on refresh; MOVE files the
    // article under a category instead of deleting it.
    suspend fun deleteArticle(row: ArticleEntity) {
        val a = articles.byId(row.id) ?: row // list rows carry no content; the trash copy needs it
        when (settings.deleteBehaviour.first()) {
            "MOVE" -> articles.setFolder(a.id, settings.deleteMoveTarget.first().ifBlank { "Uncategorized" })
            "PERMANENT" -> { misc.insertDeleted(DeletedArticleEntity(a.id, a.feedId, "", a.url)); articles.deleteById(a.id) }
            else -> { misc.insertDeleted(DeletedArticleEntity(a.id, a.feedId, a.title, a.url, a.content, a.description, a.date, a.author, a.isRead, a.isFavorite, a.mediaUrl, a.mediaType)); articles.deleteById(a.id) }
        }
    }
    suspend fun restoreDeleted(id: String) { val d = misc.deletedById(id) ?: return; articles.insertAll(listOf(ArticleEntity(d.id, d.feedId, d.title, d.url, d.content, d.description, d.date, d.author, d.isRead, d.isFavorite, d.mediaUrl, d.mediaType))); misc.purgeDeleted(id) }
    suspend fun importOpml(xml: String): Int { var n = 0; for (e in Opml.parse(xml)) { try { addFeed(e.xmlUrl, e.category, syncAfter = false); n++ } catch (_: Exception) {} }
        if (n > 0) try { syncProvider() } catch (_: Exception) {}; return n }
    // YouTube Takeout ZIP: subscriptions, playlists and watched channels
    // become subscriptions in the YouTube category.
    suspend fun importTakeout(zipBytes: ByteArray): Int { var n = 0
        for (e in Takeout.feedEntries(zipBytes)) { try { if (feeds.byUrl(FeedDiscovery.normalizeInput(e.feedUrl)) == null && feeds.byUrl(e.feedUrl) == null) { addFeed(e.feedUrl, "YouTube", syncAfter = false); n++ } } catch (_: Exception) {} }
        return n }
    // Podcast archive: recover episodes from Wayback snapshots of this feed,
    // into the ordinary feed, already read and quiet (ArchiveRecovery.markRecovered).
    // Bounded by a persisted snapshot cursor per address, so each scan
    // continues where the last stopped. A deliberate (manual) recovery scans
    // the subscribed address, then its known earlier addresses (lineage)
    // within one shared snapshot budget; an earlier address failing only
    // records its status.
    suspend fun recoverArchive(feed: FeedEntity): Int = withContext(Dispatchers.IO) {
        var (added, used) = scanArchive(feed, feed.url, automatic = false, limit = 24)
        for (address in settings.archiveLineage(feed.id, feed.url)) {
            if (used >= 24) break
            try { val (a, u) = scanArchive(feed, address, automatic = false, limit = 24 - used); added += a; used += u } catch (_: Exception) { }
        }
        added }
    // One bounded scan of one address of a feed: (episodes added, snapshots read).
    // Every web.archive.org request goes through fetchArchive (no cookies).
    // Episode ids stay keyed to the subscribed address, so the same episode
    // seen under an earlier address deduplicates.
    private suspend fun scanArchive(feed: FeedEntity, address: String, automatic: Boolean, limit: Int): Pair<Int, Int> {
        val lineage = address != feed.url
        var state = settings.archiveState(feed.id, feed.url, address); val now = System.currentTimeMillis()
        suspend fun save(st: SettingsStore.ArchiveState) {
            settings.saveArchiveState(feed.id, feed.url, st, address)
            // The feed screen shows the subscribed address's status; an earlier address reports there too.
            if (lineage) settings.saveArchiveState(feed.id, feed.url, settings.archiveState(feed.id, feed.url).copy(status = "Earlier feed address: ${st.status}"))
        }
        if (automatic && !ArchiveRecovery.safeForAutomatic(address)) {
            save(state.copy(lastScanAt = now, complete = true, status = "Automatic archive recovery is skipped for this feed because its address looks private or tokenized. Recover podcast archive still works when you choose it."))
            return 0 to 0 }
        if (!automatic && state.complete) state = state.copy(cursor = "", complete = false) // a deliberate retry rescans
        val cdx = try { fetchArchive(WaybackArchive.cdxUrl(address)) } catch (e: Exception) {
            save(state.copy(lastScanAt = now, status = "Archive recovery could not reach the Wayback Machine: ${e.message ?: e.javaClass.simpleName}. It will retry on a later refresh."))
            if (automatic) return 0 to 0 else throw e }
        // An error page or malformed index is a retryable failure, not "no snapshots".
        val snapshots = try { WaybackArchive.snapshots(cdx) } catch (e: Exception) {
            save(state.copy(lastScanAt = now, status = "Archive recovery got an unreadable snapshot index from the Wayback Machine. It will retry on a later refresh."))
            if (automatic) return 0 to 0 else throw e }
        if (snapshots.isEmpty()) {
            save(state.copy(lastScanAt = now, complete = true, status = "Archive recovery found no Wayback snapshots of this feed."))
            return 0 to 0 }
        var added = 0; var cursor = state.cursor; var checked = 0; var failure: String? = null
        val found = mutableListOf<String>()
        for (snap in ArchiveRecovery.batch(snapshots, state.cursor, limit)) {
            // A snapshot gone for good (404/410, or an address OkHttp refuses)
            // is skipped and the cursor advances; transient failures pause.
            val xml = try { fetchArchive(snap.url) } catch (e: Exception) {
                if (ArchiveRecovery.skippableSnapshotFailure(e)) { cursor = snap.timestamp; checked++; continue }
                failure = e.message ?: e.javaClass.simpleName; break }
            try {
                // A snapshot that is not a feed is skipped, not retried forever.
                val parsed = try { FeedParser.parse(xml, feed.url) } catch (_: Exception) { null }
                if (parsed != null) {
                    if (found.size < ArchiveRecovery.MAX_LINEAGE) found += ArchiveRecovery.lineageUrls(xml, address).take(ArchiveRecovery.MAX_LINEAGE - found.size)
                    val existing = articles.listByFeed(feed.id).map { ArchiveRecovery.Existing(it.id, it.url, it.mediaUrl) }
                    added += saveArticles(feed, ArchiveRecovery.newEpisodes(parsed.articles, existing) { FeedParser.stableId(feed.url, it.guid) }, recovered = true)
                }
                cursor = snap.timestamp; checked++
            } catch (e: Exception) { failure = e.message ?: e.javaClass.simpleName; break }
        }
        if (found.isNotEmpty()) rememberLineage(feed, found)
        val complete = failure == null && snapshots.none { it.timestamp > cursor }
        val total = state.recovered + added
        val status = when {
            failure != null -> "Archive recovery paused after $checked snapshots: $failure. Recovered $total episodes so far; it will retry on a later refresh."
            complete -> "Archive recovery complete. Recovered $total episodes from ${snapshots.size} Wayback snapshots."
            else -> "Archive recovery in progress. Recovered $total episodes so far; more snapshots remain and later refreshes continue automatically." }
        save(SettingsStore.ArchiveState(now, cursor, total, complete, status))
        return added to checked
    }
    // Lineage addresses (itunes:new-feed-url, Atom rel=self) seen in a feed
    // document or snapshot, merged into the feed's bounded, privacy-gated list.
    private suspend fun rememberLineage(feed: FeedEntity, found: List<String>) {
        val known = settings.archiveLineage(feed.id, feed.url)
        val next = ArchiveRecovery.mergeLineage(feed.url, known, found)
        if (next != known) settings.saveArchiveLineage(feed.id, feed.url, next)
    }
    // One due address per refresh (a podcast's subscribed address or one of
    // its earlier ones), oldest scan first, so archive.org sees a polite
    // bounded walk and a refresh never turns into a history crawl. Each
    // address has its own cursor and finishes; finished ones rescan monthly.
    // Playable subscriptions only, hosted feeds included: recovered rows are
    // local (no remote id) and provider sync never adopts them.
    private suspend fun automaticArchiveRecovery() {
        try {
            val media = articles.mediaFeedIds().toHashSet(); val now = System.currentTimeMillis()
            val due = feeds.all().filter { it.id in media }
                .flatMap { f -> (listOf(f.url) + settings.archiveLineage(f.id, f.url)).map { address -> Triple(f, address, settings.archiveState(f.id, f.url, address)) } }
                .filter { ArchiveRecovery.due(it.third.lastScanAt, it.third.complete, now) }
                .sortedBy { it.third.lastScanAt }
            due.firstOrNull()?.let { (f, address, _) -> scanArchive(f, address, automatic = true, limit = 6) }
        } catch (_: Exception) { } // recovery must never fail a refresh
    }
    // YouTube account: access tokens are refreshed from the stored refresh
    // token and cached in memory for the session, keyed to the account.
    // The refresh token is checked FIRST: after sign-out (or an account
    // switch in this process) the cache must never serve the old token.
    @Volatile private var ytAccessCache: Triple<String, Long, String>? = null
    private fun ytAccountKeyFor(refreshToken: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(refreshToken.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32) }
    suspend fun youtubeAccountId(): String {
        settings.youtubeAccountId.first().takeIf { it.isNotBlank() }?.let { return it }
        val refresh = settings.youtubeRefreshToken(); if (refresh.isBlank()) return ""
        val id = ytAccountKeyFor(refresh); settings.saveYoutubeAccountId(id); return id }
    suspend fun youtubeAccessToken(): String {
        val refresh = settings.youtubeRefreshToken()
        if (refresh.isBlank()) { ytAccessCache = null; throw java.io.IOException("Not signed in to YouTube") }
        val account = youtubeAccountId()
        ytAccessCache?.let { (token, at, acct) -> if (acct == account && System.currentTimeMillis() - at < 50 * 60_000L) return token }
        val (id, secret) = settings.youtubeClientConstants()
        val tokens = YouTubeAccount.refresh(YouTubeAccount.ClientConstants(id, secret), refresh)
        if (tokens.refreshToken.isNotBlank() && tokens.refreshToken != refresh)
            settings.saveYoutubeSession(tokens.refreshToken, id, secret, settings.youtubeAccountName.first(), account)
        ytAccessCache = Triple(tokens.accessToken, System.currentTimeMillis(), account); return tokens.accessToken }
    // Sign-in completed: scope everything to the new account. Switching
    // accounts removes the previous account's recommendations feed (its
    // articles included) so the two accounts never merge.
    suspend fun completeYouTubeSignIn(tokens: YouTubeAccount.Tokens, c: YouTubeAccount.ClientConstants) {
        val newAccount = ytAccountKeyFor(tokens.refreshToken)
        val oldAccount = settings.youtubeAccountId.first()
        if (oldAccount.isNotBlank() && oldAccount != newAccount) removeRecFeeds()
        ytAccessCache = null
        settings.saveYoutubeSession(tokens.refreshToken, c.id, c.secret, "YouTube account", newAccount)
        settings.setFlag("yt_expired_notified", false); settings.setFlag("yt_expired_pending", false) }
    suspend fun signOutYouTube(removeAccountData: Boolean) {
        ytAccessCache = null
        if (removeAccountData) { removeRecFeeds(); settings.clearYoutubeAccountData() }
        settings.clearYoutubeSession() }
    private suspend fun removeRecFeeds() { for (f in feeds.all().filter { YouTubeAccountSync.isRecFeed(it.url) }) { articles.deleteByFeed(f.id); feeds.delete(f) } }
    private suspend fun ensureRecFeed(accountId: String): FeedEntity {
        val url = YouTubeAccountSync.recFeedUrl(accountId)
        val category = settings.ytImportCategory.first()
        feeds.byUrl(url)?.let { return it }
        // A feed for a different account never survives an account switch.
        removeRecFeeds()
        val id = feeds.insert(FeedEntity(url = url, title = YouTubeAccountSync.REC_TITLE, category = category, description = "Recommendations from your signed-in YouTube account.", siteTitle = YouTubeAccountSync.REC_TITLE, muted = true))
        return feeds.byId(id)!! }
    private suspend fun recordYtFailure(e: Exception) {
        val msg = e.message ?: e.javaClass.simpleName
        settings.setYtSyncState(settings.ytLastSync.first(), "YouTube sync failed: $msg")
        if (msg.contains("sign-in expired", ignoreCase = true) || msg.contains("invalid_grant", ignoreCase = true))
            settings.setFlag("yt_expired_pending", true) }
    // Transient YouTube home (recommendations + subscriptions shelf) for
    // the account screen; the third value counts videos with no channel id.
    suspend fun youtubeHome(): Triple<List<VideoResult>, List<VideoResult>, Int> { val t = youtubeAccessToken()
        val recs = YouTubeAccount.browseVideosPaged(t, "FEwhat_to_watch", maxPages = 1)
        val subs = YouTubeAccount.parseBrowseDetailed(YouTubeAccount.browseRaw(t, "FEsubscriptions"), System.currentTimeMillis())
        return Triple(recs.videos, subs.videos, recs.missingChannelIds + subs.missingChannelIds) }
    private suspend fun refreshRecFeed(): Int = syncYouTubeAccount(importSubscriptions = false).recommendationsNew
    // One signed-in YouTube sync: recommendations into the account-scoped
    // feed (persistent read/favorite state, tombstones honored, muted so
    // it never drives notifications), then optionally the opt-in
    // subscription import into the chosen category. Import never moves
    // existing feeds, never deletes anything a browse result disputes,
    // and only marks a channel known once it is added or already present,
    // so a failed import is resumable by syncing again.
    suspend fun syncYouTubeAccount(importSubscriptions: Boolean): YtSyncResult = withContext(Dispatchers.IO) {
        val token = youtubeAccessToken()
        val accountId = youtubeAccountId()
        if (accountId.isBlank()) throw java.io.IOException("Not signed in to YouTube")
        val feed = ensureRecFeed(accountId)
        val now = System.currentTimeMillis()
        val recs = YouTubeAccount.browseVideosPaged(token, "FEwhat_to_watch", maxPages = 3)
        val rules = misc.enabledRules(); val deleted = misc.deletedIds().toHashSet()
        val entities = recs.videos.mapIndexedNotNull { position, v ->
            val videoId = YouTubeAccountSync.videoIdOfWatchUrl(v.url) ?: return@mapIndexedNotNull null
            val id = FeedParser.stableId(feed.url, videoId)
            if (id in deleted) return@mapIndexedNotNull null
            // A real publish time from the renderer wins; otherwise this is
            // an explicit first-seen date, ordered so YouTube's order holds.
            val date = if (v.uploadDateMs > 0) v.uploadDateMs else now - position * 1_000L
            val base = ArticleEntity(id, feed.id, v.title, v.url, "", "", date, v.uploader, mediaUrl = null, mediaType = "video/youtube")
            applyRules(base, rules)?.let { a -> a.copy(labels = (a.labels.split(",") + "__yt_rec" + "__no_notify").filter { it.isNotBlank() }.distinct().joinToString(",")) } }
        val rows = articles.insertAll(entities)
        val newCount = entities.zip(rows).count { it.second != -1L }
        // Recommendations churn: drop rows no longer recommended (favorites
        // stay, as on desktop), so the feed is the current snapshot plus
        // what the user starred. Read state of survivors is untouched.
        val currentIds = entities.map { it.id }.toSet()
        for (row in articles.byFeed(feed.id)) if (row.id !in currentIds && !row.isFavorite) articles.deleteById(row.id)
        feeds.markSuccess(feed.id, now, feed.title)
        var result = YtSyncResult(recommendationsNew = newCount, recommendationsShown = entities.size,
            missingChannelIds = recs.missingChannelIds, accountId = accountId)
        if (importSubscriptions) {
            var subError: String? = null
            try {
                val enumeration = YouTubeAccount.enumerateChannels(token)
                val known = settings.ytKnownChannels.first()
                val plan = YouTubeAccountSync.planImport(enumeration.channels, feeds.all().map { it.url }, known)
                val category = settings.ytImportCategory.first()
                val toProvider = settings.ytAddToProvider.first()
                val handledIds = enumeration.channels.map { it.id }.toSet() - plan.toAdd.map { it.id }.toSet()
                val failures = mutableListOf<String>(); val addedIds = mutableSetOf<String>()
                val gate = Semaphore(4)
                coroutineScope { plan.toAdd.map { ch -> async { gate.withPermit {
                    val feedUrl = YouTubeAccountSync.channelFeedUrl(ch.id)
                    if (feedUrl == null) { synchronized(failures) { failures += "${ch.title}: invalid channel id" }; return@withPermit }
                    try { addFeed(feedUrl, category, syncAfter = false, localOnly = !toProvider); synchronized(addedIds) { addedIds += ch.id } }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { synchronized(failures) { failures += "${ch.title}: ${e.message ?: e.javaClass.simpleName}" } }
                } } }.awaitAll() }
                settings.saveYtKnownChannels(known + handledIds + addedIds)
                result = result.copy(subscriptionsFound = enumeration.channels.size, subscriptionsAdded = addedIds.size,
                    subscriptionsAlreadyPresent = plan.alreadyPresent, subscriptionsSkippedKnown = plan.skippedKnown,
                    unidentifiableExistingFeeds = plan.unidentifiableExisting, failedChannels = failures)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { subError = e.message ?: e.javaClass.simpleName }
            if (subError != null) result = result.copy(subscriptionError = subError)
        }
        val status = buildString {
            append("Recommendations synced: ${result.recommendationsShown} shown, ${result.recommendationsNew} new.")
            if (importSubscriptions) append(" Subscriptions: ${result.subscriptionsFound} found, ${result.subscriptionsAdded} added, ${result.subscriptionsAlreadyPresent} already present.")
            result.subscriptionError?.let { append(" Subscription import failed: $it") } }
        settings.setYtSyncState(now, status); settings.setFlag("yt_expired_pending", false)
        result }
    // Open Article by URL: fetch a page and extract its readable text.
    suspend fun openUrlArticle(url: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val html = fetchArticleHtml(url)
        val title = try { org.jsoup.Jsoup.parse(html).title().trim() } catch (_: Exception) { "" }
        title.ifEmpty { url } to FullText.extract(html, url) }
    // Unsubscribes on the server first; if that fails the feed stays, so it cannot come back on the next sync.
    suspend fun deleteFeed(f: FeedEntity) = withContext(Dispatchers.IO) {
        f.remoteId?.let { id -> buildProvider()?.removeFeed(id, f.category) }
        articles.deleteByFeed(f.id); feeds.delete(f)
    }
    suspend fun markFeedRead(f: FeedEntity) = withContext(Dispatchers.IO) { articles.markFeedRead(f.id); f.remoteId?.let { id -> try { buildProvider()?.markFeedRead(id) } catch (_: Exception) {} } }
    // Category management (Categories screen): a category is the string on
    // its feeds plus matching article folder overrides from filter rules.
    suspend fun renameCategory(old: String, new: String) = withContext(Dispatchers.IO) { feeds.renameCategory(old, new); articles.renameFolder(old, new) }
    suspend fun deleteCategory(name: String) = withContext(Dispatchers.IO) { feeds.renameCategory(name, "Uncategorized"); articles.renameFolder(name, null) }
    suspend fun markAllRead() = withContext(Dispatchers.IO) { articles.markAllRead(); try { buildProvider()?.markAllRead() } catch (_: Exception) {} }
    suspend fun exportOpml(): String { val list = feeds.all().filter { !YouTubeAccountSync.isRecFeed(it.url) }.map { it.title to (it.url to it.category) }; return Opml.write(list) }
    suspend fun fullText(a: ArticleEntity): String {
        if (OFFLINE in a.labels.split(",")) return a.content
        // Miniflux can extract server-side; prefer it for Miniflux-synced articles.
        val p = try { buildProvider() } catch (_: Exception) { null }
        if (p is MinifluxProvider && a.remoteId != null) {
            try { val c = withContext(Dispatchers.IO) { p.fetchFullContent(a.remoteId) }; if (FullText.plainLength(c) >= 200) return c } catch (_: Exception) {}
        }
        // YouTube videos read as articles: description, chapters, transcript
        // and top comments from yt-dlp (the watch page itself hides all three).
        if (YoutubeText.isVideoUrl(a.url) && org.blindrss.android.playback.Ytdl.supported()) {
            try { val yt = youtubeArticleHtml(a.url); if (FullText.plainLength(yt) >= 200) return yt } catch (_: Exception) {}
        }
        // Forum threads (Reddit, Lemmy, Groups.io, Google Groups) read as one
        // whole discussion.
        ForumText.targetFor(a.url, feeds.byId(a.feedId)?.url ?: "")?.let { t ->
            try {
                // Member-only Groups.io archives: with an API key set, the
                // topic comes from api.groups.io instead of the public pages.
                if (t.kind == ForumText.Kind.GROUPS_IO) { val apiKey = settings.groupsioApiKey()
                    if (apiKey.isNotBlank()) { val apiHtml = GroupsIoApi.topicRef(t.jsonUrl)?.let { (_, topicId) ->
                        try { GroupsIoApi.messagesHtml(fetchJsonAuth(GroupsIoApi.messagesUrl(topicId), apiKey)) } catch (_: Exception) { "" } } ?: ""
                        if (FullText.plainLength(apiHtml) >= 200) return apiHtml } }
                if (t.kind == ForumText.Kind.REDDIT) { val first = fetchJson(t.jsonUrl)
                    val thread = ForumText.redditHtmlExpanded(first) { u -> fetchJson(u) }
                    if (FullText.plainLength(thread) >= 200) return thread }
                val payloads = when (t.kind) {
                    // Public HTML pages: follow Groups.io paging (a message
                    // page first resolves to its topic), cap 5 pages.
                    ForumText.Kind.GROUPS_IO -> { val pages = mutableListOf<String>()
                        var next = GroupsIo.canonicalTopicUrl(t.jsonUrl)
                        if (next == null) { val msgPage = fetchText(t.jsonUrl); next = GroupsIo.topicUrlFromMessagePage(msgPage, t.jsonUrl) }
                        var hops = 0
                        while (next != null && hops < 5) { val h = fetchText(next); pages += h; next = GroupsIo.parseTopicPage(h, next).nextUrl; hops++ }
                        pages }
                    ForumText.Kind.GOOGLE_GROUPS -> listOf(fetchText(t.jsonUrl + if ("?" in t.jsonUrl) "&hl=en" else "?hl=en"))
                    else -> listOf(fetchJson(t.jsonUrl)) + (t.commentsUrl?.let { listOf(fetchJson(it)) } ?: emptyList())
                }
                val thread = ForumText.buildHtml(payloads, t); if (FullText.plainLength(thread) >= 200) return thread } catch (_: Exception) {}
        }
        // A direct MP3 (or an episode with no page) has nothing to scrape, but
        // its ID3 tag often carries the complete show notes (desktop embedded_id3_metadata).
        val mp3 = when { Id3Notes.isMp3(a.url, null) -> a.url; a.url.isBlank() && Id3Notes.isMp3(a.mediaUrl, a.mediaType) -> a.mediaUrl; else -> null }
        if (mp3 != null) { val ua = identity().first
            return withContext(Dispatchers.IO) { Id3Notes.fetch(http, mp3, ua) }?.let { Id3Notes.toHtml(it) }
                ?: throw java.io.IOException("This episode has no web page or show notes to read") }
        // Blocked (HTTP error or bot check) or unreadable: desktop fallback chain.
        var fetchError: Exception? = null
        val html = try { fetchArticleHtml(a.url).also { if (FetchFallbacks.looksGated(it)) throw java.io.IOException("The site answered with a bot check") } } catch (e: Exception) { fetchError = e; null }
        var extracted = html?.let { FullText.extract(it, a.url) } ?: ""
        if (FullText.plainLength(extracted) < 200) { val ua = identity().first
            withContext(Dispatchers.IO) { FetchFallbacks.recover(http, a.url, ua) }?.let { if (FullText.plainLength(it) > FullText.plainLength(extracted)) extracted = it } }
        if (FullText.plainLength(extracted) < 200) throw fetchError ?: java.io.IOException("Could not extract article text from this page")
        return extracted
    }
    private suspend fun fetchArticleHtml(url: String): String = withContext(Dispatchers.IO) {
        val (ua, cookies) = identity()
        http.newCall(Request.Builder().url(url).identity(url, ua, cookies)
            .header("Accept", "text/html,application/xhtml+xml").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); r.body?.string() ?: "" }
    }
    // Authenticated JSON API (Groups.io): Bearer API key, no site cookies.
    private suspend fun fetchJsonAuth(url: String, bearer: String): String = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $bearer")
            .header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); r.body?.string() ?: "" }
    }
    // JSON APIs (Reddit, Lemmy) with the same identity as article pages.
    private suspend fun fetchJson(url: String): String = withContext(Dispatchers.IO) {
        val (ua, cookies) = identity()
        http.newCall(Request.Builder().url(url).identity(url, ua, cookies)
            .header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); r.body?.string() ?: "" }
    }
    // yt-dlp is blocking; its info JSON plus the subtitle track become the article.
    private suspend fun youtubeArticleHtml(pageUrl: String): String = withContext(Dispatchers.IO) {
        val info = org.blindrss.android.playback.Ytdl.infoJsonBlocking(ctx, pageUrl)
        val lines = YoutubeText.subtitleUrl(info)?.let { sub ->
            try { YoutubeText.transcriptLines(fetchJson(sub)) } catch (_: Exception) { emptyList() } }
            ?: emptyList()
        YoutubeText.buildHtml(info, lines)
    }
    suspend fun ensureChapters(a: ArticleEntity): List<ChapterEntity> {
        val existing = misc.chapters(a.id); if (existing.isNotEmpty()) return existing
        val url = a.chaptersUrl ?: return emptyList()
        return try { val parsed = PodcastChapters.parse(fetchText(url))
            val rows = parsed.map { ChapterEntity(articleId = a.id, startMs = it.first, title = it.second) }
            misc.deleteChapters(a.id); if (rows.isNotEmpty()) misc.insertChapters(rows); rows
        } catch (_: Exception) { emptyList() }
    }

    suspend fun buildProvider(): SyncProvider? {
        val type = settings.provider.first()
        if (type == ProviderType.LOCAL) return null
        val acct = settings.account(type)
        // Fall back to the legacy single-slot fields for installs from v1.0.
        val url = acct.url.ifEmpty { settings.serverUrl.first() }; val user = acct.user.ifEmpty { settings.username.first() }
        val secret = acct.secret.ifEmpty { settings.secret() }
        val appId = acct.appId.ifEmpty { settings.appId() }; val appKey = acct.appKey.ifEmpty { settings.appKey() }
        val refresh = acct.refresh.ifEmpty { settings.refreshToken() }
        return providerFor(type, SettingsStore.Account(url, user, secret, appId, appKey, refresh), settings.minifluxCursor.first())
    }
    fun providerFor(type: ProviderType, a: SettingsStore.Account, cursor: Long = 0): SyncProvider? {
        val (url, user, secret, appId, appKey, refresh) = a
        return when (type) {
            ProviderType.MINIFLUX -> MinifluxProvider(url, secret, cursor)
            ProviderType.INOREADER -> InoreaderProvider(secret, appId, appKey, refresh) { newAccess, newRefresh ->
                val cur = settings.account(ProviderType.INOREADER)
                settings.saveAccount(ProviderType.INOREADER, cur.copy(secret = newAccess, refresh = newRefresh.ifEmpty { cur.refresh })) }
            ProviderType.THEOLDREADER -> TheOldReaderProvider(user, secret)
            ProviderType.BAZQUX -> BazQuxProvider(user, secret)
            ProviderType.GREADER -> FreshRssProvider(url, user, secret)
            ProviderType.FEVER -> FeverProvider(url, if (secret.length == 32 && secret.all { it.isDigit() || it in 'a'..'f' }) secret else FeverProvider.md5Hex("$user:$secret"))
            ProviderType.NEWSBLUR -> NewsBlurProvider(secret)
            ProviderType.FEEDBIN -> FeedbinProvider(user, secret)
            ProviderType.LOCAL -> null
        }
    }
    // Tests the login first; nothing is saved or switched unless it works.
    suspend fun signIn(type: ProviderType, input: SettingsStore.Account): String = withContext(Dispatchers.IO) {
        // NewsBlur: trade username and password for a session cookie; blank password keeps the saved session.
        val acct = if (type != ProviderType.NEWSBLUR) input
            else input.copy(secret = if (input.secret.isEmpty()) settings.account(type).secret else NewsBlurProvider.login(input.user, input.secret))
        val who = providerFor(type, acct)?.testLogin() ?: ""
        settings.saveAccount(type, acct); switchTo(type); who
    }
    // Feeds from the previous provider become plain local feeds (kept, refreshed directly) when the account changes.
    private suspend fun switchTo(type: ProviderType) {
        if (settings.provider.first() != type) { feeds.clearRemoteIds(); settings.editOutbox { emptySet() } }
        settings.setMinifluxCursor(0); settings.setActive(type)
    }
    suspend fun signOut() { settings.saveAccount(settings.provider.first(), SettingsStore.Account()); switchTo(ProviderType.LOCAL); settings.saveProvider(ProviderType.LOCAL, "", "", "") }
    suspend fun exchangeInoreaderCode(code: String): String = withContext(Dispatchers.IO) {
        val acct = settings.account(ProviderType.INOREADER)
        val (access, refresh) = InoreaderProvider.exchangeCode(code, acct.appId, acct.appKey)
        settings.saveAccount(ProviderType.INOREADER, acct.copy(secret = access, refresh = refresh.ifEmpty { acct.refresh }))
        switchTo(ProviderType.INOREADER)
        "Inoreader connected"
    }
    suspend fun syncProvider(): String = withContext(Dispatchers.IO) {
        val p = buildProvider() ?: return@withContext "Local mode — use Refresh"
        val (feedCount, added) = syncWith(p)
        "Synced $feedCount feeds, $added new articles from ${p.typeName}"
    }
    // Mirrors the account: feeds added, renamed, moved or removed on the server; new articles inserted;
    // read and favorite state of known articles updated. Returns feeds, new articles, new articles not to notify about.
    private suspend fun syncWith(p: SyncProvider): Triple<Int, Int, Int> {
        flushOutbox(p)
        val remoteFeeds = p.fetchFeeds(); val remoteIds = remoteFeeds.map { it.remoteId }.toSet()
        for (f in feeds.all()) if (f.remoteId != null && f.remoteId !in remoteIds) { articles.deleteByFeed(f.id); feeds.delete(f) }
        for (rf in remoteFeeds) {
            val cur = feeds.byRemoteId(rf.remoteId) ?: feeds.byUrl(rf.url)
            if (cur == null) feeds.insert(FeedEntity(url = rf.url, title = rf.title, category = rf.category, remoteId = rf.remoteId))
            else { val next = cur.copy(remoteId = rf.remoteId, title = rf.title.ifBlank { cur.title }, category = rf.category); if (next != cur) feeds.update(next) }
        }
        val byRemote = feeds.all().filter { it.remoteId != null }.associateBy { it.remoteId }
        val owned = byRemote.values.map { it.id }.toSet()
        val rules = misc.enabledRules(); val deleted = misc.deletedIds().toHashSet()
        var added = 0; var quiet = 0
        // Local changes still waiting in the outbox win over server state until they are delivered.
        val pending = settings.outbox.first().mapNotNull { it.split("|").getOrNull(1) }.toHashSet()
        val localRows = HashMap<Long, List<ArticleEntity>>(); val adopted = HashSet<String>()
        for (ra in p.fetchArticles()) {
            val feed = byRemote[ra.feedRemoteId] ?: continue
            val id = FeedParser.stableId(feed.url, ra.remoteId)
            if (id in deleted) continue
            // Known under this id, or fetched directly before this feed was synced: update state only.
            // Adoption never takes a recovered __archive row or a shared show-page link; an episode whose
            // only local copy is a recovered row is skipped, not duplicated (ArchiveRecovery.syncMatch).
            val byId = articles.byId(id)
            when (val match = ArchiveRecovery.syncMatch(byId, ra.url, ra.mediaUrl, if (byId != null) emptyList() else localRows.getOrPut(feed.id) { articles.listByFeed(feed.id) }.filter { it.id !in adopted })) {
                is ArchiveRecovery.SyncMatch.Adopt -> { adopted += match.row.id; if (match.row.id !in pending) articles.setRemoteState(match.row.id, ra.isRead, ra.isFavorite, ra.remoteId); continue }
                is ArchiveRecovery.SyncMatch.Skip -> { adopted += match.id; continue }
                ArchiveRecovery.SyncMatch.Insert -> {}
            }
            val a = applyRules(ArticleEntity(id, feed.id, ra.title, ra.url, ra.content, "", ra.date, ra.author, ra.isRead, ra.isFavorite, ra.mediaUrl, remoteId = ra.remoteId), rules) ?: continue
            if (articles.insertAll(listOf(a)).firstOrNull() != -1L) { added++; if (feed.muted || "__no_notify" in a.labels.split(",")) quiet++ }
        }
        // Items read elsewhere drop out of the server's unread list; mirror that here.
        p.unreadIds()?.let { unread -> articles.unreadRemote().filter { it.feedId in owned && it.remoteId !in unread && it.id !in pending }.map { it.id }.chunked(500).forEach { articles.markRead(it) } }
        p.nextCursor?.let { settings.setMinifluxCursor(it) }
        return Triple(remoteFeeds.size, added, quiet)
    }
    // Provider clients do blocking HTTP, so every call leaves the main thread.
    // Only articles of feeds the current provider owns; ids from an earlier provider mean nothing to this one.
    private suspend fun remoteOf(a: ArticleEntity): String? = a.remoteId?.takeIf { feeds.byId(a.feedId)?.remoteId != null }
    // Read/favorite changes go through an outbox: sent now when online, kept and retried on every sync when not.
    suspend fun pushRead(a: ArticleEntity, read: Boolean) = queue("R", a, read)
    suspend fun pushFavorite(a: ArticleEntity, fav: Boolean) = queue("F", a, fav)
    private suspend fun queue(kind: String, a: ArticleEntity, value: Boolean) = withContext(Dispatchers.IO) {
        remoteOf(a) ?: return@withContext
        settings.editOutbox { box -> box.filterNot { it.startsWith("$kind|${a.id}|") }.toSet() + "$kind|${a.id}|${if (value) 1 else 0}" }
        try { flushOutbox(buildProvider() ?: return@withContext) } catch (_: Exception) {}
    }
    // Stops at the first failure (usually offline); entries whose article is gone are dropped.
    private suspend fun flushOutbox(p: SyncProvider) {
        for (entry in settings.outbox.first()) {
            val (kind, id, value) = entry.split("|").takeIf { it.size == 3 } ?: run { settings.editOutbox { it - entry }; null } ?: continue
            val remote = articles.byId(id)?.let { remoteOf(it) }
            try { if (remote != null) { if (kind == "R") p.setRead(remote, value == "1") else p.setFavorite(remote, value == "1") } } catch (_: Exception) { return }
            settings.editOutbox { it - entry }
        }
    }
    suspend fun saveToIntegrations(a: ArticleEntity) = withContext(Dispatchers.IO) {
        val id = remoteOf(a) ?: throw java.io.IOException("This article is not from your provider")
        (buildProvider() ?: throw java.io.IOException("No provider signed in")).saveToIntegrations(id)
    }
    // Settings > Reading > Save full text: up to 50 unread articles from the last 7 days per refresh, newest first. Text goes into content,
    // tagged so the reader uses it offline; failures are tagged too so they are not retried every refresh.
    private suspend fun saveOfflineText() {
        if (!settings.saveFullText.first()) return
        val gate = Semaphore(4)
        coroutineScope { articles.offlineCandidates(50, System.currentTimeMillis() - 7L * 86_400_000).filter { !it.url.contains("youtube.com") && !it.url.contains("youtu.be") }.map { a -> async { gate.withPermit {
            val text = try { fullText(a) } catch (_: Exception) { null }
            articles.setContent(a.id, text ?: a.content, (a.labels.split(",") + (if (text != null) OFFLINE else OFFLINE_FAILED)).filter { it.isNotBlank() }.distinct().joinToString(","))
        } } }.awaitAll() }
    }
    companion object { const val OFFLINE = "__fulltext"; const val OFFLINE_FAILED = "__fulltext_none"
        fun looksLikeFeed(body: String): Boolean { val t = body.trimStart()
            return t.startsWith("{") || (t.startsWith("<") && (t.contains("<rss") || t.contains("<feed") || t.contains("<RDF") || t.contains("\"version\""))) }
        data class Keyed(val id: String, val link: String, val media: String?)
        // Old id to new id. An item matches by its enclosure, else its link, and only when exactly one existing article
        // has that value (podcast feeds often give every episode the show's home page as link).
        fun rekeyPlan(have: List<Keyed>, incoming: List<Keyed>): Map<String, String> {
            fun unique(key: (Keyed) -> String?) = have.groupBy(key).filter { (k, v) -> !k.isNullOrEmpty() && v.size == 1 }.mapValues { it.value[0].id }
            val byMedia = unique { it.media }; val byLink = unique { it.link }; val haveIds = have.map { it.id }.toHashSet()
            val out = mutableMapOf<String, String>(); val taken = mutableSetOf<String>()
            for (n in incoming) { if (n.id in haveIds || n.id in taken) continue
                val from = n.media?.let { byMedia[it] } ?: byLink[n.link] ?: continue
                if (from in out) continue
                out[from] = n.id; taken += n.id }
            return out
        }
        // HTTP charset first, then the XML declaration (<?xml encoding="ISO-8859-1"?>), then UTF-8.
        fun decode(bytes: ByteArray, header: java.nio.charset.Charset?): String {
            val declared = Regex("""^\s*<\?xml[^>]*encoding\s*=\s*["']([\w.:-]+)["']""").find(String(bytes, 0, minOf(bytes.size, 200), Charsets.ISO_8859_1))?.groupValues?.get(1)
            val cs = header ?: declared?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
            return String(bytes, cs).removePrefix("﻿")
        }
        @Volatile private var instance: Pair<AppDatabase, OkHttpClient>? = null
        private fun shared(ctx: Context) = instance ?: synchronized(this) { instance ?: Pair(
            Room.databaseBuilder(ctx.applicationContext, AppDatabase::class.java, "blindrss.db")
                .addMigrations(object : androidx.room.migration.Migration(3, 4) {
                    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("ALTER TABLE feeds ADD COLUMN description TEXT NOT NULL DEFAULT ''")
                        db.execSQL("ALTER TABLE feeds ADD COLUMN siteTitle TEXT NOT NULL DEFAULT ''")
                        db.execSQL("ALTER TABLE filter_rules ADD COLUMN stop INTEGER NOT NULL DEFAULT 0")
                    }
                }).fallbackToDestructiveMigration().build(),
            OkHttpClient.Builder().cache(Cache(java.io.File(ctx.applicationContext.cacheDir, "http"), 50L * 1024 * 1024))
                .addNetworkInterceptor(org.blindrss.android.settings.FetchIdentity.archiveCredentialStripper).build()).also { instance = it } }
    }
}
