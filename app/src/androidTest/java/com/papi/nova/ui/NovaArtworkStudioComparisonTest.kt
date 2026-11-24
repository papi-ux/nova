package com.papi.nova.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.papi.nova.R
import com.papi.nova.api.PolarisArtworkChoice
import com.papi.nova.api.PolarisArtworkMatchCandidate
import com.papi.nova.shared.polaris.model.PolarisGame
import com.papi.nova.ui.compose.NovaComposeTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class NovaArtworkStudioComparisonTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val roles = mapOf("poster" to Color.GREEN, "hero" to Color.RED, "logo" to Color.MAGENTA, "icon" to Color.YELLOW)
    private val roleDescriptions = mapOf("poster" to R.string.nova_artwork_preview_poster, "hero" to R.string.nova_artwork_preview_hero,
        "logo" to R.string.nova_artwork_preview_logo, "icon" to R.string.nova_artwork_preview_icon)
    private fun choiceColor(choice: PolarisArtworkChoice) =
        if (choice.previewUrl == "/candidate/2/poster") Color.BLUE else Color.CYAN
    private val match = PolarisArtworkMatchCandidate("steamgriddb", "701", "Lantern Crossing")
    private fun game(id: String): PolarisGame {
        fun asset(kind: String) = PolarisGame.ArtworkAsset("/games/$id/artwork/$kind", cached = true)
        return PolarisGame(id = id, name = match.title, artwork = PolarisGame.ArtworkManifest(
            assets = PolarisGame.ArtworkAssets(poster = asset("poster"), hero = asset("hero"), logo = asset("logo"), icon = asset("icon")),
            override = PolarisGame.ArtworkOverride(active = true, kinds = listOf("poster")),
        ))
    }
    private fun label(res: Int, vararg args: Any) = rule.activity.getString(res, *args)
    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("novaStudioScreenshots") != "true") return
        rule.waitForIdle()
        val folder = File(rule.activity.getExternalFilesDir(null), "studio-comparison").apply { mkdirs() }
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(folder, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
    private fun composition(draftRoles: Set<String>? = null, savedRoles: Set<String> = roles.keys) {
        rule.onNodeWithTag("artwork-saved").assertExists()
        if (draftRoles == null) rule.onNodeWithTag("artwork-draft").assertDoesNotExist()
        else rule.onNodeWithTag("artwork-draft").assertExists()
        for ((kind, res) in roleDescriptions) {
            val image = hasContentDescription(label(res))
            rule.onAllNodes(image and hasAnyAncestor(hasTestTag("artwork-saved")), true).assertCountEquals(if (kind in savedRoles) 1 else 0)
            rule.onAllNodes(image and hasAnyAncestor(hasTestTag("artwork-draft")), true)
                .assertCountEquals(if (draftRoles?.contains(kind) == true) 1 else 0)
        }
    }

    @Test fun editsCompareRolesAndOnlyConfirmedActionsWrite() {
        var saved = game("first")
        var state by mutableStateOf(NovaArtworkStudioState.from(saved))
        val applied = mutableListOf<Pair<String, Map<String, PolarisArtworkChoice>>>()
        val cleared = mutableListOf<String>()
        val highlighted = PolarisArtworkMatchCandidate("steamgriddb", "702", match.title)
        fun edit(action: NovaArtworkStudioAction) { state = state.reduce(action) }
        fun choices(kind: String) {
            val selected = state.selectedCandidate ?: return
            edit(NovaArtworkStudioAction.KindSelected(kind))
            val options = (1..2).map { PolarisArtworkChoice(kind, "$kind-$it", "/candidate/$it/$kind", Long.MAX_VALUE) }
            edit(NovaArtworkStudioAction.ChoicesLoaded(selected, kind, options, generation = state.choiceGeneration))
        }
        rule.setContent {
            NovaComposeTheme {
                NovaGameDetailFullScreen(
                    eyebrow = label(R.string.nova_artwork_studio_title), headline = saved.name,
                    scrollState = rememberScrollState(), onDismiss = { edit(NovaArtworkStudioAction.EditingCancelled) },
                ) { height ->
                    NovaArtworkStudio(
                        state = state, initialQuery = saved.name, fillsDestination = true, fitHeight = height,
                        onRefresh = { state = state.copy(working = false) },
                        onSearch = { edit(NovaArtworkStudioAction.SearchLoaded(listOf(match, highlighted), "")) },
                        onIdentitySelected = { edit(NovaArtworkStudioAction.IdentitySelected(it)); choices("poster") },
                        onChangeIdentity = { edit(NovaArtworkStudioAction.IdentityChangeRequested) },
                        onKindSelected = ::choices, onChoiceSelected = { edit(NovaArtworkStudioAction.ChoiceSelected(it)) },
                        onEdit = ::edit,
                        onApply = { candidate, picked ->
                            assertEquals(match.providerGameId, candidate.providerGameId)
                            applied.add(saved.id to picked)
                            val old = requireNotNull(saved.artwork)
                            saved = saved.copy(artwork = old.copy(
                                revision = "applied", assets = old.assets.copy(poster = game(saved.id).posterArtwork),
                                match = PolarisGame.ArtworkMatch(source = candidate.provider, providerGameId = candidate.providerGameId,
                                    title = candidate.title, manual = true),
                                override = PolarisGame.ArtworkOverride(active = true, kinds = picked.keys.toList()),
                            ))
                            state = NovaArtworkStudioState.from(saved)
                        },
                        onClear = {
                            cleared.add(saved.id)
                            val old = requireNotNull(saved.artwork)
                            saved = saved.copy(artwork = old.copy(revision = "cleared", assets = old.assets.copy(poster = null),
                                override = PolarisGame.ArtworkOverride()))
                            state = NovaArtworkStudioState.from(saved)
                        },
                        onTransform = { _, _, _ -> }, candidatePreviewLoader = { _, _ -> },
                        currentArtworkPresentationKey = { "${saved.id}:${saved.artwork?.revision}:$it" },
                        currentArtworkLoader = { view, kind ->
                            view.setBackgroundColor(if (saved.artwork?.revision == "applied" && kind == "poster") choiceColor(applied.last().second.getValue(kind)) else roles.getValue(kind))
                        },
                        choicePreviewLoader = { view, choice -> view.setBackgroundColor(choiceColor(choice)) },
                    )
                }
            }
        }
        fun clickDescription(text: String) = rule.onNodeWithContentDescription(text).performScrollTo().performClick()
        fun clickText(res: Int) = rule.onNodeWithText(label(res)).performScrollTo().performClick()
        val first = label(R.string.nova_artwork_choice_select_description, "Poster", 1)
        val second = label(R.string.nova_artwork_choice_select_description, "Poster", 2)
        composition()
        capture("01-saved")
        clickDescription(label(R.string.nova_artwork_refresh_description))
        val field = rule.onNodeWithContentDescription(label(R.string.nova_artwork_search_title))
        field.performScrollTo().performTouchInput { click() }
        rule.onNode(hasSetTextAction()).performTextReplacement("Lantern")
        composition()
        field.performImeAction()
        val candidate = rule.onAllNodesWithContentDescription(label(R.string.nova_artwork_select_identity_description, match.title))[0]
        candidate.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
        composition()
        candidate.performClick()
        val firstButton = rule.onNodeWithContentDescription(first).performScrollTo()
        firstButton.performSemanticsAction(SemanticsActions.RequestFocus)
        composition()
        firstButton.performKeyInput { pressKey(Key.DirectionCenter) }
        composition(roles.keys)
        rule.onNodeWithContentDescription(label(R.string.nova_artwork_undo_choice_description, "Poster", 1)).assertIsFocused()
        rule.onNodeWithTag("artwork-draft").performScrollTo()
        capture("02-poster-draft")
        clickDescription(second)
        composition(roles.keys)
        rule.onNodeWithTag("artwork-draft").performScrollTo()
        capture("02b-poster-alternative")
        clickDescription(label(R.string.nova_artwork_undo_choice_description, "Poster", 2))
        composition()
        clickDescription(first)
        clickDescription(label(R.string.nova_artwork_studio_cancel_description))
        composition()
        clickText(R.string.nova_artwork_clear_match)
        composition(roles.keys - "poster")
        rule.onNodeWithTag("artwork-draft").performScrollTo()
        capture("03-clear-draft")
        clickDescription(label(R.string.nova_artwork_studio_cancel_description))
        composition()
        assertEquals(emptyList<String>(), cleared)
        clickText(R.string.nova_artwork_clear_match)
        clickText(R.string.nova_artwork_confirm_clear)
        composition(savedRoles = roles.keys - "poster")
        rule.onNodeWithText(label(R.string.nova_artwork_clear_match)).assertDoesNotExist()
        clickDescription(label(R.string.nova_artwork_search_description))
        rule.onAllNodesWithContentDescription(label(R.string.nova_artwork_select_identity_description, match.title))[0].performClick()
        clickDescription(second)
        clickDescription(label(R.string.nova_artwork_studio_apply_description))
        composition()
        rule.onNodeWithTag("artwork-saved").performScrollTo()
        capture("03b-applied")
        assertEquals(listOf("first"), cleared)
        assertEquals(listOf("first" to mapOf("poster" to PolarisArtworkChoice("poster", "poster-2", "/candidate/2/poster", Long.MAX_VALUE))), applied)
        rule.runOnIdle { saved = game("second"); state = NovaArtworkStudioState.from(saved) }
        composition()
        rule.onNodeWithContentDescription(label(R.string.nova_artwork_search_title)).assertTextContains(match.title)
        capture("04-namesake")
    }
}
