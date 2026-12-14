package cc.linebreak.feature.settings

import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.core.ui.LiNEBREAKIcon
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.motion.MotionPhase
import cc.linebreak.core.motion.MotionRole
import cc.linebreak.core.motion.PageTransitions
import cc.linebreak.core.motion.rememberReduceMotion
import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.LiNEBREAKLargeTopBar
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.LiNEBREAKTopBar
import cc.linebreak.core.ui.LiNEBREAKTopBarBackButton
import cc.linebreak.core.ui.rememberLiNEBREAKLargeTopBarScrollBehavior
import cc.linebreak.core.ui.rememberOverscrollIfContentScrolls
import cc.linebreak.core.ui.AccessibilityFocusRequest
import cc.linebreak.core.ui.accessibilityFocusRequest
import cc.linebreak.core.ui.rememberAccessibilityFocusRequest
import cc.linebreak.feature.settings.connection.ConnectionCard
import cc.linebreak.feature.settings.connection.GatewayConfigPage
import cc.linebreak.feature.settings.connection.ServerPage
import cc.linebreak.feature.settings.serverdetails.ServerDetailsPage
import cc.linebreak.feature.settings.update.AppUpdateSettingsPage
import cc.linebreak.feature.settings.whatsnew.WhatsNewDetailPage
import cc.linebreak.feature.settings.whatsnew.WhatsNewListPage
import cc.linebreak.feature.settings.whatsnew.WhatsNewSmallerListPage
import cc.linebreak.feature.system.update.AppUpdateClient
import cc.linebreak.feature.system.update.AppUpdateStage
import cc.linebreak.feature.system.update.AppUpdateStore
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.delay

/** Every Settings store page composables take (pages, not list rows, may hold a store). */
typealias SettingsStore = StoreOf<SettingsFeature.State, SettingsFeature.Action>

private sealed interface SettingsRoute {
    data object Root : SettingsRoute
    data class Page(val index: Int, val page: SettingsPage) : SettingsRoute
}

/**
 * Settings' own stack, the root page (connection card; Appearance, Sessions, Models,
 * Notifications; What’s New; Server Details; Experimental, Developer and the version line) and the
 * pages it pushes. Back on a pushed page goes back one level; at the root it closes Settings
 * ([SettingsFeature.SettingsDelegate.Close]).
 */
@Composable
fun SettingsView(store: SettingsStore, modifier: Modifier = Modifier) {
    LaunchedEffect(store) { store.send(SettingsFeature.Action.Task) }
    val path by store.observe { it.path }
    val root by store.observe { it.root }
    val backStack: List<SettingsRoute> = remember(path) {
        listOf<SettingsRoute>(SettingsRoute.Root) + path.mapIndexed { index, page -> SettingsRoute.Page(index, page) }
    }
    Box(modifier.fillMaxSize()) {
        // Pages move on Material's shared axis (and the back gesture previews the pop) instead of
        // Navigation 3's default 0.7 s cross-fade.
        val reduceMotion = rememberReduceMotion()
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val slidePx = with(LocalDensity.current) { PageTransitions.SlideDistance.roundToPx() }
        NavDisplay(
            backStack = backStack,
            onBack = { store.send(SettingsFeature.Action.BackTapped) },
            transitionSpec = { PageTransitions.forward(slidePx, rtl, reduceMotion) },
            popTransitionSpec = { PageTransitions.backward(slidePx, rtl, reduceMotion) },
            predictivePopTransitionSpec = { PageTransitions.predictiveBack(slidePx, rtl, reduceMotion) },
            entryProvider = { route ->
                when (route) {
                    SettingsRoute.Root -> NavEntry(route) {
                        // Settings asked for while What’s New is the page up switches Settings'
                        // root.
                        AnimatedContent(root, transitionSpec = { PageTransitions.fadeThrough(reduceMotion) }, label = "settings-root") { shown ->
                            when (shown) {
                                SettingsFeature.State.Root.settings -> SettingsRootPage(store)
                                SettingsFeature.State.Root.whatsNew -> WhatsNewListPage(store)
                            }
                        }
                    }
                    is SettingsRoute.Page -> NavEntry(route) { SettingsPageContent(store, route.page) }
                }
            },
        )
    }
}

@Composable
private fun SettingsPageContent(store: SettingsStore, page: SettingsPage) {
    when (page) {
        SettingsPage.Server -> ServerPage(store)
        SettingsPage.ServerConfig -> GatewayConfigPage(store)
        SettingsPage.General -> GeneralSettingsView(store)
        SettingsPage.Appearance -> AppearanceSettingsView(store)
        SettingsPage.Themes -> ThemesSettingsView(store)
        SettingsPage.Language -> LanguageSettingsView(store)
        SettingsPage.Sessions -> SessionsSettingsView(store)
        SettingsPage.Models -> ModelVisibilitySettingsView(store)
        is SettingsPage.ModelProvider -> ModelVisibilityProviderView(store, page.providerID)
        SettingsPage.Notifications -> NotificationSettingsView(store)
        SettingsPage.WhatsNew -> WhatsNewListPage(store)
        is SettingsPage.WhatsNewDetail -> WhatsNewDetailPage(store, page.entryID)
        SettingsPage.WhatsNewSmallerChanges -> WhatsNewSmallerListPage(store)
        SettingsPage.ServerDetails -> ServerDetailsPage(store)
        SettingsPage.Developer -> DeveloperSettingsView(store)
        SettingsPage.Playgrounds -> PlaygroundsSettingsView(store)
        SettingsPage.MotionPlayground -> MotionPlaygroundSettingsView(store)
        SettingsPage.Updates -> AppUpdateSettingsPage(store)
    }
}

/**
 * One Settings page's chrome: a Back control (“Back” closes Settings at the root, pops otherwise)
 * and a list of grouped rows.
 *
 * The bar is the desktop title bar ([LiNEBREAKLargeTopBar]): a start-aligned large title that
 * scrolls up into the bar as the list scrolls, and the page sets text in Material's own type scale
 * ([SettingsText.typography]). A page that draws its own title ([titleVisible] false, as What's
 * New's entry page does) keeps the small bar, its title fading in over 0.15 s once the page's title
 * scrolls under it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPageScaffold(
    title: String,
    store: SettingsStore,
    modifier: Modifier = Modifier,
    /** False hides the bar's title (fading on the swap role), as What's New's entry page does until its own title scrolls under the bar. */
    titleVisible: Boolean = true,
    /** Whether the page draws its own title, so the bar stays small (What's New's entry page). */
    drawsOwnTitle: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    val canvas = LiNEBREAKTheme.colors.groupedCanvas
    val scrollBehavior = if (drawsOwnTitle) {
        TopAppBarDefaults.pinnedScrollBehavior()
    } else {
        rememberLiNEBREAKLargeTopBarScrollBehavior(listState)
    }
    val back: @Composable () -> Unit = {
        LiNEBREAKTopBarBackButton(onClick = { store.send(SettingsFeature.Action.BackTapped) })
    }
    MaterialTheme(
        colorScheme = MaterialTheme.colorScheme,
        motionScheme = MaterialTheme.motionScheme,
        shapes = MaterialTheme.shapes,
        typography = SettingsText.typography,
    ) {
        Scaffold(
            modifier = modifier
                .background(canvas)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            containerColor = canvas,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                if (drawsOwnTitle) {
                    LiNEBREAKTopBar(
                        title = {
                            val reduceMotion = rememberReduceMotion()
                            val phase = if (titleVisible) MotionPhase.Enter else MotionPhase.Exit
                            val alpha by animateFloatAsState(if (titleVisible) 1f else 0f, MotionRole.Swap.animation(phase, reduceMotion), label = "settings-title")
                            Text(
                                title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .graphicsLayer { this.alpha = alpha }
                                    .then(if (titleVisible) Modifier.semantics { heading() } else Modifier.clearAndSetSemantics {}),
                            )
                        },
                        navigation = back,
                        actions = actions,
                        scrollBehavior = scrollBehavior,
                        containerColor = canvas,
                    )
                } else {
                    LiNEBREAKLargeTopBar(
                        title = title,
                        scrollBehavior = scrollBehavior,
                        navigation = back,
                        actions = actions,
                        containerColor = canvas,
                    )
                }
            },
            bottomBar = bottomBar,
        ) { padding ->
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 24.dp),
                modifier = Modifier.fillMaxSize(),
                overscrollEffect = rememberOverscrollIfContentScrolls(listState),
                content = content,
            )
        }
    }
}

/** Settings' root page. */
@Composable
private fun SettingsRootPage(store: SettingsStore) {
    val notificationPermission by store.observe { it.notifications.permission }
    val hasWhatsNew by store.observe { it.whatsNew.entries.isNotEmpty() }
    val updatesEnabled = remember { dependency(AppUpdateClient).isEnabled() }
    val updateStore = remember { dependency(AppUpdateStore) }
    val updateState by updateStore.state.collectAsState()
    val returnFocus = rememberSettingsReturnFocus(store, page = null)
    val push = { page: SettingsPage ->
        returnFocus.opened(page)
        store.send(SettingsFeature.Action.PagePushed(page))
    }

    CompositionLocalProvider(LocalSettingsRowIcons provides true) {
        SettingsPageScaffold(title = stringResource(CoreR.string.common_settings), store = store) {
            item(key = "connection", contentType = "connection") {
                ConnectionCard(
                    store,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    onOpen = { returnFocus.opened(SettingsPage.Server) },
                    focusRequest = returnFocus.request(SettingsPage.Server),
                )
            }
            // Preferences: Appearance, Language, Sessions, Models and Notifications.
            settingsSection(key = "preferences") {
                SettingsRow(stringResource(R.string.settings_general_title), "gearshape", SettingsTint.Gray, modifier = returnFocus.on(SettingsPage.General)) {
                    push(SettingsPage.General)
                }
                SettingsDivider(inset = true)
                SettingsRow(stringResource(R.string.settings_appearance_title), "paintpalette.fill", SettingsTint.Purple, modifier = returnFocus.on(SettingsPage.Appearance)) {
                    push(SettingsPage.Appearance)
                }
                SettingsDivider(inset = true)
                SettingsRow(stringResource(R.string.settings_language_title), "globe", SettingsTint.Blue, modifier = returnFocus.on(SettingsPage.Language)) {
                    push(SettingsPage.Language)
                }
                SettingsDivider(inset = true)
                SettingsRow(stringResource(R.string.settings_sessions_title), "bubble.left.fill", SettingsTint.Blue, modifier = returnFocus.on(SettingsPage.Sessions)) { push(SettingsPage.Sessions) }
                if (notificationPermission != null) {
                    SettingsDivider(inset = true)
                    SettingsRow(stringResource(R.string.settings_notifications_title), "bell.badge.fill", SettingsTint.Red, modifier = returnFocus.on(SettingsPage.Notifications)) {
                        push(SettingsPage.Notifications)
                    }
                }
            }
            if (hasWhatsNew) {
                settingsSection(key = "whats-new") {
                    SettingsRow(stringResource(R.string.settings_whats_new_title), "sparkles", SettingsTint.Orange, modifier = returnFocus.on(SettingsPage.WhatsNew)) { push(SettingsPage.WhatsNew) }
                }
            }
            if (updatesEnabled) {
                val updateSummary = when (val stage = updateState.stage) {
                    is AppUpdateStage.Available -> "v${stage.release.version}"
                    is AppUpdateStage.Downloading -> "v${stage.release.version}"
                    is AppUpdateStage.Verifying -> "v${stage.release.version}"
                    is AppUpdateStage.ReadyToInstall -> "v${stage.release.version}"
                    is AppUpdateStage.NeedsInstallPermission -> "v${stage.release.version}"
                    is AppUpdateStage.Installing -> "v${stage.release.version}"
                    else -> null
                }
                val hasUpdate = updateSummary != null
                settingsSection(key = "updates") {
                    SettingsRow(
                        title = stringResource(R.string.settings_update_row_title),
                        symbol = SFSymbol.ArrowDownCircleFill.sfName,
                        tint = SettingsTint.Blue,
                        value = updateSummary,
                        badge = if (hasUpdate) stringResource(R.string.settings_update_available_badge) else null,
                        modifier = returnFocus.on(SettingsPage.Updates),
                    ) { push(SettingsPage.Updates) }
                }
            }
            settingsSection(
                key = "developer",
                footer = {
                    SelectionContainer(Modifier.fillMaxWidth()) {
                        Text(
                            AppVersion.current.displayLabel,
                            style = LiNEBREAKTextStyles.footnote.copy(fontFeatureSettings = "tnum"),
                            color = LiNEBREAKTheme.colors.secondaryText,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
            ) {
                SettingsRow(stringResource(R.string.settings_developer_title), "hammer.fill", SettingsTint.Teal, modifier = returnFocus.on(SettingsPage.Developer)) {
                    push(SettingsPage.Developer)
                }
            }
        }
    }
}

/**
 * QA U-02: when NavigationStack pops a page, VoiceOver goes back to the row that pushed it;
 * TalkBack landed on Back instead. A page remembers which of its rows pushed the page above it
 * ([opened]), and once it's the top page again that row takes TalkBack's focus back ([on], `:core`'s
 * `accessibilityFocusRequest`, a no-op without touch exploration). The request is spent by that
 * move, so the list scrolling the row away and back doesn't move the focus again (QA W-05), and the
 * row is forgotten soon after, so a later return that no row started doesn't land on it.
 */
@Stable
internal class SettingsReturnFocus(
    private val opener: MutableState<String?>,
    private val returning: String?,
    private val focus: AccessibilityFocusRequest?,
) {
    fun opened(page: SettingsPage) {
        opener.value = page.toString()
    }

    fun request(page: SettingsPage): AccessibilityFocusRequest? = focus.takeIf { page.toString() == returning }

    fun on(page: SettingsPage): Modifier = Modifier.accessibilityFocusRequest(request(page))
}

/** [SettingsReturnFocus] for the page showing [page] (null: Settings' root). */
@Composable
internal fun rememberSettingsReturnFocus(store: SettingsStore, page: SettingsPage?): SettingsReturnFocus {
    val opener = rememberSaveable { mutableStateOf<String?>(null) }
    val isTop by store.observe { it.path.lastOrNull() == page }
    val returning = opener.value.takeIf { isTop }
    LaunchedEffect(returning) {
        if (returning == null) return@LaunchedEffect
        delay(SETTINGS_RETURN_FOCUS_HOLD_MS)
        opener.value = null
    }
    val focus = rememberAccessibilityFocusRequest(returning)
    return remember(opener, returning, focus) { SettingsReturnFocus(opener, returning, focus) }
}

/** How long a returning row keeps its focus request: well past the two frames it waits before moving TalkBack. */
private const val SETTINGS_RETURN_FOCUS_HOLD_MS = 1_000L

/** Shared body for pages whose list sits under [SettingsPageScaffold]. */
internal fun LazyListScope.footerOnly(key: Any, content: @Composable ColumnScope.() -> Unit) {
    item(key = key) {
        androidx.compose.foundation.layout.Column(Modifier.padding(horizontal = 32.dp, vertical = 8.dp), content = content)
    }
}
