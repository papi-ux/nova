package com.papi.nova.ui

import android.graphics.Bitmap
import android.widget.ImageView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.papi.nova.api.PolarisStreamDisplayMode
import com.papi.nova.R
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import com.papi.nova.ui.compose.NovaActionSurface
import com.papi.nova.ui.panel.NovaSplitConfirm
import com.papi.nova.ui.panel.NovaSplitConfirmState
import com.papi.nova.ui.panel.rememberNovaSplitConfirmState
import com.papi.nova.api.PolarisApiClient
import com.papi.nova.shared.polaris.model.PolarisGame
import com.papi.nova.ui.compose.LocalNovaComposeColors
import com.papi.nova.ui.compose.LocalNovaLibrarySurfaces
import com.papi.nova.ui.compose.NOVA_FIRST_FOCUS_SETTLE_MS
import com.papi.nova.ui.compose.NovaActionButton
import com.papi.nova.ui.compose.NovaChromeType
import com.papi.nova.ui.compose.NovaControllerHint
import com.papi.nova.ui.compose.NovaRadius
import com.papi.nova.ui.compose.NovaRevealingText
import com.papi.nova.ui.compose.novaControlDimension
import com.papi.nova.ui.compose.novaKeyChipSize
import com.papi.nova.utils.GameShortcutPinState
import kotlinx.coroutines.delay

/** Where the detail window currently is. Back unwinds one level before leaving. */
/**
 * Where the detail window can go.
 *
 * LAUNCH_MODE and TUNE were one decision behind two doors, each holding half of the
 * other's subject, so they are now PLAY_SETUP. Artwork stays its own destination:
 * curating images is a different job from deciding how to play.
 */
internal enum class NovaGameDetailDestination { OVERVIEW, PLAY_SETUP, ARTWORK }

/** Content insets shared by the Overview and the destinations that sit beside it. */
internal val NovaGameDetailInset = 28.dp

/**
 * What the floor keeps under it. With the bars hidden the window ends at the glass, and the
 * library's own hints stand this far off it.
 */
private val NOVA_GAME_DETAIL_FLOOR_GAP = 14.dp

/** Below this the landscape actions no longer fit one row and take two. */
private val NOVA_GAME_DETAIL_ONE_ROW_MIN_WIDTH = 600.dp
internal val NovaGameDetailFloor = 58.dp

/** Every focusable control clears the accessible target floor. */
internal val NovaGameDetailActionHeight = 48.dp

/** Frames the first focus request is repeated for, until the primary action is placed. */
private const val NOVA_GAME_DETAIL_FIRST_FOCUS_ATTEMPTS = 30

/** Matches the library's surface radius; the sharp edge was a deliberate choice there. */
/**
 * One radius scale, chosen by control size rather than by which surface it sits on.
 *
 * The window had drifted to a single 8dp for everything from a close chip to a full
 * notice card, which is why some selectable things read as cards and others as squares.
 * Three steps, taken from the concept at 2.30625px per dp: 10px, 14px, 18px.
 */
/**
 * The landing screen of the detail window.
 *
 * The artwork is the subject and nothing sits on it in a card: the content block rests on
 * the scrim floor in one reading order — who the game is, a hairline, what pressing the
 * primary action will do, then what you can do. Layout is complete before the artwork
 * arrives, so a slow or failed load changes the backdrop and moves nothing.
 */
@Composable
internal fun NovaGameDetailOverview(
    uiState: NovaGameDetailUiState,
    apiClient: PolarisApiClient,
    /** What would hold this launch back, as Play Setup's plan says it; blank when nothing would. */
    planLimit: String = "",
    playLabel: String,
    lastPlayedText: String?,
    sourceLabel: String,
    optimizationState: NovaGameDetailOptimizationState,
    reviewExpanded: Boolean,
    showLaunchModeAction: Boolean,
    logoAvailable: Boolean,
    logoPresentationKey: String,
    logoLoader: (ImageView) -> Unit,
    logoContentDescription: String,
    playFocusRequester: FocusRequester,
    /** Play Setup's button, where focus goes back when the panel it opened closes (R7). */
    playSetupFocusRequester: FocusRequester? = null,
    onPrimaryLaunch: () -> Unit,
    onRetryHighFps: () -> Unit,
    onResetProfile: () -> Unit,
    shortcutPinState: GameShortcutPinState,
    shortcutPinRequestPending: Boolean,
    onPinShortcut: () -> Unit,
    onDestination: (NovaGameDetailDestination) -> Unit,
    activeSession: NovaLibraryActiveSessionUiState?,
    onResumeSession: () -> Unit,
    onEndSession: () -> Unit,
    /** Clear Game Profile's label: its name, the work in progress, or the result in place. */
    resetProfileLabel: String? = null,
    resetProfileWorking: Boolean = false,
    /** What pinning to the home screen just came to, in the pin button's own label. */
    shortcutPinResult: String? = null,
    /** Artwork's button, where focus goes back when the studio it opened closes (R7). */
    artworkFocusRequester: FocusRequester? = null,
    /** Whether Artwork's button holds focus, so the return from the studio knows it landed. */
    onArtworkFocus: (Boolean) -> Unit = {},
    /**
     * How strongly the chrome reads while something is open over it.
     *
     * A destination that spans the width is translucent so the game stays present, but
     * "the game" means the artwork -- the Overview's own title, gauge, status line and
     * rail are high-contrast text, and ghosting them behind more text is noise rather
     * than context. Only the chrome fades; the backdrop is left alone, because it is the
     * thing worth seeing through to.
     */
    chromeAlpha: Float = 1f,
    /**
     * How far in from the end edge the chrome is not drawn: the width of a panel over it, whose
     * translucent tiles the chrome would otherwise read through. The backdrop is left whole.
     */
    chromeClipEnd: Dp = 0.dp,
    modifier: Modifier = Modifier,
    launchBlockedReason: String? = null,
    pyrowavePlan: String? = null,
    pyrowaveCaptureReason: String? = null,
    /** How this device reaches the host, when the host has confirmed it; null shows no chip. */
    hostConnectionChip: String? = null,
    /** Told what artwork the page shows and the tint read from it, for Play to carry into the stream. */
    onLaunchArtwork: (NovaLaunchArtwork?) -> Unit = {},
    /** Paired host identity for the process-wide artwork tint memo; absent owners are not cached. */
    artworkHostUuid: String? = null,
) {
    val colors = LocalNovaComposeColors.current
    val game = uiState.game
    val inset = novaGameDetailWindowInset()
    // The floor keeps a television's 27dp title-safe margin at the bottom.
    val floorGap = if (inset > NovaGameDetailInset) com.papi.nova.ui.panel.NovaPanelMetrics.TvSafeVertical else NOVA_GAME_DETAIL_FLOOR_GAP
    // The status line says what Launch will do, so it is Launch that shows the rest of it.
    var primaryFocused by remember { mutableStateOf(false) }
    // Hoisted so the floor under the actions can say what B does, and what the armed split
    // will do, while either is armed.
    val endSplit = rememberNovaSplitConfirmState()
    val resetSplit = rememberNovaSplitConfirmState()
    val armedConsequence = when {
        endSplit.armed -> stringResource(R.string.nova_panel_end_session_message)
        resetSplit.armed -> stringResource(R.string.nova_game_detail_clear_profile_consequence)
        else -> null
    }

    // The page takes its artwork's own colour once the artwork it shows has been decoded: the hero
    // behind it, or the poster standing in where there is none. Nothing is fetched for it. Over a
    // hero it is a wash under the scrims, so it can only darken what text sits on; where no
    // artwork is behind the text it is the ground itself.
    val surfaces = LocalNovaLibrarySurfaces.current
    val heroTarget = novaLibraryCinematicBackdropTarget(game)
    val artworkKey = heroTarget?.presentationKey
        ?: PolarisApiClient.artworkPresentationKey(game, PolarisGame.ARTWORK_KIND_POSTER)
    var shownArtwork by remember(artworkHostUuid, artworkKey) { mutableStateOf<Bitmap?>(null) }
    val tint = rememberNovaArtworkTint(artworkHostUuid, artworkKey, shownArtwork)
    val tintColor = tint?.takeIf { surfaces.artworkTintStrength > 0f }?.let { Color(it) }
    val pageContext = LocalContext.current
    val tintSpec: AnimationSpec<Color> =
        if (remember(pageContext) { novaAnimationsOff(pageContext) }) snap() else tween(NOVA_ARTWORK_TINT_MS)
    val ground by animateColorAsState(
        targetValue = tintColor?.let { lerp(colors.window, it, surfaces.artworkTintStrength) } ?: colors.window,
        animationSpec = tintSpec,
        label = "NovaGameDetailGround",
    )
    val wash by animateColorAsState(
        targetValue = tintColor?.takeIf { heroTarget != null }?.copy(alpha = surfaces.artworkTintStrength) ?: Color.Transparent,
        animationSpec = tintSpec,
        label = "NovaGameDetailWash",
    )
    LaunchedEffect(artworkHostUuid, artworkKey, shownArtwork, tint) {
        val kind = if (heroTarget != null) NovaLaunchArtwork.Kind.HERO else NovaLaunchArtwork.Kind.POSTER
        onLaunchArtwork(shownArtwork?.let { NovaLaunchArtwork(kind, it, tint) })
    }
    val onHeroArtwork: (String, Bitmap?) -> Unit = { key, bitmap -> if (key == artworkKey) shownArtwork = bitmap }

    BoxWithConstraints(modifier = modifier.fillMaxSize().testTag("nova-game-detail-overview")) {
        val portrait = maxHeight > maxWidth

        if (ground != colors.window) {
            Box(modifier = Modifier.fillMaxSize().background(ground).testTag(NOVA_ARTWORK_GROUND_TAG))
        }

        if (portrait) {
            // A 3:1 hero cropped to a phone's aspect shows a slice, not a subject, so it
            // gets a 16:9 band and dissolves into the ground rather than filling behind.
            NovaLibraryCinematicBackdrop(
                game = game,
                apiClient = apiClient,
                strength = 1f,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .novaFadeToGround(ground),
                wash = wash,
                onArtwork = onHeroArtwork,
            )
        } else {
            NovaLibraryCinematicBackdrop(game = game, apiClient = apiClient, strength = 1f, wash = wash, onArtwork = onHeroArtwork)
        }

        // With no hero art the top of the page was bare: 55 to 60% of the Desktop page (N23).
        // The game's own card stands where the hero would be, framed, never stretched full-bleed.
        if (heroTarget == null) {
            // Upright it stays above the column, which starts 176dp down; beside it, it keeps to the
            // upper end, clear of the bottom-anchored title and actions.
            val posterHeight = if (portrait) minOf(maxWidth * (9f / 16f) * 0.72f, 150.dp) else maxHeight * 0.46f
            val shape = RoundedCornerShape(NovaRadius.hero)
            Box(
                modifier = Modifier
                    .align(if (portrait) Alignment.TopCenter else Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = if (portrait) 16.dp else floorGap + 8.dp, end = if (portrait) 0.dp else inset * 2)
                    .height(posterHeight)
                    .aspectRatio(NOVA_GAME_DETAIL_POSTER_ASPECT)
                    .graphicsLayer { alpha = chromeAlpha }
                    .clip(shape)
                    .background(LocalNovaLibrarySurfaces.current.mediaPlaceholder)
                    .border(1.dp, LocalNovaLibrarySurfaces.current.tileBorder, shape)
                    .testTag(NOVA_GAME_DETAIL_POSTER_STAND_IN_TAG),
            ) {
                key(PolarisApiClient.artworkPresentationKey(game, PolarisGame.ARTWORK_KIND_POSTER)) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            NovaArtworkImageView(context).apply {
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                // The title under it already names the game.
                                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                isFocusable = false
                                // Before the load, which can set a cached poster at once.
                                onArtwork = { bitmap -> shownArtwork = bitmap }
                                apiClient.loadCoverInto(this, game)
                            }
                        },
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .align(if (portrait) Alignment.TopStart else Alignment.BottomStart)
                .graphicsLayer { alpha = chromeAlpha }
                .then(
                    if (chromeClipEnd > 0.dp) {
                        Modifier.drawWithContent {
                            val cut = chromeClipEnd.toPx()
                            if (layoutDirection == LayoutDirection.Ltr) {
                                clipRect(right = size.width - cut) { this@drawWithContent.drawContent() }
                            } else {
                                clipRect(left = cut) { this@drawWithContent.drawContent() }
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .fillMaxWidth()
                .then(if (portrait) Modifier.padding(top = 176.dp) else Modifier)
                // Cutouts and bars, not gesture zones, and the library's margin: the page stands
                // where the grid it opened from stands. safeContent plus a 28dp inset started the
                // title 58dp in on a handheld, which cost the status line and the action row 80dp
                // of width and put that much more of the artwork under text.
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(start = inset, end = inset, bottom = floorGap),
        ) {
            NovaGameDetailTitle(
                game = game,
                logoAvailable = logoAvailable,
                logoPresentationKey = logoPresentationKey,
                logoLoader = logoLoader,
                logoContentDescription = logoContentDescription,
            )

            Text(
                text = novaBreakAtDots(novaGameDetailIdentityLine(sourceLabel, lastPlayedText, game, spaceLabel = game.space?.let { stringResource(R.string.nova_space_in_format, it.name) }).let { if (game.space == null) it.uppercase() else it }),
                color = colors.textSecondary,
                style = NovaChromeType.label(fontSize = 11.sp, letterSpacing = 0.17.em),
                // Nothing points at this line, so it cannot wait for a cursor to be read: on a
                // narrow screen it takes a second line, broken at a dot, instead of an ellipsis.
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 11.dp),
            )

            // The hairline divides names from numbers: identity above, machine state below.
            Box(
                modifier = Modifier
                    .padding(top = 11.dp)
                    .width(330.dp)
                    .height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0.0f to colors.accent,
                                0.30f to colors.accent.copy(alpha = 0.44f),
                                0.62f to colors.textMuted.copy(alpha = 0.16f),
                                1.0f to Color.Transparent,
                            ),
                        ),
                    ),
            )

            // A duration is a number, so it sits below the hairline with the rest of them.
            // The concept's gauge needs How Long To Beat to have something to measure
            // against; until that exists it draws the played figure alone, and a game no
            // launcher owns draws nothing rather than claiming nobody has played it.
            NovaGameDetailBeatGauge(
                gameName = uiState.game.name,
                playTime = uiState.game.playTime,
                beatTime = uiState.game.beatTime,
                onCorrectMatch = { onDestination(NovaGameDetailDestination.ARTWORK) },
                // Launch takes focus only when it can act; otherwise Down keeps the
                // ordinary search rather than aiming at a button that cannot hold focus.
                exitDown = if (uiState.playEnabled || activeSession != null) {
                    playFocusRequester
                } else {
                    FocusRequester.Default
                },
            )

            hostConnectionChip?.let { NovaGameDetailConnectionChip(it, Modifier.padding(top = 10.dp)) }

            if (game.space == null) NovaGameDetailStatusLine(
                uiState = uiState,
                optimizationState = optimizationState,
                planLimit = planLimit,
                maxLines = if (portrait) 3 else 2,
                revealing = primaryFocused,
                modifier = Modifier.padding(top = 11.dp),
            )

            if (game.space != null) Text(
                text = stringResource(R.string.nova_space_exit_notice),
                color = colors.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 10.dp).testTag("nova-space-exit-notice"),
            )

            if (reviewExpanded) {
                LaunchProfileReviewNotice(
                    optimizationState = optimizationState,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            if (pyrowavePlan != null && activeSession == null) {
                if (optimizationState.profileSummary?.showsPyroWavePlan != true ||
                    optimizationState.showsLastPlan || optimizationState.preflightFailed) {
                    Text(text = pyrowavePlan, color = colors.textPrimary, fontSize = 14.sp,
                        modifier = Modifier.padding(top = 10.dp))
                }
                if (pyrowaveCaptureReason != null) Text(text = pyrowaveCaptureReason,
                    color = colors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            }
            if ((game.space != null || !launchBlockedReason.isNullOrBlank()) && !uiState.playEnabled && activeSession == null) {
                Text(
                    text = launchBlockedReason?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.nova_space_launch_mode_unavailable),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 10.dp).testTag("nova-space-launch-blocked-reason"),
                )
            }

            NovaGameDetailActions(
                stacked = portrait,
                uiState = uiState,
                optimizationState = optimizationState,
                playLabel = playLabel,
                reviewExpanded = reviewExpanded,
                showLaunchModeAction = showLaunchModeAction,
                playFocusRequester = playFocusRequester,
                playSetupFocusRequester = playSetupFocusRequester,
                onPrimaryFocus = { primaryFocused = it },
                onPrimaryLaunch = onPrimaryLaunch,
                onRetryHighFps = onRetryHighFps,
                onResetProfile = onResetProfile,
                resetProfileLabel = resetProfileLabel,
                resetProfileWorking = resetProfileWorking,
                shortcutPinState = shortcutPinState,
                shortcutPinRequestPending = shortcutPinRequestPending,
                onPinShortcut = onPinShortcut,
                onDestination = onDestination,
                activeSession = activeSession,
                onResumeSession = onResumeSession,
                onEndSession = onEndSession,
                endSplit = endSplit,
                shortcutPinResult = shortcutPinResult,
                resetSplit = resetSplit,
                artworkFocusRequester = artworkFocusRequester,
                onArtworkFocus = onArtworkFocus,
                modifier = Modifier.padding(top = 16.dp),
            )

            if (!portrait) {
                // In a row the armed split's line is drawn here, in place of the floor's hints,
                // so arming never grows the bottom-anchored block and pushes the page up.
                NovaGameDetailFooter(
                    armed = armedConsequence != null,
                    consequence = armedConsequence,
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                )
            }
        }

        // On a tall screen the floor belongs at the bottom, not trailing the actions.
        if (portrait) {
            NovaGameDetailFooter(
                armed = armedConsequence != null,
                consequence = null,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = inset, vertical = floorGap),
            )
        }

    }
}

/**
 * The floor: what the buttons do on the left, the Polaris mark on the right. Borderless,
 * because a bordered container here would be one more box on a screen whose point is that
 * nothing sits on the artwork in a box.
 */
@Composable
private fun NovaGameDetailFooter(
    armed: Boolean,
    consequence: String?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalNovaComposeColors.current
    // The chip holds a letter, so it grows with the letter: at a large font scale a fixed
    // 20dp circle cut the B in half.
    val chip = novaKeyChipSize(20.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.testTag("nova-game-detail-footer"),
    ) {
        novaGameDetailOverviewHints(armed).forEach { hint ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(end = 18.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(chip)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(colors.accent.copy(alpha = 0.22f)),
                ) {
                    Text(hint.key, color = colors.textPrimary, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
                Text(hint.label, color = colors.textSecondary, fontSize = 11.sp)
            }
        }
        if (consequence != null) {
            Text(
                text = consequence,
                color = colors.textSecondary,
                fontSize = 11.sp,
                maxLines = 2,
                modifier = Modifier
                    .weight(1f)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("nova-game-detail-armed-consequence"),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }
        Text(
            text = stringResource(R.string.nova_polaris_wordmark),
            color = colors.textMuted,
            style = NovaChromeType.label(fontSize = 9.sp),
        )
    }
}

/**
 * Curated logo artwork replaces the title outright when it is ready at first composition.
 * A logo that arrives later is ignored: swapping a settled title for one is a visible jump,
 * and the title is never wrong.
 */
@Composable
private fun NovaGameDetailTitle(
    game: PolarisGame,
    logoAvailable: Boolean,
    logoPresentationKey: String,
    logoLoader: (ImageView) -> Unit,
    logoContentDescription: String,
) {
    if (logoAvailable) {
        key(logoPresentationKey) {
            AndroidView(
                factory = { context ->
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_START
                        contentDescription = logoContentDescription
                        logoLoader(this)
                    }
                },
                modifier = Modifier
                    .sizeIn(maxWidth = 200.dp, maxHeight = 64.dp)
                    .semantics { contentDescription = logoContentDescription }
                    .testTag("nova-game-detail-logo"),
                onRelease = PolarisApiClient::releaseArtworkView,
            )
        }
    } else {
        Text(
            text = game.name,
            color = LocalNovaComposeColors.current.textPrimary,
            // A name is the one thing here that cannot end in an ellipsis, and nothing points at
            // it to show the rest. It steps down until two lines hold it; only a name too long
            // for the smallest step is still cut.
            autoSize = TextAutoSize.StepBased(
                minFontSize = NOVA_GAME_DETAIL_TITLE_MIN,
                maxFontSize = NOVA_GAME_DETAIL_TITLE_MAX,
                stepSize = 2.sp,
            ),
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.03).em,
            // In em, so it follows whichever step was chosen. Left alone the title took the
            // body text's 24sp line under a 38sp face, and a name on two lines ran its second
            // line into its first.
            lineHeight = 1.08.em,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("nova-game-detail-title"),
        )
    }
}

/**
 * How this device reaches the host, as the host confirmed it. It is read, never pressed, so it is
 * not a stop on the D-pad; Play Setup's Host connection row says what the answer covers.
 */
@Composable
private fun NovaGameDetailConnectionChip(label: String, modifier: Modifier = Modifier) {
    val colors = LocalNovaComposeColors.current
    val description = stringResource(R.string.nova_host_connection_chip_description, label)
    val shape = RoundedCornerShape(NOVA_GAUGE_CHIP_RADIUS)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = modifier
            .border(1.dp, colors.divider, shape)
            .padding(horizontal = 7.dp, vertical = 3.dp)
            .testTag(NOVA_GAME_DETAIL_CONNECTION_CHIP_TAG)
            .clearAndSetSemantics { contentDescription = description },
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_nova_host_connection),
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = label.uppercase(),
            color = colors.textSecondary,
            maxLines = 1,
            style = NovaChromeType.label(fontSize = 10.sp).copy(letterSpacing = 0.10.em),
        )
    }
}

/**
 * What pressing the primary action will do, read as an instrument line rather than a chip:
 * an indicator lamp, then mode and profile set with tabular figures.
 */
@Composable
private fun NovaGameDetailStatusLine(
    uiState: NovaGameDetailUiState,
    optimizationState: NovaGameDetailOptimizationState,
    planLimit: String,
    maxLines: Int,
    revealing: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalNovaComposeColors.current
    val summary = optimizationState.profileSummary
    // A host check that failed says why here, where what Launch will do is read, with the lamp
    // warning: the reason floated in a snackbar and was gone before it could be read (X2).
    val failure = optimizationState.preflightMessage?.takeIf { optimizationState.preflightFailed && it.isNotBlank() }
    val limit = novaGameDetailLimit(summary, planLimit)
    val limited = failure != null || optimizationState.reviewRequired || planLimit.isNotBlank() ||
        summary?.noticeTone == NovaLaunchProfileNoticeTone.WARNING
    // The last plan, kept while the host rechecks it, reads dimmed until the answer comes (#18).
    val checking = optimizationState.showsLastPlan
    val lamp = when {
        checking -> colors.textMuted
        limited -> colors.warning
        summary == null -> colors.textMuted
        else -> colors.accent
    }

    // The lamp belongs to the first line, not to the middle of however many there are.
    val lampDrop = with(LocalDensity.current) { (NOVA_GAME_DETAIL_STATUS_LINE.toDp() - NOVA_GAME_DETAIL_LAMP) / 2 }
    val style = NovaChromeType.label(fontSize = 11.sp).copy(fontFeatureSettings = "tnum")
    val measurer = rememberTextMeasurer()
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        // The line keeps to the column the title and the gauge stand in: at full width it ran on
        // across the key art (N22).
        modifier = modifier.widthIn(max = NOVA_GAME_DETAIL_STATUS_MAX).testTag("nova-game-detail-status"),
    ) {
        Box(
            modifier = Modifier
                .padding(top = lampDrop.coerceAtLeast(0.dp))
                .size(NOVA_GAME_DETAIL_LAMP)
                .clip(RoundedCornerShape(percent = 50))
                .background(lamp),
        )
        // This was one line ending in an ellipsis, and the end it lost is the part that says
        // what limited the launch. A Host Virtual launch on a 16:9 handheld already ran past
        // the edge. It takes the lines it needs, breaking only at a dot, and past that the
        // rest shows while Launch holds the cursor.
        BoxWithConstraints(modifier = Modifier.weight(1f, fill = false)) {
            val widthPx = constraints.maxWidth
            val line = novaInstrumentCase(failure ?: novaGameDetailStatusText(uiState, summary, limit))
            // Whole parts to a line, and a line never ends in a dot (N22).
            val packed = remember(line, widthPx, style) {
                novaPackAtDots(novaDottedParts(line), NOVA_GAME_DETAIL_STATUS_SEPARATOR) { candidate ->
                    measurer.measure(
                        candidate,
                        style.merge(TextStyle(fontSize = 11.sp, lineHeight = NOVA_GAME_DETAIL_STATUS_LINE)),
                        // One unwrapped line: its width is what the candidate needs.
                        softWrap = false,
                    ).size.width <= widthPx
                }
            }
            NovaRevealingText(
                text = packed,
                highlighted = revealing,
                // Launch holds the cursor from the moment the page opens and may hold it for as
                // long as the page is left open, so the line plays twice and rests. Coming back
                // to Launch plays it again.
                passes = 2,
                maxLines = maxLines,
                color = if (checking) colors.textMuted else colors.textPrimary,
                fontSize = 11.sp,
                lineHeight = NOVA_GAME_DETAIL_STATUS_LINE,
                // Measurements, so the digits line up rather than dance. Space Grotesk's
                // digits are proportional by default, so this is load-bearing here.
                style = style,
            )
        }
    }
}

/**
 * The action lane. Play holds first focus; the rail is gated so it never grows a node that
 * leads nowhere. While a review is expanded the lane becomes the review's own choices —
 * the three buttons of the alert this replaces.
 */
@Composable
private fun NovaGameDetailActions(
    stacked: Boolean,
    uiState: NovaGameDetailUiState,
    optimizationState: NovaGameDetailOptimizationState,
    playLabel: String,
    reviewExpanded: Boolean,
    showLaunchModeAction: Boolean,
    playFocusRequester: FocusRequester,
    playSetupFocusRequester: FocusRequester?,
    onPrimaryFocus: (Boolean) -> Unit,
    onPrimaryLaunch: () -> Unit,
    onRetryHighFps: () -> Unit,
    onResetProfile: () -> Unit,
    resetProfileLabel: String?,
    resetProfileWorking: Boolean,
    shortcutPinState: GameShortcutPinState,
    shortcutPinRequestPending: Boolean,
    onPinShortcut: () -> Unit,
    onDestination: (NovaGameDetailDestination) -> Unit,
    activeSession: NovaLibraryActiveSessionUiState?,
    onResumeSession: () -> Unit,
    onEndSession: () -> Unit,
    endSplit: NovaSplitConfirmState,
    /** What pinning just came to, said in the pin button's own label for a moment. */
    shortcutPinResult: String? = null,
    resetSplit: NovaSplitConfirmState,
    artworkFocusRequester: FocusRequester?,
    onArtworkFocus: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val playFocusable = uiState.playEnabled || activeSession != null
    var primaryHoldsFocus by remember { mutableStateOf(false) }
    LaunchedEffect(playFocusable) {
        if (playFocusable) {
            delay(NOVA_FIRST_FOCUS_SETTLE_MS)
            // Reopened after a stream or a refused launch, the button could still be unplaced
            // when the one request went out, and the page stood with no ring: the first Right
            // then found the How Long To Beat chip and A left Nova for the browser. Ask again,
            // a frame at a time, until the primary holds focus.
            repeat(NOVA_GAME_DETAIL_FIRST_FOCUS_ATTEMPTS) {
                runCatching { playFocusRequester.requestFocus() }
                withFrameNanos { }
                if (primaryHoldsFocus) return@LaunchedEffect
            }
        }
    }

    val primaryAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaGameDetailAction(
            text = when {
                activeSession?.watchOnly == true -> stringResource(R.string.nova_game_detail_watch)
                activeSession != null -> stringResource(R.string.nova_game_detail_resume)
                else -> playLabel
            },
            onClick = if (activeSession != null) onResumeSession else onPrimaryLaunch,
            enabled = uiState.playEnabled || activeSession != null,
            primary = activeSession?.watchOnly != true,
            modifier = actionModifier
                .focusRequester(playFocusRequester)
                .onFocusChanged {
                    primaryHoldsFocus = it.isFocused
                    onPrimaryFocus(it.isFocused)
                }
                .testTag("nova-game-detail-primary"),
        )
    }

    // End splits in its own slot into Stay and End Session (R3). The library ends the session
    // without asking again. While it is armed the other actions step aside, so the pair keeps
    // its room and nothing else can be pressed by accident beside it. In a row its line is drawn
    // on the floor below, so arming does not push the page up; in the column it grows downward.
    val endAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaSplitConfirm(
            label = stringResource(R.string.nova_game_detail_end_session),
            confirmLabel = stringResource(R.string.game_dialog_action_end_session),
            onConfirm = onEndSession,
            consequence = if (stacked) stringResource(R.string.nova_panel_end_session_message) else null,
            state = endSplit,
            // In the portrait column it is as wide as Resume above it, at rest and armed; in a row
            // it keeps its own width and, armed, grows into the room the others leave.
            fillSlot = stacked,
            modifier = actionModifier.testTag("nova-game-detail-end-session"),
        )
    }

    val retryAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaGameDetailAction(
            text = stringResource(R.string.nova_library_retry_high_fps),
            onClick = onRetryHighFps,
            mark = "\u25B2",
            modifier = actionModifier,
        )
    }

    val playSetupAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaGameDetailAction(
            text = stringResource(R.string.nova_play_setup_title),
            onClick = { onDestination(NovaGameDetailDestination.PLAY_SETUP) },
            iconRes = R.drawable.ic_settings,
            modifier = actionModifier
                .then(playSetupFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                .testTag("nova-game-detail-play-setup"),
        )
    }

    // Clearing the host's learned profile cannot be undone, so it splits like End (R3): one A
    // had wiped Control's history on the RP6. Its result then shows in its own label.
    val resetAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaSplitConfirm(
            label = resetProfileLabel ?: stringResource(R.string.nova_library_reset_game_profile),
            confirmLabel = stringResource(R.string.nova_game_detail_clear_profile_confirm),
            onConfirm = onResetProfile,
            consequence = if (stacked) stringResource(R.string.nova_game_detail_clear_profile_consequence) else null,
            icon = R.drawable.ic_update,
            enabled = !resetProfileWorking,
            state = resetSplit,
            fillSlot = stacked,
            modifier = actionModifier.testTag("nova-game-detail-reset"),
        )
    }

    val supportsHostCustomization = uiState.game.space == null
    val pinVisible = supportsHostCustomization && shortcutPinState != GameShortcutPinState.UNSUPPORTED
    val pinLabel = when {
        shortcutPinResult != null -> shortcutPinResult
        shortcutPinRequestPending -> stringResource(R.string.nova_library_pin_shortcut_pending)
        shortcutPinState == GameShortcutPinState.PINNED ->
            stringResource(R.string.nova_library_pin_shortcut_pinned)
        else -> stringResource(R.string.nova_library_pin_shortcut)
    }
    val pinAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaGameDetailAction(
            text = pinLabel,
            onClick = onPinShortcut,
            enabled = shortcutPinState == GameShortcutPinState.AVAILABLE &&
                !shortcutPinRequestPending,
            iconRes = if (shortcutPinState == GameShortcutPinState.PINNED) {
                R.drawable.ic_check
            } else {
                R.drawable.ic_nova_pin
            },
            // A result is said in the button's own words for a moment, in place: it was a Toast.
            iconOnly = shortcutPinResult == null,
            modifier = actionModifier.testTag("nova-game-detail-pin-shortcut"),
        )
    }

    val artworkAction: @Composable (Modifier) -> Unit = { actionModifier ->
        NovaGameDetailAction(
            text = stringResource(R.string.nova_artwork_studio_title),
            onClick = { onDestination(NovaGameDetailDestination.ARTWORK) },
            iconRes = R.drawable.ic_nova_artwork,
            iconOnly = true,
            modifier = actionModifier
                .then(artworkFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                .onFocusChanged { onArtworkFocus(it.isFocused) }
                .testTag("nova-game-detail-artwork"),
        )
    }

    val showEnd = activeSession != null && !activeSession.watchOnly
    val showRetry = reviewExpanded && optimizationState.profileSummary?.showRetryHighFps == true

    // A split stays at its own place in each layout while the others step aside, so arming it
    // never moves it to a new slot, which would dispose and so disarm it.
    val endArmed = showEnd && endSplit.armed
    val resetArmed = supportsHostCustomization && resetSplit.armed
    val anyArmed = endArmed || resetArmed

    if (stacked) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = modifier.fillMaxWidth(),
        ) {
            if (!anyArmed) primaryAction(Modifier.fillMaxWidth())
            if (showEnd && !resetArmed) endAction(Modifier.fillMaxWidth())
            if (showRetry && !anyArmed) retryAction(Modifier.fillMaxWidth())

            if (!endArmed) Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (!reviewExpanded && !resetArmed) playSetupAction(Modifier.weight(1f))
                if (supportsHostCustomization) resetAction(Modifier.weight(1f))
            }

            if (!anyArmed && (pinVisible || (!reviewExpanded && supportsHostCustomization))) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (pinVisible) pinAction(Modifier)
                    if (!reviewExpanded && supportsHostCustomization) artworkAction(Modifier)
                }
            }
        }
    } else {
        val showArtwork = !reviewExpanded && supportsHostCustomization
        val showSetupRow = showEnd || showRetry || !reviewExpanded || supportsHostCustomization
        BoxWithConstraints(modifier = modifier.testTag("nova-game-detail-actions")) {
            if (maxWidth < NOVA_GAME_DETAIL_ONE_ROW_MIN_WIDTH) {
                // A 4:3 handheld such as the Retroid Pocket Nova leaves about 520dp here, too
                // little for one row: Artwork sat clipped past the right edge, and letting the
                // row wrap stranded it alone on a second line. Launch keeps the two quick icons
                // beside it, and the setup actions take the row below.
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!anyArmed) Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        primaryAction(Modifier)
                        if (pinVisible) pinAction(Modifier)
                        if (showArtwork) artworkAction(Modifier)
                    }
                    if (showSetupRow) FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showEnd && !resetArmed) endAction(Modifier)
                        if (showRetry && !anyArmed) retryAction(Modifier)
                        if (!reviewExpanded && !anyArmed) playSetupAction(Modifier)
                        if (supportsHostCustomization && !endArmed) resetAction(Modifier)
                    }
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!anyArmed) primaryAction(Modifier)
                    if (showEnd && !resetArmed) endAction(Modifier)
                    if (showRetry && !anyArmed) retryAction(Modifier)
                    if (!reviewExpanded && !anyArmed) playSetupAction(Modifier)
                    if (supportsHostCustomization && !endArmed) resetAction(Modifier)
                    if (pinVisible && !anyArmed) pinAction(Modifier)
                    if (showArtwork && !anyArmed) artworkAction(Modifier)
                }
            }
        }
    }
}

/**
 * How long this has been played, against how long it takes.
 *
 * Drawn as the concept draws it: the played figure bright at the left, the three
 * estimates dimmer at the right and labelled so a number means something, and a bar
 * whose full width is the completionist figure with the other two cut through it as
 * notches — ground-coloured with a light ring, overhanging top and bottom, so they read
 * as gaps in the bar rather than marks on top of it.
 *
 * The partial cases are the concept's own answers, because a gauge that guesses is worse
 * than one that says less:
 *
 *  - both          bar, notches, figure and estimates
 *  - played only   the figure alone; there is nothing to measure it against
 *  - estimate only "Not started" over an empty track
 *  - neither       nothing, and the hairline above still separates identity from state
 *  - past the end  the bar caps and the figure keeps counting, which is the true number
 */
@Composable
private fun NovaGameDetailBeatGauge(
    gameName: String,
    playTime: PolarisGame.PlayTime?,
    beatTime: PolarisGame.BeatTime?,
    onCorrectMatch: () -> Unit,
    exitDown: FocusRequester,
) {
    val colors = LocalNovaComposeColors.current
    // A fuzzy match that went wrong looks exactly like one that went right, so the
    // name it actually found is shown whenever it is not plainly the same game.
    val matched = beatTime?.matchedName.orEmpty()
    val showCorrection = matched.isNotBlank() && novaSameTitle(matched, gameName).not()
    val correctionFocus = remember { FocusRequester() }
    val surfaces = LocalNovaLibrarySurfaces.current
    val uriHandler = LocalUriHandler.current

    val playedSeconds = playTime?.seconds?.takeIf { it > 0 } ?: 0L
    val fullWidthSeconds = beatTime?.longestSeconds?.takeIf { it > 0 } ?: 0L
    if (playedSeconds <= 0L && fullWidthSeconds <= 0L) {
        return
    }

    // Both readouts below are chrome labels that happen to contain numbers, so they take
    // the shared label style and add tabular figures on top: Space Grotesk's digits are
    // proportional, and these change while you watch them.
    val figures = NovaChromeType.label(fontSize = 10.sp).copy(fontFeatureSettings = "tnum")
    var estimateFocused by remember { mutableStateOf(false) }
    val opensBrowser = stringResource(R.string.nova_game_detail_beat_opens_browser)

    // The hairline's width until the figures need more. Fixed at 330dp, a large font scale
    // pushed the estimates off the end of the row with nothing to say they were gone, and the
    // 100% figure is the one the bar is drawn against. The column now takes the width its
    // figures ask for, and where the screen cannot give it the estimates drop to a line of
    // their own. The bar and the correction under it follow the figures' width, not the
    // other way round: a long matched name must not stretch the bar.
    val density = LocalDensity.current
    var figuresWidth by remember { mutableStateOf(NOVA_GAUGE_WIDTH) }
    Column(modifier = Modifier.padding(top = 10.dp).testTag("nova-game-detail-played")) {
        FlowRow(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .widthIn(min = NOVA_GAUGE_WIDTH)
                .onSizeChanged { figuresWidth = with(density) { it.width.toDp() } },
        ) {
            Text(
                text = if (playedSeconds > 0L) {
                    val minutes = playedSeconds / 60
                    if (minutes >= 60) {
                        stringResource(R.string.nova_game_detail_played_hours, minutes / 60)
                    } else {
                        stringResource(R.string.nova_game_detail_played_minutes, minutes)
                    }
                } else {
                    stringResource(R.string.nova_game_detail_not_started)
                }.uppercase(),
                color = colors.textPrimary,
                maxLines = 1,
                style = figures.copy(letterSpacing = 0.12.em),
                // What keeps the two readouts apart when the row is exactly as wide as they are.
                modifier = Modifier.padding(end = 12.dp),
            )

            val parts = listOfNotNull(
                beatTime?.mainSeconds?.takeIf { it > 0 }
                    ?.let { stringResource(R.string.nova_game_detail_beat_main, it / 3600) },
                beatTime?.extrasSeconds?.takeIf { it > 0 }
                    ?.let { stringResource(R.string.nova_game_detail_beat_extras, it / 3600) },
                beatTime?.completionistSeconds?.takeIf { it > 0 }
                    ?.let { stringResource(R.string.nova_game_detail_beat_complete, it / 3600) },
            )

            if (parts.isNotEmpty()) {
                val page = beatTime?.url.orEmpty()
                val linked = page.isNotBlank()
                val ring = if (estimateFocused && linked) colors.accent else Color.Transparent

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(NOVA_GAUGE_CHIP_RADIUS))
                        .background(
                            if (estimateFocused && linked) {
                                colors.accent.copy(alpha = 0.14f)
                            } else {
                                Color.Transparent
                            }
                        )
                        .border(1.dp, ring, RoundedCornerShape(NOVA_GAUGE_CHIP_RADIUS))
                        .then(
                            // A page makes this a link for a finger; without one it is a readout.
                            // It is never a stop on the D-pad: the first Right from Launch found it
                            // and A left Nova for the browser (M5). The ↗ says it leaves Nova.
                            if (linked) {
                                Modifier
                                    .focusProperties { canFocus = false }
                                    .onFocusChanged { estimateFocused = it.isFocused || it.hasFocus }
                                    .clickable(role = Role.Button, onClickLabel = opensBrowser) { uriHandler.openUri(page) }
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = parts.joinToString("  ·  ").uppercase(),
                        color = colors.textSecondary,
                        maxLines = 1,
                        style = figures.copy(letterSpacing = 0.10.em),
                    )
                    if (linked) {
                        Text(
                            text = "\u2197",
                            color = if (estimateFocused) colors.accent else colors.textMuted,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
        }

        if (fullWidthSeconds > 0L) {
            val track = colors.textPrimary.copy(alpha = 0.10f)
            val fillEnd = colors.accent
            val fillStart = lerp(colors.accent, Color.White, 0.28f)
            val notchInk = colors.window
            val notchRing = colors.textPrimary.copy(alpha = 0.34f)
            val played = (playedSeconds.toFloat() / fullWidthSeconds.toFloat()).coerceIn(0f, 1f)
            val notches = listOfNotNull(
                beatTime?.mainSeconds?.takeIf { it > 0 && it < fullWidthSeconds },
                beatTime?.extrasSeconds?.takeIf { it > 0 && it < fullWidthSeconds },
            ).map { it.toFloat() / fullWidthSeconds.toFloat() }

            Canvas(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .width(figuresWidth)
                    .height(NOVA_GAUGE_BAR + NOVA_GAUGE_NOTCH_OVERHANG * 2),
            ) {
                val barTop = NOVA_GAUGE_NOTCH_OVERHANG.toPx()
                val barHeight = NOVA_GAUGE_BAR.toPx()
                val radius = CornerRadius(barHeight / 2f, barHeight / 2f)

                drawRoundRect(
                    color = track,
                    topLeft = Offset(0f, barTop),
                    size = Size(size.width, barHeight),
                    cornerRadius = radius,
                )
                if (played > 0f) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(listOf(fillStart, fillEnd)),
                        topLeft = Offset(0f, barTop),
                        size = Size(size.width * played, barHeight),
                        cornerRadius = radius,
                    )
                }

                val notchWidth = NOVA_GAUGE_NOTCH.toPx()
                val ringWidth = notchWidth + 2f
                notches.forEach { fraction ->
                    val centre = size.width * fraction
                    // The ring first, so the notch reads as a gap cut through the bar.
                    drawRoundRect(
                        color = notchRing,
                        topLeft = Offset(centre - ringWidth / 2f, 0f),
                        size = Size(ringWidth, size.height),
                        cornerRadius = CornerRadius(ringWidth / 2f, ringWidth / 2f),
                    )
                    drawRoundRect(
                        color = notchInk,
                        topLeft = Offset(centre - notchWidth / 2f, 1f),
                        size = Size(notchWidth, size.height - 2f),
                        cornerRadius = CornerRadius(notchWidth / 2f, notchWidth / 2f),
                    )
                }
            }
        }

        if (showCorrection) {
            var correctionFocused by remember { mutableStateOf(false) }
            Text(
                text = stringResource(R.string.nova_game_detail_matched_as, matched),
                // The estimate follows whatever identity the studio settled on, so the
                // admission of a mismatch is also the way to the place that fixes it.
                color = if (correctionFocused) colors.accent else colors.textMuted,
                fontSize = 10.sp,
                letterSpacing = 0.06.em,
                maxLines = 1,
                // The name it found is the whole message, and a long one lost its end. Under
                // the cursor it runs past instead; it moves only when it does not fit.
                overflow = if (correctionFocused) TextOverflow.Clip else TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(top = 5.dp)
                    .focusRequester(correctionFocus)
                    .focusProperties { down = exitDown }
                    .onFocusChanged { correctionFocused = it.isFocused || it.hasFocus }
                    .clickable(role = Role.Button, onClick = onCorrectMatch)
                    .width(figuresWidth)
                    .then(if (correctionFocused) Modifier.basicMarquee(iterations = Int.MAX_VALUE) else Modifier),
            )
        }
    }
}

/**
 * Whether two titles are the same game as far as a reader cares.
 *
 * Punctuation and case disagree constantly between a launcher and a catalogue, and
 * saying so every time would bury the cases that matter under noise.
 */
private fun novaSameTitle(left: String, right: String): Boolean {
    fun fold(value: String) = buildString {
        value.forEach { if (it.isLetterOrDigit()) append(it.lowercaseChar()) }
    }
    return fold(left) == fold(right)
}

/** Matches the hairline above it, so the two read as one column. */
private val NOVA_GAUGE_WIDTH = 330.dp
private val NOVA_GAUGE_BAR = 4.dp
private val NOVA_GAUGE_NOTCH = 1.5.dp
/** The notches overhang the bar, which is what makes them read as cuts through it. */
private val NOVA_GAUGE_NOTCH_OVERHANG = 2.dp
private val NOVA_GAUGE_CHIP_RADIUS = 5.dp

/** Dissolves the hero band into the window colour instead of cutting against it. */
private fun Modifier.novaFadeToGround(ground: Color): Modifier = drawWithContent {
    drawContent()
    drawRect(
        brush = Brush.verticalGradient(
            colorStops = arrayOf(
                0.62f to Color.Transparent,
                1.0f to ground,
            ),
        ),
    )
}

/**
 * One action in the lane, on the one action surface the panels use. Launch, Resume and every other
 * action rest as tiles, and focus is the accent fill and the 3dp ring inside it, never a scale or
 * an offset, which is the contract the poster cards settled on. The primary is marked at rest by its
 * label and icon in the accent, and it takes the accent fill only while it holds focus (M6): its
 * gradient stayed lit after focus moved on and read as a second focus beside the real one, and
 * under focus it changed so little that the page seemed to open with no focus at all.
 */
@Composable
private fun NovaGameDetailAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    mark: String? = null,
    iconRes: Int? = null,
    iconOnly: Boolean = false,
) {
    NovaActionSurface(
        onClick = onClick,
        enabled = enabled,
        primary = primary,
        contentDescription = text,
        minHeight = NovaGameDetailActionHeight,
        cornerRadius = NovaRadius.hero,
        contentPadding = PaddingValues(horizontal = if (iconOnly) 11.dp else 14.dp, vertical = 10.dp),
        modifier = if (iconOnly) modifier.size(novaControlDimension(NovaGameDetailActionHeight)) else modifier,
    ) { contentColor, _ ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(9.dp),
        ) {
            if (mark != null) {
                Text(text = mark, color = contentColor.copy(alpha = 0.62f), fontSize = 13.sp)
            }
            if (iconRes != null) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = contentColor.copy(alpha = 0.72f),
                    modifier = Modifier.size(18.dp),
                )
            }
            if (!iconOnly) {
                // Whole words on as many lines as they need, at rest and under the cursor: an
                // ellipsis at rest cut "Reset Game Profile" in a phone's half row (C25).
                Text(
                    text = text,
                    color = contentColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun LaunchProfileReviewNotice(
    optimizationState: NovaGameDetailOptimizationState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalNovaComposeColors.current
    val summary = optimizationState.profileSummary
    val detail = listOf(
        summary?.noticeDetail,
        summary?.noticeRecommendation,
        summary?.reasonLine,
    ).firstOrNull { !it.isNullOrBlank() }
        ?: stringResource(
            R.string.nova_library_preflight_review_message,
            optimizationState.reviewReason.ifBlank { "fps_override" },
        )

    Column(
        modifier = modifier
            .sizeIn(maxWidth = 520.dp)
            .clip(RoundedCornerShape(NovaRadius.hero))
            .background(colors.warning.copy(alpha = 0.13f))
            .border(1.dp, colors.warning.copy(alpha = 0.46f), RoundedCornerShape(NovaRadius.hero))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("nova-game-detail-review"),
    ) {
        Text(
            text = stringResource(R.string.nova_library_preflight_review_title),
            color = colors.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = detail,
            color = colors.textSecondary,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            modifier = Modifier.padding(top = 5.dp),
        )
    }
}

private val NOVA_GAME_DETAIL_STATUS_LINE = 16.sp

/** A poster's shape, as the library grid draws it, for the card that stands in for a hero. */
internal const val NOVA_GAME_DETAIL_POSTER_ASPECT = 108f / 152f

/** The card standing where a game with no hero art would have one, for a test to find it. */
internal const val NOVA_GAME_DETAIL_POSTER_STAND_IN_TAG = "nova-game-detail-poster-stand-in"
internal const val NOVA_GAME_DETAIL_CONNECTION_CHIP_TAG = "nova-game-detail-connection-chip"

/** The artwork-tinted ground behind a detail page, for a test to find it. */
internal const val NOVA_ARTWORK_GROUND_TAG = "nova-artwork-ground"

/** The tint arrives with the backdrop's own crossfade. */
private const val NOVA_ARTWORK_TINT_MS = 320

/** The status line's widest: the title's column, clear of the key art. */
private val NOVA_GAME_DETAIL_STATUS_MAX = 440.dp

/** Between the status line's parts on one line, as the identity line above spaces its own. */
private const val NOVA_GAME_DETAIL_STATUS_SEPARATOR = "  ·  "
private val NOVA_GAME_DETAIL_LAMP = 7.dp
private val NOVA_GAME_DETAIL_TITLE_MAX = 38.sp
private val NOVA_GAME_DETAIL_TITLE_MIN = 24.sp

/** Source, when it was last played, and its primary genre — who the game is. */
private fun novaGameDetailIdentityLine(
    sourceLabel: String,
    lastPlayedText: String?,
    game: PolarisGame,
    spaceLabel: String?,
): String = listOf(spaceLabel, sourceLabel, lastPlayedText, game.genres.firstOrNull())
    .filter { !it.isNullOrBlank() }
    .joinToString("  ·  ")

/** Mode, profile and freshness — what the primary action will do. */
private fun novaGameDetailStatusText(
    uiState: NovaGameDetailUiState,
    summary: NovaLaunchProfileSummary?,
    /** What holds the launch back, the host's reason and the plan's bitrate said once (#10). */
    limit: String = "",
): String {
    return listOf(
        // A Host Virtual launch adds a screen to the desk, which is worth saying before Play.
        // This named the host's default instead, so a Host Virtual launch read Private Stream.
        //
        // The host's own answer outranks the request when the two differ. Desktop asks for a Host
        // Virtual Display and Polaris resolves Mirror Desktop, because its semantics are the
        // desktop, so promising a new screen here was wrong about what pressing Play does.
        summary?.resolvedTopologyLabel?.takeIf { it.isNotBlank() }
            ?: PolarisStreamDisplayMode.labelForMode(uiState.playMode).takeIf { uiState.playUsesVirtualDisplay },
        // The numbers themselves: the line is what Launch will do, so "Resolved:" in front of
        // them added a word and no meaning.
        summary?.selectedLine?.let(::novaPlaySetupValue),
        // What holds the launch back ([novaGameDetailLimit]). "Resolved: ..." followed by
        // "Resolved for this launch" said the same thing twice.
        limit.takeIf { it.isNotBlank() }
            ?: summary?.freshnessLine?.takeIf { summary.selectedLine.isNullOrBlank() },
    ).filter { !it.isNullOrBlank() }.joinToString("  ·  ")
}

/**
 * What holds the launch back, for the status line: the host's own limit, the bitrate the plan needs
 * ([planLimit]), or both, first the host's. Both said "Limited by", so the line read "LIMITED BY:
 * NETWORK · LIMITED BY BITRATE"; together they say it once, "Limited by Network and bitrate" (#10).
 * The bitrate verdict had dropped the host's line before that.
 */
@Composable
private fun novaGameDetailLimit(summary: NovaLaunchProfileSummary?, planLimit: String): String {
    val hostLine = summary?.limitingLine.orEmpty()
    val hostReason = summary?.limitingReason.orEmpty()
    return when {
        planLimit.isBlank() -> hostLine
        hostReason.isNotBlank() -> stringResource(R.string.nova_play_setup_limited_by_reason_and_bitrate, hostReason)
        // A host line with no reason of its own to join: both, the host's first.
        hostLine.isNotBlank() -> "$hostLine  ·  $planLimit"
        else -> planLimit
    }
}

/**
 * The instrument line's capitals, with the units left as units: "300 Mbps" had read "300 MBPS".
 */
internal fun novaInstrumentCase(line: String): String = line.uppercase()
    .replace(Regex("(?<=\\d|\\s)MBPS\\b"), "Mbps")
    .replace(Regex("(?<=\\d|\\s)KBPS\\b"), "kbps")
    .replace(Regex("(?<=\\d|\\s)GBPS\\b"), "Gbps")

/**
 * B unwinds a level, X reaches Tune. A is not repeated here: the primary action already
 * carries it, and this window exists to remove duplication.
 */
@Composable
private fun novaGameDetailOverviewHints(armed: Boolean): List<NovaControllerHint> = listOf(
    NovaControllerHint(
        key = stringResource(R.string.nova_controller_hint_b),
        // While a split is armed, B puts the button back; it does not close the page.
        label = stringResource(if (armed) R.string.nova_panel_stay else R.string.nova_controller_hint_close),
    ),
)
