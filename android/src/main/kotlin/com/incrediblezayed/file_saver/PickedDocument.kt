package com.incrediblezayed.file_saver

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.OutputStream

/** A document returned by ACTION_CREATE_DOCUMENT. */
internal class PickedDocument(
    private val resolver: ContentResolver,
    private val uri: Uri
) : ChosenDocument {
    /**
     * "wt" truncates: since Android 10 a plain "w" may keep the tail of a
     * longer document that is being replaced. Not every provider knows it.
     */
    override fun open(): OutputStream? = try {
        resolver.openOutputStream(uri, "wt")
    } catch (e: SecurityException) {
        throw e
    } catch (e: Exception) {
        resolver.openOutputStream(uri)
    }

    override fun isEmpty(): Boolean =
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L
        } ?: false

    override fun delete() {
        DocumentsContract.deleteDocument(resolver, uri)
    }

    override fun holdAccess(): Boolean {
        // The app may hold this one for itself; releasing that would not be ours to do.
        if (resolver.persistedUriPermissions.any { it.uri == uri }) return false
        return try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            true
        } catch (e: SecurityException) {
            false
        }
    }

    override fun releaseAccess() =
        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
}
