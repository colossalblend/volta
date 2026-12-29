package com.ars3nb.volta.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.ars3nb.volta.desktop.ui.theme.ProvideLiteMotion
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.desktop.i18n.R
import com.ars3nb.volta.desktop.i18n.Res
import com.ars3nb.volta.desktop.ui.screens.RoutingScreen
import androidx.compose.runtime.collectAsState
import androidx.compose.material.icons.outlined.AltRoute
import androidx.compose.material.icons.rounded.AltRoute
import com.ars3nb.volta.desktop.VoltaController
import com.ars3nb.volta.desktop.VoltaUiState
import com.ars3nb.volta.desktop.i18n.Lang
import com.ars3nb.volta.desktop.i18n.Strings
import com.ars3nb.volta.desktop.i18n.stringResource
import com.ars3nb.volta.desktop.ui.components.LocalContentMaxWidth
import com.ars3nb.volta.desktop.ui.components.focusOutline
import com.ars3nb.volta.desktop.ui.screens.HomeActions
import com.ars3nb.volta.desktop.ui.screens.HomeScreen
import com.ars3nb.volta.desktop.ui.screens.ImportScreen
import com.ars3nb.volta.desktop.ui.screens.ImportViewState
import com.ars3nb.volta.desktop.ui.screens.ServersScreen
import com.ars3nb.volta.desktop.ui.screens.ServersViewState
import com.ars3nb.volta.desktop.ui.screens.SettingsScreen
import com.ars3nb.volta.desktop.ui.screens.SubscriptionsScreen
import com.ars3nb.volta.desktop.ui.theme.Motion
import com.ars3nb.volta.desktop.ui.theme.VoltaTheme

enum class Page { HOME, SERVERS, SUBSCRIPTIONS, ROUTING, ADD, SETTINGS }

/** What the app needs from Windows itself, so the screens stay testable. */
interface DesktopBridge {
    fun readClipboard(): String?
    fun writeClipboard(text: String)
    fun pickFile(): String?
    fun openUrl(url: String)
    fun openFolder(dir: java.io.File)

    /** Windows' "Save as" dialog for a backup file; null when cancelled. */
    fun chooseSaveFile(suggestedName: String): java.io.File? = null

    /** Windows' "Open" dialog for a backup file; null when cancelled. */
    fun chooseOpenFile(): java.io.File? = null
}

/** Page and per-page state, kept while the window lives (and when it hides to the tray). */
class AppViewState {
    var page by mutableStateOf(Page.HOME)
    val servers = ServersViewState()
    val import = ImportViewState()
    var zoom by mutableStateOf(100)
        private set

    fun setScale(percent: Int) { zoom = percent.coerceIn(80, 150) }

    internal fun shortcut(key: Key, ctrl: Boolean, shift: Boolean = false, alt: Boolean = false): Boolean {
        if (!ctrl || alt) return false
        when {
            key == Key.Tab -> {
                val index = RAIL.indexOfFirst { it.page == page }
                page = RAIL[(index + if (shift) RAIL.lastIndex else 1) % RAIL.size].page
            }
            key == Key.Equals || key == Key.Plus || key == Key.NumPadAdd -> setScale(zoom + 10)
            shift -> return false
            key == Key.Minus || key == Key.NumPadSubtract -> setScale(zoom - 10)
            key == Key.Zero || key == Key.NumPad0 -> setScale(100)
            else -> page = RAIL.getOrNull(PAGE_KEYS.indexOf(key))?.page ?: return false
        }
        return true
    }
}

private val PAGE_KEYS = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six)

/**
 * The whole window: Volta's look in the theme the user picked, a navigation rail where
 * the Android app has its tab bar, and the page in a centred column.
 */
@Composable
fun VoltaDesktopApp(
    controller: VoltaController,
    state: VoltaUiState,
    view: AppViewState,
    bridge: DesktopBridge
) {
    val lang = Lang.resolve(state.settings.language)
    // A proxy connection says nothing about apps that ignore Windows' proxy settings.
    val strings = remember(lang) {
        object : Strings by lang.strings {
            override val stateConnected = Res.string(R.string.vpn_connected, tag = lang.tag)
        }
    }
    val density = LocalDensity.current
    val scaled = remember(density, view.zoom) { Density(density.density * view.zoom / 100f, density.fontScale) }
    val pages = rememberSaveableStateHolder()
    val tabs = remember { RAIL.associate { it.page to FocusRequester() } }
    val snackbar = remember { SnackbarHostState() }
    val update by controller.updater.state.collectAsState()
    val openFlux by OpenFluxRunner.status.collectAsState()
    // «Lite-оформление» first, so every animation below it already runs on its clock.
    ProvideLiteMotion(lite = state.settings.liteMode) {
    LaunchedEffect(controller) {
        controller.messages.collect { snackbar.showSnackbar(it) }
    }

    VoltaTheme(design = state.settings.designTheme) {
        val scheme = MaterialTheme.colorScheme
        CompositionLocalProvider(
            LocalStrings provides strings,
            LocalLang provides lang,
            LocalDensity provides scaled,
            LocalLayoutDirection provides if (lang.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            LocalScrollbarStyle provides ScrollbarStyle(
                minimalHeight = 32.dp,
                thickness = 6.dp,
                shape = RoundedCornerShape(3.dp),
                hoverDurationMillis = 250,
                unhoverColor = scheme.onSurfaceVariant.copy(alpha = 0.18f),
                hoverColor = scheme.onSurfaceVariant.copy(alpha = 0.45f)
            )
        ) {
            // The page colour as a Surface, so text without a colour of its own takes the
            // page's ink (Scaffold does this on Android).
            Surface(color = scheme.background, contentColor = scheme.onBackground, modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown || e.isMetaPressed) return@onPreviewKeyEvent false
                view.shortcut(e.key, e.isCtrlPressed, e.isShiftPressed, e.isAltPressed)
            }) {
            LaunchedEffect(view.page) { tabs.getValue(view.page).requestFocus() }
            val wide = maxWidth >= 1120.dp
            val narrow = maxWidth < 860.dp
            Row(Modifier.fillMaxSize()) {
                NavRail(
                    current = view.page,
                    state = state,
                    strings = strings,
                    tabs = tabs,
                    wide = wide,
                    narrow = narrow,
                    onSelect = { view.page = it }
                )
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    AnimatedContent(
                        targetState = view.page,
                        transitionSpec = { (fadeIn(tween(220)) + scaleIn(tween(220), initialScale = 0.98f)) togetherWith fadeOut(tween(140)) },
                        label = "page"
                    ) { page ->
                        pages.SaveableStateProvider(page.name) {
                        when (page) {
                            Page.HOME -> HomeScreen(
                                state,
                                HomeActions(
                                    onToggle = controller::toggleConnect,
                                    onSelectMode = controller::setConnectMode,
                                    onOpenServers = { view.page = Page.SERVERS },
                                    onOpenImport = { view.page = Page.ADD },
                                    onRecheckNetwork = controller::recheckNetwork,
                                    onLteMissing = { controller.message(strings.lteMissing) },
                                    onInstallUpdate = controller::installUpdate,
                                    onOpenCaptcha = bridge::openUrl,
                                    onCaptchaDone = OpenFluxRunner::cancelCaptcha,
                                    onAutoSubscription = controller::setAutoSubscription
                                ),
                                update = update,
                                openFlux = openFlux,
                                gemini = controller.gemini
                            )
                            Page.SERVERS -> CompositionLocalProvider(LocalContentMaxWidth provides 1200.dp) {
                                ServersScreen(
                                    state, controller, view.servers,
                                    onOpenImport = { view.page = Page.ADD },
                                    copyToClipboard = bridge::writeClipboard
                                )
                            }
                            Page.SUBSCRIPTIONS -> SubscriptionsScreen(
                                state, controller,
                                onOpenImport = { view.page = Page.ADD },
                                copyToClipboard = bridge::writeClipboard,
                                openUrl = bridge::openUrl
                            )
                            Page.ROUTING -> RoutingScreen(state, controller)
                            Page.ADD -> ImportScreen(
                                state, controller, view.import,
                                readClipboard = bridge::readClipboard,
                                pickFile = bridge::pickFile,
                                onDone = { view.page = Page.HOME }
                            )
                            Page.SETTINGS -> SettingsScreen(
                                state, controller,
                                copyToClipboard = bridge::writeClipboard,
                                openUrl = bridge::openUrl,
                                openFolder = bridge::openFolder,
                                bridge = bridge,
                                update = update,
                                view = view
                            )
                        }
                        }
                    }
                    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
                }
            }
            }
            }
        }
    }
}
}

private class RailItem(val page: Page, val label: (Strings) -> String, val icon: ImageVector, val chosenIcon: ImageVector)

private val RAIL = listOf(
    RailItem(Page.HOME, { it.navHome }, Icons.Outlined.Home, Icons.Rounded.Home),
    RailItem(Page.SERVERS, { it.navServers }, Icons.Outlined.Storage, Icons.Rounded.Storage),
    RailItem(Page.SUBSCRIPTIONS, { it.navSubscriptions }, Icons.Outlined.CloudSync, Icons.Rounded.CloudSync),
    RailItem(Page.ROUTING, { Res.string(R.string.home_tab_routing) }, Icons.Outlined.AltRoute, Icons.Rounded.AltRoute),
    RailItem(Page.ADD, { it.navAdd }, Icons.Outlined.AddCircleOutline, Icons.Rounded.AddCircle),
    RailItem(Page.SETTINGS, { it.navSettings }, Icons.Outlined.Settings, Icons.Rounded.Settings)
)

/** A scrollable rail keeps every destination reachable on a short or magnified display. */
@Composable
private fun NavRail(
    current: Page,
    state: VoltaUiState,
    strings: Strings,
    tabs: Map<Page, FocusRequester>,
    wide: Boolean,
    narrow: Boolean,
    onSelect: (Page) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val palette = VoltaTheme.palette
    val width = when { wide -> 200.dp; narrow -> 80.dp; else -> 100.dp }
    Surface(color = scheme.surface, modifier = Modifier.width(width).fillMaxHeight()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(4.dp).selectableGroup(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                VoltaMark(Modifier.padding(vertical = if (narrow) 4.dp else 12.dp).size(if (narrow) 32.dp else 40.dp))
                RAIL.forEachIndexed { i, item ->
                    val chosen = item.page == current
                    val tint by animateColorAsState(if (chosen) scheme.primary else scheme.onSurfaceVariant, label = "railTint")
                    val pop by animateFloatAsState(if (chosen) 1f else 0f, Motion.press(), label = "railPop")
                    val shape = RoundedCornerShape(16.dp)
                    val tab = Modifier.fillMaxWidth().heightIn(min = if (wide) 48.dp else 60.dp)
                        .clip(shape).background(if (chosen) scheme.primary.copy(alpha = 0.14f) else Color.Transparent)
                        .focusRequester(tabs.getValue(item.page)).focusOutline(shape)
                        .onPreviewKeyEvent { e ->
                            if (e.type != KeyEventType.KeyDown || e.isCtrlPressed || e.isAltPressed || e.isMetaPressed || e.isShiftPressed)
                                return@onPreviewKeyEvent false
                            val next = when (e.key) {
                                Key.DirectionUp -> (i + RAIL.lastIndex) % RAIL.size
                                Key.DirectionDown -> (i + 1) % RAIL.size
                                Key.MoveHome -> 0
                                Key.MoveEnd -> RAIL.lastIndex
                                else -> return@onPreviewKeyEvent false
                            }
                            tabs.getValue(RAIL[next].page).requestFocus()
                            true
                        }
                        .selectable(selected = chosen, role = Role.Tab, onClick = { onSelect(item.page) })
                    val icon: @Composable () -> Unit = {
                        Icon(
                            if (chosen) item.chosenIcon else item.icon, null, tint = tint,
                            modifier = Modifier.size(24.dp).graphicsLayer {
                                val sc = 1f + 0.1f * pop * (1f - pop) * 4f
                                scaleX = sc
                                scaleY = sc
                            }
                        )
                    }
                    val ink = if (chosen) scheme.onSurface else scheme.onSurfaceVariant
                    if (wide) {
                        Row(tab.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            icon()
                            Text(item.label(strings), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = ink)
                            Text("Ctrl+${i + 1}", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                        }
                    } else {
                        Column(tab.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            icon()
                            Spacer(Modifier.height(4.dp))
                            Text(item.label(strings), style = MaterialTheme.typography.labelSmall, color = ink, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
            val (dot, label) = when (state.vpnState) {
                VpnConnectionState.CONNECTED -> when {
                    state.runtime.internet.blocksConnect -> palette.poor to stringResource(R.string.network_none_title)
                    state.runtime.switching != null || state.phase != com.ars3nb.volta.desktop.ConnectPhase.IDLE ->
                        palette.fair to stringResource(R.string.home_state_switching)
                    else -> scheme.primary to strings.stateConnected
                }
                VpnConnectionState.CONNECTING -> palette.fair to strings.stateConnecting
                VpnConnectionState.DISCONNECTING -> palette.fair to strings.stateDisconnecting
                VpnConnectionState.ERROR -> palette.poor to strings.stateError
                VpnConnectionState.DISCONNECTED -> scheme.onSurfaceVariant.copy(alpha = 0.5f) to strings.stateOff
            }
            val dotColor by animateColorAsState(dot, label = "railDot")
            Spacer(Modifier.height(8.dp))
            Box(Modifier.size(10.dp).clip(CircleShape).background(dotColor))
            Spacer(Modifier.height(6.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }
            )
            Spacer(Modifier.height(18.dp))
        }
    }
}

/** Volta's mark, the folded V of the app icon: cream arm under, copper arm over. */
@Composable
fun VoltaMark(modifier: Modifier = Modifier) {
    // The cream arm would vanish on the light theme: there it takes the ink colour.
    val under = if (VoltaTheme.palette.isDark) Color(0xFFF3EFE9) else Color(0xFF2A2D33)
    Canvas(modifier) {
        val k = size.minDimension / 54f
        fun p(x: Float, y: Float) = Offset((x - 27f) * k + size.width / 2, (y - 27f) * k + size.height / 2)
        val w = 9.5f * k
        drawLine(under, p(10f, 10f), p(27f, 45f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(
            Brush.linearGradient(listOf(Color(0xFFC96F32), Color(0xFFF2B183)), start = p(27f, 45f), end = p(44f, 10f)),
            p(27f, 45f),
            p(44f, 10f),
            strokeWidth = w,
            cap = StrokeCap.Round
        )
    }
}
