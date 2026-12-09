package com.sukisu.nova.ui.screen.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sukisu.nova.dirtyfrag.DirtyFragController
import com.sukisu.nova.dirtyfrag.DirtyFragSettings
import com.sukisu.nova.dirtyfrag.KernelRoute
import com.sukisu.nova.dirtyfrag.SuManagerScanner
import com.sukisu.nova.ui.component.material.IconTile
import com.sukisu.nova.ui.component.material.SegmentedColumn
import com.sukisu.nova.ui.component.material.SegmentedListItem
import com.sukisu.nova.ui.component.material.SegmentedSwitchItem
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The DirtyFrag card.
 *
 * Every switch the payload reads lives here instead of on the home screen: the
 * home card keeps exactly one action - pulling the trigger - so a run can never
 * be started with an ambiguous set of options visible next to the button.
 *
 * All values round-trip through [DirtyFragSettings], which writes the
 * **device-protected** preference file `bootstrap.c` opens during direct boot.
 */
@Composable
fun DirtyFragSettingsSection(
    anchorRequesters: MutableMap<String, BringIntoViewRequester>,
) {
    val context = LocalContext.current
    // Snapshot has no observable backing: preferences are plain files read by a
    // root helper, so bumping a key after every edit is what re-reads them.
    var refreshKey by remember { mutableIntStateOf(0) }
    val snapshot = remember(refreshKey) { DirtyFragSettings.snapshot(context) }
    var showPicker by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }

    val requester = remember { BringIntoViewRequester() }
    SideEffect { anchorRequesters[SettingsSection.DIRTYFRAG] = requester }

    Box(modifier = Modifier.fillMaxWidth().bringIntoViewRequester(requester)) {
        SegmentedColumn(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
            content = listOf(
                {
                    // Sits above the picker on purpose: it decides which route
                    // the picker is allowed to present as usable.
                    SegmentedSwitchItem(
                        icon = Icons.Filled.Shield,
                        title = "兼容 SukiSU Nova",
                        summary = "关闭时按 KernelSU 符号解析路线检测管理器；开启后按 SukiSU Nova 内核自省（BTF）路线检测。两条路线不通用，选错会导致提权无效。",
                        checked = snapshot.compatSukiSuNova,
                        onCheckedChange = { enabled ->
                            DirtyFragSettings.setCompatSukiSuNova(context, enabled)
                            // A manager stored under the old route can no longer
                            // grant SU; say so instead of letting the row blank out.
                            if (SuManagerScanner.saved(context) != null &&
                                SuManagerScanner.restore(context) == null
                            ) {
                                Toast.makeText(
                                    context,
                                    "已清除与当前路线不兼容的 SU 管理器，请重新选择",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            refreshKey++
                        },
                    )
                },
                {
                    val label = remember(snapshot.suManager, snapshot.compatSukiSuNova) {
                        SuManagerScanner.displayName(context, snapshot.suManager)
                    }
                    SegmentedListItem(
                        onClick = { showPicker = true },
                        headlineContent = { Text("SU 管理器") },
                        supportingContent = { Text(label) },
                        leadingContent = { IconTile(Icons.Filled.AdminPanelSettings, "SU 管理器") },
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                        },
                    )
                },
                {
                    SegmentedSwitchItem(
                        icon = Icons.Filled.RestartAlt,
                        title = "开机自动提权",
                        summary = "开机时自动运行一次；失败后自动关闭，避免反复重启",
                        checked = snapshot.autorunEnabled,
                        onCheckedChange = {
                            DirtyFragSettings.setAutorunEnabled(context, it)
                            refreshKey++
                        },
                    )
                },
                {
                    SegmentedSwitchItem(
                        icon = Icons.Filled.FlashOn,
                        title = "成功后自动软重启",
                        summary = "驱动加载完成后重启框架，让新内核立即生效",
                        checked = snapshot.autoSoftReboot,
                        onCheckedChange = {
                            DirtyFragSettings.setAutoSoftReboot(context, it)
                            // The payload reads the mirrored key, so keep the two
                            // in step even when the user never runs the payload.
                            DirtyFragSettings.mirrorSoftReboot(context)
                            refreshKey++
                        },
                    )
                },
                {
                    SegmentedSwitchItem(
                        icon = Icons.Filled.Memory,
                        title = "挂载内核模块",
                        summary = "关闭后 bootstrap 跳过模块挂载（对应 disable_modules）",
                        checked = snapshot.modulesEnabled,
                        onCheckedChange = {
                            DirtyFragSettings.setModulesEnabled(context, it)
                            refreshKey++
                        },
                    )
                },
                {
                    SegmentedSwitchItem(
                        icon = Icons.Filled.BugReport,
                        title = "详细日志",
                        summary = "把每一步都写进设备保护目录，崩溃重启后仍可读取",
                        checked = snapshot.advancedLog,
                        onCheckedChange = {
                            DirtyFragSettings.setAdvancedLog(context, it)
                            refreshKey++
                        },
                    )
                },
                {
                    SegmentedListItem(
                        onClick = { showLog = true },
                        headlineContent = { Text("查看运行日志") },
                        supportingContent = { Text("上一次运行留下的完整输出") },
                        leadingContent = { IconTile(Icons.AutoMirrored.Filled.Article, "查看运行日志") },
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                        },
                    )
                },
            ),
        )
    }

    if (showPicker) {
        SuManagerPickerDialog(
            current = snapshot.suManager,
            route = if (snapshot.compatSukiSuNova) KernelRoute.SUKISU_NOVA else KernelRoute.KERNELSU,
            onPick = { packageName ->
                SuManagerScanner.save(context, packageName)
                showPicker = false
                refreshKey++
            },
            onDismiss = { showPicker = false },
        )
    }

    if (showLog) {
        DirtyFragLogDialog(onDismiss = { showLog = false })
    }
}

/**
 * Picker for the externally installed SU manager that supplies `libksud.so`.
 *
 * Rows without the daemon stay visible but disabled: hiding them makes an
 * installed-but-incompatible manager look absent, and the payload needs a
 * manager that actually ships the daemon.
 */
@Composable
private fun SuManagerPickerDialog(
    current: String?,
    route: KernelRoute,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val candidates = remember(route) {
        SuManagerScanner.scan(context.packageManager, context.packageName, route)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择 SU 管理器") },
        text = {
            if (candidates.isEmpty()) {
                Text("没有找到已安装的管理器。先装一个带 libksud.so 的 ${route.title} 系管理器，再回来选择。")
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                    items(candidates, key = { it.packageName }) { candidate ->
                        // Only the active route is offered as usable. The other
                        // route stays listed and disabled: a manager that is
                        // installed but belongs to the branch this kernel module
                        // cannot talk to is exactly the failure the switch exists
                        // to prevent, so it must be visible and explained.
                        val usable = candidate.hasKsud && !candidate.isWrongRoute(route)
                        val suffix = when {
                            // Wrong-route wins over "current": a leftover pick from
                            // the other branch must never read as valid.
                            candidate.isWrongRoute(route) ->
                                "${candidate.route?.title} 路线 · 与当前模式不兼容"
                            candidate.packageName == current -> "当前"
                            candidate.hasKsud -> "可用"
                            candidate.route == null -> "缺少 libksud.so · 路线未识别"
                            else -> "缺少 libksud.so"
                        }
                        SegmentedListItem(
                            onClick = { onPick(candidate.packageName) },
                            enabled = usable,
                            headlineContent = { Text(candidate.label) },
                            supportingContent = { Text("${candidate.packageName} · $suffix") },
                            leadingContent = { IconTile(Icons.Filled.AdminPanelSettings, candidate.label) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

/** Reads the last run's trace off the device-protected store. */
private fun readLogFile(context: Context): String? {
    val deContext = context.applicationContext.createDeviceProtectedStorageContext()
    val candidates = listOf(
        File(deContext.filesDir, DirtyFragController.LOG_FILE),
        File(deContext.filesDir, DirtyFragController.PREV_LOG_FILE),
    )
    for (file in candidates) {
        if (file.isFile && file.length() > 0L) {
            runCatching { return file.readText() }
        }
    }
    return null
}

/**
 * Live log for a run in flight, falling back to the on-disk trace of the last
 * one. A failed run can reboot the device, so the file - not the in-memory
 * state - is the only record that survives.
 */
@Composable
fun DirtyFragLogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val live by DirtyFragController.log.collectAsStateWithLifecycle()
    var stored by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        stored = withContext(Dispatchers.IO) { readLogFile(context) }
    }

    val text = if (live.isNotEmpty()) live.joinToString("\n") else stored.orEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("DirtyFrag 运行日志") },
        text = {
            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                if (text.isBlank()) {
                    Text("还没有运行记录。")
                } else {
                    LazyColumn {
                        item {
                            Text(
                                text = text,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("DirtyFrag log", text))
                }
            ) { Text("复制") }
        },
    )
}
