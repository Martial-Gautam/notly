package app.notly

import androidx.room.*
import kotlinx.coroutines.flow.Flow

// Phase 1 tables only. Categories, tags, embeddings, rules arrive by migration in Phase 2.

@Entity(
    tableName = "saved_items",
    indices = [Index(value = ["canonical_key"], unique = true), Index(value = ["external_message_id"], unique = true)],
)
data class SavedItem(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "canonical_key") val canonicalKey: String,
    @ColumnInfo(name = "original_url") val originalUrl: String?,
    @ColumnInfo(name = "original_text") val originalText: String?,
    val platform: String,
    @ColumnInfo(name = "content_type") val contentType: String,
    val title: String? = null,
    val author: String? = null,
    @ColumnInfo(name = "user_hint") val userHint: String? = null,
    @ColumnInfo(name = "thumbnail_url") val thumbnailUrl: String? = null,
    @ColumnInfo(name = "thumbnail_local_path") val thumbnailLocalPath: String? = null,
    @ColumnInfo(name = "source_channel") val sourceChannel: String,
    @ColumnInfo(name = "external_message_id") val externalMessageId: String? = null,
    val status: String = "saved", // saved | ready | partial
    @ColumnInfo(name = "source_gone") val sourceGone: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "last_opened_at") val lastOpenedAt: Long? = null,
    @ColumnInfo(name = "deleted_at") val deletedAt: Long? = null,
)

@Entity(
    tableName = "save_occurrences",
    foreignKeys = [ForeignKey(SavedItem::class, ["id"], ["item_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("item_id")],
)
data class SaveOccurrence(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "item_id") val itemId: String,
    val channel: String,
    @ColumnInfo(name = "saved_at") val savedAt: Long,
)

@Entity(
    tableName = "extracted_content",
    foreignKeys = [ForeignKey(SavedItem::class, ["id"], ["item_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("item_id")],
)
data class ExtractedContent(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "source_type") val sourceType: String, // title | description | article_text
    val content: String,
    val language: String? = null,
    val origin: String, // oembed | jsonld | readability | opengraph
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
)

@Entity(
    tableName = "processing_jobs",
    primaryKeys = ["item_id", "stage"],
    foreignKeys = [ForeignKey(SavedItem::class, ["id"], ["item_id"], onDelete = ForeignKey.CASCADE)],
)
data class ProcessingJob(
    @ColumnInfo(name = "item_id") val itemId: String,
    val stage: String,
    val status: String, // done | failed
    val attempts: Int,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "next_run_at") val nextRunAt: Long? = null,
)

/** Standalone FTS table written by the index stage; search spans several tables, so no content entity. */
@Fts4(notIndexed = ["item_id"])
@Entity(tableName = "item_fts")
data class ItemFts(
    @ColumnInfo(name = "item_id") val itemId: String,
    val title: String,
    val body: String,
    val hint: String,
)

@Dao
interface ItemDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(item: SavedItem): Long

    @Query("SELECT id FROM saved_items WHERE canonical_key = :key")
    suspend fun idForKey(key: String): String?

    @Query("UPDATE saved_items SET updated_at = :now, deleted_at = NULL WHERE id = :id")
    suspend fun bump(id: String, now: Long)

    @Insert
    suspend fun insertOccurrence(o: SaveOccurrence)

    /** The whole save path: one transaction over saved_items + save_occurrences. Returns the item id. */
    @Transaction
    suspend fun saveOrBump(item: SavedItem, now: Long): String {
        val id = if (insertIgnore(item) == -1L) idForKey(item.canonicalKey)!!.also { bump(it, now) } else item.id
        insertOccurrence(SaveOccurrence(itemId = id, channel = item.sourceChannel, savedAt = now))
        return id
    }

    @Query("SELECT * FROM saved_items WHERE id = :id")
    suspend fun get(id: String): SavedItem?

    @Query("SELECT * FROM saved_items WHERE id = :id")
    fun observe(id: String): Flow<SavedItem?>

    @Query("SELECT * FROM saved_items WHERE deleted_at IS NULL ORDER BY updated_at DESC")
    fun all(): Flow<List<SavedItem>>

    @Query(
        """SELECT s.* FROM saved_items s JOIN item_fts f ON f.item_id = s.id
           WHERE item_fts MATCH :match AND s.deleted_at IS NULL ORDER BY s.updated_at DESC"""
    )
    fun search(match: String): Flow<List<SavedItem>>

    @Query("SELECT id FROM saved_items WHERE status = 'saved' AND deleted_at IS NULL")
    suspend fun pendingIds(): List<String>

    // Targeted updates, never whole-row writes from workers: a hint typed meanwhile must survive.
    @Query("UPDATE saved_items SET status = :status WHERE id = :id")
    suspend fun setStatus(id: String, status: String)

    @Query("UPDATE saved_items SET source_gone = 1 WHERE id = :id")
    suspend fun setSourceGone(id: String)

    @Query("UPDATE saved_items SET source_gone = 0 WHERE id = :id")
    suspend fun clearSourceGone(id: String)

    @Query("""UPDATE saved_items SET title = COALESCE(title, :title), author = COALESCE(author, :author),
              thumbnail_url = COALESCE(thumbnail_url, :thumb) WHERE id = :id""")
    suspend fun fillMeta(id: String, title: String?, author: String?, thumb: String?)

    @Query("UPDATE saved_items SET user_hint = :hint, updated_at = :now WHERE id = :id")
    suspend fun setHint(id: String, hint: String?, now: Long)

    @Query("UPDATE saved_items SET deleted_at = :at WHERE id = :id")
    suspend fun setDeleted(id: String, at: Long?)

    @Query("DELETE FROM saved_items WHERE deleted_at IS NOT NULL AND deleted_at < :before")
    suspend fun deleteOld(before: Long)

    @Query("DELETE FROM item_fts WHERE item_id NOT IN (SELECT id FROM saved_items)")
    suspend fun deleteOrphanFts()

    @Query("SELECT thumbnail_local_path FROM saved_items WHERE deleted_at IS NOT NULL AND deleted_at < :before AND thumbnail_local_path IS NOT NULL")
    suspend fun oldLocalFiles(before: Long): List<String>

    /** Returns local files the caller should delete once the rows are gone. */
    @Transaction
    suspend fun purgeDeleted(before: Long): List<String> {
        val files = oldLocalFiles(before); deleteOld(before); deleteOrphanFts(); return files
    }

    @Query("SELECT COUNT(*) FROM save_occurrences WHERE item_id = :id")
    fun saveCount(id: String): Flow<Int>

    @Query("SELECT * FROM extracted_content WHERE item_id = :id")
    suspend fun contents(id: String): List<ExtractedContent>

    @Query("SELECT * FROM extracted_content WHERE item_id = :id")
    fun observeContents(id: String): Flow<List<ExtractedContent>>

    @Query("DELETE FROM extracted_content WHERE item_id = :id")
    suspend fun clearContents(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertContents(rows: List<ExtractedContent>)

    @Transaction
    suspend fun replaceContents(id: String, rows: List<ExtractedContent>) {
        clearContents(id); insertContents(rows)
    }

    @Query("SELECT * FROM processing_jobs WHERE item_id = :id AND stage = :stage")
    suspend fun job(id: String, stage: String): ProcessingJob?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putJob(job: ProcessingJob)

    @Query("DELETE FROM item_fts WHERE item_id = :id")
    suspend fun clearFts(id: String)

    @Insert
    suspend fun insertFts(row: ItemFts)

    @Transaction
    suspend fun replaceFts(row: ItemFts) {
        clearFts(row.itemId); insertFts(row)
    }
}

@Database(
    entities = [SavedItem::class, SaveOccurrence::class, ExtractedContent::class, ProcessingJob::class, ItemFts::class],
    version = 1,
    exportSchema = true,
)
abstract class NotlyDb : RoomDatabase() {
    abstract fun items(): ItemDao
}

/** Turns free typing into a safe FTS MATCH: word tokens only, each prefix-matched. Null = show everything. */
fun ftsQuery(input: String): String? =
    Regex("""[\p{L}\p{N}]+""").findAll(input).joinToString(" ") { it.value + "*" }.ifEmpty { null }
