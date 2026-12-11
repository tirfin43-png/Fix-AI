package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.EditorScreen
import com.example.ui.MainViewModel
import com.example.ui.SettingsScreen
import com.example.ui.theme.FixAiTheme
import kotlinx.coroutines.launch

private enum class AppTab {
    EDITOR,
    SETTINGS
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var openSettingsTrigger by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
            openSettingsTrigger++
        }

        setContent {
            FixAiTheme {
                FixAiApp(
                    viewModel = viewModel,
                    openSettingsTrigger = openSettingsTrigger
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            openSettingsTrigger++
        }
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS = "extra_open_settings"
    }
}

@Composable
private fun FixAiApp(
    viewModel: MainViewModel,
    openSettingsTrigger: Int
) {
    val hasApiKey by viewModel.hasApiKey.collectAsStateWithLifecycle()
    val maskedApiKey by viewModel.maskedApiKey.collectAsStateWithLifecycle()
    val keyVerificationState by viewModel.keyVerificationState.collectAsStateWithLifecycle()
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val isLoadingModels by viewModel.isLoadingModels.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val playgroundUiState by viewModel.playgroundUiState.collectAsStateWithLifecycle()
    val undoOriginalText by viewModel.undoOriginalText.collectAsStateWithLifecycle()
    val pendingConfirmation by viewModel.pendingPlaygroundConfirmation.collectAsStateWithLifecycle()

    // Show Settings screen on launch whenever no Gemini API key is configured.
    var currentTab by rememberSaveable {
        mutableStateOf(
            if (!hasApiKey || openSettingsTrigger > 0) AppTab.SETTINGS else AppTab.EDITOR
        )
    }

    androidx.compose.runtime.LaunchedEffect(openSettingsTrigger) {
        if (openSettingsTrigger > 0) {
            currentTab = AppTab.SETTINGS
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    BackHandler(enabled = currentTab != AppTab.EDITOR && hasApiKey) {
        currentTab = AppTab.EDITOR
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = currentTab == AppTab.EDITOR,
                            onClick = { currentTab = AppTab.EDITOR },
                            icon = {
                                Icon(
                                    imageVector = if (currentTab == AppTab.EDITOR) {
                                        Icons.Rounded.AutoFixHigh
                                    } else {
                                        Icons.Outlined.AutoFixHigh
                                    },
                                    contentDescription = stringResource(R.string.nav_editor)
                                )
                            },
                            label = { Text(stringResource(R.string.nav_editor)) },
                            modifier = Modifier.testTag("nav_editor_tab")
                        )
                        NavigationBarItem(
                            selected = currentTab == AppTab.SETTINGS,
                            onClick = { currentTab = AppTab.SETTINGS },
                            icon = {
                                Icon(
                                    imageVector = if (currentTab == AppTab.SETTINGS) {
                                        Icons.Rounded.Tune
                                    } else {
                                        Icons.Outlined.Tune
                                    },
                                    contentDescription = stringResource(R.string.nav_settings)
                                )
                            },
                            label = { Text(stringResource(R.string.nav_settings)) },
                            modifier = Modifier.testTag("nav_settings_tab")
                        )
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
                    NavigationRail(modifier = Modifier.fillMaxHeight()) {
                        Spacer(Modifier.height(16.dp))
                        NavigationRailItem(
                            selected = currentTab == AppTab.EDITOR,
                            onClick = { currentTab = AppTab.EDITOR },
                            icon = {
                                Icon(
                                    imageVector = if (currentTab == AppTab.EDITOR) {
                                        Icons.Rounded.AutoFixHigh
                                    } else {
                                        Icons.Outlined.AutoFixHigh
                                    },
                                    contentDescription = stringResource(R.string.nav_editor)
                                )
                            },
                            label = { Text(stringResource(R.string.nav_editor)) },
                            modifier = Modifier.testTag("rail_editor_tab")
                        )
                        NavigationRailItem(
                            selected = currentTab == AppTab.SETTINGS,
                            onClick = { currentTab = AppTab.SETTINGS },
                            icon = {
                                Icon(
                                    imageVector = if (currentTab == AppTab.SETTINGS) {
                                        Icons.Rounded.Tune
                                    } else {
                                        Icons.Outlined.Tune
                                    },
                                    contentDescription = stringResource(R.string.nav_settings)
                                )
                            },
                            label = { Text(stringResource(R.string.nav_settings)) },
                            modifier = Modifier.testTag("rail_settings_tab")
                        )
                    }
                }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Box(modifier = Modifier.widthIn(max = 760.dp)) {
                        when (currentTab) {
                            AppTab.EDITOR -> EditorScreen(
                                hasApiKey = hasApiKey,
                                settings = settings,
                                history = history,
                                playgroundUiState = playgroundUiState,
                                undoOriginalText = undoOriginalText,
                                pendingConfirmation = pendingConfirmation,
                                onOpenSettings = { currentTab = AppTab.SETTINGS },
                                onSelectMode = viewModel::setMode,
                                onFixPlaygroundText = viewModel::fixTextInPlayground,
                                onConfirmPlaygroundFix = viewModel::confirmPlaygroundFix,
                                onDismissPlaygroundConfirmation = viewModel::dismissPlaygroundConfirmation,
                                onConsumeUndo = viewModel::consumeUndo,
                                onDismissStatus = viewModel::dismissPlaygroundStatus,
                                onClearHistory = viewModel::clearHistory,
                                onShowMessage = { msg ->
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                }
                            )
                            AppTab.SETTINGS -> SettingsScreen(
                                hasApiKey = hasApiKey,
                                maskedApiKey = maskedApiKey,
                                keyVerificationState = keyVerificationState,
                                availableModels = availableModels,
                                isLoadingModels = isLoadingModels,
                                settings = settings,
                                onSaveApiKey = viewModel::saveApiKey,
                                onVerifyApiKey = { raw -> viewModel.verifyKey(raw) },
                                onDeleteApiKey = viewModel::deleteApiKey,
                                onRefreshModels = { viewModel.refreshAvailableModels() },
                                onSelectModelId = viewModel::setSelectedModelId,
                                onClearVerificationStatus = viewModel::clearVerificationStatus,
                                onSelectMode = viewModel::setMode,
                                onToggleConfirmBeforeReplace = viewModel::setConfirmBeforeReplace,
                                onTogglePreserveLanguage = viewModel::setPreserveLanguage,
                                onCustomRuleChanged = viewModel::setCustomRule,
                                onShowMessage = { msg ->
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
