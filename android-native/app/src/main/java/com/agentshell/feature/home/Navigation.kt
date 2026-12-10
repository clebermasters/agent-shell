package com.agentshell.feature.home

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.agentshell.feature.cron.CronViewModel
import com.agentshell.feature.deployment.DeploymentViewModel
import com.agentshell.feature.alerts.AlertsScreen
import com.agentshell.feature.cron.CronJobEditorScreen
import com.agentshell.feature.cron.CronScreen
import com.agentshell.feature.debug.DebugScreen
import com.agentshell.feature.dotfiles.DotfileEditorScreen
import com.agentshell.feature.dotfiles.DotfileTemplatesScreen
import com.agentshell.feature.dotfiles.DotfilesScreen
import com.agentshell.feature.file_browser.FileBrowserScreen
import com.agentshell.feature.git.GitScreen
import com.agentshell.feature.splitscreen.SplitScreenScreen
import com.agentshell.feature.hosts.HostSelectionScreen
import com.agentshell.feature.sessions.SessionsScreen
import com.agentshell.feature.settings.SettingsScreen
import com.agentshell.feature.system.SystemScreen
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.rememberUpdatedState
import com.agentshell.data.model.BrowserCompanion
import com.agentshell.feature.browser.BrowserScreen
import com.agentshell.feature.chat.DeploymentWorkspace
import com.agentshell.feature.terminal.TerminalViewModel
import com.agentshell.feature.terminal.TerminalScreen
import com.agentshell.data.model.ChatTarget
import com.agentshell.feature.share.ShareScreen
import com.agentshell.feature.share.ShareViewModel
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

object Routes {
    const val HOME = "home"
    const val BROWSER = "browser"
    const val TERMINAL = "terminal/{sessionName}?isSwipeNav={isSwipeNav}&windowIndex={windowIndex}"
    const val CHAT = "chat/{sessionName}/{windowIndex}?isAcp={isAcp}&isSwipeNav={isSwipeNav}&cwd={cwd}&shareId={shareId}"
    const val SHARE = "share"
    const val SETTINGS = "settings"
    const val DEBUG = "debug"
    const val ALERTS = "alerts?notificationId={notificationId}"
    const val FILE_BROWSER = "file_browser?path={path}&openPath={openPath}"
    const val HOST_SELECTION = "host_selection"
    const val CRON_EDITOR = "cron_editor?jobId={jobId}"
    const val DOTFILE_EDITOR = "dotfile_editor"
    const val DOTFILE_TEMPLATES = "dotfile_templates"
    const val SPLIT_SCREEN = "split_screen?layoutId={layoutId}"
    const val GIT = "git/{sessionName}?path={path}&isAcp={isAcp}"
    const val LOGIN = "login"

    fun git(sessionName: String, path: String = "", isAcp: Boolean = false): String {
        val encodedPath = Uri.encode(path, "")
        val encodedSession = encodeRouteParam(sessionName)
        return "git/$encodedSession?path=$encodedPath&isAcp=$isAcp"
    }
    fun splitScreen(layoutId: String? = null) = if (layoutId != null) "split_screen?layoutId=$layoutId" else "split_screen"
    fun terminal(sessionName: String, isSwipeNav: Boolean = false, windowIndex: Int? = null) =
        "terminal/${encodeRouteParam(sessionName)}?isSwipeNav=$isSwipeNav" +
            (windowIndex?.let { "&windowIndex=$it" } ?: "")
    fun chat(
        sessionName: String,
        windowIndex: Int,
        isAcp: Boolean = false,
        isSwipeNav: Boolean = false,
        cwd: String = "",
        shareId: String = "",
    ): String {
        val encodedSession = encodeRouteParam(sessionName)
        val encodedCwd = Uri.encode(cwd, "")
        return "chat/$encodedSession/$windowIndex?isAcp=$isAcp&isSwipeNav=$isSwipeNav&cwd=$encodedCwd&shareId=${Uri.encode(shareId)}"
    }
    fun fileBrowser(path: String = "/", openPath: String? = null): String {
        val encodedPath = Uri.encode(path, "")
        val encodedOpenPath = openPath?.let { Uri.encode(it, "") }
        return if (encodedOpenPath == null) {
            "file_browser?path=$encodedPath"
        } else {
            "file_browser?path=$encodedPath&openPath=$encodedOpenPath"
        }
    }
    fun cronEditor(jobId: String? = null) = if (jobId != null) "cron_editor?jobId=$jobId" else "cron_editor"
    fun dotfileEditor() = DOTFILE_EDITOR
    fun alerts(notificationId: String? = null): String {
        val encodedId = notificationId?.takeIf { it.isNotBlank() }?.let { Uri.encode(it, "") }
        return if (encodedId == null) "alerts" else "alerts?notificationId=$encodedId"
    }

    private fun encodeRouteParam(value: String): String = Uri.encode(value, "")
}

@Composable
fun AgentShellNavHost(
    pendingNotificationId: String? = null,
    onNotificationIntentConsumed: (String) -> Unit = {},
    pendingChatTarget: ChatTarget? = null,
    onChatIntentConsumed: (ChatTarget) -> Unit = {},
    viewModel: NavigationViewModel = hiltViewModel(),
    shareViewModel: ShareViewModel = hiltViewModel(),
    deployment: DeploymentViewModel = hiltViewModel(),
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val shareState by shareViewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var openingSharedChat by remember { mutableStateOf(false) }
    var hasOpenedChatNotification by rememberSaveable { mutableStateOf(pendingChatTarget != null || shareState.id != null) }
    var hasSwitchedServer by rememberSaveable { mutableStateOf(false) }
    val keepScreenOnEnabled by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val deploymentState by deployment.state.collectAsStateWithLifecycle()
    LaunchedEffect(deployment) {
        deployment.saveErrors.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    val keepScreenOn = keepScreenOnEnabled && when (backStackEntry?.destination?.route) {
        Routes.TERMINAL, Routes.CHAT, Routes.SPLIT_SCREEN -> true
        Routes.BROWSER -> deploymentState?.layout?.enabled == true
        else -> false
    }
    val view = LocalView.current

    // One owner for the whole navigation host avoids competing flags during screen transitions.
    // Android only keeps the display awake while this view's window is visible.
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(shareState.id) {
        if (shareState.id != null) {
            hasOpenedChatNotification = true
            navController.navigate(Routes.SHARE) { launchSingleTop = true }
        }
    }

    LaunchedEffect(pendingChatTarget) {
        val target = pendingChatTarget ?: return@LaunchedEffect
        hasOpenedChatNotification = true
        if (viewModel.prepareChatNotification(target)) {
            navController.navigate(Routes.chat(target.sessionName, target.windowIndex, isAcp = target.isAcp, cwd = target.cwd)) {
                popUpTo(Routes.HOME)
                launchSingleTop = true
            }
        } else {
            Toast.makeText(context, "This chat's server is no longer configured", Toast.LENGTH_LONG).show()
        }
        onChatIntentConsumed(target)
    }

    LaunchedEffect(pendingNotificationId) {
        val notificationId = pendingNotificationId ?: return@LaunchedEffect
        navController.navigate(Routes.alerts(notificationId)) {
            launchSingleTop = true
        }
        onNotificationIntentConsumed(notificationId)
    }

    NavHost(
        navController = navController,
        startDestination = Routes.HOME,
    ) {
        composable(Routes.BROWSER) {
            DeploymentDestination(navController, viewModel, deployment)
        }
        composable(Routes.SHARE) {
            ShareScreen(
                viewModel = shareViewModel,
                onCancel = { shareViewModel.consume(discard = true); navController.popBackStack() },
                onChoose = { target, draft ->
                    if (!openingSharedChat) {
                        openingSharedChat = true
                        scope.launch {
                            try {
                                if (viewModel.prepareChatNotification(target)) {
                                    if (shareViewModel.uiState.value.id != draft.id) return@launch
                                    navController.navigate(Routes.chat(target.sessionName, target.windowIndex, isAcp = target.isAcp, cwd = target.cwd, shareId = draft.id)) {
                                        popUpTo(Routes.HOME)
                                    }
                                    shareViewModel.consume()
                                } else {
                                    Toast.makeText(context, "This chat's server is no longer configured", Toast.LENGTH_LONG).show()
                                }
                            } finally {
                                openingSharedChat = false
                            }
                        }
                    }
                },
            )
        }
        // ── Home shell (tabs: Sessions, Cron, Dotfiles, System) ──────────────
        composable(Routes.HOME) {
            HomeScreen(
                onNavigateToBrowser = { navController.navigate(Routes.BROWSER) { launchSingleTop = true } },
                allowAutoAttach = !hasOpenedChatNotification && !hasSwitchedServer,
                onServerSwitched = {
                    hasSwitchedServer = true
                    // Drop server-bound ViewModels, dialogs and navigation state before loading the new host.
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.HOME) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onNavigateToTerminal = { name -> navController.navigate(Routes.terminal(name)) },
                onNavigateToChat = { name, idx -> navController.navigate(Routes.chat(name, idx)) },
                onNavigateToAcpChat = { id, cwd -> navController.navigate(Routes.chat(id, 0, isAcp = true, cwd = cwd)) },
                onNavigateToSettings = { navController.navigate(Routes.SETTINGS) },
                onNavigateToAlerts = { navController.navigate(Routes.alerts()) },
                onNavigateToHosts = { navController.navigate(Routes.HOST_SELECTION) },
                onNavigateToSplitScreen = { layoutId -> navController.navigate(Routes.splitScreen(layoutId)) },
                sessionsContent = { _ ->
                    SessionsScreen(
                        onNavigateToTerminal = { name -> navController.navigate(Routes.terminal(name)) },
                        onNavigateToChat = { name, idx -> navController.navigate(Routes.chat(name, idx)) },
                        onNavigateToAcpChat = { id, cwd -> navController.navigate(Routes.chat(id, 0, isAcp = true, cwd = cwd)) },
                        onNavigateToHosts = { navController.navigate(Routes.HOST_SELECTION) },
                        onNavigateToGit = { name, path, isAcp -> navController.navigate(Routes.git(name, path, isAcp)) },
                    )
                },
                cronContent = { _ ->
                    CronScreen(
                        onNavigateToEditor = { job ->
                            navController.navigate(Routes.cronEditor(job?.id))
                        },
                    )
                },
                dotfilesContent = { _ ->
                    DotfilesScreen(
                        onNavigateToEditor = { _ ->
                            // selectFile() already called in DotfilesScreen — just navigate
                            navController.navigate(Routes.dotfileEditor())
                        },
                        onNavigateToTemplates = {
                            navController.navigate(Routes.DOTFILE_TEMPLATES)
                        },
                        onNavigateToBrowse = {
                            navController.navigate(Routes.fileBrowser("/"))
                        },
                    )
                },
                systemContent = { isVisible ->
                    SystemScreen(isVisible = isVisible)
                },
            )
        }

        // ── Terminal ──────────────────────────────────────────────────────────
        composable(
            route = Routes.TERMINAL,
            arguments = listOf(
                navArgument("sessionName") { type = NavType.StringType },
                navArgument("isSwipeNav") { type = NavType.BoolType; defaultValue = false },
                navArgument("windowIndex") { type = NavType.IntType; defaultValue = -1 },
            ),
        ) { backStackEntry ->
            val sessionName = Uri.decode(backStackEntry.arguments?.getString("sessionName") ?: "")
            val isSwipeNav = backStackEntry.arguments?.getBoolean("isSwipeNav") ?: false
            val windowIndex = backStackEntry.arguments?.getInt("windowIndex")?.takeIf { it >= 0 }
            val terminalModel: TerminalViewModel = hiltViewModel()
            val terminalState by terminalModel.uiState.collectAsStateWithLifecycle()
            val latestHost by rememberUpdatedState(deploymentState?.hostId)
            val terminalScope = rememberCoroutineScope()
            val terminalPane = remember(backStackEntry) {
                movableContentOf<Boolean> { embedded ->
                    TerminalScreen(
                        sessionName = sessionName,
                        viewModel = terminalModel,
                        embedded = embedded,
                        onSplitBrowser = { name, index ->
                            latestHost?.let { deployment.openChat(ChatTarget.create(it, name, index), BrowserCompanion.TERMINAL) }
                        },
                        onSplitChat = { name, index ->
                            latestHost?.let { host ->
                                terminalScope.launch {
                                    try {
                                        if (viewModel.openChatTerminalSplit(ChatTarget.create(host, name, index))) {
                                            navController.navigate(Routes.chat(name, index)) { popUpTo(Routes.HOME) }
                                        }
                                    } catch (_: java.io.IOException) {
                                        Toast.makeText(context, "Could not open the split layout. Try again.", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        },
                        windowIndex = windowIndex,
                        isSwipeNavigation = isSwipeNav,
                        onNavigateBack = { navController.popBackStack() },
                        onSwitchToChat = { name, idx ->
                            navController.navigate(Routes.chat(name, idx)) { popUpTo(Routes.HOME) }
                        },
                        onNavigateToFileBrowser = { path ->
                            navController.navigate(Routes.fileBrowser(path))
                        },
                        onSwipeToSession = { name ->
                            navController.navigate(Routes.terminal(name, isSwipeNav = true)) {
                                popUpTo(Routes.HOME)
                            }
                        },
                    )
                }
            }
            val pair = deploymentState
            val saved = pair?.chat
            val paired = pair?.layout?.enabled == true && pair.companion == BrowserCompanion.TERMINAL &&
                saved?.sessionName == terminalState.sessionName && saved?.windowIndex == terminalState.windowIndex
            if (paired && pair != null) {
                DeploymentWorkspace(
                    preferences = pair.layout,
                    onOrientation = deployment::setOrientation,
                    onResize = deployment::resize,
                    onSwap = deployment::swapPanes,
                    onReset = deployment::resetSizes,
                    onBack = { navController.popBackStack() },
                    onExit = deployment::closeSplit,
                    primaryPaneName = "Terminal",
                    primaryPane = { terminalPane(true) },
                    browser = { BrowserScreen(onBack = { navController.popBackStack() }, embedded = true) },
                )
            } else terminalPane(false)
        }

        // ── Chat ──────────────────────────────────────────────────────────────
        composable(
            route = Routes.CHAT,
            arguments = listOf(
                navArgument("sessionName") { type = NavType.StringType },
                navArgument("windowIndex") { type = NavType.IntType; defaultValue = 0 },
                navArgument("isAcp") { type = NavType.BoolType; defaultValue = false },
                navArgument("isSwipeNav") { type = NavType.BoolType; defaultValue = false },
                navArgument("cwd") { type = NavType.StringType; defaultValue = "" },
                navArgument("shareId") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStackEntry ->
            val sessionName = Uri.decode(backStackEntry.arguments?.getString("sessionName") ?: "")
            val windowIndex = backStackEntry.arguments?.getInt("windowIndex") ?: 0
            val isAcp = backStackEntry.arguments?.getBoolean("isAcp") ?: false
            val isSwipeNav = backStackEntry.arguments?.getBoolean("isSwipeNav") ?: false
            val cwd = Uri.decode(backStackEntry.arguments?.getString("cwd") ?: "")
            DeploymentDestination(
                navController, viewModel, deployment,
                chat = DeploymentChatRoute(sessionName, windowIndex, isAcp, cwd, isSwipeNav),
            )
        }

        // ── Cron Job Editor ──────────────────────────────────────────────────
        composable(
            route = Routes.CRON_EDITOR,
            arguments = listOf(
                navArgument("jobId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val jobId = backStackEntry.arguments?.getString("jobId")
            val homeEntry = remember(navController) { navController.getBackStackEntry(Routes.HOME) }
            val cronViewModel: CronViewModel = hiltViewModel(homeEntry)
            val cronState by cronViewModel.state.collectAsState()
            val existingJob = jobId?.let { id -> cronState.jobs.firstOrNull { it.id == id } }
            CronJobEditorScreen(
                existingJob = existingJob,
                onNavigateUp = { navController.popBackStack() },
            )
        }

        // ── Dotfile Editor ───────────────────────────────────────────────────
        composable(Routes.DOTFILE_EDITOR) {
            DotfileEditorScreen(
                onNavigateUp = { navController.popBackStack() },
            )
        }

        // ── Dotfile Templates ────────────────────────────────────────────────
        composable(Routes.DOTFILE_TEMPLATES) {
            DotfileTemplatesScreen(
                onNavigateUp = { navController.popBackStack() },
            )
        }

        // ── Settings ──────────────────────────────────────────────────────────
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onNavigateToHostSelection = { navController.navigate(Routes.HOST_SELECTION) },
            )
        }

        // ── Debug ─────────────────────────────────────────────────────────────
        composable(Routes.DEBUG) {
            DebugScreen(
                onNavigateUp = { navController.popBackStack() },
            )
        }

        // ── Alerts ────────────────────────────────────────────────────────────
        composable(
            route = Routes.ALERTS,
            arguments = listOf(
                navArgument("notificationId") {
                    type = NavType.StringType
                    defaultValue = ""
                },
            ),
        ) { backStackEntry ->
            val notificationId = Uri.decode(backStackEntry.arguments?.getString("notificationId") ?: "")
                .takeIf { it.isNotBlank() }
            AlertsScreen(
                initialNotificationId = notificationId,
            )
        }

        // ── File Browser ──────────────────────────────────────────────────────
        composable(
            route = Routes.FILE_BROWSER,
            arguments = listOf(
                navArgument("path") {
                    type = NavType.StringType
                    defaultValue = "/"
                    nullable = true
                },
                navArgument("openPath") {
                    type = NavType.StringType
                    defaultValue = ""
                    nullable = true
                },
            ),
        ) { backStackEntry ->
            val path = Uri.decode(backStackEntry.arguments?.getString("path") ?: "/")
            val openPath = Uri.decode(backStackEntry.arguments?.getString("openPath") ?: "")
                .takeIf { it.isNotBlank() }
            FileBrowserScreen(
                initialPath = path,
                openPath = openPath,
                onOpenFile = { entry ->
                    // TODO: open file viewer/preview
                },
                onNavigateUp = { navController.popBackStack() },
            )
        }

        // ── Host Selection ────────────────────────────────────────────────────
        composable(Routes.HOST_SELECTION) {
            HostSelectionScreen(
                onNavigateBack = { navController.popBackStack() },
            )
        }

        // ── Split Screen ─────────────────────────────────────────────────────
        composable(
            route = Routes.SPLIT_SCREEN,
            arguments = listOf(
                navArgument("layoutId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val layoutId = backStackEntry.arguments?.getString("layoutId")
            SplitScreenScreen(
                layoutId = layoutId,
                onNavigateBack = { navController.popBackStack() },
            )
        }

        // ── Git Repository Manager ───────────────────────────────────────────
        composable(
            route = Routes.GIT,
            arguments = listOf(
                navArgument("sessionName") { type = NavType.StringType },
                navArgument("path") { type = NavType.StringType; defaultValue = "/" },
                navArgument("isAcp") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { backStackEntry ->
            val sessionName = Uri.decode(backStackEntry.arguments?.getString("sessionName") ?: "")
            val rawPath = backStackEntry.arguments?.getString("path") ?: ""
            val path = rawPath.takeIf { it.isNotEmpty() && it != "/" }
            val isAcp = backStackEntry.arguments?.getBoolean("isAcp") ?: false
            GitScreen(
                sessionName = sessionName,
                initialPath = path,
                isAcp = isAcp,
                onNavigateBack = { navController.popBackStack() },
            )
        }

        // ── Login ─────────────────────────────────────────────────────────────
        composable(Routes.LOGIN) {
            PlaceholderScreen("Login")
        }
    }
}

@Composable
private fun PlaceholderScreen(label: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(label) }
}
