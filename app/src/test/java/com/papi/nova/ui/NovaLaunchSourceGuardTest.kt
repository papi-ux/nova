package com.papi.nova.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class NovaLaunchSourceGuardTest {

    @Test
    fun gameDetailLaunchUsesSelectedMangoHudState() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        // launchConfirmed is shared by the primary action, the option picker and the
        // expanded review, so the MangoHUD state is asserted where they all pass through.
        // launchConfirmed and attemptLaunch moved above the preflight loader, which has to
        // be able to replay a held launch, so these markers follow the declaration order
        // rather than the old one.
        val launchConfirmed = detail.section("fun launchConfirmed(", "fun attemptLaunch(")
        val launchModeSelection = detail.section("fun selectLaunchMode(", "fun resetProfile(")

        assertTrue(
            "every launch path should pass the selected MangoHUD state into the launch request",
            launchConfirmed.contains("currentGame.copy(mangohud = mangoHudEnabled)")
        )
        assertTrue(
            "inline mode selection should keep the selected MangoHUD state in preview/preflight state",
            launchModeSelection.contains("loadOptimization(profilePreference, usesVirtualDisplay = PolarisGame.normalizeLaunchMode(mode) == PolarisGame.MODE_HOST_VIRTUAL_DISPLAY)") &&
                launchModeSelection.contains("currentGame = currentGame.copy(launchMode = updatedLaunchMode)")
        )
    }

    @Test
    fun libraryLaunchSynchronizesMangoHudBeforeStartingStream() {
        val activity = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")
        val launchGame = activity.section(
            "private fun launchGame(",
            "private fun resumeActiveSession("
        )

        assertTrue(
            "library launch should explicitly sync MangoHUD state before starting the stream",
            launchGame.contains("apiClient.setMangoHud(game.id, game.mangohud)") &&
                launchGame.indexOf("apiClient.setMangoHud(game.id, game.mangohud)") <
                launchGame.indexOf("ServerHelper.doStart(")
        )
    }

    @Test
    fun desktopSteamDecisionSheetUsesNovaGlassAndExplicitMirrorDesktopPlumbing() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val serverHelper = readSource("src/main/java/com/papi/nova/utils/ServerHelper.kt")
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val streamConfiguration = readSource("src/main/java/com/papi/nova/nvstream/StreamConfiguration.kt")
        val nvHttp = readSource("src/main/java/com/papi/nova/nvstream/http/NvHTTP.kt")
        val decisionRows = detail.section(
            "internal fun NovaDesktopSteamLaunchDecisionRows(",
            "internal fun NovaSteamChoiceRow("
        )

        assertTrue(
            "the desktop Steam choice belongs in the Launch mode destination, not a sheet or an alert raised over the artwork",
            detail.contains("destination = NovaGameDetailDestination.PLAY_SETUP") &&
                detail.contains("steamDecision = decision") &&
                !detail.contains("BottomSheetDialog(") &&
                !detail.contains("AlertDialog.Builder")
        )
        assertTrue(
            "the decision should offer explicit Private Stream, Mirror Desktop, and close-Steam paths",
            decisionRows.contains("nova_desktop_steam_private_stream") &&
                decisionRows.contains("nova_desktop_steam_mirror_desktop") &&
                decisionRows.contains("NovaSteamLaunchChoice.CLOSE_STEAM_THEN_PRIVATE")
        )
        assertTrue(
            "a blocked option stays visible and inert, because the reason it is blocked is the useful part",
            decisionRows.contains("enabled = decision.privateStreamEnabled") &&
                decisionRows.contains("caption = decision.privateStreamUnavailableReason")
        )
        // This asserted on the option path's own copy of the decision. It had one, which was
        // the problem: two launch paths meant two places for the guard to be got round, and
        // only one of them was ever watched. There is one now, and the option's display mode
        // is what it is judged on.
        assertTrue(
            "Launch Options must not bypass desktop-Steam safety for selected private headless launches",
            detail.contains("fun attemptLaunch(useSdr: Boolean = false) {") &&
                detail.contains("val optimization = launchOptimization()") &&
                detail.contains("steamDecision = decision")
        )
        assertTrue(
            "Mirror Desktop must be carried as an explicit launch override through the stream launch path",
            detail.contains("mirrorDesktop = true") &&
                serverHelper.contains("Game.EXTRA_MIRROR_DESKTOP") &&
                game.contains("EXTRA_MIRROR_DESKTOP") &&
                game.contains(".setMirrorDesktop(workerLaunch == null && mirrorDesktop)") &&
                game.contains(".setForcePrivateAfterSteamClose(workerLaunch == null && forcePrivateAfterSteamClose)") &&
                streamConfiguration.contains("fun setMirrorDesktop(enable: Boolean)") &&
                streamConfiguration.contains("fun setForcePrivateAfterSteamClose(enable: Boolean)") &&
                nvHttp.contains("&mirrorDesktop=") &&
                nvHttp.contains("&launchMode=mirror_desktop")
        )
    }

    @Test
    fun launchFailureAndDesktopSteamActionsUseNovaThemedFlow() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val serverHelper = readSource("src/main/java/com/papi/nova/utils/ServerHelper.kt")
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val nvHttp = readSource("src/main/java/com/papi/nova/nvstream/http/NvHTTP.kt")
        val errorSection = game.section(
            "var dialogText:String = getResources().getString(R.string.conn_error_msg)",
            "private fun showNovaLaunchIssueSheet"
        )

        // Pinned on the rows that actually render. This asserted onForcePrivateAfterSteamClose
        // until it was noticed that the only declaration of that parameter lived in a
        // composable nothing called, so the guard was green off dead code while the live
        // path went unwatched.
        assertTrue(
            "desktop Steam decision should expose an explicit force-private path that closes desktop Steam before private launch",
            detail.contains("decision.forcePrivateAfterSteamCloseEnabled") &&
                detail.contains("onChoice(NovaSteamLaunchChoice.CLOSE_STEAM_THEN_PRIVATE)") &&
                detail.contains("nova_desktop_steam_force_private") &&
                serverHelper.contains("Game.EXTRA_FORCE_PRIVATE_AFTER_STEAM_CLOSE") &&
                game.contains("EXTRA_FORCE_PRIVATE_AFTER_STEAM_CLOSE") &&
                nvHttp.contains("closeDesktopSteamForPrivate=1") &&
                nvHttp.contains("launchMode=force_private_stream")
        )
        assertTrue(
            "a launch must wait for the preflight the desktop Steam guard is read from -- guarded on the " +
                "RAW blob, because a resolution pick or fps pin makes the composed blob non-null while " +
                "the guard's answer is still on the wire",
            detail.contains("val preflightInFlight: Boolean = false") &&
                // In flight with no plan settled: the last plan rides along only to be shown (#18).
                detail.contains("fun recheckState() = NovaGameDetailOptimizationState(\n            preflightInFlight = true,\n            lastPlan = ") &&
                detail.contains("when (optimizationState.launchPreflightGate())") &&
                detail.contains("NovaLaunchPreflightGate.WAIT ->") &&
                detail.contains("if (launchCanReplay)")
        )
        assertTrue(
            "every launch path must come through the one gate, so a second path cannot go round the guard the first one gained",
                detail.contains("onPrimaryLaunch = if (canOfferSdrLaunch()) ({ attemptLaunch(true) }) else ({ attemptLaunch() })") &&
                !detail.contains("fun launchSelected(") &&
                // A settle that fires late must not let a launch through on the previous
                // value, so it marks in flight now and the launch flushes it early.
                detail.contains("optimizationState = recheckState()") &&
                detail.contains("preflightRequestFence.invalidate()") &&
                detail.contains("settleJob?.cancel()") &&
                detail.contains("flushSettled()")
        )
        assertTrue(
            "Game connection failures should route through the Nova themed launch issue drawer instead of legacy square Dialog.displayDialog",
            game.contains("showNovaLaunchIssueSheet(") &&
                ! errorSection.contains("Dialog.displayDialog(")
        )
        // The launch issue is a full-screen state page now: no sheet, so no theme background
        // to peek out as a clipped bump and no handle to drag it away.
        val launchIssue = game.section("private fun showNovaLaunchIssueSheet(", "private fun finishSecondScreen(")
        val launchIssuePage = readSource("src/main/java/com/papi/nova/ui/NovaLaunchIssuePage.kt")
        assertTrue(
            "Launch issue must be a full-screen Nova state page, not a sheet whose theme background can peek out as a clipped bump",
            launchIssue.contains("novaLaunchIssuePage(") &&
                launchIssuePage.contains("NovaStatePage.Problem(") &&
                launchIssue.contains("surfaces.show(page)") &&
                !launchIssue.contains("BottomSheetDialog") &&
                !game.contains("setBackgroundColor(Color.rgb(18, 22, 28))")
        )
        assertTrue(
            "B on a failed launch returns to Nova and never retries: each page states its back as the way out (R5)",
            launchIssuePage.split("NovaStatePage.Problem(").size == 3 &&
                launchIssuePage.split("back = NovaProblemBack.Close(").size == 3
        )
        // Group 3: game detail and Polaris Sync host no bottom sheet any more (Play Setup is a panel
        // in the detail window, Polaris Sync a page of the library's System panel), so there is no
        // sheet behaviour of theirs left to lock; a panel is dragged only by its frame, and the
        // sheet drag handle went with the sheet (R13 bans default drag handles).
        assertTrue(
            "game detail content scrolls without dragging anything away: no sheet behaviour and no drag handle",
            !detail.contains("BottomSheetBehavior") &&
                !detail.contains("novaSheetHandleDrag") &&
                !detail.contains("NovaSheetDragHandle(")
        )
    }


    @Test
    fun transientPopupsUseQuietThemeAwareChromeInsteadOfPurpleSnackbarCards() {
        val snackbar = readSource("src/main/java/com/papi/nova/ui/NovaSnackbar.kt")
        val game = readSource("src/main/java/com/papi/nova/Game.kt")

        assertTrue(
            "Nova Snackbar should use active NovaThemeManager glass tokens, not hardcoded elevated purple card colors",
            snackbar.contains("NovaThemeManager.getDialogBackgroundColor(activity)") &&
                snackbar.contains("NovaThemeManager.getTextPrimaryColor(activity)") &&
                snackbar.contains("NovaThemeManager.getAccentColor(activity)") &&
                !snackbar.contains("setBackgroundTint(activity.getColor(R.color.nova_bg_elevated))")
        )
        assertTrue(
            "Streaming transient messages should not stack Android toast/purple card popups over the launch drawer/overlay",
            game.contains("showQuietStreamTransientMessage") &&
                game.contains("NovaSnackbar.showQuiet") &&
                !game.section("override fun displayTransientMessage", "override fun rumble").contains("Toast.makeText")
        )
    }

    @Test
    fun composeBottomSheetsUseThemeAwareGlassHostInsteadOfStaticOldThemeInset() {
        val gameDetail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val library = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")

        assertTrue(
            "the game detail window hosts no bottom sheet and no legacy alert at all, so there is no Material host left to restyle",
            !gameDetail.contains("BottomSheetDialog(") &&
                !gameDetail.contains("AlertDialog.Builder") &&
                !gameDetail.contains("sheet.setBackgroundResource")
        )
        assertTrue(
            "a destination is a surface, not media: its glass must sit on an opaque ground or the artwork reads straight through it",
            gameDetail.contains(".background(colors.window)\n            .background(surfaces.panel)") ||
                gameDetail.contains(".background(colors.window)\n                .background(surfaces.panel)")
        )
        assertTrue(
            "Polaris Sync is a page of the library's System panel now, drawn on the panel's own theme-aware surface, so no sheet host with a static inset background is left",
            library.contains("return LibraryPage.PolarisSync(getString(R.string.nova_polaris_sync_title))") &&
                !library.contains("NovaPolarisSyncSheet") &&
                !library.contains("sheet.setBackgroundResource")
        )
    }

    @Test
    fun virtualLaunchPreflightUsesHostVirtualDisplayContractConstants() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val trampoline = readSource("src/main/java/com/papi/nova/ShortcutTrampoline.kt")
        val displayMode = readSource("src/main/java/com/papi/nova/api/PolarisStreamDisplayMode.kt")

        val preflightHelper = readSource("src/main/java/com/papi/nova/ui/NovaLaunchPreflight.kt")

        assertTrue(displayMode.contains("fun preflightModeForLaunch("))
        assertTrue(displayMode.contains("PolarisClientSettings.MODE_HOST_VIRTUAL_DISPLAY"))
        assertTrue(displayMode.contains("PolarisClientSettings.MODE_HEADLESS_STREAM"))
        // All launch surfaces ride the one preflight helper. Staged fix step 1: a
        // per-game launch must NOT push a host stream mode (that durably clobbered the
        // host-wide default). The helper pushes only per-client display/bitrate now; the
        // per-session mode returns via /launch in step 2.
        assertTrue(preflightHelper.contains("apiClient.updateClientSettings("))
        assertTrue(preflightHelper.contains("displayMode = PreferenceConfiguration.formatStreamingDisplayMode"))
        assertTrue(
            "launch preflight must not push stream_display_mode",
            !preflightHelper.contains("streamDisplayMode ="),
        )
        assertTrue(detail.contains("NovaLaunchPreflight.push("))
        assertTrue(trampoline.contains("NovaLaunchPreflight.push("))
    }

    @Test
    fun shortcutLaunchUsesPolarisPreflightBeforeStartingStream() {
        val trampoline = readSource("src/main/java/com/papi/nova/ShortcutTrampoline.kt")
        val serverHelper = readSource("src/main/java/com/papi/nova/utils/ServerHelper.kt")
        val directLaunch = trampoline.section(
            "if (currentApp != null) {",
            "} else {\n                                            finish()"
        )

        assertTrue(
            "shortcut launch should split read-only Polaris metadata resolution from side-effecting launch preflight",
            trampoline.contains("private fun resolvePolarisShortcutLaunchPlan(") &&
                trampoline.contains("private fun applyPolarisShortcutLaunchPreflight(")
        )

        val resolvePlan = trampoline.section(
            "private fun resolvePolarisShortcutLaunchPlan(",
            "private fun applyPolarisShortcutLaunchPreflight("
        )
        val applyPreflight = trampoline.section(
            "private fun applyPolarisShortcutLaunchPreflight(",
            "private fun findPolarisShortcutGame("
        )
        val startIntent = trampoline.section(
            "private fun createShortcutStartIntent(",
            "private fun startConfirmedShortcutLaunch("
        )

        assertTrue(
            "shortcut launch should resolve Polaris library metadata before direct game start without mutating host/client state",
            resolvePlan.contains("findPolarisShortcutGame(apiClient, shortcutApp)") &&
                trampoline.contains("apiClient.getGames(limit = 100)") &&
                !resolvePlan.contains("setMangoHud(") &&
                !resolvePlan.contains("syncShortcutLaunchPreflightSettings") &&
                !resolvePlan.contains("getOptimization(")
        )
        assertTrue(
            "shortcut launch should resolve deterministic preset fields before pushing the exact launch contract",
            applyPreflight.contains("apiClient.setMangoHud(polarisGame.id, polarisGame.mangohud)") &&
                applyPreflight.contains("apiClient.getClientSettings()") &&
                applyPreflight.contains("apiClient.getOptimization(") &&
                !applyPreflight.contains("recoveryLaunchProfile(") &&
                applyPreflight.contains("NovaGameDetailUiState.from(") &&
                applyPreflight.contains("NovaLaunchModeOverrides.loadAvailable(") &&
                applyPreflight.contains("val launchUsesVirtualDisplay = launchUiState.playUsesVirtualDisplay") &&
                applyPreflight.contains("val launchMirrorDesktop = false") &&
                applyPreflight.contains("val launchResolution = StreamSyncManager.resolveAutoSafeResolution(") &&
                applyPreflight.contains("val launchFps = StreamSyncManager.resolveAutoSafeTargetFps(") &&
                applyPreflight.contains("val launchBitrateKbps = StreamSyncManager.resolveAutoSafeBitrateKbps(") &&
                applyPreflight.indexOf("apiClient.getOptimization(") <
                    applyPreflight.indexOf("syncShortcutLaunchPreflightSettings(") &&
                trampoline.contains("applyPolarisShortcutLaunchPreflight(details, it, prefConfig.useVirtualDisplay)") &&
                directLaunch.contains("startConfirmedShortcutLaunch(")
        )
        assertTrue(
            "shortcut launch should carry deterministic fields into Game without persisting them as paired settings",
            directLaunch.contains("createShortcutStartIntent(") &&
                trampoline.contains("createShortcutStartIntent(details, activeBinder, readyLaunchPlan, withVirtualDisplay)") &&
                startIntent.contains("readyLaunchPlan.profilePreference") &&
                startIntent.contains("readyLaunchPlan.launchOptimizationJson") &&
                applyPreflight.contains("width = preferences.width") &&
                applyPreflight.contains("height = preferences.height") &&
                applyPreflight.contains("fps = preferences.fps") &&
                // The one-launch metered/normalized bitrate stays in the
                // resolved optimization envelope. Paired settings retain the
                // user's ordinary bitrate instead of persisting that lock.
                applyPreflight.contains("bitrateKbps = preferences.bitrate") &&
                applyPreflight.contains("launchOptimizationJson = composed?.toString()") &&
                trampoline.contains("readyLaunchPlan.usesVirtualDisplay") &&
                trampoline.contains("streamWidth = readyLaunchPlan.streamWidth") &&
                trampoline.contains("streamHeight = readyLaunchPlan.streamHeight") &&
                trampoline.contains("streamFps = readyLaunchPlan.streamFps") &&
                trampoline.contains("streamMode = readyLaunchPlan.streamMode") &&
                serverHelper.contains("Game.EXTRA_AI_PROFILE_PREFERENCE") &&
                serverHelper.contains("Game.EXTRA_LAUNCH_OPTIMIZATION")
        )
    }

    @Test
    fun libraryFollowsUpActiveSessionRefreshAfterReturningFromStream() {
        val activity = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val quickMenu = readSource("src/main/java/com/papi/nova/ui/NovaQuickMenu.kt")
        val onResume = activity.section(
            "override fun onResume()",
            "override fun onKeyDown("
        )
        val refresh = activity.section(
            "private fun refreshActiveSession(",
            "private fun scheduleActiveSessionFollowUpRefreshes("
        )
        val followUps = activity.section(
            "private fun scheduleActiveSessionFollowUpRefreshes(",
            "private fun queryActiveSession()"
        )
        val endSession = game.section(
            "fun endSession()",
            "fun quit()"
        )
        val markLocalSessionEnd = game.section(
            "private fun markLocalSessionEnd()",
            "fun disconnect()"
        )

        assertTrue(
            "Game End should mark the local session card stale before returning to Library",
            endSession.contains("markLocalSessionEnd()") &&
                markLocalSessionEnd.contains("NovaSessionEndSignal.mark(") &&
                markLocalSessionEnd.contains("EXTRA_PC_UUID") &&
                markLocalSessionEnd.contains("EXTRA_HOST")
        )
        assertTrue(
            "Game stop should also mark local End so all confirmed quit paths clear the Library session card",
            game.contains("if (quitOnStop && !watchOnlyRequested)") &&
                game.contains("markLocalSessionEnd()")
        )
        assertTrue(
            "Game should write the local End marker only once so stopConnection cannot re-mark after Library consumes it",
            game.contains("localSessionEndMarked") &&
                markLocalSessionEnd.contains("if (localSessionEndMarked)") &&
                markLocalSessionEnd.contains("localSessionEndMarked = true")
        )
        assertTrue(
            "Command Center End should defer the local End marker to Game's confirmed end: the header's split confirms, then Game ends the session",
            !quickMenu.contains("NovaSessionEndSignal.mark(") &&
                quickMenu.contains("end = game::endSession") &&
                quickMenu.contains("onEndStream = { haptic(sessionEnd::perform) }")
        )
        assertTrue(
            "Library resume should consume the local End marker before polling can re-add a paused session",
            onResume.contains("refreshActiveSession(scheduleFollowUps = true)") &&
                refresh.contains("val generation = beginActiveSessionRefresh()") &&
                refresh.contains("if (consumeLocalSessionEndSignal())") &&
                refresh.indexOf("val generation = beginActiveSessionRefresh()") <
                    refresh.indexOf("if (consumeLocalSessionEndSignal())")
        )
        assertTrue(
            "initial session refresh should consume a local End marker before querying Polaris",
            refresh.contains("if (consumeLocalSessionEndSignal())") &&
                refresh.contains("activeSession = null") &&
                refresh.contains("clearOnly = true") &&
                refresh.contains("generation = generation") &&
                refresh.indexOf("if (consumeLocalSessionEndSignal())") <
                    refresh.indexOf("queryActiveSession()")
        )
        assertTrue(
            "Library should consume the End marker scoped by both PC UUID and host",
            activity.contains("NovaSessionEndSignal.consume(this, streamPcUuid, streamHost)")
        )

        assertTrue(
            "library resume should schedule delayed active-session refreshes for host quit teardown",
            onResume.contains("refreshActiveSession(scheduleFollowUps = true)")
        )
        assertTrue(
            "cold start should schedule delayed refreshes independently of game-library loading",
            activity.contains("setContentView(content)\n        refreshActiveSession(scheduleFollowUps = true)") &&
                refresh.contains("if (published && scheduleFollowUps && refreshed != null)") &&
                refresh.contains("generation = generation")
        )
        assertTrue(
            "follow-up refreshes should wait before polling Polaris again",
            followUps.contains("ACTIVE_SESSION_RESUME_REFRESH_DELAYS_MS") &&
                followUps.contains("delay(delayMillis)")
        )
        assertTrue(
            "follow-up refreshes should stop once Polaris reports idle/no active session",
            followUps.contains("if (refreshed == null)")
        )
        assertTrue(
            "clear-only follow-ups should avoid re-showing paused teardown after local End",
            followUps.contains("clearOnly: Boolean = false") &&
                followUps.contains("if (clearOnly && refreshed != null)")
        )
    }


    @Test
    fun displayPlannerAndPostSessionReportStayControllerFirstAndLowNoise() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val quickContent = readSource("src/main/java/com/papi/nova/ui/NovaQuickMenuContent.kt")
        val planner = readSource("src/main/java/com/papi/nova/ui/NovaDisplayResolutionPlanner.kt")
        val playSetup = readSource("src/main/java/com/papi/nova/ui/NovaPlaySetup.kt")
        val optionSheet = detail.section(
            "private fun resolutionPlanner(",
            "private fun optionLabel("
        )

        assertTrue(
            "Launch Options should switch to Polaris display planner rows when display_planner is advertised, " +
                "and a pick composes over the host blob rather than replacing it -- replacement is what " +
                "silently discarded the recovery clamp",
            detail.contains("game.displayPlanner") &&
                detail.contains("NovaDisplayResolutionPlanner.from(") &&
                detail.contains("NovaLaunchStreamOverride.compose(")
        )
        assertTrue(
            "Planner choices are a row with a value rather than redundant Press A badges. The " +
                "d-pad stops on the row, and the strip states what each choice would mean without " +
                "being a stop of its own",
            playSetup.contains("enum class NovaPlaySetupRow") &&
                detail.contains("row = NovaPlaySetupRow.RESOLUTION,") &&
                detail.contains("onSelect = { chooseResolution(choice) },") &&
                !detail.contains("Press A") &&
                planner.contains("takeUnless { it.equals(\"Press A\", ignoreCase = true) }")
        )
        assertTrue(
            "Post-session recovery report should surface quality, issue, next launch, and recovery copy in Command Center",
            quickContent.contains("NovaQuickMenuPostSessionReportCard") &&
                quickContent.contains("report.qualityLine") &&
                quickContent.contains("report.issueLine") &&
                quickContent.contains("report.nextLaunchLine") &&
                quickContent.contains("report.recoveryLine")
        )
    }

    @Test
    fun playSetupPlansResolutionsFromThisDeviceAndNeverStoresTheDeviceSettingAsAChoice() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        val plannerFor = detail.section("private fun resolutionPlanner(", "private fun optionLabel(")
        val choose = detail.section("fun chooseResolution(", "fun chooseFrameRate(")

        assertTrue(
            "nova#302: the row planned from the host's fallback display mode, so a device set to 1340x800 was " +
                "offered 1920x1080 sizes and the row's value was not what a launch would use",
            plannerFor.contains("PreferenceConfiguration.readPreferences(this)") &&
                plannerFor.contains("device = NovaDisplayResolutionPlanner.DeviceMode(")
        )
        assertTrue(
            "This Device means nothing chosen. Saved as a choice it would freeze today's size into " +
                "the launch and stop following the setting",
            choose.contains("choice.id == NovaDisplayResolutionPlanner.DEVICE_SETTINGS_ID") &&
                choose.contains("chosenResolution = null") &&
                choose.contains("clearResolutionOverride(currentGame)")
        )
    }

    @Test
    fun streamStartupOverlayWaitsForNativeConnectionStartedBeforeDismissal() {
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val overlay = readSource("src/main/java/com/papi/nova/ui/SessionProgressOverlay.kt")
        val stageStarting = game.section(
            "override fun stageStarting(stage:String)",
            "override fun stageComplete(stage:String)"
        )
        val connectionStarted = game.section(
            "override fun connectionStarted()",
            "fun handleStreamStartedState()"
        )

        assertTrue(
            "native Moonlight stage names should feed the Nova startup overlay instead of only the legacy spinner",
            stageStarting.contains("novaProgressOverlay") &&
                stageStarting.contains("updateState(stage")
        )
        assertTrue(
            "Polaris 'streaming' should mean stream active/waiting for first frame, not immediate overlay dismissal",
            !overlay.contains("state == \"streaming\"")
        )
        assertTrue(
            "raw native stage ordering should not make startup overlay progress jump backwards",
            overlay.contains("progressFraction >= overlayState.value.progressFraction")
        )
        assertTrue(
            "native connectionStarted should mark input ready and then dismiss the startup overlay",
            connectionStarted.contains("updateState(\"input_ready\"") &&
                connectionStarted.contains("NOVA_PROGRESS_READY_DISMISS_DELAY_MS") &&
                connectionStarted.contains("novaProgressOverlay") &&
                connectionStarted.contains("dismiss()")
        )
    }

    @Test
    fun gameKeepsSingleSessionProgressOverlayInstanceForStartupLifecycle() {
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val occurrences = game.split("SessionProgressOverlay(this)").size - 1
        val startup = game.section(
            "setContentView(R.layout.activity_game)",
            "appName = this@Game.getIntent().getStringExtra(EXTRA_APP_NAME)"
        )
        val polarisSetup = game.section(
            "// Nova: set up Polaris integration without blocking stream startup on REST probes.",
            "if (appId == StreamConfiguration.INVALID_APP_ID)"
        )

        assertTrue(
            "Game should create one SessionProgressOverlay instance; replacing it later leaves the first shown overlay orphaned",
            occurrences == 1 &&
                startup.contains("novaProgressOverlay = com.papi.nova.ui.SessionProgressOverlay(this)") &&
                !polarisSetup.contains("novaProgressOverlay = com.papi.nova.ui.SessionProgressOverlay(this)")
        )
    }

    @Test
    fun polarisEventSourceDoesNotReshowStartupOverlayAfterStreamIsActive() {
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val eventSource = game.section(
            "private fun startNovaEventSourceIfSupported()",
            "private fun schedulePolarisLiveSessionStatusRefresh"
        )

        assertTrue(
            "Polaris SSE startup should not resurrect the session progress overlay once native connectionStarted made the stream active",
            eventSource.contains("if (!connected && !isStreamActive)") &&
                eventSource.indexOf("if (!connected && !isStreamActive)") < eventSource.indexOf("novaProgressOverlay") &&
                eventSource.contains("show()")
        )
    }

    @Test
    fun gameAcceptsSyntheticNovaControllerShortcutBeforeIgnoringAdbKeyEvents() {
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val handleKeyDown = game.section(
            "override fun handleKeyDown(event:KeyEvent):Boolean",
            "override fun onKeyUp("
        )
        val handleKeyUp = game.section(
            "override fun handleKeyUp(event:KeyEvent):Boolean",
            "override fun onKeyMultiple("
        )
        val shortcutHandler = game.section(
            "private fun handleFallbackNovaShortcut(",
            "// We cannot simply use modifierFlags"
        )

        assertTrue(
            "Game should keep a fallback shortcut state for adb/synthetic controller keyevents that are not attached to a recognized game controller",
            game.contains("fallbackNovaShortcutState")
        )
        assertTrue(
            "synthetic Nova shortcut handling must run before ignoreSynthEvents can discard adb keyevents",
            handleKeyDown.indexOf("handleFallbackNovaShortcut(event, down = true)") <
                handleKeyDown.indexOf("prefConfig!!.ignoreSynthEvents") &&
                handleKeyUp.indexOf("handleFallbackNovaShortcut(event, down = false)") <
                handleKeyUp.indexOf("prefConfig!!.ignoreSynthEvents")
        )
        assertTrue(
            "fallback Guide/Mode + Start/Menu should open the Command Center without requiring a GameInputDevice context",
            shortcutHandler.contains("NovaControllerShortcutAction.OPEN_QUICK_MENU") &&
                shortcutHandler.contains("showGameMenu(null)")
        )
        assertTrue(
            "fallback shortcuts should still support NovaHUD cycling for adb/controller smoke parity",
            shortcutHandler.contains("NovaControllerShortcutAction.CYCLE_NOVA_HUD") &&
                shortcutHandler.contains("cycleNovaHudFromController()")
        )
    }


    @Test
    fun virtualDisplayUnavailableCopyUsesHostVirtualDisplayLanguageAndReason() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val strings = readSource("src/main/res/values/strings.xml")

        assertTrue(strings.contains("nova_library_virtual_display_unavailable_title") && strings.contains("Host Virtual Display is not ready"))
        assertTrue(strings.contains("nova_library_virtual_display_unavailable_body") && strings.contains("Polaris says this host cannot start a virtual-display stream right now. Nova will use the available launch mode shown above instead."))
        assertTrue(strings.contains("nova_library_virtual_display_unavailable_reason_format") && strings.contains("Reason: %1"))
        assertTrue(detail.contains("nova_library_virtual_display_unavailable_body"))
        assertTrue(detail.contains("nova_library_virtual_display_unavailable_reason_format"))
        assertTrue(detail.contains("virtualDisplayUnavailableReason"))
    }

    @Test
    fun androidExternalDisplayCopyIsSeparateFromHostVirtualDisplay() {
        val preferences = readSource("src/main/res/xml/preferences.xml")
        val strings = readSource("src/main/res/values/strings.xml")

        assertTrue(preferences.contains("checkbox_enable_fullexdisplay"))
        assertTrue(strings.contains("title_fullexdisplay_mode"))
        assertTrue(strings.contains("Use Android external display"))
        assertTrue(strings.contains("Show the stream on an Android-connected display while keeping Nova controls on this device. This is separate from Polaris Host Virtual Display."))
    }

    @Test
    fun novaLaunchAndSessionStringsUsePlayerLifecycleLanguage() {
        val strings = readSource("src/main/res/values/strings.xml")

        assertTrue(
            "launch mode copy should make Private Stream the default, demote GPU-native to a capability/status, and treat desktop mirroring as advanced",
            strings.contains("<string name=\"nova_library_launch_headless\">Private Stream</string>") &&
                strings.contains("nova_library_launch_virtual_display" + 34.toChar() + ">Host Virtual Display</string>") &&
                strings.contains("nova_library_launch_desktop_display" + 34.toChar() + ">Mirror Desktop</string>") &&
                strings.contains("nova_library_launch_gpu_native_test" + 34.toChar() + ">Private Stream (GPU-native)</string>") &&
                strings.contains("private stream for this launch") &&
                strings.contains("GPU-native appears in Command Center as a capture path")
        )
        assertTrue(
            "session lifecycle copy should distinguish disconnecting the client from ending the running host session",
            strings.contains("<string name=\"nova_library_resume_ready\">Game still running</string>") &&
                strings.contains("<string name=\"applist_menu_resume\">Resume Stream</string>") &&
                strings.contains("<string name=\"applist_menu_watch\">Watch Stream</string>") &&
                strings.contains("<string name=\"game_menu_disconnect\">Disconnect</string>") &&
                strings.contains("<string name=\"nova_quick_menu_end_stream\">End Session</string>") &&
                strings.contains("<string name=\"applist_menu_quit\">End Session</string>")
        )
    }

    @Test
    fun gameReturnsToLibraryWhenPolarisReportsHostSessionEnded() {
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val hostEnded = game.section(
            "private fun handlePolarisHostSessionEnded(",
            " fun disconnect() {"
        )

        assertTrue(
            "resilience give-up should finish the Game activity when Polaris reports the host session is gone",
            game.contains("ConnectionResilienceManager(") &&
                game.contains("handlePolarisHostSessionEnded()") &&
                hostEnded.contains("hostSessionEnded = true") &&
                hostEnded.contains("markLocalSessionEnd()") &&
                hostEnded.contains("finish()")
        )
        assertTrue(
            "SSE terminal events should use the same host-ended teardown path after Nova observes a current-session event",
            game.contains("polarisSseSawCurrentSessionEvent") &&
                game.contains("PolarisSessionEvents.isCurrentSessionEvent(event, state)") &&
                game.contains("PolarisSessionEvents.shouldFinishGameActivity(event, state, polarisSseSawCurrentSessionEvent)") &&
                game.contains("handlePolarisHostSessionEnded()")
        )
        assertTrue(
            "host-ended teardown should stop background-resume state and shut down resilience executor",
            hostEnded.contains("stopBackgroundResumeWindow()") &&
                hostEnded.contains("novaResilienceManager?.shutdown()") &&
                !hostEnded.contains("prepareBackgroundResumeWindow()")
        )
    }

    @Test
    fun gameStreamSurfaceProvidesAccessibilityNodeForDeviceSmokeAutomation() {
        val container = readSource("src/main/java/com/papi/nova/ui/StreamContainer.kt")
        val strings = readSource("src/main/res/values/strings.xml")

        assertTrue(
            "Game stream should expose a stable accessibility node so adb UI automation can identify the foreground stream surface",
            container.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES") &&
                container.contains("contentDescription = context.getString(R.string.nova_stream_surface_accessibility_label)") &&
                strings.contains("nova_stream_surface_accessibility_label")
        )
        assertTrue(
            "StreamContainer should keep the container accessible and hide the raw SurfaceView child from traversal",
            container.contains("child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO")
        )
    }

    @Test
    fun drawerLaunchAppliesPreflightStreamModeToSettingsAndIntent() {
        val activity = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")
        val game = readSource("src/main/java/com/papi/nova/Game.kt")
        val launchGame = activity.section(
            "private fun launchGame(",
            "private fun resumeActiveSession("
        )

        assertTrue(
            "drawer launch should derive its one-launch stream envelope from deterministic preflight",
            launchGame.contains("val launchResolution = StreamSyncManager.resolveAutoSafeResolution(") &&
                launchGame.contains("val launchFps = StreamSyncManager.resolveAutoSafeTargetFps(")
        )
        val pairedSettingsPush = launchGame.substringAfter("NovaLaunchPreflight.push(").substringBefore("val app = NvApp")
        val spaceGuard = launchGame.indexOf("if (!NovaSpaceUiState.isSpace(game))")
        assertTrue("a Space launch must skip the ordinary paired-settings write",
            spaceGuard >= 0 && spaceGuard < launchGame.indexOf("NovaLaunchPreflight.push("))
        assertTrue(
            "preset-normalized launch fields must not become durable paired-client settings",
            pairedSettingsPush.contains("width = preferences.width") &&
                pairedSettingsPush.contains("height = preferences.height") &&
                pairedSettingsPush.contains("fps = preferences.fps") &&
                pairedSettingsPush.contains("bitrateKbps = preferences.bitrate") &&
                !pairedSettingsPush.contains("launchResolution") &&
                !pairedSettingsPush.contains("launchFps") &&
                !pairedSettingsPush.contains("launchBitrateKbps")
        )
        assertTrue(
            "the Game intent should still carry the one-launch resolved display envelope",
            launchGame.contains("launchResolution.width") &&
                launchGame.contains("launchResolution.height") &&
                launchGame.contains("launchFps") &&
                launchGame.contains("launchFps,")
        )
        val launchSetup = game.section(
            "watchOnlyRequested = this@Game.getIntent().getBooleanExtra(EXTRA_WATCH_ONLY, false)",
            // Where the decoder is chosen, which is the end of launch setup and all this section
            // cares about. It stopped being a plain construction when a second renderer arrived and
            // the choice became conditional; the boundary still means the same place.
            "decoderRenderer = if (prefConfig!!.videoFormat"
        )
        assertTrue(
            "Game should read explicit stream dimensions before selecting the decoder resolution",
            launchSetup.indexOf("watchStreamWidth = this@Game.getIntent().getIntExtra(EXTRA_STREAM_WIDTH, 0)") <
                launchSetup.indexOf("if (watchStreamWidth > 0 && watchStreamHeight > 0)")
        )
        assertTrue(
            "Game should honor explicit stream FPS extras for normal launch paths, not watch-only paths",
            game.contains("var explicitStreamFpsOverride:Boolean = watchStreamFps > 0f") &&
                game.contains("Nova: Launch using explicit stream FPS") &&
                game.indexOf("watchStreamFps = this@Game.getIntent().getFloatExtra(EXTRA_STREAM_FPS, 0f)") <
                    game.indexOf("var explicitStreamFpsOverride:Boolean = watchStreamFps > 0f")
        )
    }

    @Test
    fun ownerResumeCarriesTheActiveTopologySemanticsIntoTheExactIntent() {
        val activity = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")
        val resume = activity.section(
            "private fun resumeActiveSession(",
            "private fun endActiveSession("
        )

        assertTrue(
            "Resume Existing must preserve the active owner generation's canonical topology, mirror, and private-Steam semantics",
            resume.contains("streamMode = session.streamMode") &&
                resume.contains("mirrorDesktop = session.mirrorDesktop") &&
                resume.contains("forcePrivateAfterSteamClose = session.forcePrivateAfterSteamClose")
        )
    }

    @Test
    fun gameDetailLaunchDoesNotRewriteHostStreamMode() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        val preflight = detail.section(
            "private fun syncLaunchPreflightSettings(",
            "private fun modeLabel("
        )

        val preflightHelper = readSource("src/main/java/com/papi/nova/ui/NovaLaunchPreflight.kt")

        assertTrue(
            "Staged fix step 1: a game-detail launch rides the single preflight helper but must NOT push a host stream mode (that durably clobbered the host-wide default), and must not resurrect the old 2-value collapse",
            preflight.contains("NovaLaunchPreflight.push") &&
                !preflightHelper.contains("streamDisplayMode =") &&
                !preflightHelper.contains("if (usesVirtualDisplay) \"host_virtual_display\" else \"headless_stream\"")
        )
    }

    @Test
    fun perGameOverrideTravelsSessionScopedOnLaunchUrl() {
        val nvhttp = readSource("src/main/java/com/papi/nova/nvstream/http/NvHTTP.kt")
        val serverHelper = readSource("src/main/java/com/papi/nova/utils/ServerHelper.kt")
        val library = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")
        val streamConfig = readSource("src/main/java/com/papi/nova/nvstream/StreamConfiguration.kt")

        assertTrue(
            "step 2: a per-game override rides the /launch URL session-scoped (never client-settings)",
                nvhttp.contains("\"&streamMode=\" + URLEncoder.encode(") &&
                streamConfig.contains("fun getStreamMode(): String") &&
                serverHelper.contains("gameIntent.putExtra(Game.EXTRA_STREAM_MODE, streamMode)") &&
                library.contains("val launchMode = resolvedMode") &&
                !library.contains("recoveryProfile?.streamDisplayMode") &&
                library.contains("streamMode = launchMode")
        )

        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        val detailState = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailUiState.kt")
        assertTrue(
            "a launch sends only the validated session mode: normal host defaults stay unpinned, while an unavailable default can use Polaris's safe per-session replacement",
            detail.contains("uiState.launchStreamMode,") &&
                detail.contains("its resolved name separately so the library can describe it truthfully") &&
                detail.contains("uiState.playMode,") &&
                detailState.contains("!perGameOverride.isNullOrBlank() -> playMode") &&
                detailState.contains("hostDefaultUnavailable &&") &&
                detailState.contains("clientSettings.isLaunchModeSessionOverridable(playMode) -> playMode")
        )
    }

    @Test
    fun preflightPublishesCapabilityStateBeforeOptimizingAndLaunchingItsFallback() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        val publish = detail.section(
            "suspend fun syncAndPublishLaunchPreflightSettings(",
            "/**\n         * The host scope",
        )
        val optimization = detail.section(
            "fun loadOptimization(",
            "/**\n         * Tell the host once the presses stop.",
        )
        val highFps = detail.section(
            "fun selectHighFpsPreset()",
            "fun selectLaunchMode(",
        )

        assertTrue(
            "the settings returned by launch preflight must rebuild UI state before either optimizer path captures the exact mode",
            publish.contains("} ?: return false") &&
                publish.contains("clientSettings = updated") &&
                publish.contains("refreshUiState()") &&
                publish.contains("return true") &&
                publish.contains("preflightRequestFence.owns(requestGeneration)") &&
                optimization.contains("syncAndPublishLaunchPreflightSettings(") &&
                optimization.contains("requestGeneration,") &&
                optimization.contains("check(StreamSyncManager.hasTrustedResolvedProfile(opt))") &&
                optimization.contains("val optimizationMode = uiState.playMode") &&
                optimization.contains("mode = optimizationMode") &&
                optimization.contains("NovaGameDetailOptimizationState(preflightFailed = true, preflightMessage = e.rejection.error)") &&
                optimization.contains("preflightFailed = true,\n                        preflightMessage = getString(R.string.nova_game_detail_launch_preflight_unavailable),") &&
                optimization.contains("pendingLaunch = false") &&
                highFps.contains("loadOptimization(profilePreference)") &&
                highFps.contains("pendingSettledWork = null") &&
                !highFps.contains("lifecycleScope.launch")
        )

        // The rejection's own words ride on the state the status line reads, not a snackbar (audit
        // X2), and the held launch that cannot replay adds no message of its own over them.
        assertTrue(
            "a typed host rejection must remain visible instead of being replaced by the generic retry message",
            optimization.contains("preflightMessage = e.rejection.error") &&
                Regex("nova_game_detail_launch_preflight_unavailable").findAll(optimization).count() == 1 &&
                !optimization.substringAfter("pendingLaunch = false").substringBefore("}").contains("preflightMessage")
        )

        assertTrue(
            "only the newest preflight may publish state or replay a held launch, and a selection change must retire the request immediately",
            detail.contains("val preflightRequestFence = NovaLaunchPreflightRequestFence()") &&
                optimization.contains("preflightJob?.cancel()") &&
                optimization.contains("val requestGeneration = preflightRequestFence.begin()") &&
                optimization.contains("awaitLatestSteamLaunchModeWrite()") &&
                optimization.contains("if (!preflightRequestFence.owns(requestGeneration)) return@launch") &&
                optimization.indexOf("if (!preflightRequestFence.owns(requestGeneration)) return@launch") <
                optimization.indexOf("optimizationState = nextOptimizationState") &&
                optimization.indexOf("optimizationState = nextOptimizationState") <
                optimization.indexOf("if (pendingLaunch)") &&
                detail.section("fun settleThen(", "fun selectHighFpsPreset(")
                    .contains("preflightRequestFence.invalidate()")
        )
    }

    @Test
    fun aSpaceLaunchSaysWhereItRunsOnceAndIsNeverAFallback() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        val content = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt")
        val state = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailUiState.kt")
        assertTrue(
            "a Space game runs in its Space with its own Steam sign-in and saves. The host lists only the " +
                "Space's mode for it, which made the host default look unavailable, so every Space launch said " +
                "twice, in the warning colour, that Private Stream was not ready",
            state.contains("get() = !runsInSpace &&") &&
                state.contains("runsInSpace = NovaSpaceUiState.isSpace(game),") &&
                detail.contains("if (uiState.runsInSpace) {") &&
                detail.contains("R.string.nova_space_launch_intro") &&
                content.contains("hostFacts = if (uiState.runsInSpace) emptyList() else buildList {")
        )
    }

    @Test
    fun launchCopyNamesTheExactResolvedModeAndAutomaticFallbackHonestly() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt")
        val content = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt")
        val library = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")

        assertTrue(
            "automatic fallback copy must be distinct from a user override and include the current host rejection reason",
            detail.contains("uiState.usesSafeHostFallback ->") &&
                detail.contains("hostStreamDisplayModeUnavailableReason") &&
                content.contains("uiState.usesSafeHostFallback") &&
                content.contains("nova_play_setup_host_safe_fallback")
        )
        assertTrue(
            "the launch snackbar must name an unpinned host default without sending that presentation value as streamMode authority",
            detail.contains(".put(RESULT_KEY_PRESENTATION_MODE, presentationMode)") &&
                detail.contains("uiState.launchStreamMode,") &&
                detail.contains("uiState.playMode,") &&
                library.contains("presentationMode = request.optString(") &&
                library.contains("val presentedLaunchMode = launchMode.ifBlank { presentationMode }") &&
                library.contains("val resolvedLaunchModeLabel = when") &&
                library.contains("PolarisGame.MODE_GAMESCOPE_STREAM") &&
                library.contains("resolvedLaunchModeLabel.isNotBlank() -> resolvedLaunchModeLabel") &&
                library.contains("streamMode = launchMode")
        )
    }

    @Test
    fun trustedResolvedLaunchCarriesExactBitrateAndHdrAuthority() {
        val nvhttp = readSource("src/main/java/com/papi/nova/nvstream/http/NvHTTP.kt")
        val game = readSource("src/main/java/com/papi/nova/Game.kt")

        assertTrue(
            "the deterministic launch marker must carry every consumed typed value, including an exact HDR boolean",
            nvhttp.contains("&resolvedProfile=1&bitrateKbps=") &&
                nvhttp.contains("&resolvedHdr=") &&
                nvhttp.contains("&expectedTopology=") &&
                game.contains("setResolvedProfile(launchResolvedProfileTrusted)") &&
                game.contains("setExpectedTopology(expectedLaunchTopology)") &&
                !game.contains(".setResolvedProfile(true)")
        )
    }

    @Test
    fun libraryAndShortcutLaunchDoNotRewriteHostStreamMode() {
        val library = readSource("src/main/java/com/papi/nova/ui/NovaLibraryActivity.kt")
        val shortcut = readSource("src/main/java/com/papi/nova/ShortcutTrampoline.kt")

        val preflightHelper = readSource("src/main/java/com/papi/nova/ui/NovaLaunchPreflight.kt")

        assertTrue(
            "Staged fix step 1: a library launch rides the preflight helper but must NOT push a host stream mode, and must not resurrect the old 2-value collapse",
            library.contains("NovaLaunchPreflight.push") &&
                !preflightHelper.contains("streamDisplayMode =") &&
                !library.contains("if (withVirtualDisplay) \"host_virtual_display\" else \"headless_stream\"")
        )
        assertTrue(
            "Staged fix step 1: a shortcut launch rides the preflight helper and must not resurrect the old 2-value collapse",
            shortcut.contains("NovaLaunchPreflight.push") &&
                !shortcut.contains("if (withVirtualDisplay) \"host_virtual_display\" else \"headless_stream\"")
        )
        val shortcutPush = shortcut.substringAfter("syncShortcutLaunchPreflightSettings(").substringBefore("\n            )")
        assertTrue(
            "shortcut presets must stay one-shot while paired settings retain raw Nova preferences",
            shortcutPush.contains("width = preferences.width") &&
                shortcutPush.contains("height = preferences.height") &&
                shortcutPush.contains("fps = preferences.fps") &&
                shortcutPush.contains("bitrateKbps = preferences.bitrate") &&
                !shortcutPush.contains("launchResolution") &&
                !shortcutPush.contains("launchFps")
        )
    }

    @Test
    fun steamLaunchSelectionDoesNotDismissGameDetailOrStartStream() {
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val retainedLaunch = readSource("src/main/java/com/papi/nova/ui/NovaLaunchPreflight.kt")
        val selection = detail.section(
            "fun selectSteamLaunchMode(value: String) {",
            "/**\n         * The act column"
        )

        assertTrue(!selection.contains("dismiss()"))
        assertTrue(!selection.contains("onLaunch?.invoke"))
        assertTrue(retainedLaunch.contains("apiClient.setSteamLaunchMode(gameId, mode)"))
        // The row advances on every press, but its mutation is independently debounced;
        // unrelated profile/topology settling must not discard the pending host write.
        assertTrue(retainedLaunch.contains("delay(settleDelayMs)"))
        assertTrue(retainedLaunch.contains("intents.owns(commit)"))
        assertTrue(selection.contains("launchViewModel.selectSteamLaunchMode(requestedMode)"))
        assertTrue(!selection.contains("settleThen {"))
    }

    @Test
    fun steamLaunchModeUpdateConfirmsHostModeAndStaysInline() {
        val api = readSource("src/main/java/com/papi/nova/api/PolarisApiClient.kt")
        val detail = readSource("src/main/java/com/papi/nova/ui/NovaGameDetailActivity.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailContent.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailOverview.kt") +
            readSource("src/main/java/com/papi/nova/ui/NovaGameDetailDestinations.kt")
        val retainedLaunch = readSource("src/main/java/com/papi/nova/ui/NovaLaunchPreflight.kt")

        assertTrue(api.contains("fun setSteamLaunchMode(gameId: String, mode: String): String?"))
        assertTrue(api.contains("json.optString(\"mode\", normalizedMode)"))
        assertTrue(detail.contains("row = NovaPlaySetupRow.STEAM_LAUNCH,"))
        assertTrue(retainedLaunch.contains("intents.complete(commit, confirmedMode)"))
        val steamSelection = detail.section("fun selectSteamLaunchMode(", "/**\n         * The act column")
        assertTrue(
            "Steam mutations need retained serialized ownership so cross-row debounce or Activity recreation cannot discard or reorder them",
            detail.contains("NovaGameDetailLaunchViewModel.Factory(") &&
                detail.contains("launchViewModel.steamLaunchModeSnapshot().displayMode") &&
                steamSelection.contains("launchViewModel.selectSteamLaunchMode(requestedMode)") &&
                retainedLaunch.contains("class NovaGameDetailLaunchViewModel(") &&
                retainedLaunch.contains("scope = viewModelScope") &&
                retainedLaunch.contains("writeQueue.commit { write(commit.mode) }") &&
                retainedLaunch.contains("intents.complete(commit, confirmedMode)") &&
                !steamSelection.contains("settleThen {")
        )
        assertTrue(
            "all optimizer paths must wait until the newest Steam mutation confirms or rolls back",
            detail.contains("suspend fun awaitLatestSteamLaunchModeWrite()") &&
                detail.section("fun loadOptimization(", "/**\n         * Tell the host once the presses stop.")
                    .contains("awaitLatestSteamLaunchModeWrite()")
        )
    }

    private fun readSource(path: String): String =
        String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8)


    private fun String.section(startMarker: String, endMarker: String): String {
        val start = indexOf(startMarker)
        require(start >= 0) { "Missing start marker: $startMarker" }
        val end = indexOf(endMarker, start)
        require(end >= 0) { "Missing end marker: $endMarker" }
        return substring(start, end)
    }
}
