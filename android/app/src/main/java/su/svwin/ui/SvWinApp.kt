package su.svwin.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import su.svwin.R
import su.svwin.data.ImportInbox
import su.svwin.ui.about.AboutScreen
import su.svwin.ui.apps.AppPickerScreen
import su.svwin.ui.apps.AppPickerViewModel
import su.svwin.ui.components.LocalSnackbarHostState
import su.svwin.ui.connect.ConnectScreen
import su.svwin.ui.navigation.Destination
import su.svwin.ui.navigation.navigationDirection
import su.svwin.ui.servers.ServersScreen
import su.svwin.ui.settings.SettingsScreen
import su.svwin.ui.settings.SettingsViewModel
import su.svwin.ui.stats.TrafficStatsScreen
import su.svwin.ui.theme.LocalSvBrand
import su.svwin.vpn.VpnState
import su.svwin.vpn.VpnStatus

@Composable
fun SvWinApp(settingsViewModel: SettingsViewModel) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val isTopLevel = Destination.entries.any { it.route == currentRoute }
    val snackbarHostState = remember { SnackbarHostState() }

    // A deep link brings the user to the server list, where the pending
    // import is consumed and shown as a prefilled confirmation dialog.
    val pendingImport by ImportInbox.pending.collectAsStateWithLifecycle()
    LaunchedEffect(pendingImport) {
        if (pendingImport != null) navController.navigateToTab(Destination.SERVERS)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            // Nested screens (About) own the whole window and show a back arrow.
            if (isTopLevel || currentRoute == null) {
                // Collected here, not at the top: a VPN status change only
                // recomposes the navigation bar, never the whole app shell.
                val vpnStatus by VpnState.status.collectAsStateWithLifecycle()
                val brand = LocalSvBrand.current
                val scheme = MaterialTheme.colorScheme
                Surface(
                    color = brand.glassFill,
                    border = BorderStroke(1.dp, brand.glassBorder),
                ) {
                    NavigationBar(
                        containerColor = Color.Transparent,
                        tonalElevation = 0.dp,
                    ) {
                        Destination.entries.forEach { destination ->
                            val connected = destination == Destination.CONNECT &&
                                vpnStatus == VpnStatus.CONNECTED
                            val connectedLabel = stringResource(R.string.status_connected)
                            NavigationBarItem(
                                selected = currentRoute == destination.route,
                                onClick = { navController.navigateToTab(destination) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = brand.auroraCyan,
                                    selectedTextColor = scheme.onSurface,
                                    indicatorColor = brand.auroraCyan.copy(alpha = 0.16f),
                                    unselectedIconColor = scheme.onSurfaceVariant,
                                    unselectedTextColor = scheme.onSurfaceVariant,
                                ),
                                icon = {
                                    Box(
                                        modifier = Modifier.semantics {
                                            // The badge dot is visual only: name
                                            // the state for TalkBack.
                                            if (connected) stateDescription = connectedLabel
                                        },
                                    ) {
                                        Icon(
                                            imageVector = destination.icon(),
                                            contentDescription = null,
                                        )
                                        if (connected) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .offset(x = 4.dp, y = (-2).dp)
                                                    .size(8.dp)
                                                    .background(
                                                        brand.auroraLime,
                                                        CircleShape,
                                                    ),
                                            )
                                        }
                                    }
                                },
                                label = {
                                    // One line at any font scale: wrapped labels
                                    // overflowed the tab at 200 % (UX audit U5).
                                    Text(
                                        text = stringResource(destination.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        CompositionLocalProvider(LocalSnackbarHostState provides snackbarHostState) {
            NavHost(
                navController = navController,
                startDestination = Destination.start.route,
                modifier = Modifier.padding(padding),
                enterTransition = { forwardEnter() },
                exitTransition = { forwardExit() },
                popEnterTransition = { backwardEnter() },
                popExitTransition = { backwardExit() },
            ) {
                composable(Destination.CONNECT.route) {
                    ConnectScreen(
                        onOpenServers = { navController.navigateToTab(Destination.SERVERS) },
                    )
                }
                composable(Destination.TRAFFIC.route) {
                    TrafficStatsScreen()
                }
                composable(Destination.SERVERS.route) {
                    ServersScreen(
                        onOpenConnect = { navController.navigateToTab(Destination.CONNECT) },
                    )
                }
                composable(Destination.SETTINGS.route) {
                    SettingsScreen(
                        viewModel = settingsViewModel,
                        onOpenAbout = { navController.navigate(Destination.ABOUT_ROUTE) },
                        onOpenApps = { navController.navigate(Destination.APPS_ROUTE) },
                    )
                }
                composable(Destination.ABOUT_ROUTE) {
                    AboutScreen(onBack = { navController.popBackStack() })
                }
                composable(Destination.APPS_ROUTE) {
                    val appsViewModel: AppPickerViewModel = viewModel()
                    AppPickerScreen(
                        viewModel = appsViewModel,
                        onBack = { navController.popBackStack() },
                    )
                }
            }
        }
    }
}

private fun Destination.icon(): ImageVector = when (this) {
    Destination.CONNECT -> Icons.Filled.Lock
    Destination.TRAFFIC -> TrafficIcon
    Destination.SERVERS -> Icons.AutoMirrored.Filled.List
    Destination.SETTINGS -> Icons.Filled.Settings
}

/**
 * Bar-chart glyph for the Traffic tab. `material-icons-core` ships no chart
 * icon and the extended set is not a dependency, so the three bars are drawn
 * as a tiny vector instead of pulling in a whole icon pack.
 */
private val TrafficIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Traffic",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(4f, 20f)
            lineTo(8f, 20f)
            lineTo(8f, 12f)
            lineTo(4f, 12f)
            close()
            moveTo(10f, 20f)
            lineTo(14f, 20f)
            lineTo(14f, 6f)
            lineTo(10f, 6f)
            close()
            moveTo(16f, 20f)
            lineTo(20f, 20f)
            lineTo(20f, 9f)
            lineTo(16f, 9f)
            close()
        }
    }.build()
}

private fun NavHostController.navigateToTab(destination: Destination) {
    navigate(destination.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

private val tabSpring = spring<IntOffset>(
    dampingRatio = 0.9f,
    stiffness = Spring.StiffnessMediumLow,
)

// Shared axis X: the outgoing screen leaves in the opposite direction of the
// incoming one, both faded. The offset is a fraction of the width, not a full
// page slide, so the motion reads as a hierarchy change instead of a pager.
private val tabFade = tween<Float>(durationMillis = 220, easing = FastOutSlowInEasing)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.direction(): Int =
    navigationDirection(initialState.destination.route, targetState.destination.route)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.forwardEnter(): EnterTransition {
    val direction = direction()
    return slideInHorizontally(
        animationSpec = tabSpring,
        initialOffsetX = { direction * it / 8 },
    ) + fadeIn(animationSpec = tabFade)
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.forwardExit(): ExitTransition {
    val direction = direction()
    return slideOutHorizontally(
        animationSpec = tabSpring,
        targetOffsetX = { -direction * it / 8 },
    ) + fadeOut(animationSpec = tabFade)
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.backwardEnter(): EnterTransition =
    slideInHorizontally(animationSpec = tabSpring, initialOffsetX = { -it / 8 }) +
        fadeIn(animationSpec = tabFade)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.backwardExit(): ExitTransition =
    slideOutHorizontally(animationSpec = tabSpring, targetOffsetX = { it / 8 }) +
        fadeOut(animationSpec = tabFade)
