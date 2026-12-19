package app.notly

import androidx.room.*
import kotlinx.coroutines.flow.Flow

// v1: Phase 1. v2: categories, tags, rules (auto-migration; embeddings come later).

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
    /** "yt:<channel>" or "host:<host>": what learned rules match on. */
    @ColumnInfo(name = "source_key") val sourceKey: String? = null,
    /** Lexicon version this item was last classified with; lower = reclassify. */
    @ColumnInfo(name = "classified_version", defaultValue = "0") val classifiedVersion: Int = 0,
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

@Entity(tableName = "categories")
data class Category(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "parent_id") val parentId: String?,
    @ColumnInfo(name = "is_system") val isSystem: Boolean,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
)

@Entity(
    tableName = "item_categories",
    primaryKeys = ["item_id", "category_id"],
    foreignKeys = [
        ForeignKey(SavedItem::class, ["id"], ["item_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Category::class, ["id"], ["category_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("category_id")],
)
data class ItemCategory(
    @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "category_id") val categoryId: String,
    val confidence: Double,
    val source: String, // yt_category | rule | lexicon | hashtag | user_hint | user
    val state: String,  // assigned | suggested | rejected
)

@Entity(tableName = "tags", indices = [Index(value = ["name"], unique = true)])
data class Tag(@PrimaryKey val id: String, val name: String)

@Entity(
    tableName = "item_tags",
    primaryKeys = ["item_id", "tag_id"],
    foreignKeys = [
        ForeignKey(SavedItem::class, ["id"], ["item_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Tag::class, ["id"], ["tag_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("tag_id")],
)
data class ItemTag(@ColumnInfo(name = "item_id") val itemId: String, @ColumnInfo(name = "tag_id") val tagId: String, val source: String)

@Entity(tableName = "rules", indices = [Index(value = ["kind", "pattern"], unique = true)])
data class Rule(
    @PrimaryKey val id: String,
    val kind: String, // source_key
    val pattern: String,
    @ColumnInfo(name = "category_id") val categoryId: String,
    val hits: Int,
    val origin: String, // learned
)

/** An item row plus its assigned/suggested category, for list rows and filters. */
data class ItemRow(
    @Embedded val item: SavedItem,
    @ColumnInfo(name = "cat_id") val catId: String?,
    @ColumnInfo(name = "cat_state") val catState: String?,
)

private const val BEST_CAT_WHERE = "FROM item_categories WHERE item_id = s.id AND state != 'rejected' ORDER BY state = 'assigned' DESC, confidence DESC LIMIT 1"
const val BEST_CAT = "(SELECT category_id $BEST_CAT_WHERE) AS cat_id, (SELECT state $BEST_CAT_WHERE) AS cat_state"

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

    @Query("SELECT s.*, $BEST_CAT FROM saved_items s WHERE s.deleted_at IS NULL ORDER BY s.updated_at DESC")
    fun all(): Flow<List<ItemRow>>

    @Query(
        """SELECT s.*, $BEST_CAT FROM saved_items s JOIN item_fts f ON f.item_id = s.id
           WHERE item_fts MATCH :match AND s.deleted_at IS NULL ORDER BY s.updated_at DESC"""
    )
    fun search(match: String): Flow<List<ItemRow>>

    @Query(
        """SELECT s.*, $BEST_CAT FROM saved_items s JOIN item_fts f ON f.item_id = s.id
           WHERE item_fts MATCH :match AND s.deleted_at IS NULL ORDER BY s.updated_at DESC LIMIT :limit"""
    )
    suspend fun searchNow(match: String, limit: Int): List<ItemRow>

    @Query("SELECT s.*, $BEST_CAT FROM saved_items s WHERE s.deleted_at IS NULL ORDER BY s.updated_at DESC LIMIT :limit")
    suspend fun recentNow(limit: Int): List<ItemRow>

    /** Not yet filed and no successful AI vote. Failed votes are retried on later runs (e.g. after fixing the token). */
    @Query("""SELECT s.id FROM saved_items s WHERE s.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM item_categories ic WHERE ic.item_id = s.id AND ic.state = 'assigned')
              AND NOT EXISTS (SELECT 1 FROM processing_jobs j WHERE j.item_id = s.id AND j.stage = 'ai' AND j.status IN ('done', 'skipped'))
              ORDER BY s.updated_at DESC LIMIT :limit""")
    suspend fun aiBacklog(limit: Int): List<String>

    @Query("SELECT id FROM saved_items WHERE classified_version < :version AND deleted_at IS NULL")
    suspend fun idsBelowVersion(version: Int): List<String>

    @Query("UPDATE saved_items SET classified_version = :version, source_key = :sourceKey WHERE id = :id")
    suspend fun setClassified(id: String, version: Int, sourceKey: String?)

    @Query("SELECT id FROM saved_items WHERE status = 'saved' AND deleted_at IS NULL")
    suspend fun pendingIds(): List<String>

    /** Linked Reels and posts saved before :before, never read or last blocked by Instagram: the back-fill's queue, newest first. */
    @Query("""SELECT id FROM saved_items WHERE platform = 'instagram' AND canonical_key LIKE 'ig:%' AND deleted_at IS NULL AND created_at < :before
              AND id NOT IN (SELECT item_id FROM processing_jobs WHERE stage = 'media' AND status != 'blocked') ORDER BY created_at DESC LIMIT :limit""")
    suspend fun unreadReels(before: Long, limit: Int): List<String>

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

    @Query("UPDATE saved_items SET last_opened_at = :now WHERE id = :id")
    suspend fun markOpened(id: String, now: Long)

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

    @Query("DELETE FROM extracted_content WHERE item_id = :id AND source_type IN (:types)")
    suspend fun clearContents(id: String, types: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertContents(rows: List<ExtractedContent>)

    @Transaction
    /** Each stage replaces only its own rows: an OCR or YouTube refresh must not wipe AI results, and so on. */
    suspend fun replaceContents(id: String, types: List<String>, rows: List<ExtractedContent>) {
        clearContents(id, types); insertContents(rows)
    }

    /** YouTube API terms: stored API data is refreshed (or deleted) within 30 days. */
    @Query("SELECT DISTINCT item_id FROM extracted_content WHERE origin = 'youtube_api' AND fetched_at < :before")
    suspend fun staleYoutubeApi(before: Long): List<String>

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
    entities = [
        SavedItem::class, SaveOccurrence::class, ExtractedContent::class, ProcessingJob::class, ItemFts::class,
        Category::class, ItemCategory::class, Tag::class, ItemTag::class, Rule::class,
    ],
    version = 2,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
abstract class NotlyDb : RoomDatabase() {
    abstract fun items(): ItemDao
    abstract fun cats(): CategoryDao
}

@Dao
interface CategoryDao {
    @Query("SELECT * FROM categories ORDER BY sort_order")
    fun all(): Flow<List<Category>>

    @Query("SELECT * FROM item_categories WHERE item_id = :id")
    suspend fun forItem(id: String): List<ItemCategory>

    @Query("SELECT * FROM item_categories WHERE item_id = :id AND state != 'rejected' ORDER BY state, confidence DESC")
    fun observeForItem(id: String): Flow<List<ItemCategory>>

    @Query("DELETE FROM item_categories WHERE item_id = :id AND source != 'user' AND state != 'rejected'")
    suspend fun clearAuto(id: String)

    @Query("DELETE FROM item_categories WHERE item_id = :id AND state != 'rejected'")
    suspend fun clearAllButRejected(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(rows: List<ItemCategory>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun putTag(t: Tag)

    @Query("DELETE FROM item_tags WHERE item_id = :id AND source != 'user'")
    suspend fun clearAutoTags(id: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun putItemTags(rows: List<ItemTag>)

    @Query("SELECT t.name FROM item_tags it JOIN tags t ON t.id = it.tag_id WHERE it.item_id = :id")
    fun observeTags(id: String): Flow<List<String>>

    @Query("SELECT pattern, category_id FROM rules WHERE kind = 'source_key'")
    suspend fun ruleRows(): List<RulePair>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putRule(r: Rule)

    /** How many items from this source the user filed under this category. */
    @Query("""SELECT COUNT(*) FROM item_categories ic JOIN saved_items s ON s.id = ic.item_id
              WHERE s.source_key = :sourceKey AND ic.category_id = :cat AND ic.source = 'user' AND ic.state = 'assigned'""")
    suspend fun userFiledCount(sourceKey: String, cat: String): Int
}

data class RulePair(val pattern: String, @ColumnInfo(name = "category_id") val categoryId: String)

/** Turns free typing into a safe FTS MATCH: word tokens only, each prefix-matched. Null = show everything. */
fun ftsQuery(input: String): String? =
    Regex("""[\p{L}\p{N}]+""").findAll(input).joinToString(" ") { it.value + "*" }.ifEmpty { null }
