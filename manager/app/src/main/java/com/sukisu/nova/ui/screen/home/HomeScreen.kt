package com.sukisu.nova.ui.screen.home

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.sukisu.nova.R
import com.sukisu.nova.magica.MagicaService
import com.sukisu.nova.ui.LocalMainPagerState
import com.sukisu.nova.ui.LocalUiMode
import com.sukisu.nova.ui.UiMode
import com.sukisu.nova.ui.component.bottombar.BottomBarDestination
import com.sukisu.nova.ui.component.dialog.rememberConfirmDialog
import com.sukisu.nova.ui.component.dialog.rememberLoadingDialog
import com.sukisu.nova.ui.util.CustomTextKey
import com.sukisu.nova.ui.util.customText
import com.sukisu.nova.ui.navigation3.Navigator
import com.sukisu.nova.ui.navigation3.Route
import com.sukisu.nova.ui.util.rootAvailable
import com.sukisu.nova.dirtyfrag.DirtyFragController
import com.sukisu.nova.dirtyfrag.SuManagerScanner
import com.sukisu.nova.ui.screen.settings.DirtyFragLogDialog
import com.sukisu.nova.ui.viewmodel.HomeViewModel
import kotlin.time.Duration.Companion.milliseconds
import androidx.core.net.toUri

@Composable
fun HomePager(
    navigator: Navigator,
    bottomInnerPadding: Dp,
    isCurrentPage: Boolean = true,
) {
    val viewModel = viewModel<HomeViewModel>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val loadingDialog = rememberLoadingDialog()
    val scope = rememberCoroutineScope()
    val latestIsCurrentPage by rememberUpdatedState(isCurrentPage)

    // The ViewModel starts the first probe; only later foreground resumes need another one.
    LifecycleResumeEffect(viewModel) {
        viewModel.onResume(latestIsCurrentPage)
        onPauseOrDispose { }
    }

    // Switching back to this tab must still refresh counts changed elsewhere; the ViewModel
    // already probed once on creation, so skip the selection that coincides with it.
    val skipInitialSelection = remember { mutableStateOf(isCurrentPage) }
    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage) return@LaunchedEffect
        if (skipInitialSelection.value) skipInitialSelection.value = false else viewModel.refresh()
    }

    val resources = LocalResources.current

    LaunchedEffect(uiState.error, isCurrentPage) {
        if (isCurrentPage && uiState.content != null && uiState.error != null) {
            Toast.makeText(
                context,
                "${resources.getString(R.string.operation_failed)}: ${uiState.error}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    val state = uiState.content
    if (state == null) {
        HomeLoadingContent(uiState, bottomInnerPadding, viewModel::refresh)
        return
    }

    var pendingCiInstall by rememberSaveable { mutableStateOf(false) }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (pendingCiInstall) viewModel.installCiUpdate() else viewModel.installReleaseUpdate()
        }
    }
    val startUpdate: (Boolean) -> Unit = { isCi ->
        scope.launch {
            val hasRoot = withContext(Dispatchers.IO) { rootAvailable() }
            val installsBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            when {
                !hasRoot && installsBlocked -> {
                    Toast.makeText(context, R.string.ci_update_install_permission, Toast.LENGTH_LONG).show()
                    context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${context.packageName}".toUri()))
                }
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED -> {
                    pendingCiInstall = isCi
                    storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
                else -> if (isCi) viewModel.installCiUpdate() else viewModel.installReleaseUpdate()
            }
        }
    }

    val mainPagerState = LocalMainPagerState.current

    val controllerPhase by DirtyFragController.phase.collectAsStateWithLifecycle()
    var logDialogVisible by remember { mutableStateOf(false) }
    // Any phase other than Idle means a run happened (or is happening), and the
    // dialog is how the trace becomes visible; a run that rebooted the device
    // only reaches this point on the next start of the screen.
    LaunchedEffect(controllerPhase) {
        if (controllerPhase != DirtyFragController.Phase.Idle) logDialogVisible = true
        // The card's rooted state is /dev/df, which only appears once the payload
        // has run; rebuilding the state is what flips "not installed" to working.
        if (controllerPhase == DirtyFragController.Phase.Success) viewModel.refresh()
    }

    // The card keeps exactly one button and it pulls the trigger. Everything the
    // payload needs - which manager supplies ksud, whether to reboot afterwards -
    // is configured in Settings, so the button cannot fire a half-set payload.
    val triggerExploit: () -> Unit = {
        when {
            DirtyFragController.isRunning() -> logDialogVisible = true
            // restore() adopts a manager on its own whenever one can drive
            // ksud, so reaching null here means there is nothing to adopt.
            SuManagerScanner.restore(context) == null -> {
                Toast.makeText(
                    context,
                    "没有可用的 SU 管理器，请先安装带 libksud.so 的 KernelSU 或 SukiSU Nova 系管理器",
                    Toast.LENGTH_LONG,
                ).show()
                mainPagerState.animateToPage(BottomBarDestination.Setting.ordinal)
            }
            else -> DirtyFragController.run(context, scope)
        }
    }

    // Once the payload has root there is nothing left to install: the card
    // opens the SU manager chosen in Settings, which is where SU gets granted.
    val openSuManager: () -> Unit = {
        val manager = SuManagerScanner.restore(context)
        val launch = manager?.packageName?.let(context.packageManager::getLaunchIntentForPackage)
        if (launch == null) {
            Toast.makeText(
                context,
                "找不到已选的 SU 管理器，请重新选择",
                Toast.LENGTH_LONG,
            ).show()
            mainPagerState.animateToPage(BottomBarDestination.Setting.ordinal)
        } else {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
        }
    }

    val actions = HomeActions(
        onInstallClick = triggerExploit,
        // The Superuser, Module and Kpm destinations were removed with the port,
        // and the SukiSU-only entry points (version spoof, AI, theme store,
        // Magica jailbreak) have no receiver any more; the hooks stay so the
        // card composes without touching either implementation.
        onSuperuserClick = {},
        onModuleClick = {},
        onKpmClick = {},
        onOpenUrl = uriHandler::openUri,
        onCiUpdateClick = { startUpdate(true) },
        onReleaseUpdateClick = { startUpdate(false) },
        onOpenVersionSpoof = {},
        onOpenAi = {},
        onOpenThemeStore = {},
        onJailbreakClick = {},
        onOpenManagerClick = openSuManager,
    )

    when (LocalUiMode.current) {
        UiMode.Miuix -> HomePagerMiuix(
            state = state,
            actions = actions,
            bottomInnerPadding = bottomInnerPadding,
        )

        UiMode.Material -> HomePagerMaterial(
            state = state,
            actions = actions,
            bottomInnerPadding = bottomInnerPadding,
        )
    }

    if (logDialogVisible) {
        DirtyFragLogDialog(onDismiss = { logDialogVisible = false })
    }
}

@Composable
private fun HomeLoadingContent(
    state: HomeLoadState,
    bottomInnerPadding: Dp,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(bottom = bottomInnerPadding).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (LocalUiMode.current) {
            UiMode.Material -> if (state.isRefreshing) {
                androidx.compose.material3.LoadingIndicator()
            } else {
                androidx.compose.material3.Text(stringResource(R.string.operation_failed))
                state.error?.let { androidx.compose.material3.Text(it) }
                androidx.compose.material3.TextButton(onClick = onRetry) {
                    androidx.compose.material3.Text(stringResource(R.string.network_retry))
                }
            }

            UiMode.Miuix -> if (state.isRefreshing) {
                top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator()
            } else {
                top.yukonga.miuix.kmp.basic.Text(stringResource(R.string.operation_failed))
                state.error?.let { top.yukonga.miuix.kmp.basic.Text(it) }
                top.yukonga.miuix.kmp.basic.TextButton(
                    text = stringResource(R.string.network_retry),
                    onClick = onRetry,
                )
            }
        }
    }
}
