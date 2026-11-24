package com.papi.nova.launcherexport

import java.io.IOException
import java.util.Locale

/**
 * An in-memory folder tree behaving like a document provider: names compared ignoring case, a
 * taken name renamed on create the way ExternalStorageProvider does ("Name (1).ext"), and faults
 * to inject. Paths in and out are slash-separated from the picked folder.
 */
class FakeLauncherStore(rootName: String = "ROMs") : NovaLauncherDocumentStore {
    inner class Node(var name: String, val isDirectory: Boolean, var parent: Node?) {
        val id: String = "doc${nextId++}"
        var bytes: ByteArray = ByteArray(0)
        val children = ArrayList<Node>()
        var writable = true
        var canCreate = isDirectory
        var canRename = true
        var canDelete = true

        /** Exists but is missing from listings, as a file another app made after Nova listed. */
        var hidden = false

        val path: String get() = generateSequence(this) { it.parent }.toList().reversed().drop(1).joinToString("/") { it.name }

        fun doc() = NovaLauncherDocument(id, name, isDirectory, writable, canCreate, canRename, canDelete)
    }

    private var nextId = 0
    val rootNode = Node(rootName, isDirectory = true, parent = null)

    var writes = 0
        private set
    var creates = 0
        private set
    var renames = 0
        private set
    var deletes = 0
        private set

    /** Writes whose file name matches fail with an I/O error. */
    var failWrite: (String) -> Boolean = { false }

    /** After this many more operations every call fails as revoked access. */
    var accessLostAfter: Int? = null

    /** When set, the provider gives created files this name instead of the one asked for. */
    var createNameOverride: ((String) -> String)? = null

    private fun tick() {
        val left = accessLostAfter ?: return
        if (left <= 0) throw NovaLauncherStoreException(NovaLauncherExportProblem.ACCESS_LOST, "revoked")
        accessLostAfter = left - 1
    }

    private fun node(doc: NovaLauncherDocument): Node =
        all().firstOrNull { it.id == doc.id } ?: throw IOException("gone: ${doc.name}")

    private fun all(): Sequence<Node> = sequence {
        val queue = ArrayDeque(listOf(rootNode))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            yield(next)
            queue.addAll(next.children)
        }
    }

    fun find(path: String): Node? {
        var at = rootNode
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            at = at.children.firstOrNull { it.name.equals(segment, ignoreCase = true) } ?: return null
        }
        return at
    }

    fun text(path: String): String? = find(path)?.takeIf { !it.isDirectory }?.bytes?.toString(Charsets.UTF_8)

    fun put(path: String, text: String): Node = putBytes(path, text.toByteArray(Charsets.UTF_8))

    fun putBytes(path: String, bytes: ByteArray): Node {
        val parts = path.split('/')
        val parent = mkdirs(parts.dropLast(1).joinToString("/"))
        val existing = parent.children.firstOrNull { it.name.equals(parts.last(), ignoreCase = true) }
        val file = existing ?: Node(parts.last(), isDirectory = false, parent = parent).also { parent.children += it }
        file.bytes = bytes
        return file
    }

    fun mkdirs(path: String): Node {
        var at = rootNode
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            at = at.children.firstOrNull { it.name.equals(segment, ignoreCase = true) }
                ?: Node(segment, isDirectory = true, parent = at).also { at.children += it }
        }
        return at
    }

    /** Every file's path, sorted, for asserting what exists. */
    fun files(): List<String> = all().filter { !it.isDirectory }.map { it.path }.sorted().toList()

    override fun root(): NovaLauncherDocument {
        tick()
        return rootNode.doc()
    }

    override fun list(dir: NovaLauncherDocument): List<NovaLauncherDocument> {
        tick()
        return node(dir).children.filter { !it.hidden }.map { it.doc() }
    }

    override fun createDirectory(parent: NovaLauncherDocument, name: String): NovaLauncherDocument {
        tick()
        val at = node(parent)
        if (!at.canCreate) throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
        require('/' !in name)
        return Node(uniqueName(at, name), isDirectory = true, parent = at).also { at.children += it; creates++ }.doc()
    }

    override fun createFile(parent: NovaLauncherDocument, name: String, mimeType: String): NovaLauncherDocument {
        tick()
        val at = node(parent)
        if (!at.canCreate) throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
        check('/' !in name && '\\' !in name && name != "." && name != "..") { "unsafe name $name" }
        val given = createNameOverride?.invoke(name) ?: uniqueName(at, name)
        return Node(given, isDirectory = false, parent = at).also { at.children += it; creates++ }.doc()
    }

    private fun uniqueName(parent: Node, name: String): String {
        fun taken(candidate: String) = parent.children.any { it.name.equals(candidate, ignoreCase = true) }
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var n = 1
        while (true) {
            val candidate = name.substring(0, dot) + " ($n)" + name.substring(dot)
            if (!taken(candidate)) return candidate
            n++
        }
    }

    override fun read(file: NovaLauncherDocument, maxBytes: Int): ByteArray? {
        tick()
        val bytes = node(file).bytes
        return if (bytes.size > maxBytes) null else bytes.copyOf()
    }

    override fun write(file: NovaLauncherDocument, bytes: ByteArray) {
        tick()
        val at = node(file)
        if (!at.writable) throw NovaLauncherStoreException(NovaLauncherExportProblem.READ_ONLY, "read-only")
        if (failWrite(at.name)) throw IOException("disk said no")
        at.bytes = bytes.copyOf()
        writes++
    }

    override fun rename(file: NovaLauncherDocument, name: String): NovaLauncherDocument? {
        tick()
        val at = node(file)
        if (!at.canRename) return null
        val parent = at.parent!!
        if (parent.children.any { it !== at && it.name.equals(name, ignoreCase = true) }) throw IOException("taken")
        at.name = name
        renames++
        return at.doc()
    }

    override fun delete(file: NovaLauncherDocument): Boolean {
        val at = all().firstOrNull { it.id == file.id } ?: return false
        if (!at.canDelete) return false
        at.parent?.children?.remove(at)
        deletes++
        return true
    }

    override fun toString(): String = files().joinToString("\n") { it.lowercase(Locale.ROOT) }
}
