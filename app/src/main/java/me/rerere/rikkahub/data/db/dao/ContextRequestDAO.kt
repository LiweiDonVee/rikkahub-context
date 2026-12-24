package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ContextRequestBodyEntity
import me.rerere.rikkahub.data.db.entity.ContextRequestEntity
import me.rerere.rikkahub.data.db.entity.ContextRequestSummary
import me.rerere.rikkahub.data.db.entity.ContextResponseBodyEntity
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.sqliteTextChunks

private const val ARCHIVE_CHUNK_LENGTH = 64 * 1024

@Dao
abstract class ContextRequestDAO {
    @Insert abstract suspend fun insert(request: ContextRequestEntity)

    @Insert abstract suspend fun insertChunks(chunks: List<ContextRequestBodyEntity>)

    @Query("SELECT * FROM context_request WHERE conversation_id = :conversationId ORDER BY created_at DESC, id DESC")
    abstract fun observe(conversationId: String): Flow<List<ContextRequestEntity>>

    @Query("SELECT * FROM context_request WHERE conversation_id = :conversationId ORDER BY created_at DESC, id DESC")
    internal abstract suspend fun list(conversationId: String): List<ContextRequestEntity>

    @Query(
        """SELECT id, run_id, response_message_id, protocol, model, created_at,
            transport_status, generation_status, attempts, response_code, failure_type
            FROM context_request WHERE conversation_id = :conversationId ORDER BY created_at DESC, id DESC"""
    )
    internal abstract fun observeSummaries(conversationId: String): Flow<List<ContextRequestSummary>>

    @Query("SELECT * FROM context_request WHERE id = :id")
    abstract suspend fun get(id: String): ContextRequestEntity?

    @Query(
        """SELECT id, run_id, response_message_id, protocol, model, created_at,
            transport_status, generation_status, attempts, response_code, failure_type
            FROM context_request WHERE conversation_id = :conversationId AND response_message_id IN (:responseIds)"""
    )
    internal abstract suspend fun summaries(
        conversationId: String,
        responseIds: List<String>,
    ): List<ContextRequestSummary>

    @Query("SELECT content FROM context_request_body WHERE request_id = :id ORDER BY chunk_index")
    abstract suspend fun bodyChunks(id: String): List<String>

    @Query("SELECT content FROM context_response_body WHERE run_id = :runId ORDER BY chunk_index")
    abstract suspend fun responseChunks(runId: String): List<String>

    @Query(
        "SELECT content FROM context_response_body WHERE conversation_id = :conversationId AND run_id = :runId ORDER BY chunk_index"
    )
    internal abstract suspend fun responseChunksForConversation(conversationId: String, runId: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM context_response_body WHERE run_id = :runId)")
    internal abstract suspend fun hasResponse(runId: String): Boolean

    @Query("SELECT COUNT(*) FROM context_request WHERE run_id = :runId")
    abstract suspend fun requestCount(runId: String): Int

    @Query(
        "SELECT EXISTS(SELECT 1 FROM context_response_body WHERE chunk_index = 0 AND instr(file_urls, :encodedFileUrl) > 0)"
    )
    abstract suspend fun hasResponseFileReference(encodedFileUrl: String): Boolean

    @Query("SELECT file_urls FROM context_response_body WHERE conversation_id = :conversationId AND chunk_index = 0")
    abstract suspend fun responseFileLists(conversationId: String): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertResponseChunks(chunks: List<ContextResponseBodyEntity>)

    @Transaction
    open suspend fun finishWithResponse(
        runId: String,
        conversationId: String,
        status: String,
        response: String?,
        fileUrls: String = "[]"
    ) {
        if (response != null) saveResponse(runId, conversationId, response, fileUrls)
        finish(runId, status)
    }

    @Transaction
    open suspend fun saveResponse(runId: String, conversationId: String, response: String, fileUrls: String) {
        if (requestCount(runId) > 0 && !hasResponse(runId)) {
            insertResponseChunks(response.sqliteTextChunks(ARCHIVE_CHUNK_LENGTH).mapIndexed { index, content ->
                ContextResponseBodyEntity(
                    runId,
                    conversationId,
                    index,
                    content,
                    if (index == 0) fileUrls.replaceLoneSurrogates() else "[]",
                )
            })
        }
    }

    @Query(
        "UPDATE context_request SET transport_status = :status, attempts = attempts + :increment, response_code = :code, failure_type = :failure WHERE id = :id"
    )
    abstract suspend fun transport(
        id: String,
        status: String,
        increment: Int = 0,
        code: Int? = null,
        failure: String? = null
    )

    @Query(
        "UPDATE context_request SET generation_status = :status WHERE run_id = :runId AND generation_status = 'running'"
    )
    abstract suspend fun finish(runId: String, status: String)

    @Query("UPDATE context_request SET response_message_id = :visibleId WHERE response_message_id = :temporaryId")
    abstract suspend fun reassociate(temporaryId: String, visibleId: String)

    @Query("DELETE FROM context_request WHERE id = :id")
    abstract suspend fun delete(id: String)

    @Transaction
    open suspend fun save(request: ContextRequestEntity, body: String) {
        insert(request)
        insertChunks(
            body.sqliteTextChunks(ARCHIVE_CHUNK_LENGTH)
                .mapIndexed { index, content -> ContextRequestBodyEntity(request.id, index, content) }
        )
    }
}
