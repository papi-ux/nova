package com.papi.nova.launcherexport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The export as it runs against a folder: what it writes, what it finds again on the next run,
 * and everything it must leave alone.
 */
class NovaLauncherExporterTest {
    private val host = "11111111-2222-3333-4444-555555555555"
    private val otherHost = "99999999-8888-7777-6666-555555555555"
    private val pkg = "com.papi.nova.pre"
    private val portal = NovaLauncherGame("aaaaaaaa-0000-0000-0000-000000000001", 10, "Portal")
    private val celeste = NovaLauncherGame("aaaaaaaa-0000-0000-0000-000000000002", 11, "Celeste")
    private val hades = NovaLauncherGame("aaaaaaaa-0000-0000-0000-000000000003", 12, "Hades")

    private fun exporter(
        store: FakeLauncherStore,
        target: NovaLauncherTarget = NovaLauncherTarget.BEACON,
        esDe: FakeLauncherStore? = null,
        hostName: String = "Gaming PC",
        art: (NovaLauncherGame) -> ByteArray? = { null },
    ) = NovaLauncherExporter(target, host, hostName, pkg, store, esDe) { art(it) }

    private fun export(exporter: NovaLauncherExporter, vararg games: NovaLauncherGame) =
        runBlocking { exporter.export(games.toList()) }

    private fun entryOf(store: FakeLauncherStore, path: String) =
        (NovaLauncherEntry.parse(store.text(path)!!) as NovaLauncherEntry.Parsed.Entry).identity

    @Test
    fun aFirstExportWritesOneEntryPerGameInANovaFolder() {
        val store = FakeLauncherStore()
        store.put("Other system/game.zip", "zip")
        val report = export(exporter(store), portal, celeste)

        assertEquals(listOf("Other system/game.zip", "nova/Celeste.art", "nova/Portal.art"), store.files())
        assertEquals(NovaLauncherEntry.Identity(host, portal.appUuid, 10), entryOf(store, "nova/Portal.art"))
        assertEquals(2, report.added)
        assertEquals(0, report.failures.size)
        assertNull(report.problem)
        assertEquals("zip", store.text("Other system/game.zip"))
    }

    @Test
    fun aSecondRunWithNothingNewChangesNothing() {
        val store = FakeLauncherStore()
        export(exporter(store), portal, celeste)
        val writes = store.writes
        val creates = store.creates
        val report = export(exporter(store), portal, celeste)
        assertEquals(2, report.unchanged)
        assertEquals(0, report.added + report.updated)
        assertEquals(writes, store.writes)
        assertEquals(creates, store.creates)
    }

    @Test
    fun aRenamedGameKeepsItsEntryWhichTakesTheNewName() {
        val store = FakeLauncherStore()
        export(exporter(store), portal)
        val id = store.find("nova/Portal.art")!!.id

        val report = export(exporter(store), portal.copy(name = "Portal 2", appId = 99))
        assertEquals(listOf("nova/Portal 2.art"), store.files())
        assertEquals(id, store.find("nova/Portal 2.art")!!.id)
        assertEquals(NovaLauncherEntry.Identity(host, portal.appUuid, 99), entryOf(store, "nova/Portal 2.art"))
        assertEquals(1, report.updated)
        assertEquals(1, report.renamed)

        assertEquals("the rename is idempotent", 1, export(exporter(store), portal.copy(name = "Portal 2", appId = 99)).unchanged)
    }

    @Test
    fun aProviderThatCannotRenameKeepsTheOldNameAndStillUpdates() {
        val store = FakeLauncherStore()
        export(exporter(store), portal)
        store.find("nova/Portal.art")!!.canRename = false
        val report = export(exporter(store), portal.copy(name = "Portal 2"))
        assertEquals(listOf("nova/Portal.art"), store.files())
        assertEquals("Portal 2", (NovaLauncherEntry.parse(store.text("nova/Portal.art")!!) as NovaLauncherEntry.Parsed.Entry).values["app_name"])
        assertEquals(1, report.updated)
        assertEquals(0, report.renamed)
    }

    @Test
    fun anotherHostsEntryOfTheSameNameIsNeverWritten() {
        val store = FakeLauncherStore()
        val theirs = NovaLauncherEntry.serialize(otherHost, "Laptop", portal)
        store.put("nova/Portal.art", theirs)
        val report = export(exporter(store), portal)

        assertEquals(theirs, store.text("nova/Portal.art"))
        assertEquals(NovaLauncherEntry.Identity(host, portal.appUuid, 10), entryOf(store, "nova/Portal (Gaming PC).art"))
        assertEquals(1, report.added)
    }

    @Test
    fun aFileTheUserMadeIsNeverWrittenWhateverItsName() {
        val store = FakeLauncherStore()
        store.put("nova/Portal.art", "my own notes, not an entry")
        store.put("nova/Celeste.art", "[host_uuid] $host\n[app_name] Celeste\n")
        store.putBytes("nova/Hades.art", byteArrayOf(0xC3.toByte(), 0x28))
        export(exporter(store), portal, celeste, hades)

        assertEquals("my own notes, not an entry", store.text("nova/Portal.art"))
        assertEquals("[host_uuid] $host\n[app_name] Celeste\n", store.text("nova/Celeste.art"))
        assertArrayEquals(byteArrayOf(0xC3.toByte(), 0x28), store.find("nova/Hades.art")!!.bytes)
        assertNotNull(store.find("nova/Portal (Gaming PC).art"))
        assertNotNull(store.find("nova/Celeste (Gaming PC).art"))
        assertNotNull(store.find("nova/Hades (Gaming PC).art"))
    }

    @Test
    fun aRenameNeverTakesANameThatIsSomeoneElses() {
        val store = FakeLauncherStore()
        export(exporter(store), portal)
        store.put("nova/Celeste.art", "user file")
        export(exporter(store), portal.copy(name = "Celeste"))
        assertEquals("user file", store.text("nova/Celeste.art"))
        assertEquals(listOf("nova/Celeste (Gaming PC).art", "nova/Celeste.art"), store.files())
    }

    @Test
    fun twoGamesOfOneNameGetTwoEntries() {
        val store = FakeLauncherStore()
        val twin = NovaLauncherGame("aaaaaaaa-0000-0000-0000-000000000009", 50, "portal")
        export(exporter(store), portal, twin)
        assertEquals(2, store.files().size)
        val again = export(exporter(store), twin, portal)
        assertEquals("each finds its own entry again", 2, again.unchanged)
    }

    @Test
    fun anEntryFromTheSingleGameExportIsAdoptedInPlace() {
        val store = FakeLauncherStore()
        store.put(
            "nova/Old name.art",
            "# Artemis app entry\n# Generated by Artemis for Android\n\n[host_uuid] $host\n[host_name] PC\n" +
                "[app_uuid] ${portal.appUuid.uppercase()}\n[app_name] Old name\n",
        )
        store.find("nova/Old name.art")!!.canRename = false
        val report = export(exporter(store), portal)
        assertEquals(listOf("nova/Old name.art"), store.files())
        assertEquals(NovaLauncherEntry.Identity(host, portal.appUuid, 10), entryOf(store, "nova/Old name.art"))
        assertEquals(1, report.updated)

        val byId = FakeLauncherStore()
        byId.put("nova/x.art", "[host_uuid] $host\n[app_id] 10\n")
        byId.find("nova/x.art")!!.canRename = false
        export(exporter(byId), portal)
        assertEquals(listOf("nova/x.art"), byId.files())
    }

    @Test
    fun duplicateEntriesPreferTheFirstFileByNameAndUuidBeforeLegacyId() {
        val store = FakeLauncherStore()
        val portalUuid = "[host_uuid] $host\n[app_uuid] ${portal.appUuid}\n"
        val portalId = "[host_uuid] $host\n[app_id] ${portal.appId}\n"
        val celesteId = "[host_uuid] $host\n[app_id] ${celeste.appId}\n"
        store.put("nova/Z Portal.art", portalUuid)
        val firstPortal = store.put("nova/B Portal.art", portalUuid)
        store.put("nova/A Portal.art", portalId)
        store.put("nova/Z Celeste.art", celesteId)
        val firstCeleste = store.put("nova/B Celeste.art", celesteId)

        val report = export(exporter(store), portal, celeste)

        assertEquals(2, report.updated)
        assertEquals(firstPortal.id, store.find("nova/Portal.art")?.id)
        assertEquals(firstCeleste.id, store.find("nova/Celeste.art")?.id)
        assertEquals(portalUuid, store.text("nova/Z Portal.art"))
        assertEquals(portalId, store.text("nova/A Portal.art"))
        assertEquals(celesteId, store.text("nova/Z Celeste.art"))
    }

    @Test
    fun hostileGameNamesStayInsideTheFolder() {
        val store = FakeLauncherStore()
        val games = listOf("../../../sdcard/evil", "a/b\\c", "..", ".", "CON", "\n").mapIndexed { i, name ->
            NovaLauncherGame("aaaaaaaa-0000-0000-0000-00000000010$i", i + 1, name)
        }
        val report = runBlocking { exporter(store).export(games) }
        assertEquals(0, report.failures.size)
        assertTrue(store.files().all { it.startsWith("nova/") && it.count { c -> c == '/' } == 1 })
        assertNull(store.find("sdcard"))
    }

    @Test
    fun gamesWithoutAStableIdentityAreNotExported() {
        val store = FakeLauncherStore()
        val report = runBlocking {
            exporter(store).export(listOf(NovaLauncherGame("space.alex.library-v1", 1, "Space"), portal))
        }
        assertEquals(1, report.total)
        assertEquals(listOf("nova/Portal.art"), store.files())
    }

    @Test
    fun aFolderPickedAsNovaIsUsedAsItIs() {
        val store = FakeLauncherStore(rootName = "Nova")
        export(exporter(store), portal)
        assertEquals(listOf("Portal.art"), store.files())
    }

    @Test
    fun aReadOnlyFolderIsReportedBeforeAnythingIsWritten() {
        val store = FakeLauncherStore()
        store.rootNode.canCreate = false
        val report = export(exporter(store), portal)
        assertEquals(NovaLauncherExportProblem.READ_ONLY, report.problem)
        assertTrue(store.files().isEmpty())
    }

    @Test
    fun aFileInThePlaceOfTheFolderIsReported() {
        val store = FakeLauncherStore()
        store.put("nova", "a file")
        val report = export(exporter(store), portal)
        assertEquals(NovaLauncherExportProblem.NAME_IN_USE, report.problem)
        assertEquals("a file", store.text("nova"))
    }

    @Test
    fun revokedAccessIsReportedAsSuch() {
        val store = FakeLauncherStore()
        store.accessLostAfter = 0
        assertEquals(NovaLauncherExportProblem.ACCESS_LOST, export(exporter(store), portal).problem)
    }

    @Test
    fun oneFailedWriteIsReportedAndTheRestAreWritten() {
        val store = FakeLauncherStore()
        store.failWrite = { it == "Celeste.art" }
        val report = export(exporter(store), portal, celeste, hades)
        assertEquals(listOf(NovaLauncherExportFailure("Celeste", NovaLauncherExportProblem.PROVIDER)), report.failures)
        assertEquals("the half-made file is removed", listOf("nova/Hades.art", "nova/Portal.art"), store.files())
        assertEquals(2, report.added)
    }

    @Test
    fun aReadOnlyEntryIsReportedAndOthersGoOn() {
        val store = FakeLauncherStore()
        export(exporter(store), portal, celeste)
        store.find("nova/Portal.art")!!.writable = false
        store.find("nova/Portal.art")!!.canRename = false
        val report = export(exporter(store), portal.copy(appId = 1), celeste.copy(appId = 2))
        assertEquals(listOf(NovaLauncherExportFailure("Portal", NovaLauncherExportProblem.READ_ONLY)), report.failures)
        assertEquals(1, report.updated)
    }

    @Test
    fun accessLostPartWayStopsAndKeepsWhatWasWritten() {
        val store = FakeLauncherStore()
        export(exporter(store, NovaLauncherTarget.PEGASUS), portal)
        // Root, two listings, reading Portal's entry, creating Celeste's; its write is refused.
        store.accessLostAfter = 5
        val report = export(exporter(store, NovaLauncherTarget.PEGASUS), portal, celeste, hades)
        assertEquals(NovaLauncherExportProblem.ACCESS_LOST, report.problem)
        assertTrue(report.processed < 3)
        assertNotNull(store.find("nova/Portal.art"))
    }

    @Test
    fun cancelStopsAfterTheGameInHandAndWhatWasWrittenStays() {
        val store = FakeLauncherStore()
        val exporter = exporter(store, NovaLauncherTarget.PEGASUS)
        // Celeste, Hades, Portal by name: Cancel while Hades is in hand.
        val report = runBlocking {
            exporter.export(listOf(portal, celeste, hades)) { progress ->
                if (progress.completed == 1) exporter.cancel()
            }
        }
        assertTrue(report.cancelled)
        assertEquals(2, report.processed)
        assertEquals(listOf("nova/Celeste.art", "nova/Hades.art", "nova/metadata.pegasus.txt"), store.files())
        val metadata = store.text("nova/metadata.pegasus.txt")!!
        assertTrue("the metadata covers what was written", metadata.contains("file: Hades.art"))
        assertFalse(metadata.contains("Portal"))
    }

    @Test
    fun aNameTheProviderChangesIsTheOneRecorded() {
        val store = FakeLauncherStore()
        store.put("nova/Portal.art", "made by another app after Nova looked").hidden = true
        export(exporter(store, NovaLauncherTarget.PEGASUS), portal)
        assertEquals("made by another app after Nova looked", store.text("nova/Portal.art"))
        assertNotNull(store.find("nova/Portal (1).art"))
        assertTrue(store.text("nova/metadata.pegasus.txt")!!.contains("file: Portal (1).art"))
    }

    @Test
    fun aProviderThatDropsTheExtensionLeavesNoUnlistableFile() {
        val store = FakeLauncherStore()
        store.createNameOverride = { "$it.bin" }
        val report = export(exporter(store), portal)
        assertEquals(1, report.failures.size)
        assertTrue(store.files().isEmpty())
    }

    @Test
    fun pegasusGamesLaunchWithTheShortcutExtrasAndOtherHostsStay() {
        val store = FakeLauncherStore()
        val theirs = "game: Their Game\nfile: Their Game.art\nx-nova-host: $otherHost\nx-nova-app: ${hades.appUuid}\n"
        store.put("nova/metadata.pegasus.txt", "# my notes\n\ngame: Hand written\nfile: hand.art\n\n$theirs")
        export(exporter(store, NovaLauncherTarget.PEGASUS), portal, celeste)
        val metadata = store.text("nova/metadata.pegasus.txt")!!

        assertTrue(metadata.contains("# my notes"))
        assertTrue(metadata.contains("game: Hand written\nfile: hand.art"))
        assertTrue(metadata.contains(theirs.trimEnd()))
        assertTrue(metadata.contains("collection: Nova\nshortname: nova\nextensions: art\n"))
        assertTrue(
            metadata.contains(
                "game: Portal\nfile: Portal.art\n" +
                    "launch: am start -n com.papi.nova.pre/com.papi.nova.ShortcutTrampoline -e UUID $host " +
                    "-e AppUUID ${portal.appUuid} -e AppId 10\n",
            ),
        )
        val writes = store.writes
        export(exporter(store, NovaLauncherTarget.PEGASUS), portal, celeste)
        assertEquals("unchanged metadata is not rewritten", metadata, store.text("nova/metadata.pegasus.txt"))
        assertEquals(writes, store.writes)
    }

    @Test
    fun aRenameMovesNovasCoverAndLeavesTheUsersCover() {
        val store = FakeLauncherStore()
        val art = mutableMapOf(portal.appUuid to byteArrayOf(1, 2, 3), celeste.appUuid to byteArrayOf(4))
        store.putBytes("nova/media/Celeste/boxFront.png", byteArrayOf(9))
        val first = export(exporter(store, NovaLauncherTarget.PEGASUS) { art[it.appUuid] }, portal, celeste)
        assertEquals(1, first.coversWritten)
        assertEquals("a cover the user chose is kept", 1, first.coversKept)
        assertArrayEquals(byteArrayOf(1, 2, 3), store.find("nova/media/Portal/boxFront.jpg")!!.bytes)
        assertNull(store.find("nova/media/Celeste/boxFront.jpg"))
        assertTrue(store.text("nova/metadata.pegasus.txt")!!.contains("assets.box_front: media/Portal/boxFront.jpg"))

        art[portal.appUuid] = byteArrayOf(7, 7)
        export(exporter(store, NovaLauncherTarget.PEGASUS) { art[it.appUuid] }, portal.copy(name = "Portal 2"), celeste)
        assertNull("Nova's own cover moves with the entry", store.find("nova/media/Portal/boxFront.jpg"))
        assertArrayEquals(byteArrayOf(7, 7), store.find("nova/media/Portal 2/boxFront.jpg")!!.bytes)
        assertArrayEquals(byteArrayOf(9), store.find("nova/media/Celeste/boxFront.png")!!.bytes)
    }

    @Test
    fun aCoverTheUserReplacedIsTheirs() {
        val store = FakeLauncherStore()
        export(exporter(store, NovaLauncherTarget.PEGASUS) { byteArrayOf(1) }, portal)
        store.putBytes("nova/media/Portal/boxFront.jpg", byteArrayOf(5, 5, 5))
        val report = export(exporter(store, NovaLauncherTarget.PEGASUS) { byteArrayOf(2) }, portal)
        assertEquals(1, report.coversKept)
        assertArrayEquals(byteArrayOf(5, 5, 5), store.find("nova/media/Portal/boxFront.jpg")!!.bytes)

        val forged = FakeLauncherStore()
        forged.putBytes("nova/media/Portal/boxFront.jpg", byteArrayOf(5))
        forged.put(
            "nova/${NovaLauncherExportManifest.FILE_NAME}",
            "art\tentries\t../../DCIM/photo.jpg\t${NovaLauncherExportManifest.sha256(byteArrayOf(5))}\t$host\t${portal.appUuid}\n",
        )
        export(exporter(forged, NovaLauncherTarget.PEGASUS) { byteArrayOf(2) }, portal)
        assertArrayEquals("a record outside the cover paths is ignored", byteArrayOf(5), forged.find("nova/media/Portal/boxFront.jpg")!!.bytes)
    }

    @Test
    fun esDeGetsItsSystemMergedRulesForEveryPackageAndCovers() {
        val roms = FakeLauncherStore()
        val esDe = FakeLauncherStore(rootName = "ES-DE")
        esDe.put(
            "custom_systems/es_systems.xml",
            "<?xml version=\"1.0\"?>\n<systemList>\n    <system>\n        <name>mine</name>\n    </system>\n" +
                "    <system>\n        <name>nova</name>\n        <fullname>Old</fullname>\n    </system>\n</systemList>\n",
        )
        esDe.putBytes("downloaded_media/nova/covers/Celeste.png", byteArrayOf(8))
        val report = export(
            exporter(roms, NovaLauncherTarget.ES_DE, esDe) { byteArrayOf(1) },
            portal,
            celeste,
        )
        val systems = esDe.text("custom_systems/es_systems.xml")!!
        assertTrue(systems.contains("<name>mine</name>"))
        assertFalse(systems.contains("<fullname>Old</fullname>"))
        assertTrue(systems.contains("%DATA%=%ROMPROVIDER%"))
        assertEquals(1, Regex("<name>nova</name>").findAll(systems).count())
        val rules = esDe.text("custom_systems/es_find_rules.xml")!!
        val entries = Regex("<entry>(.*?)</entry>").findAll(rules).map { it.groupValues[1] }.toList()
        assertEquals("com.papi.nova.pre/com.papi.nova.ShortcutTrampoline", entries.first())
        assertTrue(entries.contains("com.papi.nova/com.papi.nova.ShortcutTrampoline"))
        assertEquals(NovaLauncherConfigResult.Written, report.config)
        assertArrayEquals(byteArrayOf(1), esDe.find("downloaded_media/nova/covers/Portal.jpg")!!.bytes)
        assertNull("the user's own cover in another format wins", esDe.find("downloaded_media/nova/covers/Celeste.jpg"))
        assertNull("ES-DE needs no Pegasus metadata", roms.find("nova/metadata.pegasus.txt"))

        val systemsWrites = esDe.writes
        export(exporter(roms, NovaLauncherTarget.ES_DE, esDe) { byteArrayOf(1) }, portal, celeste)
        assertEquals("a second run rewrites nothing in ES-DE", systemsWrites, esDe.writes)
    }

    @Test
    fun anEsDeFileNovaCannotReadSafelyIsLeftAlone() {
        for (bad in listOf(
            "<systemList><system>",
            "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><systemList>&e;</systemList>",
            "<somethingElse/>",
        )) {
            val roms = FakeLauncherStore()
            val esDe = FakeLauncherStore(rootName = "ES-DE")
            esDe.put("custom_systems/es_systems.xml", bad)
            val report = export(exporter(roms, NovaLauncherTarget.ES_DE, esDe), portal)
            assertEquals(bad, esDe.text("custom_systems/es_systems.xml"))
            assertTrue(report.config is NovaLauncherConfigResult.Refused)
            assertEquals("entries are still written", 1, report.added)
        }
    }

    @Test
    fun beaconAndDaijishoGetEntriesOnlyAndCommandsForTheInstalledPackage() {
        for (target in listOf(NovaLauncherTarget.BEACON, NovaLauncherTarget.DAIJISHO)) {
            val store = FakeLauncherStore()
            export(exporter(store, target) { byteArrayOf(1) }, portal)
            assertEquals(listOf("nova/Portal.art"), store.files())
        }
        assertEquals(
            "am start -n com.papi.nova.pre/com.papi.nova.ShortcutTrampoline -a android.intent.action.VIEW " +
                "--grant-read-uri-permission -d {file_uri}",
            NovaLauncherTarget.BEACON.launchCommand(pkg),
        )
        assertEquals(
            "-n com.papi.nova/com.papi.nova.ShortcutTrampoline -a android.intent.action.VIEW " +
                "--grant-read-uri-permission -d {file.uri}",
            NovaLauncherTarget.DAIJISHO.launchCommand("com.papi.nova"),
        )
        assertNull(NovaLauncherTarget.ES_DE.launchCommand(pkg))
        assertEquals(listOf("com.papi.nova.debug", "com.papi.nova", "com.papi.nova.pre", "com.papi.nova.root"),
            NovaLauncherTarget.packagesFor("com.papi.nova.debug"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aPackageNameThatCouldBreakACommandIsRefused() {
        NovaLauncherTarget.component("com.papi.nova; rm -rf /")
    }
}
