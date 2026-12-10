package org.blindrss.android

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.blindrss.android.data.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// Issue #3: v4 -> v5 migration SQL against a v4-shaped database (schemas are
// not exported, so MigrationTestHelper cannot be used; the ALTER list and the
// legacy-JSON conversion are the exact ones MIGRATION_4_5 runs), plus DAO
// ordering: displayed order (position) is the application order.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RulesRoomTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test fun migrationAltersConvertLegacyRowsAndSeedPositions() {
        val raw = SQLiteDatabase.openOrCreateDatabase(":memory:", null)
        try {
            raw.execSQL("CREATE TABLE smart_folders (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL, query TEXT NOT NULL DEFAULT '', field TEXT NOT NULL DEFAULT 'title', op TEXT NOT NULL DEFAULT 'contains', value TEXT NOT NULL DEFAULT '')")
            raw.execSQL("CREATE TABLE filter_rules (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL, field TEXT NOT NULL DEFAULT 'title', op TEXT NOT NULL DEFAULT 'contains', value TEXT NOT NULL DEFAULT '', action TEXT NOT NULL DEFAULT 'mark_read', target TEXT, enabled INTEGER NOT NULL DEFAULT 1, stop INTEGER NOT NULL DEFAULT 0)")
            raw.execSQL("INSERT INTO smart_folders (name, field, op, value) VALUES ('News', 'title', 'contains', 'spo''rt')")
            raw.execSQL("INSERT INTO smart_folders (name, field, op, value) VALUES ('Odd', 'bogus', 'bogus', 'x')")
            raw.execSQL("INSERT INTO filter_rules (name, field, op, value, action, target, enabled, stop) VALUES ('First', 'author', 'starts_with', 'Ada', 'mark_read', NULL, 1, 0)")
            raw.execSQL("INSERT INTO filter_rules (name, field, op, value, action, target, enabled, stop) VALUES ('Second', 'title', 'contains', '50%_off', 'move,label', 'Archive', 1, 1)")
            raw.execSQL("INSERT INTO filter_rules (name, field, op, value, action, target, enabled, stop) VALUES ('Off', 'url', 'contains', 'spam', 'delete', NULL, 0, 0)")

            for (sql in SchemaMigrations.ALTERS_V4_V5) raw.execSQL(sql)

            // Same conversion loop MIGRATION_4_5 runs (ORDER BY id, positions
            // 0..n-1), driven here over the raw database.
            for (table in listOf("smart_folders", "filter_rules")) {
                val rows = mutableListOf<List<Any>>()
                raw.query(table, arrayOf("id", "field", "op", "value"), null, null, null, null, "id").use { c ->
                    while (c.moveToNext()) rows += listOf(c.getLong(0), c.getString(1), c.getString(2), c.getString(3))
                }
                rows.forEachIndexed { i, r ->
                    raw.execSQL(
                        "UPDATE $table SET conditionsJson = ?, position = ? WHERE id = ?",
                        arrayOf<Any>(SchemaMigrations.legacyGroupJson(r[1] as String, r[2] as String, r[3] as String), i.toLong(), r[0])
                    )
                }
            }

            fun columns(table: String): Set<String> {
                val out = mutableSetOf<String>()
                raw.rawQuery("PRAGMA table_info($table)", null).use { c -> while (c.moveToNext()) out += c.getString(1) }
                return out
            }
            assertTrue(columns("smart_folders").containsAll(listOf("matchMode", "conditionsJson", "position")))
            assertTrue(columns("filter_rules").containsAll(listOf("matchMode", "conditionsJson", "position", "labelTarget")))

            fun folderRow(id: Long): Triple<String, String, Int> {
                raw.query("smart_folders", arrayOf("conditionsJson", "matchMode", "position", "value"), "id = ?", arrayOf(id.toString()), null, null, null).use { c ->
                    assertTrue(c.moveToFirst())
                    return Triple(c.getString(0), c.getString(1), c.getInt(2))
                }
            }
            val (json1, mode1, pos1) = folderRow(1)
            assertEquals("all", mode1); assertEquals(0, pos1)
            assertEquals(ConditionGroup("all", listOf(Condition("title", "contains", "spo'rt"))), decodeGroup(json1))
            val (json2, _, pos2) = folderRow(2)
            assertEquals(1, pos2)
            assertEquals(Condition("title", "contains", "x"), decodeGroup(json2).conditions.single())

            raw.query("filter_rules", arrayOf("name", "conditionsJson", "position", "stop", "enabled"), null, null, null, null, "position").use { c ->
                val names = mutableListOf<String>(); val positions = mutableListOf<Int>()
                var stopOfSecond = -1; var enabledOfThird = -1
                while (c.moveToNext()) {
                    names += c.getString(0); positions += c.getInt(2)
                    if (c.getString(0) == "Second") stopOfSecond = c.getInt(3)
                    if (c.getString(0) == "Off") enabledOfThird = c.getInt(4)
                }
                assertEquals(listOf("First", "Second", "Off"), names)
                assertEquals(listOf(0, 1, 2), positions)
                assertEquals(1, stopOfSecond); assertEquals(0, enabledOfThird)
            }
            // Legacy columns survive untouched for the fallback path.
            raw.query("filter_rules", arrayOf("target"), "name = 'Second'", null, null, null, null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals("Archive", c.getString(0))
            }
        } finally {
            raw.close()
        }
    }

    @Test fun observedAndEnabledRulesFollowPositionOrder() {
        runBlocking {
            val misc = db.miscDao()
            val g = encodeGroup(ConditionGroup("all", listOf(Condition("title", "contains", "x"))))
            misc.insertRule(FilterRuleEntity(name = "third", conditionsJson = g, position = 2))
            misc.insertRule(FilterRuleEntity(name = "first", conditionsJson = g, position = 0))
            val off = FilterRuleEntity(name = "second-off", conditionsJson = g, position = 1, enabled = false)
            misc.insertRule(off)
            assertEquals(listOf("first", "second-off", "third"), misc.observeRules().first().map { it.name })
            assertEquals(listOf("first", "third"), misc.enabledRules().map { it.name })
            // Reorder (as the editor's Move up/down does) and re-read.
            val all = misc.observeRules().first()
            all.forEachIndexed { i, r -> misc.setRulePosition(r.id, all.size - 1 - i) }
            assertEquals(listOf("third", "second-off", "first"), misc.observeRules().first().map { it.name })
            assertEquals(listOf("third", "first"), misc.enabledRules().map { it.name })
        }
    }

    @Test fun updateRuleAndSmartFolderPersistEditsAndOrder() {
        runBlocking {
            val misc = db.miscDao()
            misc.insertRule(FilterRuleEntity(name = "before", position = 0))
            val rule = misc.observeRules().first().single()
            val group = ConditionGroup("any", listOf(Condition("author", "contains", "Ada"), Condition("read", "equals", "true")))
            misc.updateRule(rule.copy(name = "after", matchMode = "any", conditionsJson = encodeGroup(group), enabled = false, stop = true))
            val edited = misc.observeRules().first().single()
            assertEquals("after", edited.name)
            assertEquals(group, edited.group())
            assertFalse(edited.enabled); assertTrue(edited.stop)
            assertTrue(misc.enabledRules().isEmpty())

            misc.insertSmart(SmartFolderEntity(name = "zeta", position = 1))
            misc.insertSmart(SmartFolderEntity(name = "alpha", position = 0))
            assertEquals(listOf("alpha", "zeta"), misc.observeSmart().first().map { it.name })
            val folder = misc.observeSmart().first().first()
            misc.updateSmart(folder.copy(name = "renamed"))
            assertEquals("renamed", misc.observeSmart().first().first().name)
        }
    }

}
