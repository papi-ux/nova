package com.papi.nova.launcherexport

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException

/**
 * A folder the system folder picker returned, through the Storage Access Framework: Nova reads and
 * writes only inside it, with the access the user granted, and needs no storage permission.
 * Provider failures become [NovaLauncherExportProblem]s the user can act on.
 */
class NovaLauncherSafStore(private val resolver: ContentResolver, private val tree: Uri) : NovaLauncherDocumentStore {
    override fun root(): NovaLauncherDocument = guard(missing = NovaLauncherExportProblem.MISSING) {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        query(uri) ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.MISSING, "folder is gone")
    }

    override fun list(dir: NovaLauncherDocument): List<NovaLauncherDocument> = guard {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(Uri.parse(dir.id)))
        val cursor = resolver.query(children, COLUMNS, null, null, null)
            ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "folder cannot be listed")
        cursor.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val id = rows.getString(0) ?: continue
                    add(document(rows, DocumentsContract.buildDocumentUriUsingTree(tree, id)))
                }
            }
        }
    }

    override fun createDirectory(parent: NovaLauncherDocument, name: String): NovaLauncherDocument =
        create(parent, Document.MIME_TYPE_DIR, name)

    override fun createFile(parent: NovaLauncherDocument, name: String, mimeType: String): NovaLauncherDocument =
        create(parent, mimeType, name)

    private fun create(parent: NovaLauncherDocument, mimeType: String, name: String): NovaLauncherDocument = guard {
        val uri = DocumentsContract.createDocument(resolver, Uri.parse(parent.id), mimeType, name)
            ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "not created")
        query(uri) ?: NovaLauncherDocument(uri.toString(), name, isDirectory = mimeType == Document.MIME_TYPE_DIR)
    }

    override fun read(file: NovaLauncherDocument, maxBytes: Int): ByteArray? = guard {
        val input = resolver.openInputStream(Uri.parse(file.id))
            ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "not readable")
        input.use { NovaLauncherArtContentPolicy.readBounded(it, maxBytes) }
    }

    override fun write(file: NovaLauncherDocument, bytes: ByteArray) = guard {
        // "wt" truncates: "w" alone left the end of a longer old file behind on some providers.
        val output = resolver.openOutputStream(Uri.parse(file.id), "wt")
            ?: throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, "not writable")
        output.use {
            it.write(bytes)
            it.flush()
        }
    }

    override fun rename(file: NovaLauncherDocument, name: String): NovaLauncherDocument? = guard {
        val renamed = try {
            DocumentsContract.renameDocument(resolver, Uri.parse(file.id), name)
        } catch (e: UnsupportedOperationException) {
            null
        } ?: return@guard null
        query(renamed) ?: file.copy(id = renamed.toString(), name = name)
    }

    override fun delete(file: NovaLauncherDocument): Boolean = try {
        DocumentsContract.deleteDocument(resolver, Uri.parse(file.id))
    } catch (e: Exception) {
        false
    }

    private fun query(uri: Uri): NovaLauncherDocument? =
        resolver.query(uri, COLUMNS, null, null, null)?.use { if (it.moveToFirst()) document(it, uri) else null }

    private fun document(row: Cursor, uri: Uri): NovaLauncherDocument {
        val flags = if (row.isNull(3)) 0 else row.getInt(3)
        val directory = row.getString(2) == Document.MIME_TYPE_DIR
        return NovaLauncherDocument(
            id = uri.toString(),
            name = row.getString(1).orEmpty(),
            isDirectory = directory,
            writable = flags and Document.FLAG_SUPPORTS_WRITE != 0,
            canCreate = directory && flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0,
            canRename = flags and Document.FLAG_SUPPORTS_RENAME != 0,
            canDelete = flags and Document.FLAG_SUPPORTS_DELETE != 0,
        )
    }

    /** Runs [block], naming what went wrong; [missing] is what a missing document means here. */
    private inline fun <T> guard(missing: NovaLauncherExportProblem = NovaLauncherExportProblem.PROVIDER, block: () -> T): T =
        try {
            block()
        } catch (e: NovaLauncherStoreException) {
            throw e
        } catch (e: SecurityException) {
            throw NovaLauncherStoreException(NovaLauncherExportProblem.ACCESS_LOST, "access was revoked", e)
        } catch (e: FileNotFoundException) {
            throw NovaLauncherStoreException(missing, "not found", e)
        } catch (e: IOException) {
            throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, e.message ?: "provider failed", e)
        } catch (e: IllegalArgumentException) {
            throw NovaLauncherStoreException(missing, e.message ?: "provider refused", e)
        } catch (e: IllegalStateException) {
            throw NovaLauncherStoreException(missing, e.message ?: "provider unavailable", e)
        } catch (e: UnsupportedOperationException) {
            throw NovaLauncherStoreException(NovaLauncherExportProblem.PROVIDER, e.message ?: "unsupported", e)
        }

    private companion object {
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS,
        )
    }
}
