package com.davy.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Cached WebDAV listing entry of an account's files root.
 *
 * [path] is relative to the account's files URL, decoded, without leading slash; the root is "".
 * [childrenFetchedAt] is set on folders whose children were listed, for listing freshness.
 */
@Entity(
    tableName = "file_entries",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["account_id", "path"], unique = true),
        Index(value = ["account_id", "parent_path"])
    ]
)
data class FileEntryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "account_id")
    val accountId: Long,

    @ColumnInfo(name = "path")
    val path: String,

    @ColumnInfo(name = "parent_path")
    val parentPath: String,

    @ColumnInfo(name = "name")
    val name: String,

    @ColumnInfo(name = "is_dir")
    val isDir: Boolean,

    @ColumnInfo(name = "size")
    val size: Long = 0,

    @ColumnInfo(name = "mime_type")
    val mimeType: String? = null,

    @ColumnInfo(name = "etag")
    val etag: String? = null,

    @ColumnInfo(name = "last_modified")
    val lastModified: Long? = null,

    /** Nextcloud oc:fileid, used for previews. */
    @ColumnInfo(name = "file_id")
    val fileId: String? = null,

    /** Nextcloud oc:permissions letters (for example "RGDNVW"); null when the server does not send them. */
    @ColumnInfo(name = "permissions")
    val permissions: String? = null,

    @ColumnInfo(name = "children_fetched_at")
    val childrenFetchedAt: Long? = null
)
