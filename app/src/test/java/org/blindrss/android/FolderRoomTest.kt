package org.blindrss.android

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.AppDatabase
import org.blindrss.android.data.ArticleEntity
import org.blindrss.android.data.FeedEntity
import org.blindrss.android.data.FilterRuleEntity
import org.blindrss.android.data.FolderPath
import org.blindrss.android.data.FolderStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

// Issue #8 branch operations against the real Room DAOs (in-memory):
// runtime migration of legacy path strings, create/rename/move/delete
// cascading to descendant feeds, article folder overrides and rule targets.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FolderRoomTest {
    private lateinit var db: AppDatabase
    private lateinit var store: FolderStore

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        store = FolderStore(db.feedDao(), db.articleDao(), db.miscDao())
    }

    @After fun tearDown() { if (::db.isInitialized) db.close() }

    private suspend fun addFeed(title: String, category: String): FeedEntity {
        val id = db.feedDao().insert(FeedEntity(url = "https://example.com/$title.xml", title = title, category = category))
        return db.feedDao().byId(id)!!
    }

    private suspend fun addArticle(id: String, feedId: Long, folder: String?) {
        db.articleDao().insertAll(listOf(ArticleEntity(id = id, feedId = feedId, title = id, url = "https://example.com/$id", folder = folder)))
    }

    private suspend fun feedCategory(title: String): String =
        db.feedDao().all().single { it.title == title }.category

    private suspend fun fails(block: suspend () -> Unit): Boolean {
        try { block(); return false } catch (_: IOException) { return true }
    }

    @Test fun ensureTreeMigratesLegacyStringsOnceAndBuildsRows() {
        runBlocking {
            val f = addFeed("A", "  News  /  Canada ")
            addArticle("a1", f.id, "News / Canada")
            store.ensureTree()
            assertEquals("News / Canada", feedCategory("A"))
            val paths = store.allRowPaths()
            assertTrue(listOf("News") in paths)
            assertTrue(listOf("News", "Canada") in paths)
            // idempotent: a second run changes nothing
            val before = db.miscDao().allCategories()
            store.ensureTree()
            assertEquals("News / Canada", feedCategory("A"))
            assertEquals(before.size, db.miscDao().allCategories().size)
        }
    }

    @Test fun createFolderMakesEmptyBranchesWithDuplicateLeafNames() {
        runBlocking {
            assertEquals(listOf("News"), store.createFolder(emptyList(), "News"))
            assertEquals(listOf("News", "Canada"), store.createFolder(listOf("News"), "Canada"))
            store.createFolder(emptyList(), "Sports")
            store.createFolder(listOf("Sports"), "Canada")
            val paths = store.allRowPaths()
            assertTrue(listOf("News", "Canada") in paths)
            assertTrue(listOf("Sports", "Canada") in paths)
            assertTrue(fails { store.createFolder(listOf("News"), "Canada") })
            assertTrue(fails { store.createFolder(listOf("Nope"), "Child") })
            assertTrue(fails { store.createFolder(emptyList(), "  ") })
        }
    }

    @Test fun renameBranchCascadesToDescendantFeedsArticlesAndRules() {
        runBlocking {
            val deep = addFeed("Deep", "News / Canada / Local")
            val direct = addFeed("Direct", "News / Canada")
            val other = addFeed("Other", "Sports / Canada")
            addArticle("a1", deep.id, "News / Canada / Local")
            addArticle("a2", direct.id, "News / Canada")
            db.miscDao().insertRule(FilterRuleEntity(name = "file", action = "move", target = "News / Canada / Local"))
            store.renameBranch(listOf("News", "Canada"), "North")
            assertEquals("News / North / Local", feedCategory("Deep"))
            assertEquals("News / North", feedCategory("Direct"))
            assertEquals("Sports / Canada", feedCategory("Other"))
            assertEquals("News / North / Local", db.articleDao().byId("a1")!!.folder)
            assertEquals("News / North", db.articleDao().byId("a2")!!.folder)
            assertEquals("News / North / Local", db.miscDao().ruleTargets().single())
            val paths = store.allRowPaths()
            assertTrue(listOf("News", "North", "Local") in paths)
            assertTrue(listOf("News", "Canada") !in paths)
            store.createFolder(listOf("News"), "Canada")
            assertTrue(fails { store.renameBranch(listOf("News", "North"), "Canada") })
            assertTrue(fails { store.renameBranch(listOf("Uncategorized"), "X") })
        }
    }

    @Test fun moveBranchReparentsSubtreeAndRejectsCyclesAndCollisions() {
        runBlocking {
            val deep = addFeed("Deep", "Tech / Phones / Android")
            addFeed("Top", "Tech")
            store.createFolder(emptyList(), "Work")
            assertEquals(listOf("Work", "Tech", "Phones", "Android"), store.moveBranch(listOf("Tech"), listOf("Work")))
            assertEquals("Work / Tech / Phones / Android", feedCategory("Deep"))
            // move back to top level: leaf kept, descendants follow
            assertEquals(listOf("Tech", "Phones", "Android"), store.moveBranch(listOf("Work", "Tech"), emptyList()))
            assertEquals("Tech / Phones / Android", feedCategory("Deep"))
            assertEquals("Tech", feedCategory("Top"))
            assertTrue(fails { store.moveBranch(listOf("Tech"), listOf("Tech", "Phones")) })
            assertTrue(fails { store.moveBranch(listOf("Tech"), listOf("Tech")) })
            assertTrue(fails { store.moveBranch(listOf("Tech"), listOf("Missing")) })
            assertTrue(fails { store.moveBranch(listOf("Uncategorized"), emptyList()) })
            store.createFolder(listOf("Work"), "Tech")
            assertTrue(fails { store.moveBranch(listOf("Tech"), listOf("Work")) })
        }
    }

    @Test fun deleteBranchReparentsChildrenAndSendsDirectFeedsToRoot() {
        runBlocking {
            val direct = addFeed("Direct", "News / Canada")
            val deep = addFeed("Deep", "News / Canada / Local")
            addArticle("a1", direct.id, "News / Canada")
            addArticle("a2", deep.id, "News / Canada / Local")
            val mapping = store.deleteBranch(listOf("News", "Canada"))
            assertEquals("Uncategorized", feedCategory("Direct"))
            assertEquals("News / Local", feedCategory("Deep"))
            assertEquals(null, db.articleDao().byId("a1")!!.folder)
            assertEquals("News / Local", db.articleDao().byId("a2")!!.folder)
            assertEquals(listOf("Uncategorized"), mapping[listOf("News", "Canada")])
            assertEquals(listOf("News", "Local"), mapping[listOf("News", "Canada", "Local")])
            val paths = store.allRowPaths()
            assertTrue(listOf("News", "Local") in paths)
            assertTrue(listOf("News", "Canada") !in paths)
            assertTrue(fails { store.deleteBranch(listOf("Uncategorized")) })
        }
    }

    @Test fun deleteBranchCollisionFallsBackToRootForWholeSubtree() {
        runBlocking {
            val deep = addFeed("Deep", "News / Canada / Local")
            val aunt = addFeed("Aunt", "News / Local")
            val direct = addFeed("Direct", "News / Canada")
            // deleting News/Canada would reparent Local to News/Local, taken
            store.deleteBranch(listOf("News", "Canada"))
            assertEquals("Uncategorized", feedCategory("Deep"))
            assertEquals("Uncategorized", feedCategory("Direct"))
            assertEquals("News / Local", feedCategory("Aunt"))
            assertTrue(store.allRowPaths().none { FolderPath.isAtOrUnder(it, listOf("News", "Canada")) })
        }
    }

    @Test fun literalSlashFolderSurvivesEnsureTreeUntouched() {
        runBlocking {
            val encoded = FolderPath.encode(listOf("News / Canada"))
            addFeed("Tricky", encoded)
            store.ensureTree()
            assertEquals(encoded, feedCategory("Tricky"))
            assertTrue(listOf("News / Canada") in store.allRowPaths())
            assertTrue(listOf("News", "Canada") !in store.allRowPaths())
        }
    }
}
