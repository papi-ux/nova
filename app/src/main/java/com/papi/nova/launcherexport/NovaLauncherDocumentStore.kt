package com.papi.nova.launcherexport

import java.io.IOException

/**
 * A folder the user picked, as the export sees it. On a device it is the Storage Access
 * Framework tree the folder picker returned ([NovaLauncherSafStore]), so Nova needs no storage
 * permission; tests use an in-memory one. Names are compared ignoring case, as on FAT cards.
 */
interface NovaLauncherDocumentStore {
    /** The picked folder itself. */
    @Throws(IOException::class)
    fun root(): NovaLauncherDocument

    @Throws(IOException::class)
    fun list(dir: NovaLauncherDocument): List<NovaLauncherDocument>

    @Throws(IOException::class)
    fun createDirectory(parent: NovaLauncherDocument, name: String): NovaLauncherDocument

    /** Creates [name]; the provider may give it another name if that one is taken, so use the result's. */
    @Throws(IOException::class)
    fun createFile(parent: NovaLauncherDocument, name: String, mimeType: String): NovaLauncherDocument

    /** The file's bytes, or null when it is longer than [maxBytes]. */
    @Throws(IOException::class)
    fun read(file: NovaLauncherDocument, maxBytes: Int): ByteArray?

    /** Replaces the file's contents. */
    @Throws(IOException::class)
    fun write(file: NovaLauncherDocument, bytes: ByteArray)

    /** The renamed document, or null when the provider cannot rename it. */
    @Throws(IOException::class)
    fun rename(file: NovaLauncherDocument, name: String): NovaLauncherDocument?

    /** Removes a file Nova wrote; false when the provider would not. */
    fun delete(file: NovaLauncherDocument): Boolean
}

data class NovaLauncherDocument(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val writable: Boolean = true,
    val canCreate: Boolean = isDirectory,
    val canRename: Boolean = true,
    val canDelete: Boolean = true,
)

/** A store failure the export can name, so the user is told what to do rather than an error. */
class NovaLauncherStoreException(val problem: NovaLauncherExportProblem, message: String, cause: Throwable? = null) :
    IOException(message, cause)

/** Why a folder could not be used, each with one thing the user can do about it. */
enum class NovaLauncherExportProblem {
    /** Folder access was revoked or expired: pick the folder again. */
    ACCESS_LOST,

    /** The folder or its card is gone: put the card back or pick another folder. */
    MISSING,

    /** The folder cannot be written: pick one that can. */
    READ_ONLY,

    /** A file named like Nova's folder is in the way: pick another folder. */
    NAME_IN_USE,

    /** The folder's app failed in some other way. */
    PROVIDER,
}
