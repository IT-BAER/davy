package com.davy.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.davy.data.local.entity.FileEntryEntity
import com.davy.data.local.entity.FileLocalEntity
import com.davy.data.local.entity.FilePinEntity
import kotlinx.coroutines.flow.Flow

/**
 * DAO for the WebDAV file listing cache, local copies and offline pins.
 *
 * Subtree queries compare a "<path>/" prefix with substr() instead of LIKE, because file
 * names may contain % and _. They do not cover the root (""); callers clear an account instead.
 * Upserts match on the primary key, so callers pass the existing row id for a known path.
 */
@Dao
interface FileDao {

    // Listing cache

    @Query("SELECT * FROM file_entries WHERE account_id = :accountId AND path = :path")
    suspend fun getEntry(accountId: Long, path: String): FileEntryEntity?

    @Query("SELECT * FROM file_entries WHERE account_id = :accountId AND parent_path = :parentPath AND path != '' ORDER BY is_dir DESC, name COLLATE NOCASE")
    suspend fun getChildren(accountId: Long, parentPath: String): List<FileEntryEntity>

    @Upsert
    suspend fun upsertEntries(entries: List<FileEntryEntity>)

    @Query("UPDATE file_entries SET children_fetched_at = :fetchedAt WHERE account_id = :accountId AND path = :path")
    suspend fun setChildrenFetchedAt(accountId: Long, path: String, fetchedAt: Long?)

    @Query("DELETE FROM file_entries WHERE account_id = :accountId AND (path = :path OR substr(path, 1, length(:path) + 1) = :path || '/')")
    suspend fun deleteEntrySubtree(accountId: Long, path: String)

    @Query("DELETE FROM file_entries WHERE account_id = :accountId")
    suspend fun deleteEntries(accountId: Long)

    /** Replaces the cached children of [parentPath] with [children] and marks the folder as listed. */
    @Transaction
    suspend fun replaceChildren(accountId: Long, parent: FileEntryEntity, children: List<FileEntryEntity>, fetchedAt: Long) {
        val existing = getEntry(accountId, parent.path)
        upsertEntries(listOf(parent.copy(id = existing?.id ?: 0, childrenFetchedAt = fetchedAt)))
        val keep = children.map { it.path }
        // Removed children take their cached subtree with them.
        getChildren(accountId, parent.path).filter { it.path !in keep }.forEach { deleteEntrySubtree(accountId, it.path) }
        val withIds = children.map { child ->
            val old = getEntry(accountId, child.path)
            child.copy(id = old?.id ?: 0, childrenFetchedAt = old?.takeIf { it.etag == child.etag }?.childrenFetchedAt)
        }
        upsertEntries(withIds)
    }

    // Local copies

    @Query("SELECT * FROM file_local WHERE account_id = :accountId AND path = :path")
    suspend fun getLocal(accountId: Long, path: String): FileLocalEntity?

    @Upsert
    suspend fun upsertLocal(local: FileLocalEntity): Long

    @Query("DELETE FROM file_local WHERE id = :id")
    suspend fun deleteLocal(id: Long)

    @Query("SELECT * FROM file_local WHERE account_id = :accountId AND (path = :path OR substr(path, 1, length(:path) + 1) = :path || '/')")
    suspend fun getLocalSubtree(accountId: Long, path: String): List<FileLocalEntity>

    @Query("SELECT * FROM file_local WHERE account_id = :accountId")
    suspend fun getLocals(accountId: Long): List<FileLocalEntity>

    @Query("SELECT * FROM file_local WHERE pinned = 0 ORDER BY last_access ASC")
    suspend fun getUnpinnedByAge(): List<FileLocalEntity>

    @Query("SELECT COALESCE(SUM(size), 0) FROM file_local WHERE pinned = 0")
    suspend fun unpinnedSize(): Long

    @Query("SELECT COALESCE(SUM(size), 0) FROM file_local WHERE account_id = :accountId AND pinned = 0")
    fun unpinnedSizeFlow(accountId: Long): Flow<Long>

    @Query("SELECT COALESCE(SUM(size), 0) FROM file_local WHERE account_id = :accountId AND pinned = 1")
    fun pinnedSizeFlow(accountId: Long): Flow<Long>

    @Query("SELECT * FROM file_local WHERE dirty = 1 AND account_id = :accountId")
    suspend fun getDirty(accountId: Long): List<FileLocalEntity>

    @Query("UPDATE file_local SET last_access = :time WHERE id = :id")
    suspend fun touchLocal(id: Long, time: Long)

    /** Rewrites the paths of [oldPath] and everything below it to start with [newPath] (rename, move). */
    @Query("UPDATE file_local SET path = :newPath || substr(path, length(:oldPath) + 1) WHERE account_id = :accountId AND (path = :oldPath OR substr(path, 1, length(:oldPath) + 1) = :oldPath || '/')")
    suspend fun moveLocalSubtree(accountId: Long, oldPath: String, newPath: String)

    // Pins

    @Query("SELECT * FROM file_pins WHERE account_id = :accountId ORDER BY path")
    suspend fun getPins(accountId: Long): List<FilePinEntity>

    @Query("SELECT * FROM file_pins WHERE account_id = :accountId AND path = :path")
    suspend fun getPin(accountId: Long, path: String): FilePinEntity?

    @Query("SELECT * FROM file_pins WHERE account_id = :accountId ORDER BY path")
    fun getPinsFlow(accountId: Long): Flow<List<FilePinEntity>>

    @Upsert
    suspend fun upsertPin(pin: FilePinEntity): Long

    @Query("DELETE FROM file_pins WHERE account_id = :accountId AND path = :path")
    suspend fun deletePin(accountId: Long, path: String)

    @Query("DELETE FROM file_pins WHERE account_id = :accountId")
    suspend fun deletePins(accountId: Long)

    @Query("DELETE FROM file_pins WHERE account_id = :accountId AND (path = :path OR substr(path, 1, length(:path) + 1) = :path || '/')")
    suspend fun deletePinSubtree(accountId: Long, path: String)

    @Query("UPDATE file_pins SET path = :newPath || substr(path, length(:oldPath) + 1) WHERE account_id = :accountId AND (path = :oldPath OR substr(path, 1, length(:oldPath) + 1) = :oldPath || '/')")
    suspend fun movePinSubtree(accountId: Long, oldPath: String, newPath: String)
}
