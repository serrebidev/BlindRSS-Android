package org.blindrss.android

import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody
import okio.Buffer
import org.blindrss.android.providers.CategoryPartialDeleteException
import org.blindrss.android.providers.GReaderProvider
import org.blindrss.android.providers.InoreaderProvider
import org.blindrss.android.providers.MinifluxProvider
import org.blindrss.android.providers.RemoteFeed
import org.blindrss.android.providers.categoryLabelRewrite
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

// Hosted category rename/delete (iOS parity): the provider change is
// preflighted, verified against a fresh subscription list, and rolled
// back when verification fails. Transports are fakes with server state.
class ProviderCategoryTest {

    @Test fun labelRewriteIsSegmentAware() {
        assertEquals("Gadgets", categoryLabelRewrite("Tech", "Tech", "Gadgets"))
        assertEquals("Gadgets / News", categoryLabelRewrite("Tech / News", "Tech", "Gadgets"))
        assertEquals("Tech / Gadgets", categoryLabelRewrite("Tech / News", "Tech / News", "Tech / Gadgets"))
        assertNull(categoryLabelRewrite("Other", "Tech", "Gadgets"))
        assertNull(categoryLabelRewrite("Tech", "Tech / News", "Gadgets"))
        assertNull(categoryLabelRewrite("Technology", "Tech", "Gadgets"))
    }

    @Test fun parseSubscriptionLabelsKeepsEveryLabel() {
        val raw = JSONObject().put("subscriptions", JSONArray()
            .put(JSONObject().put("id", "feed/1").put("categories", JSONArray()
                .put(JSONObject().put("label", "Tech")).put(JSONObject().put("label", "News"))))
            .put(JSONObject().put("id", "feed/2"))).toString()
        val map = GReaderProvider.parseSubscriptionLabels(raw)
        assertEquals(listOf("Tech", "News"), map["feed/1"])
        assertEquals(emptyList<String>(), map["feed/2"])
    }

    // A fake Google Reader server: subscription labels as state, the tag
    // endpoints mutate it (unless [frozen] makes every edit a silent no-op,
    // the bare-OK refusal the verification step exists to catch).
    open class FakeGReader(typeName: String = "Fake") : GReaderProvider("https://fake.example/reader/api/0", "u", "", typeName) {
        val labels = mutableMapOf<String, MutableList<String>>()
        val forms = mutableListOf<Pair<String, Map<String, String>?>>()
        var frozen = false

        private fun subsJson(): String {
            val arr = JSONArray()
            for ((id, labs) in labels) {
                val cats = JSONArray()
                labs.forEach { cats.put(JSONObject().put("id", "user/-/label/$it").put("label", it)) }
                arr.put(JSONObject().put("id", id).put("title", id).put("url", "https://example.com/$id").put("categories", cats))
            }
            return JSONObject().put("subscriptions", arr).toString()
        }

        override fun req(url: String, auth: Pair<String, String>?, method: String, body: RequestBody?, form: Map<String, String>?): String {
            forms += url to form
            return when {
                url.endsWith("/token") -> "tok"
                url.contains("/subscription/list") -> subsJson()
                url.contains("/rename-tag") -> {
                    if (!frozen) {
                        val old = form!!["s"]!!.removePrefix("user/-/label/")
                        val dest = form["dest"]!!.removePrefix("user/-/label/")
                        for ((_, labs) in labels) { val i = labs.indexOf(old); if (i >= 0) labs[i] = dest }
                    }
                    "OK"
                }
                url.contains("/disable-tag") -> {
                    if (!frozen) {
                        val old = form!!["s"]!!.removePrefix("user/-/label/")
                        for ((_, labs) in labels) labs.remove(old)
                    }
                    "OK"
                }
                url.contains("/subscription/edit") -> {
                    if (!frozen) form!!["a"]?.removePrefix("user/-/label/")?.let { lab ->
                        labels.getOrPut(form["s"]!!) { mutableListOf() }.let { if (lab !in it) it += lab } }
                    "OK"
                }
                else -> "OK"
            }
        }
    }

    private fun feed(id: String, category: String) = RemoteFeed(id, id, "https://example.com/$id", category)

    @Test fun greaderRenameVerifiedAgainstFreshList() = runBlocking {
        val p = FakeGReader()
        p.labels["feed/1"] = mutableListOf("Tech")
        p.labels["feed/2"] = mutableListOf("Tech / News")
        p.renameCategory("Tech", "Gadgets", listOf(feed("feed/1", "Tech"), feed("feed/2", "Tech / News")))
        assertEquals(listOf("Gadgets"), p.labels["feed/1"])
        assertEquals(listOf("Gadgets / News"), p.labels["feed/2"])
        val dests = p.forms.filter { it.first.contains("/rename-tag") }.map { it.second!!["dest"] }
        assertEquals(listOf("user/-/label/Gadgets", "user/-/label/Gadgets / News"), dests)
    }

    @Test fun greaderRenameRollsBackWhenServerRefuses() = runBlocking {
        val p = FakeGReader()
        p.labels["feed/1"] = mutableListOf("Tech")
        p.frozen = true
        val e = assertThrows(IOException::class.java) {
            runBlocking { p.renameCategory("Tech", "Gadgets", listOf(feed("feed/1", "Tech"))) }
        }
        assertTrue(e.message!!, e.message!!.contains("rolled back"))
        assertEquals(listOf("Tech"), p.labels["feed/1"])
    }

    @Test fun greaderRenameStaleMirrorChangesNothing() = runBlocking {
        val p = FakeGReader()
        p.labels["feed/1"] = mutableListOf("Other")
        val e = assertThrows(IOException::class.java) {
            runBlocking { p.renameCategory("Tech", "Gadgets", listOf(feed("feed/1", "Tech"))) }
        }
        assertTrue(e.message!!, e.message!!.contains("nothing was changed"))
        assertTrue(p.forms.none { it.first.contains("/rename-tag") })
    }

    @Test fun greaderRenameRefusesExistingDestination() = runBlocking {
        val p = FakeGReader()
        p.labels["feed/1"] = mutableListOf("Tech")
        p.labels["feed/9"] = mutableListOf("Gadgets")
        val e = assertThrows(IOException::class.java) {
            runBlocking { p.renameCategory("Tech", "Gadgets", listOf(feed("feed/1", "Tech"))) }
        }
        assertTrue(e.message!!, e.message!!.contains("already has a folder"))
        assertTrue(p.forms.none { it.first.contains("/rename-tag") })
    }

    @Test fun greaderDeleteVerifiedAndRolledBackOnRefusal() = runBlocking {
        val p = FakeGReader()
        p.labels["feed/1"] = mutableListOf("Tech")
        p.deleteCategory("Tech", listOf(feed("feed/1", "Tech")))
        assertEquals(emptyList<String>(), p.labels["feed/1"])
        assertTrue(p.forms.any { it.first.contains("/disable-tag") })

        val q = FakeGReader()
        q.labels["feed/1"] = mutableListOf("Tech")
        q.frozen = true
        val e = assertThrows(IOException::class.java) {
            runBlocking { q.deleteCategory("Tech", listOf(feed("feed/1", "Tech"))) }
        }
        assertTrue(e.message!!, e.message!!.contains("rolled back"))
        assertEquals(listOf("Tech"), q.labels["feed/1"])
    }

    @Test fun inoreaderRenameUsesBareDest() = runBlocking {
        val p = object : InoreaderProvider("token", "appid", "appkey", "") {
            val labels = mutableMapOf<String, MutableList<String>>()
            val dests = mutableListOf<String>()
            override fun req(url: String, auth: Pair<String, String>?, method: String, body: RequestBody?, form: Map<String, String>?): String {
                return when {
                    url.endsWith("/token") -> "tok"
                    url.contains("/subscription/list") -> {
                        val arr = JSONArray()
                        for ((id, labs) in labels) {
                            val cats = JSONArray()
                            labs.forEach { cats.put(JSONObject().put("label", it)) }
                            arr.put(JSONObject().put("id", id).put("title", id).put("url", "https://example.com/$id").put("categories", cats))
                        }
                        JSONObject().put("subscriptions", arr).toString()
                    }
                    url.contains("/rename-tag") -> {
                        dests += form!!["dest"]!!
                        val old = form["s"]!!.removePrefix("user/-/label/")
                        for ((_, labs) in labels) { val i = labs.indexOf(old); if (i >= 0) labs[i] = form["dest"]!! }
                        "OK"
                    }
                    else -> "OK"
                }
            }
        }
        p.labels["feed/1"] = mutableListOf("Tech")
        p.renameCategory("Tech", "Gadgets", listOf(feed("feed/1", "Tech")))
        assertEquals(listOf("Gadgets"), p.dests)
        assertEquals(listOf("Gadgets"), p.labels["feed/1"])
    }

    // A fake Miniflux server: categories and feed placements as state.
    class FakeMiniflux : MinifluxProvider("https://mf.example", "key") {
        val cats = mutableMapOf<Long, String>(1L to "Tech", 2L to "Uncategorized")
        val feedCats = mutableMapOf<String, Long>("11" to 1L, "12" to 1L)
        var failDelete = false
        private var nextId = 100L

        private fun bodyText(body: RequestBody?): String {
            if (body == null) return ""
            val buf = Buffer(); body.writeTo(buf); return buf.readUtf8()
        }

        override fun req(url: String, auth: Pair<String, String>?, method: String, body: RequestBody?, form: Map<String, String>?): String {
            val path = url.removePrefix("https://mf.example")
            return when {
                path == "/v1/categories" && method == "GET" -> {
                    val arr = JSONArray()
                    for ((id, title) in cats) arr.put(JSONObject().put("id", id).put("title", title))
                    arr.toString()
                }
                path == "/v1/categories" && method == "POST" -> {
                    val title = JSONObject(bodyText(body)).getString("title")
                    val id = nextId++
                    cats[id] = title
                    JSONObject().put("id", id).toString()
                }
                path.startsWith("/v1/categories/") && method == "PUT" -> {
                    cats[path.removePrefix("/v1/categories/").toLong()] = JSONObject(bodyText(body)).getString("title")
                    "{}"
                }
                path.startsWith("/v1/categories/") && method == "DELETE" -> {
                    if (failDelete) throw IOException("HTTP 500: no")
                    cats.remove(path.removePrefix("/v1/categories/").toLong())
                    "{}"
                }
                path.startsWith("/v1/feeds/") && method == "PUT" -> {
                    feedCats[path.removePrefix("/v1/feeds/")] = JSONObject(bodyText(body)).getLong("category_id")
                    "{}"
                }
                else -> "{}"
            }
        }
    }

    @Test fun minifluxRenameVerified() = runBlocking {
        val p = FakeMiniflux()
        p.renameCategory("Tech", "Gadgets", listOf(feed("11", "Tech"), feed("12", "Tech")))
        assertEquals("Gadgets", p.cats[1L])
    }

    @Test fun minifluxDeleteMovesFeedsThenDeletes() = runBlocking {
        val p = FakeMiniflux()
        p.deleteCategory("Tech", listOf(feed("11", "Tech"), feed("12", "Tech")))
        assertEquals(2L, p.feedCats["11"])
        assertEquals(2L, p.feedCats["12"])
        assertFalse(p.cats.containsValue("Tech"))
    }

    @Test fun minifluxDeletePartialWhenEmptyCategorySurvives() = runBlocking {
        val p = FakeMiniflux()
        p.failDelete = true
        val e = assertThrows(CategoryPartialDeleteException::class.java) {
            runBlocking { p.deleteCategory("Tech", listOf(feed("11", "Tech"))) }
        }
        assertTrue(e.message!!, e.message!!.contains("moved to Uncategorized"))
        assertEquals(2L, p.feedCats["11"]) // the feed is safe
        assertTrue(p.cats.containsValue("Tech")) // only the empty category is left
    }
}
