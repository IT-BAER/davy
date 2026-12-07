package com.davy.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Complete local copy of a server file: an LRU cache entry, or a pinned offline copy when [pinned] is set.
 *
 * [etag] is the server ETag the copy was downloaded at or last uploaded as. [dirty] marks a
 * local change that still has to be uploaded.
 */
@Entity(
    tableName = "file_local",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["account_id", "path"], unique = true)
    ]
)
data class FileLocalEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "account_id")
    val accountId: Long,

    @ColumnInfo(name = "path")
    val path: String,

    @ColumnInfo(name = "etag")
    val etag: String? = null,

    @ColumnInfo(name = "local_path")
    val localPath: String,

    @ColumnInfo(name = "size")
    val size: Long = 0,

    @ColumnInfo(name = "last_access")
    val lastAccess: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "pinned")
    val pinned: Boolean = false,

    @ColumnInfo(name = "dirty")
    val dirty: Boolean = false
)
