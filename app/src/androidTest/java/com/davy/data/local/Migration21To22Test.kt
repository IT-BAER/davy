package com.davy.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration21To22Test {
    private val dbName = "migration-21-22-test"

    @get:Rule
    val helper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            DavyDatabase::class.java,
        )

    @Test
    fun pinsSurviveAndHostPinsStartEmpty() {
        helper.createDatabase(dbName, 21).use { db ->
            db.execSQL(
                "INSERT INTO accounts (id, account_name, server_url, username, calendar_enabled, contacts_enabled, " +
                    "tasks_enabled, created_at, auth_type, certificate_fingerprint, files_enabled, files_url, " +
                    "files_pins_wifi_only, files_certificate_fingerprint) " +
                    "VALUES (7, 'u@host', 'https://host', 'u', 1, 1, 0, 1000, 'BASIC', 'S', 1, 'https://files/', 0, 'F')",
            )
        }

        // Validates the migrated schema against schemas/22.json.
        helper.runMigrationsAndValidate(dbName, 22, true, DavyDatabase.MIGRATION_21_22).use { db ->
            db.query("SELECT certificate_fingerprint, files_certificate_fingerprint, extra_certificate_pins FROM accounts WHERE id = 7").use { c ->
                assertThat(c.moveToFirst()).isTrue()
                assertThat(c.getString(0)).isEqualTo("S")
                assertThat(c.getString(1)).isEqualTo("F")
                assertThat(c.isNull(2)).isTrue()
            }
        }
    }
}
