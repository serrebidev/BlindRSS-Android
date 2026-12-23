package org.blindrss.android.data
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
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
import org.blindrss.android.sync.NotifyItem
import org.blindrss.android.sync.NotifyPlanner
import java.util.concurrent.TimeUnit

class Repository(val ctx: Context) {
    // One database and one HTTP cache per process: the background worker builds its own Repository, and two Room
    // instances do not see each other's writes (lists would not update), two caches on one folder corrupt it.
    val db: AppDatabase = shared(ctx).first
    val feeds = db.feedDao(); val articles = db.articleDao(); val misc = db.miscDao()
    val folders = FolderStore(feeds, articles, misc)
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
    // Idempotent runtime migration of legacy "Parent / Child" strings to the
    // canonical escaped path form, plus folder-row repair (data/FolderTree.kt).
    suspend fun ensureFolderTree() = withContext(Dispatchers.IO) { folders.ensureTree() }
    // With a provider signed in, the feed is subscribed on the server; Fever (no subscribe API) stays local.
    suspend fun addFeed(urlInput: String, categoryInput: String = "Uncategorized", syncAfter: Boolean = true, localOnly: Boolean = false): FeedEntity = withContext(Dispatchers.IO) {
        val category = FolderPath.canonical(categoryInput)
        val url = resolveFeedUrl(urlInput)
        if (YouTubeAccountSync.isRecFeed(url)) throw java.io.IOException("That address is reserved for the YouTube recommendations feed")
        feeds.byUrl(url)?.let { existing ->
            if (syncAfter && category != "Uncategorized" && !existing.category.equals(category, ignoreCase = true)) {
                updateFeed(existing, existing.title, category, existing.url)
                return@withContext feeds.byId(existing.id) ?: throw java.io.IOException("This feed no longer exists")
            }
            return@withContext existing
        }
        val listing = MediaSites.listingKind(url) != null
        if (!listing && !localOnly) buildProvider()?.let { p ->
            // Providers are flat: they receive the plain display path and their
            // label comes back in the same form; canonical() re-escapes it.
            val providerCategory = FolderPath.display(category)
            val remote = if (p is MinifluxProvider) p.createOrFindFeed(url, providerCategory, moveExisting = syncAfter) else p.addFeed(url, providerCategory)
            remote?.let { rf ->
            if (syncAfter) syncWith(p) else { val rc = FolderPath.canonical(rf.category)
                feeds.insert(FeedEntity(url = rf.url.ifEmpty { url }, title = rf.title.ifEmpty { url }, category = rc, remoteId = rf.remoteId)); folders.ensurePath(FolderPath.decode(rc)) }
            (feeds.byRemoteId(rf.remoteId) ?: feeds.byUrl(url))?.let { return@withContext it } } }
        val parsed = if (listing) fetchListingFeed(url) else FeedParser.parse(fetchText(url), url)
        val id = feeds.insert(FeedEntity(url = url, title = parsed.title, category = category, description = parsed.description, siteTitle = parsed.title))
        folders.ensurePath(FolderPath.decode(category))
        val feed = feeds.byId(id)!!
        saveArticles(feed, parsed.articles); feed
    }
    suspend fun refreshFeed(feed: FeedEntity, notifyOut: MutableList<NotifyItem>? = null): Int = withContext(Dispatchers.IO) {
        // The YouTube recommendations feed is refreshed from the signed-in
        // account, never by fetching its reserved address.
        if (YouTubeAccountSync.isRecFeed(feed.url)) try { return@withContext refreshRecFeed() } catch (e: Exception) { org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.FETCH, feed.title, feed.url, e); throw e }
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
            val n = saveArticles(feed, parsed.articles, notifyOut = notifyOut)
            feeds.markSuccess(feed.id, System.currentTimeMillis(), parsed.title)
            feeds.updateMeta(feed.id, parsed.title, parsed.description); n
        } catch (e: Exception) { feeds.markFailure(feed.id, e.message, System.currentTimeMillis()); org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.FETCH, feed.title, feed.url, e); throw e }
    }
    // Feed properties. Provider feeds are renamed and moved on the server first, so the next sync keeps the change;
    // their address belongs to the server. A local feed's new address must answer with a feed before anything is saved.
    suspend fun updateFeed(f: FeedEntity, titleInput: String, categoryInput: String, urlInput: String) = withContext(Dispatchers.IO) {
        val title = titleInput.trim(); val category = FolderPath.canonical(categoryInput)
        if (title.isEmpty()) throw java.io.IOException("Title is required")
        val cur = feeds.byId(f.id) ?: throw java.io.IOException("This feed no longer exists")
        // The account feed's address is managed by the YouTube sign-in;
        // only its title and category can be edited here.
        if (YouTubeAccountSync.isRecFeed(cur.url)) {
            if (urlInput.trim() != cur.url) throw java.io.IOException("The YouTube recommendations feed address cannot be changed")
            feeds.update(cur.copy(title = title, category = category)); folders.ensurePath(FolderPath.decode(category)); return@withContext
        }
        cur.remoteId?.let { remote ->
            if (title != cur.title || category != cur.category) (buildProvider() ?: throw java.io.IOException("No provider signed in")).updateFeed(remote, cur.title, title, FolderPath.display(cur.category), FolderPath.display(category))
            feeds.update(cur.copy(title = title, category = category)); folders.ensurePath(FolderPath.decode(category)); return@withContext
        }
        val typed = urlInput.trim(); if (typed.isEmpty()) throw java.io.IOException("Feed address is required")
        if (typed == cur.url) { feeds.update(cur.copy(title = title, category = category)); folders.ensurePath(FolderPath.decode(category)); return@withContext }
        val url = resolveFeedUrl(typed)
        if (YouTubeAccountSync.isRecFeed(url)) throw java.io.IOException("That address is reserved for the YouTube recommendations feed")
        feeds.byUrl(url)?.takeIf { it.id != cur.id }?.let { throw java.io.IOException("Already subscribed at that address: ${it.title}") }
        val parsed = if (MediaSites.listingKind(url) != null) fetchListingFeed(url) else {
            val body = fetchText(url); if (!looksLikeFeed(body)) throw java.io.IOException("No feed found at $url"); FeedParser.parse(body, url) }
        // Label-sidecar rekeys are DataStore writes: apply them only after
        // the Room transaction commits, so a rollback cannot strand them.
        val labelMoves = db.withTransaction { val moves = adoptArticles(cur.id, url, parsed.articles)
            feeds.update(cur.copy(url = url, title = title, category = category, lastError = null, lastSuccessAt = System.currentTimeMillis(), consecutiveFailures = 0)); moves }
        for ((from, to) in labelMoves) settings.moveDeletedLabels(from, to)
        folders.ensurePath(FolderPath.decode(category))
        saveArticles(feeds.byId(cur.id)!!, parsed.articles)
    }
    // Article ids hash the feed address, so a moved feed would come back as all new. Articles (and deleted ones) that
    // the new address still lists keep their read, favorite, download, resume and chapter state under the new ids.
    // ponytail: the saved Up next queue keeps old ids; a moved episode drops out of it at the next launch.
    private suspend fun adoptArticles(feedId: Long, newUrl: String, parsed: List<ParsedArticle>): List<Pair<String, String>> {
        val incoming = parsed.map { Keyed(FeedParser.stableId(newUrl, it.guid), it.url, it.mediaUrl) }
        for ((from, to) in rekeyPlan(articles.byFeed(feedId).map { Keyed(it.id, it.url, it.mediaUrl) }, incoming)) {
            articles.rekey(from, to); misc.rekeyDownload(from, to); misc.rekeyPlayback(from, to); misc.rekeyChapters(from, to) }
        val labelMoves = mutableListOf<Pair<String, String>>()
        for ((from, to) in rekeyPlan(misc.deletedByFeed(feedId).map { Keyed(it.id, it.url, it.mediaUrl) }, incoming)) { misc.rekeyDeleted(from, to); labelMoves += from to to }
        return labelMoves
    }
    data class RefreshResult(val newArticles: Int, val toNotify: Int, val failedFeeds: Int, val localFeeds: Int, val providerError: String?, val nothingWorked: Boolean, val notifyItems: List<NotifyItem> = emptyList())
    // One refresh for the Refresh button and the background worker: local feeds 8 at a time, then the provider.
    // Provider-owned feeds (remoteId set) come only from the provider, never fetched directly, so nothing doubles.
    // manual: also asks the provider's server to fetch its feeds first (Miniflux), so new items appear on the next sync.
    suspend fun refreshAll(manual: Boolean = false): RefreshResult = withContext(Dispatchers.IO) {
        val local = feeds.all().filter { it.remoteId == null && !YouTubeAccountSync.isRecFeed(it.url) }; val gate = Semaphore(8)
        // Each feed collects its own notify items (concurrent inserts never share a list).
        val counts = coroutineScope { local.map { f -> async { gate.withPermit { try { val items = mutableListOf<NotifyItem>(); val n = refreshFeed(f, items); Triple(n, f.muted, items) } catch (_: Exception) { null } } } }.awaitAll() }
        var total = counts.sumOf { it?.first ?: 0 }
        val notifyItems = counts.flatMap { it?.third ?: emptyList() }.toMutableList()
        val p0 = buildProvider()
        if (manual) try { p0?.refreshServer() } catch (_: Exception) {}
        val err = p0?.let { p -> try { val (_, n, _) = syncWith(p, notifyItems); total += n; null } catch (e: Exception) { e.message ?: e.javaClass.simpleName } }
        // Optional periodic YouTube account refresh (opt-in setting):
        // recommendations, plus subscription import when that is enabled.
        // Failures are recorded for the account screen and never fail the
        // whole refresh; an expired sign-in is flagged once for the worker.
        if (settings.ytPeriodicSync.first() && settings.youtubeRefreshToken().isNotBlank()) {
            try { val r = syncYouTubeAccount(settings.ytImportEnabled.first()); total += r.recommendationsNew }
            catch (e: Exception) { recordYtFailure(e) } }
        automaticArchiveRecovery()
        trimFeeds()
        // Trim/retention may have deleted a just-inserted article before its
        // notification posts; keep only rows that survived.
        val survived = if (notifyItems.isEmpty()) emptyList() else { val ids = notifyItems.map { it.id }.chunked(500).flatMap { articles.existingIds(it) }.toHashSet(); notifyItems.filter { it.id in ids } }
        saveOfflineText()
        val failed = counts.count { it == null }
        RefreshResult(total, survived.size, failed, local.size, err, failed == local.size && (p0 == null || err != null) && (local.isNotEmpty() || p0 != null), survived)
    }
    // Settings > Sync > Keep per feed: drop the oldest beyond the limit, favorites always kept.
    // Retention by age (Settings > Sync) drops non-favorites older than the cutoff.
    private suspend fun trimFeeds() { val keep = settings.maxPerFeed.first(); if (keep > 0) for (f in feeds.all()) if (!YouTubeAccountSync.isRecFeed(f.url)) articles.trimFeed(f.id, keep)
        val days = settings.retentionDays.first(); if (days > 0) articles.deleteOlderThanExcludingRecs(System.currentTimeMillis() - days * 86_400_000L) }
    // Cookie-free fetch for Sky resolution only: the Podfollow link comes
    // from untrusted summary HTML, so it must never carry the user's site
    // clearance cookies (fetchFeed/fetchText attach them). HTTPS only, a
    // real per-call timeout, and a response size cap.
    private suspend fun skyFetch(url: String): String = withContext(Dispatchers.IO) {
        val uri = try { java.net.URI(url) } catch (_: Exception) { throw java.io.IOException("Bad Sky resolution URL") }
        if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank()) throw java.io.IOException("Sky resolution URL is not HTTPS: $url")
        val client = http.newBuilder().callTimeout(15, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", "BlindRSS").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url")
            val body = r.body ?: throw java.io.IOException("Empty response for $url")
            // Bounded stream read: the 2 MB cap must stop the download, not
            // merely reject an already-buffered body.
            val stream = body.byteStream(); val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
            while (true) { val n = stream.read(buf); if (n < 0) break; total += n
                if (total > 2_000_000) throw java.io.IOException("Response too large for $url"); out.write(buf, 0, n) }
            decode(out.toByteArray(), body.contentType()?.charset()) }
    }
    // Sky podcast media for one parsed batch, keyed by index into the batch:
    // resolved audio where the summary links a Podfollow series, nothing
    // where the enclosure is only an image. One resolver per batch caches
    // each series feed. Failures degrade to the unresolved decision and
    // never fail the refresh that carries the batch.
    private suspend fun skyMediaFor(parsed: List<ParsedArticle>): Map<Int, Pair<String?, String?>> {
        // Items whose summary links a Podfollow series resolve from the
        // hint. Podcast-shaped items without that link (Sky RSS carries an
        // image enclosure even for podcast articles) fall back to the
        // article page, capped per batch by articleFallbackIndexes so a
        // refresh never fetches a Sky story page per item. Everything else
        // merely loses an image enclosure (a thumbnail is not a playable
        // episode, so it must not reach the Podcasts list or the player).
        // The resolver reuses its once-per-series cache within the batch,
        // and every failure degrades to the unresolved decision above.
        val candidates = parsed.withIndex().filter { (_, p) ->
            SkyPodcast.isSkyNewsUrl(p.url) && !SkyPodcast.isAudioMedia(p.mediaUrl, p.mediaType) &&
                (SkyPodcast.isImageMedia(p.mediaUrl, p.mediaType) || SkyPodcast.podfollowUrl(p.content + "\n" + p.description) != null) }
        if (candidates.isEmpty()) return emptyMap()
        val fallback = SkyPodcast.articleFallbackIndexes(parsed).toHashSet()
        val resolver = SkyResolver { url -> skyFetch(url) }
        val out = mutableMapOf<Int, Pair<String?, String?>>()
        for ((idx, p) in candidates) {
            val hint = p.content + "\n" + p.description
            val resolved = when {
                SkyPodcast.podfollowUrl(hint) != null -> try { resolver.resolve(p.url, p.title, hint) } catch (_: Exception) { null }
                idx in fallback -> try { resolver.resolve(p.url, p.title, "") } catch (_: Exception) { null }
                else -> null
            }
            out[idx] = SkyPodcast.desiredMedia(p.mediaUrl, p.mediaType, resolved)
        }
        return out
    }
    private suspend fun saveArticles(feed: FeedEntity, all: List<ParsedArticle>, recovered: Boolean = false, notifyOut: MutableList<NotifyItem>? = null): Int {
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
        val skyMedia = try { skyMediaFor(parsed) } catch (_: Exception) { emptyMap() }
        val entities = parsed.withIndex().filter { (_, p) -> FeedParser.stableId(feed.url, p.guid) !in deleted && p.url !in synced }.mapNotNull { (idx, p) ->
            val media = skyMedia[idx] ?: (p.mediaUrl to p.mediaType)
            applyRules(ArticleEntity(FeedParser.stableId(feed.url, p.guid), feed.id, p.title, p.url, p.content, p.description, p.date, p.author, mediaUrl = media.first, mediaType = media.second, chaptersUrl = p.chaptersUrl), rules, feed.title)?.let { a ->
                // Quiet insertion: years of history must not alert as brand-new
                // episodes. Filter rules still ran first, delete rules included.
                if (!recovered) a else ArchiveRecovery.markRecovered(a) } }
        val rows = articles.insertAll(entities)
        // Backfill: insertAll IGNORE never heals a row stored before Sky
        // resolution existed (its image mediaUrl would survive forever).
        // Update media only, keyed by the stable id, so read/favorite/labels
        // and identity are untouched. Full parsed items carry the summary
        // the Podfollow link lives in; list rows truncate it away.
        for ((idx, desired) in skyMedia) { val p = parsed[idx]; val id = FeedParser.stableId(feed.url, p.guid)
            val existing = articles.byId(id) ?: continue
            if (existing.mediaUrl != desired.first || existing.mediaType != desired.second) articles.setMedia(id, desired.first, desired.second) }
        val inserted = entities.zip(rows).filter { (_, row) -> row != -1L }
        // Notify candidates flow only from a refresh (callers that pass a
        // list): first add, feed move and archive recovery pass none, and
        // recovered rows are excluded by the planner predicate anyway.
        if (notifyOut != null && !recovered) for ((a, _) in inserted) if (NotifyPlanner.isEligible(a, feed.muted)) notifyOut += NotifyPlanner.itemOf(a, feed.title)
        return inserted.size
    }
    // Filter rules run on every arriving article, from feeds and providers alike; null means "delete".
    // A rule's action may be an ordered comma-separated pipeline (desktop
    // semantics); a rule with stop set ends processing after it applies.
    private fun applyRules(start: ArticleEntity, rules: List<FilterRuleEntity>, feedTitle: String? = null): ArticleEntity? =
        RuleEngine.apply(start, rules, feedTitle)
    fun ruleMatches(r: FilterRuleEntity, a: ArticleEntity, feedTitle: String? = null): Boolean = RuleEngine.matches(r, a, feedTitle)
    // Delete behaviour setting: TOMBSTONE keeps a restorable copy in Deleted
    // Articles (default); PERMANENT keeps only a blank-title id marker in the
    // tombstone table — invisible in Deleted Articles (its query skips blank
    // titles) but still blocking resurrection on refresh; MOVE files the
    // article under a category instead of deleting it.
    suspend fun deleteArticle(row: ArticleEntity) {
        val a = articles.byId(row.id) ?: row // list rows carry no content; the trash copy needs it
        when (settings.deleteBehaviour.first()) {
            "MOVE" -> articles.setFolder(a.id, FolderPath.canonical(settings.deleteMoveTarget.first()))
            "PERMANENT" -> { misc.insertDeleted(DeletedArticleEntity(a.id, a.feedId, "", a.url)); settings.clearDeletedLabels(a.id); articles.deleteById(a.id); misc.deleteChapters(a.id); misc.deletePlayback(a.id); misc.deleteDownload(a.id) }
            else -> { misc.insertDeleted(DeletedArticleEntity(a.id, a.feedId, a.title, a.url, a.content, a.description, a.date, a.author, a.isRead, a.isFavorite, a.mediaUrl, a.mediaType)); settings.saveDeletedLabels(a.id, a.labels); articles.deleteById(a.id); misc.deleteChapters(a.id); misc.deletePlayback(a.id); misc.deleteDownload(a.id) }
        }
    }
    // Bulk delete (issue #16): one transaction, label sidecar maintained
    // exactly as deleteArticle above, MOVE target canonicalised (folders8).
    suspend fun deleteArticles(rows: List<ArticleEntity>): Triple<Int, List<String>, String> {
        val behaviour = settings.deleteBehaviour.first()
        val target = FolderPath.canonical(settings.deleteMoveTarget.first())
        val done = mutableListOf<String>()
        // DataStore label-sidecar writes are recorded here and applied only
        // after the Room transaction commits, so a rollback cannot strand a
        // sidecar entry for an article that was never deleted.
        val labelSaves = mutableListOf<Pair<String, String>>(); val labelClears = mutableListOf<String>()
        db.withTransaction {
            for (row in rows) {
                val a = articles.byId(row.id) ?: continue
                when (behaviour) {
                    "MOVE" -> articles.setFolder(a.id, target)
                    "PERMANENT" -> { misc.insertDeleted(DeletedArticleEntity(a.id, a.feedId, "", a.url)); labelClears += a.id; articles.deleteById(a.id); misc.deleteChapters(a.id); misc.deletePlayback(a.id); misc.deleteDownload(a.id) }
                    else -> { misc.insertDeleted(DeletedArticleEntity(a.id, a.feedId, a.title, a.url, a.content, a.description, a.date, a.author, a.isRead, a.isFavorite, a.mediaUrl, a.mediaType)); labelSaves += a.id to a.labels; articles.deleteById(a.id); misc.deleteChapters(a.id); misc.deletePlayback(a.id); misc.deleteDownload(a.id) }
                }
                done += a.id
            }
        }
        for ((id, labels) in labelSaves) settings.saveDeletedLabels(id, labels)
        for (id in labelClears) settings.clearDeletedLabels(id)
        return Triple(done.size, done, behaviour)
    }
    // Restoring also restores the labels saved beside the tombstone, so a
    // recovered episode comes back quiet and retention-exempt, not ordinary.
    suspend fun restoreDeleted(id: String) { val d = misc.deletedById(id) ?: return; val labels = settings.deletedLabels(id); articles.insertAll(listOf(ArticleEntity(d.id, d.feedId, d.title, d.url, d.content, d.description, d.date, d.author, d.isRead, d.isFavorite, d.mediaUrl, d.mediaType, labels = labels))); misc.purgeDeleted(id); settings.clearDeletedLabels(id) }
    suspend fun purgeDeletedArticle(id: String) { misc.purgeDeleted(id); settings.clearDeletedLabels(id) }
    suspend fun purgeAllDeletedArticles() { misc.purgeAllDeleted(); settings.clearAllDeletedLabels() }
    // Nested OPML import: folder outlines (including empty ones) become
    // folder rows, feeds land at their encoded path, and a feed already in
    // the library MOVES to the OPML folder instead of staying put (provider
    // feeds are moved on the server first, flat display path; a failed
    // provider move still leaves the local branch placement, which syncWith
    // preserves against flat providers).
    suspend fun importOpml(xml: String): org.blindrss.android.ImportCounts = withContext(Dispatchers.IO) {
        val tree = try { OpmlTree.parseTree(xml) } catch (ex: Exception) {
            org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.IMPORT, "OPML file", "", ex); throw ex }
        folders.ensureTree()
        folders.ensurePaths(OpmlTree.folderPaths(tree))
        var imported = 0; var alreadyPresent = 0; var failed = 0
        for (e in OpmlTree.flatten(tree)) {
            try {
                val target = FolderPath.canonical(e.category)
                val existing = feeds.byUrl(e.xmlUrl) ?: feeds.byUrl(FeedDiscovery.normalizeInput(e.xmlUrl))
                if (existing != null) {
                    var moved = false
                    if (existing.category != target) {
                        existing.remoteId?.let { rid -> try {
                            buildProvider()?.updateFeed(rid, existing.title, existing.title, FolderPath.display(existing.category), FolderPath.display(target))
                        } catch (_: Exception) { } }
                        feeds.update(existing.copy(category = target))
                        folders.ensurePath(FolderPath.decode(target))
                        moved = true
                    }
                    alreadyPresent++
                    org.blindrss.android.RssLog.log(ctx, org.blindrss.android.RssLogCategory.IMPORT, existing.title.ifBlank { e.title }, e.xmlUrl,
                        if (moved) "Already subscribed; moved to ${FolderPath.display(target)}" else "Already subscribed", success = true)
                } else {
                    // addFeed resolves the address first, so an already-known
                    // feed can surface here instead; move it like the direct
                    // lookup above (import is a reorganization, not a no-op).
                    val added = addFeed(e.xmlUrl, target, syncAfter = false)
                    if (added.category != target) feeds.update(added.copy(category = target))
                    imported++
                    org.blindrss.android.RssLog.log(ctx, org.blindrss.android.RssLogCategory.IMPORT, added.title.ifBlank { e.title }, e.xmlUrl, "Imported", success = true)
                }
            } catch (ex: Exception) {
                failed++
                org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.IMPORT, e.title, e.xmlUrl, ex)
            }
        }
        val counts = org.blindrss.android.ImportCounts(imported, alreadyPresent, failed)
        if (counts.imported + counts.alreadyPresent > 0) try { syncProvider() } catch (_: Exception) {}
        counts }
    // YouTube Takeout ZIP: subscriptions, playlists and watched channels
    // become subscriptions in the YouTube category.
    suspend fun importTakeout(zipBytes: ByteArray): Int { var n = 0
        for (e in Takeout.feedEntries(zipBytes)) { try {
            if (feeds.byUrl(FeedDiscovery.normalizeInput(e.feedUrl)) == null && feeds.byUrl(e.feedUrl) == null) {
                val added = addFeed(e.feedUrl, "YouTube", syncAfter = false); n++
                org.blindrss.android.RssLog.log(ctx, org.blindrss.android.RssLogCategory.IMPORT, added.title.ifBlank { e.title }, e.feedUrl, "Imported from YouTube Takeout", success = true)
            } else org.blindrss.android.RssLog.log(ctx, org.blindrss.android.RssLogCategory.IMPORT, e.title, e.feedUrl, "Already subscribed", success = true)
        } catch (ex: Exception) { org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.IMPORT, e.title, e.feedUrl, ex) } }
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
    // Hosted feeds are never refreshed directly: refreshAll's local path
    // skips remoteId feeds and syncWith only sees provider articles, so a
    // hosted podcast's live document named no lineage and earlier addresses
    // surfaced only if a Wayback snapshot happened to name them. Fetch each
    // playable hosted feed's own document once per sync: conditional (a 304
    // learns nothing), cookie-free (archive=true sends the user agent only,
    // as the desktop hosted path does), persisted through the same
    // rememberLineage merge, and gated by hostedLineageUrls (the unchanged
    // automatic-scan privacy gate on both the subscribed address and every
    // address the document names). A failure is swallowed per feed: lineage
    // learning must never fail a sync.
    private suspend fun learnHostedLineage(hosted: List<FeedEntity>) {
        try {
            val media = articles.mediaFeedIds().toHashSet()
            for (feed in hosted) {
                if (feed.id !in media || MediaSites.listingKind(feed.url) != null) continue
                try {
                    val xml = fetchFeed(feed.url, ifChanged = true, archive = true) ?: continue
                    ArchiveRecovery.hostedLineageUrls(xml, feed.url).takeIf { it.isNotEmpty() }?.let { rememberLineage(feed, it) }
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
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
        val category = FolderPath.canonical(settings.ytImportCategory.first())
        feeds.byUrl(url)?.let { return it }
        // A feed for a different account never survives an account switch.
        removeRecFeeds()
        val id = feeds.insert(FeedEntity(url = url, title = YouTubeAccountSync.REC_TITLE, category = category, description = "Recommendations from your signed-in YouTube account.", siteTitle = YouTubeAccountSync.REC_TITLE, muted = true))
        folders.ensurePath(FolderPath.decode(category))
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
            applyRules(base, rules, feed.title)?.let { a -> a.copy(labels = (a.labels.split(",") + "__yt_rec" + "__no_notify").filter { it.isNotBlank() }.distinct().joinToString(",")) } }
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
    // Expanded forum routes (Lemmy v3/v4, Discourse, Google Help): the
    // fetch lambda carries the user-agent only — never the stored site
    // cookies, which belong to other hosts — and Repository bounds every
    // response body. "" means unrecognized or unavailable: caller falls back.
    private suspend fun forumThreadHtml(t: ForumText.Target): String = when (t.kind) {
        ForumText.Kind.LEMMY -> ForumThreads.lemmyHtmlExpanded(t.origin, t.entityId, fetch = { u -> fetchForum(u) })
        ForumText.Kind.DISCOURSE -> ForumThreads.discourseHtmlExpanded(t.origin, t.entityId, fetch = { u -> fetchForum(u) })
        ForumText.Kind.GOOGLE_SUPPORT -> ForumThreads.googleSupportHtmlExpanded(t.jsonUrl) { u -> fetchForum(u) }
        else -> ""
    }
    private suspend fun fetchForum(url: String): String = withContext(Dispatchers.IO) {
        val (ua, _) = identity()
        http.newCall(Request.Builder().url(url).header("User-Agent", ua)
            .header("Accept", "application/json, text/html;q=0.9").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url")
            val stream = r.body?.byteStream() ?: return@use ""
            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
            while (true) { val n = stream.read(buf); if (n < 0) break; total += n
                if (total > 4_000_000) throw java.io.IOException("Response too large for $url"); out.write(buf, 0, n) }
            decode(out.toByteArray(), r.body?.contentType()?.charset())
        }
    }
    suspend fun openUrlArticle(url: String): Pair<String, String> = withContext(Dispatchers.IO) {
        // A forum link pasted/opened directly reads as its thread, same as a
        // feed article; unrecognized candidates fall through to extraction.
        ForumText.targetFor(url, "")?.let { t ->
            try { val thread = forumThreadHtml(t)
                if (thread.isNotBlank()) return@withContext ForumThreads.titleFromHtml(thread).ifBlank { url } to thread } catch (_: Exception) {}
        }
        val html = fetchArticleHtml(url)
        val title = try { org.jsoup.Jsoup.parse(html).title().trim() } catch (_: Exception) { "" }
        title.ifEmpty { url } to FullText.extract(html, url) }
    // Unsubscribes on the server first; if that fails the feed stays, so it cannot come back on the next sync.
    suspend fun deleteFeed(f: FeedEntity) = withContext(Dispatchers.IO) {
        f.remoteId?.let { id -> buildProvider()?.removeFeed(id, f.category) }
        // The feed's trashed articles leave tombstone rows plus a label
        // sidecar entry each; both must go with the feed, exactly as a
        // purge clears them (purgeDeletedArticle), or they leak forever.
        // Live articles deleted by deleteByFeed never had sidecar entries
        // (the sidecar is written only when an article is trashed), so no
        // label work is owed for them. Sidecar clears run after the Room
        // transaction commits, as in deleteArticles, so a rollback cannot
        // strand a label entry for a tombstone that still exists.
        val trashed = misc.deletedByFeed(f.id)
        db.withTransaction {
            for (d in trashed) {
                misc.deleteChapters(d.id); misc.deletePlayback(d.id); misc.deleteDownload(d.id)
                misc.purgeDeleted(d.id)
            }
            articles.deleteByFeed(f.id); feeds.delete(f)
        }
        for (d in trashed) settings.clearDeletedLabels(d.id)
    }
    suspend fun markFeedRead(f: FeedEntity) = withContext(Dispatchers.IO) { articles.markFeedRead(f.id); f.remoteId?.let { id -> try { buildProvider()?.markFeedRead(id) } catch (_: Exception) {} } }
    // Folder branch management (Categories screen), via FolderStore: paths
    // are encoded strings (legacy "A / B" also accepted), rename takes the new
    // LEAF name. All three cascade to descendant feeds, article folder
    // overrides and filter-rule targets. Provider feeds keep their local
    // placement; the next sync preserves a nested local path against a flat
    // provider category (syncWith).
    suspend fun renameCategory(old: String, newLeaf: String) = withContext(Dispatchers.IO) {
        val oldSegs = FolderPath.decode(old)
        propagateCategoryRename(oldSegs, newLeaf)
        val newSegs = folders.renameBranch(oldSegs, newLeaf)
        remapDeleteTarget(oldSegs, newSegs) }

    // Hosted branches change on the provider first and are verified there;
    // the local rewrite lands only after that succeeds, so a failure leaves
    // the local library unchanged (iOS parity). Local-only branches skip
    // this. The provider feeds in the branch are matched against a fresh
    // server subscription list: one missing there means the mirror is
    // stale and nothing changes anywhere.
    private suspend fun hostedBranchRefs(p: org.blindrss.android.providers.SyncProvider, segs: List<String>): List<org.blindrss.android.providers.RemoteFeed>? {
        val hosted = feeds.all().filter { it.remoteId != null && FolderPath.isAtOrUnder(FolderPath.decode(it.category), segs) }
        if (hosted.isEmpty()) return null
        if (FolderPath.isRoot(segs)) throw java.io.IOException("${p.typeName} has no Uncategorized folder to rename or delete. Change it on your server.")
        val branch = FolderPath.display(segs)
        val server = p.fetchFeeds().associateBy { it.remoteId }
        return hosted.map { f -> server[f.remoteId] ?: throw java.io.IOException("A feed in $branch is not on ${p.typeName} yet; sync first, nothing was changed") }
    }

    private suspend fun propagateCategoryRename(oldSegs: List<String>, newLeaf: String) {
        val p = buildProvider() ?: return
        val refs = hostedBranchRefs(p, oldSegs) ?: return
        val branch = FolderPath.display(oldSegs)
        val newBranch = FolderPath.display(oldSegs.dropLast(1) + FolderPath.sanitizeLeaf(newLeaf))
        // Inoreader folder names cannot contain slashes, so a nested
        // destination is refused before any network use (iOS parity).
        if (p is org.blindrss.android.providers.InoreaderProvider) for (r in refs) {
            val rewritten = org.blindrss.android.providers.categoryLabelRewrite(r.category, branch, newBranch)
            if (rewritten != null && rewritten.contains(" / "))
                throw java.io.IOException("Inoreader folder names cannot contain slashes, so $branch cannot be renamed to $newBranch there; nothing was changed")
        }
        p.renameCategory(branch, newBranch, refs)
    }
    suspend fun createFolder(parentPath: String, leaf: String): List<String> = withContext(Dispatchers.IO) {
        folders.createFolder(if (parentPath.isBlank()) emptyList() else FolderPath.decode(parentPath), leaf) }
    suspend fun moveFolder(old: String, newParentPath: String): List<String> = withContext(Dispatchers.IO) {
        val oldSegs = FolderPath.decode(old)
        val newSegs = folders.moveBranch(oldSegs, if (newParentPath.isBlank()) emptyList() else FolderPath.decode(newParentPath))
        remapDeleteTarget(oldSegs, newSegs); newSegs }
    suspend fun deleteCategory(name: String) = withContext(Dispatchers.IO) {
        val segs = FolderPath.decode(name)
        var partial: org.blindrss.android.providers.CategoryPartialDeleteException? = null
        val p = buildProvider()
        if (p != null) {
            val refs = hostedBranchRefs(p, segs)
            if (refs != null) {
                // Provider first, verified there; the local delete lands
                // only after that succeeds. A partial delete (feeds safe
                // in Uncategorized, empty folder left behind) still lands
                // locally to match the server, then the error surfaces.
                try { p.deleteCategory(FolderPath.display(segs), refs) }
                catch (e: org.blindrss.android.providers.CategoryPartialDeleteException) { partial = e }
            }
        }
        val mapping = folders.deleteBranch(segs)
        val cur = FolderPath.decode(settings.deleteMoveTarget.first())
        mapping[cur]?.let { settings.setDeleteBehaviour(settings.deleteBehaviour.first(), FolderPath.encode(it)) }
        partial?.let { throw it } }
    private suspend fun remapDeleteTarget(old: List<String>, newSegs: List<String>) {
        FolderPath.remap(FolderPath.decode(settings.deleteMoveTarget.first()), old, newSegs)
            ?.let { settings.setDeleteBehaviour(settings.deleteBehaviour.first(), FolderPath.encode(it)) } }
    suspend fun markAllRead() = withContext(Dispatchers.IO) { articles.markAllRead(); try { buildProvider()?.markAllRead() } catch (_: Exception) {} }
    suspend fun exportOpml(): String = withContext(Dispatchers.IO) {
        folders.ensureTree()
        val list = feeds.all().filter { !YouTubeAccountSync.isRecFeed(it.url) }.map { Triple(it.title, it.url, FolderPath.canonical(it.category)) }
        OpmlTree.writeNested(list, folders.allRowPaths()) }
    // fresh: skip the saved copy (the reader's Fetch again button).
    suspend fun fullText(a: ArticleEntity, fresh: Boolean = false): String {
        if (!fresh && OFFLINE in a.labels.split(",")) return a.content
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
                // Expanded routes (Lemmy v3/v4 paginated/cursored, Discourse,
                // Google Help) are validated thread documents: a recognized
                // thread wins on structure, not on the 200-char text gate.
                // "" (unrecognized candidate or fetch failure) falls through.
                val expanded = forumThreadHtml(t)
                if (expanded.isNotBlank()) return expanded
                // Member-only Groups.io archives: with an API key set, the
                // topic comes from api.groups.io instead of the public pages.
                if (t.kind == ForumText.Kind.GROUPS_IO) { val apiKey = settings.groupsioApiKey()
                    if (apiKey.isNotBlank()) { val apiHtml = GroupsIoApi.topicRef(t.jsonUrl)?.let { (_, topicId) ->
                        try { GroupsIoApi.messagesHtml(fetchJsonAuth(GroupsIoApi.messagesUrl(topicId), apiKey)) } catch (_: Exception) { "" } } ?: ""
                        if (FullText.plainLength(apiHtml) >= 200) return apiHtml } }
                if (t.kind == ForumText.Kind.REDDIT) { val first = fetchBoundedNoCookies(t.jsonUrl, 4_000_000) ?: throw java.io.IOException("Reddit fetch failed for ${t.jsonUrl}")
                    val thread = ForumText.redditHtmlExpanded(first) { u -> fetchBoundedNoCookies(u, 4_000_000) ?: throw java.io.IOException("Reddit fetch failed for $u") }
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
                    // Expanded kinds already failed validation/fetch above:
                    // fall through to article extraction instead of retrying
                    // through the unbounded cookie-bearing fetchJson.
                    ForumText.Kind.LEMMY, ForumText.Kind.DISCOURSE, ForumText.Kind.GOOGLE_SUPPORT ->
                        throw java.io.IOException("Forum thread route unavailable for ${t.jsonUrl}")
                    else -> listOf(fetchJson(t.jsonUrl)) + (t.commentsUrl?.let { listOf(fetchJson(it)) } ?: emptyList())
                }
                val thread = ForumText.buildHtml(payloads, t); if (FullText.plainLength(thread) >= 200) return thread } catch (_: Exception) {}
        }
        // A direct MP3 (or an episode with no page) has nothing to scrape, but
        // its ID3 tag often carries the complete show notes (desktop embedded_id3_metadata).
        val mp3 = when { Id3Notes.isMp3(a.url, null) -> a.url; a.url.isBlank() && Id3Notes.isMp3(a.mediaUrl, a.mediaType) -> a.mediaUrl; else -> null }
        if (mp3 != null) { val ua = identity().first
            return withContext(Dispatchers.IO) { Id3Notes.fetch(http, mp3, ua) }?.let { Id3Notes.toHtml(it) }
                ?: run { val err = java.io.IOException("This episode has no web page or show notes to read"); org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.FULL_TEXT, a.title, mp3, err); throw err } }
        // Blocked (HTTP error or bot check) or unreadable: desktop fallback chain.
        var fetchError: Exception? = null
        val html = try { fetchArticleHtml(a.url).also { if (FetchFallbacks.looksGated(it)) throw java.io.IOException("The site answered with a bot check") } } catch (e: Exception) { fetchError = e; null }
        var extracted = html?.let { FullText.extract(it, a.url) } ?: ""
        if (FullText.plainLength(extracted) < 200) { val ua = identity().first
            withContext(Dispatchers.IO) { FetchFallbacks.recover(http, a.url, ua) }?.let { if (FullText.plainLength(it) > FullText.plainLength(extracted)) extracted = it } }
        if (FullText.plainLength(extracted) < 200) { val err = fetchError ?: java.io.IOException("Could not extract article text from this page"); org.blindrss.android.RssLog.logFailure(ctx, org.blindrss.android.RssLogCategory.FULL_TEXT, a.title, a.url, err); throw err }
        return extracted
    }
    private suspend fun fetchArticleHtml(url: String): String = withContext(Dispatchers.IO) {
        val (ua, cookies) = identity()
        http.newCall(Request.Builder().url(url).identity(url, ua, cookies)
            .header("Accept", "text/html,application/xhtml+xml").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); r.body?.string() ?: "" }
    }
    // Streamed bounded body read: the cap stops the download instead of
    // rejecting an already-buffered body. Used by the JSON API fetches.
    private fun readBounded(body: okhttp3.ResponseBody?, maxBytes: Int, url: String): String {
        val stream = body?.byteStream() ?: return ""
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
        while (true) { val n = stream.read(buf); if (n < 0) break; total += n
            if (total > maxBytes) throw java.io.IOException("Response too large for $url"); out.write(buf, 0, n) }
        return out.toString("UTF-8")
    }
    // Authenticated JSON API (Groups.io): Bearer API key, no site cookies.
    private suspend fun fetchJsonAuth(url: String, bearer: String): String = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $bearer")
            .header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); readBounded(r.body, 4_000_000, url) }
    }
    // JSON APIs (Reddit, Lemmy) with the same identity as article pages.
    private suspend fun fetchJson(url: String): String = withContext(Dispatchers.IO) {
        val (ua, cookies) = identity()
        http.newCall(Request.Builder().url(url).identity(url, ua, cookies)
            .header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code} for $url"); readBounded(r.body, 4_000_000, url) }
    }
    // yt-dlp is blocking; its info JSON plus the subtitle track become the article.
    // Caption candidates are tried in ranked order for the real interface
    // locale; a failed track falls through to the next. Caption fetches are
    // cookie-free, host-checked and size-bounded (the URL is remote JSON).
    private suspend fun youtubeArticleHtml(pageUrl: String): String = withContext(Dispatchers.IO) {
        val rawInfo = org.blindrss.android.playback.Ytdl.infoJsonBlocking(ctx, pageUrl)
        // Comment completeness: one bounded retry + union by id when the
        // first fetch came back short (desktop parity, YoutubeText).
        val info = YoutubeText.completeComments(rawInfo) {
            org.blindrss.android.playback.Ytdl.commentsJsonBlocking(ctx, pageUrl) }
        val locale = try { ctx.resources.configuration.locales[0]?.toLanguageTag() ?: "" } catch (_: Exception) { "" }
            .ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        var lines: List<Pair<Long, String>> = emptyList()
        for (cand in YoutubeText.subtitleCandidates(info, locale).take(6)) {
            if (!YoutubeText.captionUrlAllowed(cand.url)) continue
            val body = try { fetchBoundedNoCookies(cand.url, 2_000_000) } catch (_: Exception) { null } ?: continue
            lines = if (cand.ext == "vtt") YoutubeText.transcriptLinesVtt(body)
                else YoutubeText.transcriptLines(body).ifEmpty { YoutubeText.transcriptLinesVtt(body) }
            if (lines.isNotEmpty()) break
        }
        YoutubeText.buildHtml(info, lines)
    }
    // Cookie-free bounded GET (caption tracks, chapter JSON): only a
    // User-Agent, HTTPS only (a feed-supplied chapters URL must not reach a
    // private LAN address over plaintext), body capped at [maxBytes].
    private suspend fun fetchBoundedNoCookies(url: String, maxBytes: Int): String? = withContext(Dispatchers.IO) {
        val u = try { java.net.URI(url) } catch (_: Exception) { return@withContext null }
        if (!u.scheme.equals("https", true) || u.host.isNullOrBlank()) return@withContext null
        val ua = identity().first
        http.newCall(Request.Builder().url(url).header("User-Agent", ua).header("Accept", "application/json, text/vtt, */*;q=0.1").build()).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.byteStream()?.use { input ->
                val buf = java.io.ByteArrayOutputStream(); val chunk = ByteArray(8192); var total = 0
                while (true) { val n = input.read(chunk); if (n < 0) break; total += n; if (total > maxBytes) return@use null; buf.write(chunk, 0, n) }
                buf.toString("UTF-8")
            }
        }
    }
    // Chapter sources in order: linked Podcasting 2.0 JSON (cookie-free,
    // bounded), YouTube chapters (InnerTube watch-next, then a light yt-dlp
    // call), then embedded ID3/MP4/Ogg/FLAC chapters (downloaded file
    // first, else bounded ranged reads).
    // The winning source and check time persist in ChapterStore: fresh rows
    // are kept 15 minutes; a "none" result is retried after 7 days or when
    // the source changes, instead of refetching on every play.
    suspend fun ensureChapters(a: ArticleEntity): List<ChapterEntity> {
        val existing = misc.chapters(a.id)
        val sourceKey = a.chaptersUrl ?: a.mediaUrl ?: a.url
        val meta = org.blindrss.android.playback.ChapterStore.load(ctx, a.id)
        val now = System.currentTimeMillis()
        if (!org.blindrss.android.playback.ChapterFreshness.shouldLoad(existing.isNotEmpty(), meta?.source, meta?.sourceKey, meta?.checkedAtMs ?: 0L, sourceKey, now)) return existing
        var pairs: List<Pair<Long, String>> = emptyList(); var source = "none"
        val linked = a.chaptersUrl
        if (linked != null && pairs.isEmpty()) {
            val body = try { fetchBoundedNoCookies(linked, 1_000_000) } catch (_: Exception) { null }
            if (body != null) { val parsed = PodcastChapterJson.parse(body); if (parsed.isNotEmpty()) { pairs = parsed; source = "linked" } }
        }
        if (pairs.isEmpty() && YoutubeText.isVideoUrl(a.url)) {
            // InnerTube watch-next chapters first (the desktop order: no
            // yt-dlp run, works on every device), yt-dlp as its fallback.
            try { val parsed = withContext(Dispatchers.IO) { org.blindrss.android.playback.YouTubeInnertube.chapters(a.url) }
                if (parsed.isNotEmpty()) { pairs = parsed; source = "youtube" } } catch (_: Exception) {}
            if (pairs.isEmpty() && org.blindrss.android.playback.Ytdl.supported()) {
                try { val info = withContext(Dispatchers.IO) { org.blindrss.android.playback.Ytdl.chaptersInfoJsonBlocking(ctx, a.url) }
                    val parsed = YoutubeText.chapters(info); if (parsed.isNotEmpty()) { pairs = parsed; source = "youtube" } } catch (_: Exception) {}
            }
        }
        if (pairs.isEmpty()) {
            val local = misc.download(a.id)?.filePath?.let { java.io.File(it) }?.takeIf { it.exists() }
            val parsed = withContext(Dispatchers.IO) {
                when {
                    local != null -> EmbeddedChapters.chaptersFromLocalFile(local, EmbeddedChapters.isMp4(local.path, a.mediaType))
                    a.mediaUrl != null && Id3Notes.isMp3(a.mediaUrl, a.mediaType) -> EmbeddedChapters.fetchId3Chapters(http, a.mediaUrl, identity().first)
                    a.mediaUrl != null && EmbeddedChapters.isMp4(a.mediaUrl, a.mediaType) -> EmbeddedChapters.fetchMp4Chapters(http, a.mediaUrl, identity().first)
                    a.mediaUrl != null && EmbeddedChapters.isOggOrFlac(a.mediaUrl, a.mediaType) -> EmbeddedChapters.fetchVorbisChapters(http, a.mediaUrl, identity().first)
                    else -> emptyList()
                }
            }
            if (parsed.isNotEmpty()) { pairs = parsed; source = "embedded" }
        }
        pairs = org.blindrss.android.playback.ChapterLogic.normalize(pairs)
        org.blindrss.android.playback.ChapterStore.save(ctx, a.id, source, sourceKey, now)
        if (pairs.isEmpty()) return existing
        val rows = org.blindrss.android.playback.ChapterFreshness.toEntities(a.id, pairs)
        misc.deleteChapters(a.id); misc.insertChapters(rows)
        return rows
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
    private suspend fun syncWith(p: SyncProvider, notifyOut: MutableList<NotifyItem>? = null): Triple<Int, Int, Int> {
        flushOutbox(p)
        val remoteFeeds = p.fetchFeeds(); val remoteIds = remoteFeeds.map { it.remoteId }.toSet()
        for (f in feeds.all()) if (f.remoteId != null && f.remoteId !in remoteIds) { articles.deleteByFeed(f.id); feeds.delete(f) }
        for (rf in remoteFeeds) {
            val cur = feeds.byRemoteId(rf.remoteId) ?: feeds.byUrl(rf.url)
            // Flat providers cannot represent a local branch: when the local
            // path is nested and the provider's is a single segment, keep the
            // local placement instead of flattening it on every sync. A
            // provider path that itself decodes nested ("A / B") still wins.
            val remoteSegs = FolderPath.decode(rf.category)
            if (cur == null) feeds.insert(FeedEntity(url = rf.url, title = rf.title, category = FolderPath.encode(remoteSegs), remoteId = rf.remoteId))
            else {
                val localSegs = FolderPath.decode(cur.category)
                val keepLocal = localSegs.size > 1 && remoteSegs.size == 1 && !FolderPath.isRoot(localSegs)
                val next = cur.copy(remoteId = rf.remoteId, title = rf.title.ifBlank { cur.title },
                    category = if (keepLocal) FolderPath.encode(localSegs) else FolderPath.encode(remoteSegs))
                if (next != cur) feeds.update(next)
            }
        }
        folders.ensurePaths(remoteFeeds.map { FolderPath.decode(it.category) })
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
            val a = applyRules(ArticleEntity(id, feed.id, ra.title, ra.url, ra.content, "", ra.date, ra.author, ra.isRead, ra.isFavorite, ra.mediaUrl, remoteId = ra.remoteId), rules, feed.title) ?: continue
            if (articles.insertAll(listOf(a)).firstOrNull() != -1L) { added++
                // Same predicate as direct refresh: muted, already-read (on the
                // server or by a mark_read rule), __no_notify and __archive stay quiet.
                if (NotifyPlanner.isEligible(a, feed.muted)) notifyOut?.add(NotifyPlanner.itemOf(a, feed.title)) else quiet++ }
        }
        // Items read elsewhere drop out of the server's unread list; mirror that here.
        p.unreadIds()?.let { unread -> articles.unreadRemote().filter { it.feedId in owned && it.remoteId !in unread && it.id !in pending }.map { it.id }.chunked(500).forEach { articles.markRead(it) } }
        learnHostedLineage(byRemote.values.toList())
        p.nextCursor?.let { settings.setMinifluxCursor(it) }
        return Triple(remoteFeeds.size, added, quiet)
    }
    // Provider clients do blocking HTTP, so every call leaves the main thread.
    // Only articles of feeds the current provider owns; ids from an earlier provider mean nothing to this one.
    private suspend fun remoteOf(a: ArticleEntity): String? = a.remoteId?.takeIf { feeds.byId(a.feedId)?.remoteId != null }
    // Read/favorite changes go through an outbox: sent now when online, kept and retried on every sync when not.
    suspend fun pushRead(a: ArticleEntity, read: Boolean) = queue("R", a, read)
    suspend fun pushFavorite(a: ArticleEntity, fav: Boolean) = queue("F", a, fav)
    // Bulk push (issue #16): one outbox edit for the whole set and one flush
    // attempt, instead of an outbox edit plus a provider build per article.
    // Providers mostly accept one id per call, so the flush still sends per
    // entry; offline entries stay queued and win over server state on the
    // next sync, exactly like the per-article path. Returns (queued, sent).
    suspend fun pushReadBulk(items: List<ArticleEntity>, read: Boolean): Pair<Int, Int> = pushBulk("R", items, read)
    suspend fun pushFavoriteBulk(items: List<ArticleEntity>, fav: Boolean): Pair<Int, Int> = pushBulk("F", items, fav)
    private suspend fun pushBulk(kind: String, items: List<ArticleEntity>, value: Boolean): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val ids = items.mapNotNull { a -> if (remoteOf(a) != null) a.id else null }.toSet()
        if (ids.isEmpty()) return@withContext 0 to 0
        settings.editOutbox { box -> org.blindrss.android.ui.ArticleOutbox.apply(box, kind, ids, value) }
        val sent = try { val p = buildProvider(); if (p == null) 0 else flushOutbox(p) } catch (_: Exception) { 0 }
        ids.size to sent
    }
    private suspend fun queue(kind: String, a: ArticleEntity, value: Boolean) = withContext(Dispatchers.IO) {
        remoteOf(a) ?: return@withContext
        settings.editOutbox { box -> box.filterNot { it.startsWith("$kind|${a.id}|") }.toSet() + "$kind|${a.id}|${if (value) 1 else 0}" }
        try { flushOutbox(buildProvider() ?: return@withContext) } catch (_: Exception) {}
    }
    // Stops at the first failure (usually offline); entries whose article is gone are dropped.
    // Returns how many entries were actually sent to the provider.
    private suspend fun flushOutbox(p: SyncProvider): Int {
        var sent = 0
        for (entry in settings.outbox.first()) {
            val (kind, id, value) = entry.split("|").takeIf { it.size == 3 } ?: run { settings.editOutbox { it - entry }; null } ?: continue
            val remote = articles.byId(id)?.let { remoteOf(it) }
            try { if (remote != null) { if (kind == "R") p.setRead(remote, value == "1") else p.setFavorite(remote, value == "1"); sent++ } } catch (_: Exception) { return sent }
            settings.editOutbox { it - entry }
        }
        return sent
    }
    suspend fun saveToIntegrations(a: ArticleEntity) = withContext(Dispatchers.IO) {
        val id = remoteOf(a) ?: throw java.io.IOException("This article is not from your provider")
        (buildProvider() ?: throw java.io.IOException("No provider signed in")).saveToIntegrations(id)
    }
    // Settings > Reading > Save full text: up to 50 unread articles from the last 7 days per refresh, newest first. Text goes into content,
    // tagged so the reader uses it offline; failures are tagged too so they are not retried every refresh.
    private suspend fun saveOfflineText() {
        if (!settings.saveFullText.first()) return
        coroutineScope { articles.offlineCandidates(50, System.currentTimeMillis() - 7L * 86_400_000).filter { wantsSavedFullText(it) }.map { a -> async { fullTextGate.withPermit {
            storeFullText(a.id, try { fullText(a) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null })
        } } }.awaitAll() }
    }
    private val fullTextGate = Semaphore(4)
    // Saves fetched full text into content, so list rows speak the whole article (their label reads content).
    // Kept only when longer than the feed text; failures are tagged so they are not retried.
    suspend fun storeFullText(id: String, text: String?) {
        val a = articles.byId(id) ?: return
        val feedText = a.content.ifBlank { a.description }
        val better = text != null && FullText.plainLength(text) > FullText.plainLength(feedText)
        val labels = a.labels.split(",").filter { it.isNotBlank() && it != OFFLINE && it != OFFLINE_FAILED } + (if (text != null) OFFLINE else OFFLINE_FAILED)
        articles.setContent(id, if (better) text!! else feedText, labels.joinToString(","))
    }
    // A list row on screen with Save full text on: fetch its full text once, like the refresh batch,
    // for articles the batch skips (read, older than 7 days, past the 50 per refresh). Returns the updated row.
    suspend fun rowFullText(id: String): ArticleEntity? {
        if (!settings.saveFullText.first()) return null
        val a = articles.byId(id)?.takeIf { wantsSavedFullText(it) } ?: return null
        fullTextGate.withPermit {
            val text = try { fullText(a) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            storeFullText(id, text)
        }
        return articles.byId(id)
    }
    companion object { const val OFFLINE = "__fulltext"; const val OFFLINE_FAILED = "__fulltext_none"
        // Not yet tried, a web page, not YouTube, and no playable enclosure (an image enclosure is only a thumbnail).
        fun wantsSavedFullText(a: ArticleEntity): Boolean { val l = a.labels.split(",")
            return OFFLINE !in l && OFFLINE_FAILED !in l && a.url.startsWith("http") && !a.url.contains("youtube.com") && !a.url.contains("youtu.be") &&
                (a.mediaUrl.isNullOrBlank() || SkyPodcast.isImageMedia(a.mediaUrl, a.mediaType)) }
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
                }, MIGRATION_4_5).fallbackToDestructiveMigration().build(),
            OkHttpClient.Builder().cache(Cache(java.io.File(ctx.applicationContext.cacheDir, "http"), 50L * 1024 * 1024))
                .addNetworkInterceptor(org.blindrss.android.settings.FetchIdentity.archiveCredentialStripper)
                .addNetworkInterceptor(org.blindrss.android.settings.FetchIdentity.crossHostCredentialStripper).build()).also { instance = it } }
    }
}
