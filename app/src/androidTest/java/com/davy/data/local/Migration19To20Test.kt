package com.davy.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration19To20Test {

    private val dbName = "migration-19-20-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        DavyDatabase::class.java
    )

    @Test
    fun accountsSurviveAndFileTablesExist() {
        helper.createDatabase(dbName, 19).use { db ->
            db.execSQL(
                "INSERT INTO accounts (id, account_name, server_url, username, calendar_enabled, " +
                    "contacts_enabled, tasks_enabled, created_at, auth_type, certificate_fingerprint) " +
                    "VALUES (7, 'u@host', 'https://host', 'u', 1, 1, 0, 1000, 'APP_PASSWORD', NULL)"
            )
        }

        // Validates the migrated schema against schemas/20.json.
        val db = helper.runMigrationsAndValidate(dbName, 20, true, DavyDatabase.MIGRATION_19_20)

        db.query("SELECT account_name, auth_type, files_enabled, files_url, files_pins_wifi_only FROM accounts WHERE id = 7").use { c ->
            assertThat(c.moveToFirst()).isTrue()
            assertThat(c.getString(0)).isEqualTo("u@host")
            assertThat(c.getString(1)).isEqualTo("APP_PASSWORD")
            assertThat(c.getInt(2)).isEqualTo(0)
            assertThat(c.isNull(3)).isTrue()
            assertThat(c.getInt(4)).isEqualTo(0)
        }

        db.execSQL("PRAGMA foreign_keys = ON")
        db.execSQL("INSERT INTO file_pins (account_id, path, is_dir, created_at) VALUES (7, 'Docs', 1, 1)")
        db.execSQL("INSERT INTO file_entries (account_id, path, parent_path, name, is_dir, size) VALUES (7, 'Docs', '', 'Docs', 1, 0)")
        db.execSQL("INSERT INTO file_local (account_id, path, local_path, size, last_access, pinned, dirty) VALUES (7, 'Docs/a.txt', '/x', 3, 1, 1, 0)")
        db.execSQL("DELETE FROM accounts WHERE id = 7")
        for (table in listOf("file_pins", "file_entries", "file_local")) {
            db.query("SELECT COUNT(*) FROM $table").use { c ->
                c.moveToFirst()
                assertThat(c.getInt(0)).isEqualTo(0)
            }
        }
        db.close()
    }
}
