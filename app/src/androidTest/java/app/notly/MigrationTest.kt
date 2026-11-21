package app.notly

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A broken migration is the one bug that can lose the library: v1 data must survive into v2. */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), NotlyDb::class.java)

    @Test
    fun v1ToV2KeepsItems() {
        helper.createDatabase("mig.db", 1).use {
            it.execSQL(
                """INSERT INTO saved_items (id, canonical_key, original_url, platform, content_type, source_channel, status, source_gone, created_at, updated_at)
                   VALUES ('a', 'yt:dQw4w9WgXcQ', 'https://youtu.be/dQw4w9WgXcQ', 'youtube', 'link', 'share', 'ready', 0, 1, 1)"""
            )
        }
        helper.runMigrationsAndValidate("mig.db", 2, true).use { db ->
            db.query("SELECT canonical_key, classified_version FROM saved_items WHERE id = 'a'").use { c ->
                c.moveToFirst()
                assertEquals("yt:dQw4w9WgXcQ", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
        }
    }
}
