package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.TranslationHistoryEntity

@Dao
interface TranslationHistoryDAO {
    @Query("SELECT * FROM translation_history ORDER BY create_at DESC")
    fun pagingAll(): PagingSource<Int, TranslationHistoryEntity>

    @Query("""
        SELECT * FROM translation_history
        WHERE :query = '' OR instr(lower(source_text), lower(:query)) > 0
            OR instr(lower(translated_text), lower(:query)) > 0
            OR instr(lower(target_language), lower(:query)) > 0
        ORDER BY create_at DESC, id ASC LIMIT :limit OFFSET :offset
    """)
    suspend fun page(query: String, offset: Int, limit: Int): List<TranslationHistoryEntity>

    @Query("SELECT * FROM translation_history WHERE id = :id")
    suspend fun byId(id: String): TranslationHistoryEntity?

    @Query("""
        UPDATE translation_history SET translated_text = :replacement
        WHERE id = :id AND source_text = :source AND translated_text = :previous
            AND target_language = :language AND model_id = :modelId AND create_at = :created
    """)
    suspend fun correctIfUnchanged(
        id: String,
        source: String,
        previous: String,
        language: String,
        modelId: String,
        created: Long,
        replacement: String,
    ): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: TranslationHistoryEntity)

    @Query("DELETE FROM translation_history WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM translation_history")
    suspend fun deleteAll()

    // 只留最新的 keep 条
    @Query(
        "DELETE FROM translation_history WHERE id NOT IN (SELECT id FROM translation_history ORDER BY create_at DESC LIMIT :keep)"
    )
    suspend fun trimTo(keep: Int)
}
