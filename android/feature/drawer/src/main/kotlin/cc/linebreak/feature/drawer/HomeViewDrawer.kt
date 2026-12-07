package cc.linebreak.feature.drawer

import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.motion.MotionRole
import cc.linebreak.core.motion.MotionPhase
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.ui.LiNEBREAKSurfaces
import cc.linebreak.core.ui.LiNEBREAKRadius
import cc.linebreak.server.ServerSharedKeys
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.shape.RoundedCornerShape
import cc.linebreak.feature.drawer.style.drawerCanvas
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.motion.rememberReduceMotion
import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKIconButton
import cc.linebreak.core.ui.LiNEBREAKIconButtonStyle
import cc.linebreak.core.ui.LiNEBREAKNotice
import cc.linebreak.core.ui.LiNEBREAKNoticePresence
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.core.ui.linebreakTapTarget
import cc.linebreak.core.ui.rememberHighContrast
import cc.linebreak.feature.drawer.list.DrawerListActions
import cc.linebreak.feature.drawer.list.DrawerListInputs
import cc.linebreak.feature.drawer.list.DrawerListView
import cc.linebreak.feature.drawer.list.ArchivedPage
import cc.linebreak.feature.drawer.list.archivedBeneath
import cc.linebreak.feature.drawer.list.archivedPage
import cc.linebreak.feature.drawer.list.rememberArchivedTransition
import cc.linebreak.feature.drawer.list.DeleteSelectionConfirmation
import cc.linebreak.feature.drawer.list.archivedSelectionActions
import cc.linebreak.feature.drawer.list.DrawerPinDrag
import cc.linebreak.feature.drawer.list.DrawerSelectionBar
import cc.linebreak.feature.drawer.list.SelectionHeaderSwap
import cc.linebreak.feature.drawer.list.selectionActions
import cc.linebreak.feature.drawer.motion.DrawerSearchPill
import cc.linebreak.feature.drawer.motion.DrawerSearchPillDefaults
import cc.linebreak.feature.drawer.motion.drawerPanList
import cc.linebreak.feature.drawer.motion.drawerSearchFocusFade
import cc.linebreak.feature.drawer.motion.drawerSearchTitleFade
import cc.linebreak.feature.drawer.motion.rememberDrawerShortcutMotion
import cc.linebreak.feature.drawer.style.DrawerEdgeStyle
import cc.linebreak.feature.drawer.style.DrawerFooterBackdrop
import cc.linebreak.feature.drawer.style.DrawerHeaderBackdrop
import cc.linebreak.feature.drawer.style.DrawerMetrics
import cc.linebreak.feature.drawer.style.DrawerSectionBreak
import cc.linebreak.feature.drawer.style.DrawerTunables
import cc.linebreak.feature.drawer.switcher.ServerFlowTitle
import cc.linebreak.feature.session.ComposerTunables
import cc.linebreak.feature.settings.whatsnew.WhatsNewFeature
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import cc.linebreak.core.ui.LiNEBREAKAlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.min

/*
 * The drawer's chrome (its title, which is the server switcher, and search; New Session and
 * Settings at its bottom), the list's inputs and selection mode's bar. The container
 * (`SessionDrawerContainer`) places [HomeDrawer] in its drawer slot.
 *
 * The title and search, and New Session and Settings, lie over the list rather than beside it:
 * rows scroll on beneath them and soften into their edges, and they set the list's content
 * padding, so the first row starts below the title and the last scrolls clear of the controls.
 *
 * The drawer always draws its own footer wash. `drawerControlsRaisedTargets` is n/a: the controls
 * draw above the list, so Compose's hit testing already gives the part of New Session and Settings
 * that rises above their bar to the buttons. `scrawlScreenName` and `tuningContext` live with
 * [HomeViewState] / have no Tuning Panel.
 */

/**
 * Search's centre on the session header buttons' centre line (`TranscriptMetrics.clustered` 8 + (48
 * − 48) / 2).
 */
private val DrawerHeaderTop: Dp = 8.dp

private val DrawerFooterBottom: Dp = 16.dp

/**
 * The session drawer's panel: everything inside the drawer, for the container's `drawer` slot.
 *
 * Size it with [modifier] (the drawer's width, full height); it pads itself by the system bars
 * and display cutout (never the keyboard: New Session and Settings stay put while it comes and
 * goes) and fills its background with the theme's canvas. It owns the drawer's
 * [DrawerPinDrag] and installs [HomeViewState.cancelPinDrag] while composed; it reads
 * [HomeViewState.shortcutMotion] and [HomeViewState.keyboardHold] when the container has set them.
 *
 * @param hostsDeleteConfirmation Shows the delete confirmation for
 *     [HomeFeature.State.pendingDeletion]. Pass `false` when the container places
 *     [HomeDeleteConfirmation] at Home's root instead.
 */
@Composable
fun HomeDrawer(
    store: StoreOf<HomeFeature.State, HomeFeature.Action>,
    viewState: HomeViewState,
    modifier: Modifier = Modifier,
    hostsDeleteConfirmation: Boolean = true,
) {
    val density = LocalDensity.current
    val colors = LiNEBREAKTheme.colors
    val reducedMotion = rememberReduceMotion()
    val highContrast = rememberHighContrast()
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val insetTop = with(density) { safe.getTop(this).toDp() }
    val insetBottom = with(density) { safe.getBottom(this).toDp() }

    val pinDrag = remember { DrawerPinDrag() }
    DisposableEffect(pinDrag, viewState) {
        viewState.cancelPinDrag = { pinDrag.cancelDrag() }
        onDispose {
            pinDrag.cancelDrag()
            viewState.cancelPinDrag = {}
        }
    }
    val localShortcutMotion = rememberDrawerShortcutMotion()
    val shortcutMotion = viewState.shortcutMotion ?: localShortcutMotion

    val isDrawerVisible = rememberIsDrawerVisible(store, viewState)
    val selectedSessionID by store.observe { viewState.drawerSelectedSessionID(it) }
    val disconnected by store.observe { it.connectionStatus == HomeConnectionFeature.State.ConnectionStatus.disconnected }
    val search by store.observe { it.search }
    val failure by store.observe { it.deletionError ?: it.archiveStatus.archiveError }
    HarnessCatchUpSheet(store)
    val current by store.observe { it.server }
    val switchingTo by store.observe { it.switchingTo }
    val serverSwapTarget = ServerSwapTarget(current, switchingTo)

    // Always draws its own bottom edge.
    val hardBottomEdge = highContrast || DrawerTunables.bottomEdge == DrawerEdgeStyle.Hard

    // Measured: the first row starts below the title, the last scrolls clear of the controls.
    var headerHeight by remember { mutableFloatStateOf(0f) }
    var controlsHeight by remember { mutableFloatStateOf(DrawerTunables.footerHeight.value) }
    val controlsReach = (controlsHeight * DrawerTunables.controlsReach.coerceIn(0f, 1f)).dp
    val footerBottom = DrawerFooterBottom

    // Selection mode: while rows are chosen a tap adds or removes one, and system back, ✕ or the
    // drawer closing ends it.
    val selection = viewState.selection
    val haptics = remember { dependency(HapticsClient) }
    val select: (String) -> Unit = remember(viewState) {
        { id ->
            if (selection.isActive) {
                haptics.play(Haptic.selection)
                selection.toggle(id)
            } else {
                viewState.selectSession(id)
            }
        }
    }
    BackHandler(enabled = isDrawerVisible && viewState.search.isSearching) { viewState.endSearch() }
    // The Archived page: back (system back, or once the selection has ended) returns to the list,
    // and a predictive back drag moves the page with the finger.
    val archivedTransition = rememberArchivedTransition(viewState.showsArchived, reducedMotion)
    PredictiveBackHandler(enabled = viewState.showsArchived) { events ->
        try {
            events.collect { archivedTransition.back.snapTo(it.progress) }
            viewState.showsArchived = false
        } catch (cancel: CancellationException) {
            // Let go before the system's threshold: the page settles back.
            archivedTransition.back.animateTo(0f, MotionRole.Layout.animation(MotionPhase.Enter, reducedMotion))
            throw cancel
        }
    }
    BackHandler(enabled = selection.isActive) { selection.clear() }
    // The bar keeps its last count while it leaves.
    var shownCount by remember { mutableIntStateOf(0) }
    if (selection.isActive) shownCount = selection.ids.size
    LaunchedEffect(isDrawerVisible) {
        if (!isDrawerVisible) {
            selection.clear()
            viewState.showsArchived = false
        }
    }
    // Archived's count is fetched each time the drawer shows, so another client's archiving shows too.
    val serverID by store.observe { it.server.scopeKey }
    LaunchedEffect(serverID, isDrawerVisible) {
        if (isDrawerVisible) store.send(HomeFeature.Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedListRequested))
    }
    val openArchived: () -> Unit = remember(viewState) {
        {
            selection.clear()
            store.send(HomeFeature.Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedSearchChanged("")))
            store.send(HomeFeature.Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedListRequested))
            viewState.showsArchived = true
        }
    }

    val inputs = DrawerListInputs(
        selectedSessionID = selectedSessionID,
        reducedMotion = reducedMotion,
        increasedContrast = highContrast,
        alwaysShowsHeaders = DrawerTunables.sectionBreak == DrawerSectionBreak.Header,
        serverSwap = serverSwapTarget,
        checkedIDs = selection.ids,
    )
    val actions = remember(store, viewState) {
        DrawerListActions(
            select = select,
            held = selection::toggle,
            openCatchUp = viewState::openCatchUp,
            openWhatsNew = viewState::openWhatsNew,
            hideWhatsNew = { store.send(HomeFeature.Action.WhatsNew(WhatsNewFeature.Action.HideTapped)) },
            openArchived = openArchived,
        )
    }

    Box(
        modifier
            .fillMaxSize()
            .background(colors.drawerCanvas)
            .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal))
            // TalkBack reads top to bottom, list and bottom bar: the title and search, the list,
            // then New Session and Settings. The bands lie over the full-height list, so without an
            // order TalkBack read the controls first.
            .semantics { isTraversalGroup = true },
    ) {
        val listPadding = PaddingValues(
            top = headerHeight.dp + DrawerTunables.topGap,
            bottom = controlsHeight.dp + insetBottom + footerBottom + DrawerTunables.bottomGap,
        )
        // TalkBack reads only the Archived page while it covers the list and its title band.
        val beneathArchived = (if (viewState.showsArchived) Modifier.clearAndSetSemantics {} else Modifier)
            .archivedBeneath(archivedTransition, reducedMotion)
        DrawerListView(
            store = store,
            pinDrag = pinDrag,
            timeReveal = viewState.timeReveal,
            headerScroll = viewState.headerScroll,
            shortcutMotion = shortcutMotion,
            inputs = inputs,
            isDrawerVisible = isDrawerVisible,
            catchUpFocusRequests = viewState.catchUpFocusRequests,
            actions = actions,
            contentPadding = listPadding,
            modifier = Modifier.fillMaxSize().then(beneathArchived),
        )
        // The list as the drawer's pan sees it: between the title band and the controls, which take
        // their own touches.
        Spacer(
            Modifier
                .fillMaxSize()
                .padding(top = headerHeight.dp, bottom = controlsHeight.dp + insetBottom + footerBottom)
                .drawerPanList(viewState.panRegions),
        )

        // The title band: the server's name (the switcher) and search, over the list.
        Box(
            Modifier
                .fillMaxWidth()
                .onSizeChanged { headerHeight = it.height / density.density }
                // The band takes its own touches: a row scrolled beneath it is never tapped through it.
                .swallowingTouches()
                .semantics {
                    isTraversalGroup = true
                    traversalIndex = -1f
                }
                .then(beneathArchived),
        ) {
            // Revealed by the list's scroll, so the list at rest reads clear.
            DrawerHeaderBackdrop(
                opaque = highContrast,
                safeTop = insetTop,
                scrollState = viewState.headerScroll,
                modifier = Modifier.matchParentSize(),
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DrawerMetrics.rowEdge)
                    .windowInsetsPadding(safe.only(WindowInsetsSides.Top))
                    .padding(top = DrawerHeaderTop, bottom = DrawerTunables.headerBottom),
                contentAlignment = Alignment.CenterEnd,
            ) {
                SelectionHeaderSwap(
                    active = selection.isActive,
                    bar = {
                        val (main, overflow) = selectionActions(store, selection, pins = true)
                        DrawerSelectionBar(count = shownCount, onClose = selection::clear, actions = main, overflow = overflow)
                    },
                ) {
                    val titleModifier = Modifier
                        .fillMaxWidth()
                        .padding(start = DrawerMetrics.textInset, end = DrawerSearchPillDefaults.size + DrawerTunables.searchGap)
                        .drawerSearchTitleFade(viewState.search)
                    ServerFlowTitle(store = store, onManage = viewState::manageServers, modifier = titleModifier)
                    DrawerSearchPill(
                        state = viewState.search,
                        text = search,
                        onTextChange = { store.send(HomeFeature.Action.SearchChanged(it)) },
                        reducedMotion = reducedMotion,
                        onEnd = viewState::endSearch,
                        keyboardHold = viewState.keyboardHold,
                    )
                }
            }
        }

        if (viewState.showsArchived || archivedTransition.isVisible) ArchivedPage(
            store = store,
            checkedIDs = selection.ids,
            select = { id ->
                if (selection.isActive) {
                    select(id)
                } else {
                    store.send(HomeFeature.Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedRowTapped(id)))
                    viewState.selectSession(id)
                }
            },
            held = selection::toggle,
            onBack = { viewState.showsArchived = false },
            contentPadding = PaddingValues(top = insetTop + DrawerHeaderTop, bottom = listPadding.calculateBottomPadding()),
            modifier = Modifier.archivedPage(archivedTransition, reducedMotion).swallowingTouches(),
            header = if (selection.isActive) {
                { DrawerSelectionBar(count = selection.ids.size, onClose = selection::clear, actions = archivedSelectionActions(store, selection), overflow = emptyList()) }
            } else {
                null
            },
        )

        LiNEBREAKNoticePresence(
            failure,
            Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = DrawerMetrics.rowEdge)
                .padding(bottom = controlsHeight.dp + insetBottom + footerBottom + 12.dp),
        ) {
            LiNEBREAKNotice(it.title, detail = it.detail, modifier = Modifier.testTag("drawer-failure-notice"))
        }

        // New Session and Settings, pinned to the drawer's bottom; they never move with the keyboard.
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .drawerSearchFocusFade(viewState.search, reducedMotion)
                .semantics {
                    isTraversalGroup = true
                    traversalIndex = 1f
                },
        ) {
            // From the buttons' top edge to the screen's bottom: rows run on behind their upper
            // part (`controlsReach`), then fade into the drawer's colour.
            DrawerFooterBackdrop(
                opaque = hardBottomEdge,
                reach = controlsReach,
                insetBottom = insetBottom,
                modifier = Modifier.matchParentSize(),
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DrawerMetrics.rowEdge)
                    .windowInsetsPadding(safe.only(WindowInsetsSides.Bottom))
                    .padding(bottom = footerBottom)
                    // Their band takes its own touches, the disabled pill's included.
                    .swallowingTouches(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .onSizeChanged { controlsHeight = it.height / density.density },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DrawerNewSessionButton(enabled = !disconnected, onClick = viewState::startNewSessionFromDrawer)
                    Spacer(Modifier.weight(1f))
                    DrawerFooterTrailing(onOpenSettings = viewState::openSettings)
                }
            }
        }
    }

    if (hostsDeleteConfirmation) {
        HomeDeleteConfirmation(store)
        HomeProjectDeletionDialog(store)
    }
    DeleteSelectionConfirmation(store, selection)
}

/**
 * Whether the drawer can be seen: in the foreground, not catching up, and open (or, beside a
 * sidebar, the sidebar showing).
 */
@Composable
private fun rememberIsDrawerVisible(store: StoreOf<HomeFeature.State, HomeFeature.Action>, viewState: HomeViewState): Boolean {
    val catchingUp by store.observe { it.catchUp != null }
    val showsDrawerLabel by store.observe { it.showsDrawerLabel }
    val isDrawerOpen by store.observe { it.isDrawerOpen }
    val sidebarShown by store.observe { it.isSidebarShown }
    return viewState.isSceneActive && !catchingUp &&
        (if (showsDrawerLabel) viewState.isSessionDrawerPresented || isDrawerOpen else sidebarShown)
}

/**
 * The delete confirmation: “Delete “<title>”?”, This removes the session from the server for all
 * clients., Delete (destructive) and Cancel.
 */
@Composable
fun HomeDeleteConfirmation(store: StoreOf<HomeFeature.State, HomeFeature.Action>) {
    val pending by store.observe { it.pendingDeletion }
    val session = pending ?: return
    LiNEBREAKAlertDialog(
        onDismissRequest = { store.send(HomeFeature.Action.DeleteSessionCancelled) },
        title = { Text(stringResource(R.string.drawer_delete_session_title, session.title)) },
        text = { Text(stringResource(R.string.drawer_delete_session_message)) },
        confirmButton = {
            TextButton(onClick = { store.send(HomeFeature.Action.DeleteSessionConfirmed) }) {
                Text(stringResource(CoreR.string.common_delete), color = LiNEBREAKTheme.colors.destructive)
            }
        },
        dismissButton = {
            TextButton(onClick = { store.send(HomeFeature.Action.DeleteSessionCancelled) }) { Text(stringResource(CoreR.string.common_cancel)) }
        },
        modifier = Modifier.testTag("drawer-delete-confirmation"),
    )
}

/**
 * New Session's pill. The symbol's ink sits as far from the pill's leading end as from its top at
 * every text size, so its leading padding shrinks as the symbol grows; the trailing stays
 * `footerPadding`. Disconnected, the label dims (not the capsule) and it takes no taps.
 */
@Composable
private fun DrawerNewSessionButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = LiNEBREAKTheme.colors
    // The label caps at accessibility1 (28 sp over 17 sp body).
    val fontScale = min(LocalDensity.current.fontScale, 28f / 17f)
    val glyph = 17f * fontScale
    val height = DrawerTunables.footerHeight.value
    val bearing = DrawerTunables.footerGlyphBearing.value * glyph / 17f
    val rise = DrawerTunables.footerGlyphRise.value * glyph / 17f
    val tint = if (enabled) colors.text else colors.tertiaryText
    val newSession = stringResource(R.string.drawer_new_session)
    Surface(
        // The desktop's floating control: the popover fill, hairline ring and a soft shadow, at the
        // floating panels' radius so the tall footer buttons don't read as keys.
        shape = RoundedCornerShape(LiNEBREAKRadius.panel),
        color = LiNEBREAKSurfaces.color,
        border = LiNEBREAKSurfaces.border,
        shadowElevation = LiNEBREAKSurfaces.raisedShadow,
        contentColor = tint,
        modifier = Modifier
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .linebreakTapTarget()
            .testTag("drawer-new-session")
            .clearAndSetSemantics {
                contentDescription = newSession
                role = Role.Button
                if (!enabled) disabled()
                onClick { onClick(); true }
            },
    ) {
        Row(
            Modifier
                .heightIn(min = DrawerTunables.footerHeight)
                .padding(start = max(4f, (height - glyph) / 2 - bearing).dp, end = DrawerTunables.footerPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LiNEBREAKIcon(
                SFSymbol.SquareAndPencil,
                contentDescription = null,
                size = glyph.dp,
                tint = tint,
                modifier = Modifier.offset(y = -rise.dp),
            )
            Text(
                newSession,
                style = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                color = tint,
                maxLines = 1,
            )
        }
    }
}

/** Takes the touches that land on this band, so nothing beneath it reacts. */
private fun Modifier.swallowingTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent()
    }
}

@Composable
private fun DrawerFooterTrailing(onOpenSettings: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(LiNEBREAKRadius.panel),
        color = LiNEBREAKSurfaces.color,
        border = LiNEBREAKSurfaces.border,
        shadowElevation = LiNEBREAKSurfaces.raisedShadow,
        contentColor = LiNEBREAKTheme.colors.text,
    ) {
        LiNEBREAKIconButton(
            symbol = SFSymbol.GearshapeFill,
            contentDescription = stringResource(CoreR.string.common_settings),
            onClick = onOpenSettings,
            style = LiNEBREAKIconButtonStyle.Standard,
            size = DrawerTunables.footerHeight,
            modifier = Modifier.testTag("drawer-settings"),
        )
    }
}
