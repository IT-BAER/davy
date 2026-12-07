package com.davy.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException

/** Document ids are "<accountId>/<decoded path>"; the root of an account is "<accountId>/" (spec R8). */
object DocumentIds {

    fun of(accountId: Long, path: String) = "$accountId/$path"

    /** Account id and path; [FileNotFoundException] for an id this provider never issued. */
    fun parse(documentId: String): Pair<Long, String> {
        val slash = documentId.indexOf('/')
        val accountId = documentId.substring(0, slash.coerceAtLeast(0)).toLongOrNull()
        if (slash <= 0 || accountId == null) throw FileNotFoundException("Unknown document $documentId")
        val path = documentId.substring(slash + 1).trim('/')
        // OkHttp resolves "." and "..", which would let a folder grant reach outside the folder.
        if (path.isNotEmpty() && path.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
            throw FileNotFoundException("Unknown document $documentId")
        }
        return accountId to path
    }

    /** A new file or folder name must be one path segment. */
    fun checkName(name: String) {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..") { "Invalid name \"$name\"" }
    }

    fun authority(context: Context) = context.packageName + ".files"

    fun childrenUri(context: Context, accountId: Long, folderPath: String): Uri =
        DocumentsContract.buildChildDocumentsUri(authority(context), of(accountId, folderPath))

    fun rootsUri(context: Context): Uri = DocumentsContract.buildRootsUri(authority(context))

    /** Tells the Files app that a folder listing changed. */
    fun notifyChildren(context: Context, accountId: Long, folderPath: String) =
        context.contentResolver.notifyChange(childrenUri(context, accountId, folderPath), null, 0)
}

/** Document flags from Nextcloud oc:permissions (R10); unknown permissions allow everything. */
object DocumentFlags {

    fun of(isDir: Boolean, permissions: String?): Int {
        fun has(letter: Char) = permissions == null || letter in permissions
        var flags = Document.FLAG_SUPPORTS_COPY
        if (has('D')) flags = flags or Document.FLAG_SUPPORTS_DELETE
        if (has('N')) flags = flags or Document.FLAG_SUPPORTS_RENAME
        if (has('V')) flags = flags or Document.FLAG_SUPPORTS_MOVE
        if (isDir) {
            if (has('C') || has('K')) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (has('W')) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        return flags
    }
}
