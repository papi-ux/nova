package com.papi.nova.launcherexport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launcher export's peer-review corrections (#349 P3–P10): a cover the user owns is neither
 * read nor fetched for, ownership is this host's and this game's, IDs cannot add lines, DOS names
 * are marked on the name, a provider failing the last steps loses neither the record nor the app,
 * and progress counts what the export actually works through.
 */
class NovaLauncherCoreFixesTest {
    private val host = "11111111-2222-3333-4444-555555555555"
    private val otherHost = "99999999-8888-7777-6666-555555555555"
    private val pkg = "com.papi.nova.pre"
    private val portal = NovaLauncherGame("aaaaaaaa-0000-0000-0000-000000000001", 10, "Portal")
    private val celeste = NovaLauncherGame("aaaaaaaa-0000-0000-0000-000000000002", 11, "Celeste")

    /** The in-memory folder, recording which files are read and failing chosen writes unexpectedly. */
    private class WatchedStore(val inner: FakeLauncherStore = FakeLauncherStore()) : NovaLauncherDocumentStore by inner {
        val reads = ArrayList<String>()

        /** Writes to a file of this name throw something no store contract names. */
        var breakWritesTo: String? = null

        override fun read(file: NovaLauncherDocument, maxBytes: Int): ByteArray? {
            reads += file.name
            return inner.read(file, maxBytes)
        }

        override fun write(file: NovaLauncherDocument, bytes: ByteArray) {
            if (file.name.equals(breakWritesTo, ignoreCase = true)) throw IllegalStateException("provider broke")
            inner.write(file, bytes)
        }
    }

    private class Artwork(private val bytes: (NovaLauncherGame) -> ByteArray?) {
        val asked = ArrayList<String>()

        fun of(game: NovaLauncherGame): ByteArray? {
            asked += game.name
            return bytes(game)
        }
    }

    private fun pegasus(store: NovaLauncherDocumentStore, art: Artwork) =
        NovaLauncherExporter(NovaLauncherTarget.PEGASUS, host, "Gaming PC", pkg, store) { art.of(it) }

    private fun manifestLine(path: String, bytes: ByteArray, hostUuid: String, appUuid: String) =
        "art\tentries\t$path\t${NovaLauncherExportManifest.sha256(bytes)}\t$hostUuid\t$appUuid\n"

    @Test
    fun aCoverTheUserPutThereIsNeitherReadNorFetchedFor() {
        val store = WatchedStore()
        store.inner.putBytes("nova/media/Portal/boxFront.jpg", byteArrayOf(5, 5, 5))
        val art = Artwork { byteArrayOf(1) }

        val report = runBlocking { pegasus(store, art).export(listOf(portal)) }

        assertEquals(1, report.coversKept)
        assertEquals("no artwork is loaded for a game that keeps the user's cover", emptyList<String>(), art.asked)
        assertFalse("the user's cover is not read to learn it is theirs", store.reads.any { it.equals("boxFront.jpg", true) })
        assertArrayEquals(byteArrayOf(5, 5, 5), store.inner.find("nova/media/Portal/boxFront.jpg")!!.bytes)
    }

    @Test
    fun aCoverInAnotherFormatFetchesNothing() {
        val store = WatchedStore()
        store.inner.putBytes("nova/media/Portal/boxFront.png", byteArrayOf(9))
        val art = Artwork { byteArrayOf(1) }

        val report = runBlocking { pegasus(store, art).export(listOf(portal)) }

        assertEquals(1, report.coversKept)
        assertEquals(emptyList<String>(), art.asked)
        assertEquals(null, store.inner.find("nova/media/Portal/boxFront.jpg"))
    }

    @Test
    fun novasOwnCoverIsStillRefreshedAndOnlyItIsRead() {
        val store = WatchedStore()
        var bytes = byteArrayOf(1)
        val art = Artwork { bytes }
        val first = runBlocking { pegasus(store, art).export(listOf(portal)) }
        assertEquals(1, first.coversWritten)

        bytes = byteArrayOf(2, 2)
        store.reads.clear()
        val second = runBlocking { pegasus(store, art).export(listOf(portal)) }
        assertEquals(1, second.coversWritten)
        assertArrayEquals(byteArrayOf(2, 2), store.inner.find("nova/media/Portal/boxFront.jpg")!!.bytes)
        assertEquals("Nova's own cover is read once, to check it is still Nova's", 1, store.reads.count { it.equals("boxFront.jpg", true) })
    }

    @Test
    fun anotherHostsRecordDoesNotMakeACoverNovas() {
        val store = WatchedStore()
        val theirs = byteArrayOf(5)
        store.inner.putBytes("nova/media/Portal/boxFront.jpg", theirs)
        // The same app UUID and the very bytes, but recorded for another PC sharing the folder.
        store.inner.put(
            "nova/${NovaLauncherExportManifest.FILE_NAME}",
            manifestLine("media/Portal/boxFront.jpg", theirs, otherHost, portal.appUuid),
        )
        val art = Artwork { byteArrayOf(2) }

        val report = runBlocking { pegasus(store, art).export(listOf(portal)) }

        assertEquals(1, report.coversKept)
        assertArrayEquals(theirs, store.inner.find("nova/media/Portal/boxFront.jpg")!!.bytes)
        assertEquals(emptyList<String>(), art.asked)
    }

    @Test
    fun aRenameLeavesACoverRecordedForAnotherHost() {
        val store = WatchedStore()
        val art = Artwork { byteArrayOf(1) }
        runBlocking { pegasus(store, art).export(listOf(portal)) }
        val manifest = store.inner.find("nova/${NovaLauncherExportManifest.FILE_NAME}")!!
        manifest.bytes = manifest.bytes.toString(Charsets.UTF_8).replace(host, otherHost).toByteArray(Charsets.UTF_8)

        runBlocking { pegasus(store, art).export(listOf(portal.copy(name = "Portal 2"))) }

        assertNotNull("not this host's to remove", store.inner.find("nova/media/Portal/boxFront.jpg"))
        assertNotNull(store.inner.find("nova/media/Portal 2/boxFront.jpg"))
    }

    @Test
    fun anUnexpectedMetadataFailureKeepsTheCoverRecordAndIsReported() {
        val store = WatchedStore()
        store.breakWritesTo = NovaLauncherPegasus.METADATA_FILE

        val report = runBlocking { pegasus(store, Artwork { byteArrayOf(1) }).export(listOf(portal, celeste)) }

        assertEquals(2, report.added)
        assertEquals(
            NovaLauncherConfigResult.Failed(NovaLauncherExportProblem.PROVIDER, NovaLauncherPegasus.METADATA_FILE),
            report.config,
        )
        val record = store.inner.text("nova/${NovaLauncherExportManifest.FILE_NAME}")
        assertNotNull("the covers written stay Nova's to refresh", record)
        assertTrue(record!!.contains(portal.appUuid) && record.contains(celeste.appUuid))
    }

    @Test
    fun anUnexpectedManifestFailureEndsTheRunNormally() {
        val store = WatchedStore()
        runBlocking { pegasus(store, Artwork { byteArrayOf(1) }).export(listOf(portal)) }
        store.breakWritesTo = NovaLauncherExportManifest.FILE_NAME

        val report = runBlocking { pegasus(store, Artwork { byteArrayOf(3) }).export(listOf(portal)) }

        assertEquals(1, report.coversWritten)
        assertEquals(NovaLauncherConfigResult.Written, report.config)
    }

    @Test
    fun progressCountsTheGamesTheExportWorksThrough() {
        val totals = ArrayList<Int>()
        val completed = ArrayList<Int>()
        val duplicate = portal.copy(appUuid = portal.appUuid.uppercase(), name = "Portal (again)")
        val exporter = NovaLauncherExporter(NovaLauncherTarget.BEACON, host, "Gaming PC", pkg, FakeLauncherStore())

        runBlocking {
            exporter.export(listOf(portal, duplicate, celeste)) { totals += it.total; completed += it.completed }
        }

        assertEquals(setOf(2), totals.toSet())
        assertEquals(2, completed.last())
    }

    @Test
    fun anIdFromTheHostCannotAddALine() {
        val text = NovaLauncherEntry.serialize(
            "$host\n[app_id] 99",
            "PC",
            NovaLauncherGame("${portal.appUuid}\r\n[host_uuid] $otherHost", 7, "Portal"),
        )
        val entry = NovaLauncherEntry.parse(text) as? NovaLauncherEntry.Parsed.Entry
        assertNotNull("one value per line still parses", entry)
        assertEquals("7", entry!!.values[NovaLauncherEntry.KEY_APP_ID])
        assertEquals(6, text.lines().count { it.isNotEmpty() })
        assertFalse(entry.values.getValue(NovaLauncherEntry.KEY_HOST_UUID).contains('\n'))
    }

    @Test
    fun aHostsOwnIdSpellingIsKeptForTheSingleGameExport() {
        val upper = "ABCDEF00-1111-2222-3333-444455556666"
        val legacy = "0123456789ABCDEF"
        val text = NovaLauncherEntry.serialize(legacy, "Old PC", NovaLauncherGame(upper, 3, "Game"))
        val values = (NovaLauncherEntry.parse(text) as NovaLauncherEntry.Parsed.Entry).values
        assertEquals(legacy, values[NovaLauncherEntry.KEY_HOST_UUID])
        assertEquals(upper, values[NovaLauncherEntry.KEY_APP_UUID])
    }

    @Test
    fun aDeviceNameIsMarkedOnTheNameItself() {
        val cases = mapOf(
            "CON.Game" to "CON_.Game",
            "nul.txt" to "nul_.txt",
            "Aux .Thing" to "Aux_ .Thing",
            "LPT1" to "LPT1_",
            "Conan.Game" to "Conan.Game",
        )
        for ((name, expected) in cases) assertEquals(name, expected, NovaLauncherEntry.fileBaseName(name))
    }
}
