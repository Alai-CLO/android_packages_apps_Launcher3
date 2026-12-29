/*
 * Copyright (C) 2026 Alai CLO
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.parallelspace

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.UserHandle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.IOException

/**
 * Transfers files bidirectionally between the owner profile and the isolated
 * Parallel Space profile using MediaStore and cross-user ContentResolvers.
 */
object ParallelSpaceFileTransfer {

    private const val TAG = "ParallelSpaceTransfer"
    private const val BUFFER_BYTES = 64 * 1024
    private const val DEFAULT_MIME = "application/octet-stream"
    private const val FOLDER_NAME = "ParallelSpace"
    private const val MAX_QUERY_ITEMS = 500

    enum class Filter(val label: String) {
        ALL("All"),
        IMAGES("Photos"),
        VIDEOS("Videos"),
        DOCS("Files"),
    }

    data class SpaceFile(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val dateModifiedSec: Long,
        val relativePath: String,
    )

    data class TransferResult(
        val succeeded: Int,
        val total: Int,
    )

    fun createProfileResolver(context: Context, profileUser: UserHandle): ContentResolver? {
        return try {
            context.createContextAsUser(profileUser, 0).contentResolver
        } catch (e: Exception) {
            Log.e(TAG, "createContextAsUser failed for $profileUser", e)
            null
        }
    }

    fun listProfileFiles(
        context: Context,
        profileUser: UserHandle,
        filter: Filter = Filter.ALL,
        query: String = "",
    ): List<SpaceFile> {
        val resolver = createProfileResolver(context, profileUser) ?: return emptyList()
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )

        val clauses = mutableListOf(
            "${MediaStore.MediaColumns.SIZE} > 0",
            "${MediaStore.MediaColumns.IS_PENDING} = 0",
            // Guard against SQL NULL evaluating to false in NOT LIKE.
            "(${MediaStore.MediaColumns.RELATIVE_PATH} IS NULL OR ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE ?)",
        )
        val args = mutableListOf("Android/%")

        // Apply MIME filter in SQL before the row cap so older documents aren't hidden by photos.
        when (filter) {
            Filter.IMAGES -> {
                clauses += "${MediaStore.MediaColumns.MIME_TYPE} LIKE ?"
                args += "image/%"
            }
            Filter.VIDEOS -> {
                clauses += "${MediaStore.MediaColumns.MIME_TYPE} LIKE ?"
                args += "video/%"
            }
            Filter.DOCS -> {
                clauses += "(${MediaStore.MediaColumns.MIME_TYPE} IS NULL OR (" +
                    "${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE ? AND " +
                    "${MediaStore.MediaColumns.MIME_TYPE} NOT LIKE ?))"
                args += "image/%"
                args += "video/%"
            }
            Filter.ALL -> Unit
        }

        val needle = query.trim()
        if (needle.isNotEmpty()) {
            clauses += "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            args += "%$needle%"
        }

        val selection = clauses.joinToString(" AND ")
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        val out = mutableListOf<SpaceFile>()

        try {
            resolver.query(collection, projection, selection, args.toTypedArray(), sortOrder)?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val nameIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val pathIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)

                while (c.moveToNext() && out.size < MAX_QUERY_ITEMS) {
                    val name = c.getString(nameIdx) ?: continue
                    if (name.startsWith(".")) continue
                    val mime = c.getString(mimeIdx) ?: inferMimeType(name)
                    val id = c.getLong(idIdx)
                    val uri = ContentUris.withAppendedId(collection, id)
                    out.add(
                        SpaceFile(
                            uri = uri,
                            displayName = name,
                            mimeType = mime,
                            sizeBytes = c.getLong(sizeIdx),
                            dateModifiedSec = c.getLong(dateIdx),
                            relativePath = c.getString(pathIdx).orEmpty(),
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "listProfileFiles failed", e)
        }
        return out
    }

    /** Copies or moves owner URIs into the Parallel Space profile. */
    fun transferToProfile(
        context: Context,
        profileUser: UserHandle,
        sourceUris: List<Uri>,
        keepOriginal: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): TransferResult {
        val targetResolver = createProfileResolver(context, profileUser)
            ?: return TransferResult(0, sourceUris.size)
        return transferBatch(
            context = context,
            sourceResolver = context.contentResolver,
            targetResolver = targetResolver,
            sourceUris = sourceUris,
            keepOriginal = keepOriginal,
            onProgress = onProgress,
        )
    }

    /** Copies or moves Parallel Space MediaStore URIs back into the owner profile. */
    fun transferFromProfile(
        context: Context,
        profileUser: UserHandle,
        sourceUris: List<Uri>,
        keepOriginal: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): TransferResult {
        val sourceResolver = createProfileResolver(context, profileUser)
            ?: return TransferResult(0, sourceUris.size)
        return transferBatch(
            context = context,
            sourceResolver = sourceResolver,
            targetResolver = context.contentResolver,
            sourceUris = sourceUris,
            keepOriginal = keepOriginal,
            onProgress = onProgress,
        )
    }

    private fun transferBatch(
        context: Context,
        sourceResolver: ContentResolver,
        targetResolver: ContentResolver,
        sourceUris: List<Uri>,
        keepOriginal: Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
    ): TransferResult {
        var success = 0
        val total = sourceUris.size
        sourceUris.forEachIndexed { index, sourceUri ->
            if (Thread.currentThread().isInterrupted) {
                return TransferResult(success, total)
            }
            val ok = transferSingle(context, sourceResolver, targetResolver, sourceUri, keepOriginal)
            if (ok) success++
            onProgress(index + 1, total)
        }
        return TransferResult(success, total)
    }

    private fun transferSingle(
        context: Context,
        sourceResolver: ContentResolver,
        targetResolver: ContentResolver,
        sourceUri: Uri,
        keepOriginal: Boolean,
    ): Boolean {
        val rawName = queryDisplayName(sourceResolver, sourceUri)
        val rawMime = sourceResolver.getType(sourceUri)?.takeIf { it.isNotBlank() }
        val mimeType = rawMime ?: inferMimeType(rawName.orEmpty())
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        val displayName = when {
            !rawName.isNullOrBlank() -> rawName
            !ext.isNullOrBlank() -> "file_${System.currentTimeMillis()}.$ext"
            else -> "file_${System.currentTimeMillis()}"
        }
        val (collection, relativePath) = destinationForMime(mimeType)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val destUri = try {
            targetResolver.insert(collection, values)
        } catch (e: Exception) {
            Log.e(TAG, "Insert failed for $displayName into $relativePath", e)
            null
        } ?: return false

        var finalized = false
        try {
            val input = sourceResolver.openInputStream(sourceUri)
            if (input == null) {
                Log.e(TAG, "Null input stream for $sourceUri")
                safeDelete(targetResolver, destUri)
                return false
            }
            input.use { ins ->
                val output = targetResolver.openOutputStream(destUri)
                if (output == null) {
                    Log.e(TAG, "Null output stream for $destUri")
                    safeDelete(targetResolver, destUri)
                    return false
                }
                output.use { outs ->
                    val buf = ByteArray(BUFFER_BYTES)
                    var read: Int
                    while (ins.read(buf).also { read = it } >= 0) {
                        if (Thread.currentThread().isInterrupted) {
                            throw IOException("Transfer interrupted")
                        }
                        if (read > 0) outs.write(buf, 0, read)
                    }
                    outs.flush()
                }
            }
            val updated = targetResolver.update(
                destUri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            if (updated > 0) {
                finalized = true
            } else {
                Log.e(TAG, "Failed clearing IS_PENDING for $destUri (updated=$updated); aborting move")
            }
        } catch (e: IOException) {
            Log.e(TAG, "Copy failed for $displayName", e)
        } catch (e: SecurityException) {
            Log.e(TAG, "Permission error copying $displayName", e)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error copying $displayName", e)
        }

        if (!finalized) {
            safeDelete(targetResolver, destUri)
            return false
        }

        if (!keepOriginal) {
            deleteSource(context, sourceResolver, sourceUri)
        }
        return true
    }

    private fun safeDelete(resolver: ContentResolver, uri: Uri) {
        try {
            resolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }

    private fun deleteSource(context: Context, resolver: ContentResolver, uri: Uri) {
        try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                if (DocumentsContract.deleteDocument(resolver, uri)) return
            }
        } catch (_: Exception) {
        }
        try {
            resolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove original file $uri after move", e)
        }
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
        return try {
            resolver.query(uri, projection, null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun destinationForMime(mimeType: String): Pair<Uri, String> {
        return when {
            mimeType.startsWith("image/") ->
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI to
                    "${Environment.DIRECTORY_PICTURES}/$FOLDER_NAME/"
            mimeType.startsWith("video/") ->
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI to
                    "${Environment.DIRECTORY_MOVIES}/$FOLDER_NAME/"
            mimeType.startsWith("audio/") ->
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to
                    "${Environment.DIRECTORY_MUSIC}/$FOLDER_NAME/"
            else ->
                MediaStore.Downloads.EXTERNAL_CONTENT_URI to
                    "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER_NAME/"
        }
    }

    private fun inferMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return DEFAULT_MIME
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: DEFAULT_MIME
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }
}
