package org.blindrss.android.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// Room v4 -> v5 (issue #3): compound Smart Folders and ordered filter rules.
//
// New columns (the backup slice serializes these directly):
// - smart_folders.matchMode     TEXT NOT NULL DEFAULT 'all'   ("all" or "any")
// - smart_folders.conditionsJson TEXT NOT NULL DEFAULT ''     JSON group; '' = legacy columns
// - smart_folders.position      INTEGER NOT NULL DEFAULT 0    display order
// - filter_rules.matchMode / conditionsJson / position        same meaning
// - filter_rules.labelTarget    TEXT (nullable)               label destination, separate from move target
//
// The ALTER statements live in one list so the Robolectric migration test can
// run the identical SQL against a v4-shaped database (schemas are not
// exported, so MigrationTestHelper is not available). Legacy field/op/value
// converts to a one-condition "all" group; positions seed 0..n-1 in id
// (insertion) order, which is deterministic. The legacy smart_folders.query
// column was never read by the old app and is left untouched.
object SchemaMigrations {
    val ALTERS_V4_V5 = listOf(
        "ALTER TABLE smart_folders ADD COLUMN matchMode TEXT NOT NULL DEFAULT 'all'",
        "ALTER TABLE smart_folders ADD COLUMN conditionsJson TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE smart_folders ADD COLUMN position INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE filter_rules ADD COLUMN matchMode TEXT NOT NULL DEFAULT 'all'",
        "ALTER TABLE filter_rules ADD COLUMN conditionsJson TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE filter_rules ADD COLUMN position INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE filter_rules ADD COLUMN labelTarget TEXT"
    )

    fun legacyGroupJson(field: String, op: String, value: String): String =
        encodeGroup(legacyGroup(field, op, value))

    private fun convert(db: SupportSQLiteDatabase, table: String) {
        val ids = mutableListOf<Long>()
        val fields = mutableListOf<String>()
        val ops = mutableListOf<String>()
        val values = mutableListOf<String>()
        db.query("SELECT id, field, op, value FROM $table ORDER BY id").use { c ->
            while (c.moveToNext()) {
                ids += c.getLong(0)
                fields += c.getString(1) ?: ""
                ops += c.getString(2) ?: ""
                values += c.getString(3) ?: ""
            }
        }
        for (i in ids.indices) {
            db.execSQL(
                "UPDATE $table SET conditionsJson = ?, position = ? WHERE id = ?",
                arrayOf<Any>(legacyGroupJson(fields[i], ops[i], values[i]), i.toLong(), ids[i])
            )
        }
    }

    fun convertSmartFolders(db: SupportSQLiteDatabase) = convert(db, "smart_folders")

    fun convertFilterRules(db: SupportSQLiteDatabase) = convert(db, "filter_rules")
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for (sql in SchemaMigrations.ALTERS_V4_V5) db.execSQL(sql)
        SchemaMigrations.convertSmartFolders(db)
        SchemaMigrations.convertFilterRules(db)
    }
}
