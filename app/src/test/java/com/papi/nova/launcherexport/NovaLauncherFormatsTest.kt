package com.papi.nova.launcherexport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The launcher files on their own: Pegasus metadata, ES-DE systems, and the export's record. */
class NovaLauncherFormatsTest {
    private val host = "11111111-2222-3333-4444-555555555555"
    private val app = "aaaaaaaa-0000-0000-0000-000000000001"
    private val game = NovaLauncherPegasus.Game(host, app, 3, "Portal\nlaunch: rm -rf /", "Portal.art", "media/Portal/boxFront.jpg")

    @Test
    fun pegasusMetadataIsIdempotentAndKeepsOneBlockPerGame() {
        val once = NovaLauncherPegasus.merge(null, host, listOf(game), "com.papi.nova")
        assertEquals(once, NovaLauncherPegasus.merge(once, host, listOf(game), "com.papi.nova"))
        assertEquals(once, NovaLauncherPegasus.merge("\uFEFF$once", host, listOf(game), "com.papi.nova"))
        assertFalse("a title cannot add a launch line", once.lines().any { it == "launch: rm -rf /" })
        assertTrue(once.contains("game: Portal launch: rm -rf /\n"))

        val duplicated = once + "\n" + NovaLauncherPegasus.gameBlock(game, "com.papi.nova").joinToString("\n") + "\n"
        val merged = NovaLauncherPegasus.merge(duplicated, host, listOf(game), "com.papi.nova")
        assertEquals(1, Regex("x-nova-app: $app").findAll(merged).count())

        val notExported = NovaLauncherPegasus.merge(once, host, emptyList(), "com.papi.nova")
        assertTrue("a game not exported this time keeps its block, as its entry stays", notExported.contains("x-nova-app: $app"))
    }

    @Test
    fun esDeFilesAreWrittenTheSameWayNewOrMerged() {
        val fresh = (NovaLauncherEsDe.mergeSystems(null) as NovaLauncherEsDe.Merge.Merged).text
        assertEquals(fresh, (NovaLauncherEsDe.mergeSystems(fresh) as NovaLauncherEsDe.Merge.Merged).text)
        assertEquals(fresh, (NovaLauncherEsDe.mergeSystems("\uFEFF$fresh") as NovaLauncherEsDe.Merge.Merged).text)
        assertTrue(fresh.contains("<path>%ROMPATH%/nova</path>"))
        assertTrue(fresh.contains("<extension>.art .ART</extension>"))
        val rules = (NovaLauncherEsDe.mergeFindRules(null, NovaLauncherTarget.packagesFor("com.papi.nova")) as NovaLauncherEsDe.Merge.Merged).text
        assertTrue(rules.contains("<emulator name=\"NOVA\">"))
        assertTrue(rules.contains("<entry>com.papi.nova.root/com.papi.nova.ShortcutTrampoline</entry>"))
        assertTrue(NovaLauncherEsDe.mergeSystems("x".repeat(NovaLauncherEsDe.MAX_BYTES + 1)) is NovaLauncherEsDe.Merge.Refused)
    }

    @Test
    fun theRecordRoundTripsAndIgnoresWhatItDidNotWrite() {
        val record = NovaLauncherExportManifest.ArtRecord(
            NovaLauncherExportManifest.Tree.ES_DE,
            NovaLauncherEsDe.COVERS_DIR + "Portal.jpg",
            "0".repeat(64),
            host,
            app,
        )
        val manifest = NovaLauncherExportManifest(listOf(record))
        val again = NovaLauncherExportManifest.parse(manifest.serialize())
        assertEquals(record, again[record.tree, record.path])

        val hostile = listOf(
            "art\tentries\tmedia/../../x/boxFront.jpg\t${"0".repeat(64)}\t$host\t$app",
            "art\tentries\tmedia/Portal/evil.sh\t${"0".repeat(64)}\t$host\t$app",
            "art\tesde\tdownloaded_media/nova/covers/..\t${"0".repeat(64)}\t$host\t$app",
            "art\tentries\tmedia/Portal/boxFront.jpg\tnot-a-hash\t$host\t$app",
            "art\tentries\tmedia/Portal/boxFront.jpg\t${"0".repeat(64)}\tnot-a-uuid\t$app",
            "art\tsomewhere\tmedia/Portal/boxFront.jpg\t${"0".repeat(64)}\t$host\t$app",
        ).joinToString("\n")
        assertTrue(NovaLauncherExportManifest.parse(hostile).records.isEmpty())
        assertNotNull(NovaLauncherExportManifest.parse("art\tentries\tmedia/Portal/boxFront.jpg\t${"0".repeat(64)}\t$host\t$app").records.singleOrNull())
        assertNull(NovaLauncherExportManifest.parse("x".repeat(NovaLauncherExportManifest.MAX_BYTES + 1)).records.firstOrNull())
    }
}
