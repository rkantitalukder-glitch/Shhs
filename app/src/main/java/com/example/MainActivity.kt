package com.example

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import com.example.ui.theme.AppIcons
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.automation.WebViewLifecycleManager
import com.example.ui.screens.ExtensionsScreen
import com.example.ui.screens.RunnerScreen
import com.example.ui.screens.VaultScreen
import com.example.ui.theme.AutoTaskTheme
import com.example.viewmodel.MainViewModel

private enum class AppTab(
    val labelRes: Int,
    val icon: ImageVector,
    val testTag: String
) {
    RUNNER(R.string.tab_runner, AppIcons.PlayCircle, "nav_tab_runner"),
    EXTENSIONS(R.string.tab_extensions, AppIcons.Extension, "nav_tab_extensions"),
    VAULT(R.string.tab_vault, AppIcons.Inventory2, "nav_tab_vault")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebViewLifecycleManager.initGlobalDefaults()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        setContent {
            AutoTaskTheme(darkTheme = true) {
                AutoTaskShell()
            }
        }
    }
}

@Composable
private fun AutoTaskShell() {
    val context = LocalContext.current
    val viewModel: MainViewModel = viewModel(
        factory = remember {
            MainViewModel.provideFactory(context)
        }
    )

    val telegramConfig by viewModel.telegramConfig.collectAsStateWithLifecycle()
    val hasJoinedTelegram by viewModel.hasJoinedTelegramChannel.collectAsStateWithLifecycle()
    val activeTabIndex by viewModel.activeTabIndex.collectAsStateWithLifecycle()
    val tabStates by viewModel.tabStates.collectAsStateWithLifecycle()
    val tabWebViewEpochs by viewModel.tabWebViewEpochs.collectAsStateWithLifecycle()
    val savedPassword by viewModel.savedPassword.collectAsStateWithLifecycle()
    val selectedCountry by viewModel.selectedCountry.collectAsStateWithLifecycle()
    val savedAccounts by viewModel.savedAccounts.collectAsStateWithLifecycle()
    val extensions by viewModel.extensions.collectAsStateWithLifecycle()
    val extensionNotice by viewModel.extensionNotice.collectAsStateWithLifecycle()
    val isImportingExtension by viewModel.isImportingExtension.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableStateOf(AppTab.RUNNER) }
    val runningTabCount = remember(tabStates) { tabStates.count { it.isRunning } }
    val activeExtensionCount = remember(extensions) { extensions.count { it.enabled } }
    val visibleTabs = AppTab.entries

    BackHandler(enabled = selectedTab != AppTab.RUNNER) {
        selectedTab = AppTab.RUNNER
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 720.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
            bottomBar = {
                if (!useRail) {
                    Column {
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        )
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 0.dp
                        ) {
                            visibleTabs.forEach { tab ->
                                val selected = selectedTab == tab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { selectedTab = tab },
                                    icon = {
                                        if (tab == AppTab.RUNNER && runningTabCount > 0) {
                                            BadgedBox(
                                                badge = {
                                                    Badge(
                                                        containerColor = MaterialTheme.colorScheme.primary,
                                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                                    ) {
                                                        Text("$runningTabCount")
                                                    }
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = tab.icon,
                                                    contentDescription = stringResource(tab.labelRes)
                                                )
                                            }
                                        } else if (tab == AppTab.EXTENSIONS && activeExtensionCount > 0) {
                                            BadgedBox(
                                                badge = {
                                                    Badge(
                                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                        contentColor = MaterialTheme.colorScheme.secondary
                                                    ) {
                                                        Text("$activeExtensionCount")
                                                    }
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = tab.icon,
                                                    contentDescription = stringResource(tab.labelRes)
                                                )
                                            }
                                        } else if (tab == AppTab.VAULT && savedAccounts.isNotEmpty()) {
                                            BadgedBox(
                                                badge = {
                                                    Badge(
                                                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                                        contentColor = MaterialTheme.colorScheme.tertiary
                                                    ) {
                                                        Text("${savedAccounts.size}")
                                                    }
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = tab.icon,
                                                    contentDescription = stringResource(tab.labelRes)
                                                )
                                            }
                                        } else {
                                            Icon(
                                                imageVector = tab.icon,
                                                contentDescription = stringResource(tab.labelRes)
                                            )
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(tab.labelRes),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.testTag(tab.testTag)
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        visibleTabs.forEach { tab ->
                            NavigationRailItem(
                                selected = selectedTab == tab,
                                onClick = { selectedTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = tab.icon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                // Keep RunnerScreen permanently mounted so WebViews never get destroyed when inspecting Vault
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    RunnerScreen(
                        tabStates = tabStates,
                        activeTabIndex = activeTabIndex,
                        tabWebViewEpochs = tabWebViewEpochs,
                        savedPassword = savedPassword,
                        selectedCountry = selectedCountry,
                        telegramConfig = telegramConfig,
                        hasJoinedTelegram = hasJoinedTelegram,
                        activeExtensionCount = activeExtensionCount,
                        isRunnerVisible = selectedTab == AppTab.RUNNER,
                        onOpenExtensions = { selectedTab = AppTab.EXTENSIONS },
                        onGridModeChanged = viewModel::setGridCompactMode,
                        onTelegramOpened = viewModel::markTelegramChannelJoined,
                        onSelectTab = viewModel::selectTab,
                        onAttachWebView = viewModel::attachWebView,
                        onDetachWebView = viewModel::detachWebView,
                        onPasswordChange = viewModel::updatePassword,
                        onCountryChange = viewModel::updateCountry,
                        onStartTab = viewModel::startTab,
                        onStopTab = viewModel::stopTab,
                        onStartAll = viewModel::startAllTabs,
                        onStopAll = viewModel::stopAllTabs,
                        onWipeTab = viewModel::wipeTabSession,
                        onClearTabLogs = viewModel::clearTabLogs
                    )

                    if (selectedTab == AppTab.EXTENSIONS) {
                        Surface(
                            color = MaterialTheme.colorScheme.background,
                            modifier = Modifier
                                .fillMaxSize()
                                .zIndex(1f)
                        ) {
                            ExtensionsScreen(
                                extensions = extensions,
                                extensionManager = viewModel.extensionManager,
                                isImporting = isImportingExtension,
                                notice = extensionNotice,
                                onImportUri = viewModel::importExtension,
                                onInstallBundledHalper = viewModel::installBundledHalper,
                                onToggleExtension = viewModel::toggleExtension,
                                onRemoveExtension = viewModel::removeExtension,
                                onDismissNotice = viewModel::clearExtensionNotice
                            )
                        }
                    }

                    if (selectedTab == AppTab.VAULT) {
                        Surface(
                            color = MaterialTheme.colorScheme.background,
                            modifier = Modifier
                                .fillMaxSize()
                                .zIndex(1f)
                        ) {
                            VaultScreen(
                                accounts = savedAccounts,
                                onClearAll = viewModel::clearSavedAccounts
                            )
                        }
                    }
                }
            }
        }
    }
}
