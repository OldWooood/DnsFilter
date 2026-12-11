package com.deatrg.dnsfilter.ui.screens.dashboard

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deatrg.dnsfilter.R
import com.deatrg.dnsfilter.domain.model.DnsStatistics
import com.deatrg.dnsfilter.ui.components.PageHeader
import com.deatrg.dnsfilter.ui.components.SectionLabel
import com.deatrg.dnsfilter.ui.components.StatusDot
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel = viewModel(factory = DashboardViewModel.Factory)
) {
    val isRunning by viewModel.isVpnRunning.collectAsStateWithLifecycle()
    val isProcessing by viewModel.isVpnProcessing.collectAsStateWithLifecycle()
    val statistics by viewModel.statistics.collectAsStateWithLifecycle()
    val filterCount by viewModel.filterListCount.collectAsStateWithLifecycle()
    val isFilterLoading by viewModel.isFilterLoading.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) viewModel.toggleVpn(true)
    }

    // 错误文案在组合期用 stringResource 预解析（配置变化时自动重组），
    // LaunchedEffect 内只消费已解析字符串，避免 LocalContext.getString 的过期值问题。
    val noDnsServersMessage = stringResource(R.string.dashboard_snackbar_no_dns_servers)
    val noBlocklistMessage = stringResource(R.string.dashboard_snackbar_no_blocklist)
    val startFailedMessage = stringResource(R.string.dashboard_snackbar_vpn_start_failed)
    val stopFailedMessage = stringResource(R.string.dashboard_snackbar_vpn_stop_failed)

    LaunchedEffect(Unit) {
        viewModel.vpnErrors.collect { error ->
            val message = when (error) {
                VpnError.NoDnsServers -> noDnsServersMessage
                VpnError.NoBlocklistData -> noBlocklistMessage
                VpnError.StartFailed -> startFailedMessage
                VpnError.StopFailed -> stopFailedMessage
            }
            snackbarHostState.showSnackbar(message)
        }
    }

    // 启动流程：先确保通知权限（API 33+ 前台服务通知需要），拒绝也不阻断启动
    //（仅是没有通知栏的停止入口）；无论结果如何，随后继续原有的 VPN 权限流程。
    val startVpnFlow: () -> Unit = {
        val permissionIntent = viewModel.requestVpnPermission()
        if (permissionIntent == null) viewModel.toggleVpn(true) else vpnPermissionLauncher.launch(permissionIntent)
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { startVpnFlow() }

    val toggleVpn: (Boolean) -> Unit = { enabled ->
        if (!enabled) {
            viewModel.toggleVpn(false)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startVpnFlow()
        }
    }

    // 经 LocalConfiguration 读取 locale（可观察），语言变化时自动重组重算。
    // revision 在恢复前台、系统时间/时区变化及午夜时更新，避免跨日后仍显示旧日期。
    val locale = LocalConfiguration.current.locales[0]
    var dateRevision by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        dateRevision++
    }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                dateRevision++
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(dateRevision) {
        delay(millisUntilNextMidnight(System.currentTimeMillis()))
        dateRevision++
    }
    val dateLabel = remember(locale, dateRevision) {
        SimpleDateFormat("EEEE · MMM d", locale).format(Date())
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            PageHeader(
                eyebrow = stringResource(R.string.dashboard_eyebrow),
                title = stringResource(R.string.dashboard_title),
                supportingText = dateLabel
            )
            ProtectionPanel(
                isRunning = isRunning,
                isProcessing = isProcessing,
                isFilterLoading = isFilterLoading,
                downloadProgress = downloadProgress,
                filterCount = filterCount,
                onToggle = { toggleVpn(!isRunning) }
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(stringResource(R.string.statistics_title))
                ActivityPanel(statistics)
            }
        }
    }
}

@Composable
private fun ProtectionPanel(
    isRunning: Boolean,
    isProcessing: Boolean,
    isFilterLoading: Boolean,
    downloadProgress: Pair<Int, Int>?,
    filterCount: Int,
    onToggle: () -> Unit
) {
    val containerColor = if (isRunning) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val contentColor = if (isRunning) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val progressSuffix = downloadProgress?.let { (current, total) ->
        if (total > 0) "  $current/$total" else ""
    }.orEmpty()
    val title = when {
        isProcessing && isRunning -> stringResource(R.string.status_stopping)
        isProcessing -> stringResource(R.string.status_starting)
        isRunning -> stringResource(R.string.status_protection_active)
        else -> stringResource(R.string.status_protection_inactive)
    }
    val detail = when {
        isFilterLoading && filterCount == 0 -> stringResource(R.string.status_downloading_filter_rules, progressSuffix)
        isRunning && filterCount > 0 -> stringResource(R.string.status_dns_filtering_enabled)
        isRunning -> stringResource(R.string.status_dns_filtering_no_blocklist)
        filterCount == 0 -> stringResource(R.string.status_tap_enable_no_blocklist)
        else -> stringResource(R.string.status_tap_enable)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = containerColor,
        tonalElevation = if (isRunning) 0.dp else 1.dp
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(active = isRunning)
                    Spacer(Modifier.width(9.dp))
                    Text(
                        text = if (isRunning) stringResource(R.string.dns_server_enabled) else stringResource(R.string.dns_server_disabled),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.72f)
                    )
                }
                Text(
                    text = stringResource(
                        R.string.dashboard_rules_loaded,
                        formatLargeNumber(filterCount.toLong(), LocalConfiguration.current.locales[0])
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = contentColor.copy(alpha = 0.72f)
                )
            }

            Spacer(Modifier.height(18.dp))
            AnimatedContent(
                targetState = title,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "protection_status"
            ) { status ->
                Text(text = status, style = MaterialTheme.typography.headlineMedium, color = contentColor)
            }
            Spacer(Modifier.height(7.dp))
            Text(text = detail, style = MaterialTheme.typography.bodyMedium, color = contentColor.copy(alpha = 0.72f))

            if (isFilterLoading && filterCount == 0) {
                Spacer(Modifier.height(12.dp))
                val progress = downloadProgress?.let { (current, total) ->
                    if (total > 0) current.toFloat() / total else 0f
                }
                if (progress == null) {
                    val progressDescription = stringResource(
                        R.string.dashboard_download_progress_indeterminate
                    )
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = progressDescription },
                        color = contentColor,
                        trackColor = contentColor.copy(alpha = 0.15f)
                    )
                } else {
                    val progressDescription = stringResource(
                        R.string.dashboard_download_progress,
                        downloadProgress.first,
                        downloadProgress.second
                    )
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = progressDescription },
                        color = contentColor,
                        trackColor = contentColor.copy(alpha = 0.15f)
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onToggle,
                enabled = !isProcessing,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(16.dp),
                colors = if (isRunning) {
                    ButtonDefaults.buttonColors(
                        containerColor = contentColor,
                        contentColor = containerColor
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                elevation = ButtonDefaults.buttonElevation(0.dp)
            ) {
                Icon(Icons.Default.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(9.dp))
                Text(if (isRunning) stringResource(R.string.action_stop) else stringResource(R.string.action_start))
            }
        }
    }
}

@Composable
private fun ActivityPanel(statistics: DnsStatistics) {
    val locale = LocalConfiguration.current.locales[0]
    val total = statistics.totalQueries
    val blocked = statistics.blockedQueries
    val average = statistics.averageResponseTime
    val blockRate = if (total == 0L) 0f else blocked.toFloat() / total
    val blockRateLabel = String.format(locale, "%.1f%%", blockRate * 100f)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
            Text(
                text = stringResource(R.string.stat_total),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(3.dp))
            AnimatedContent(
                targetState = formatLargeNumber(total, locale),
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "total_queries"
            ) { value ->
                Text(
                    text = value,
                    style = MaterialTheme.typography.headlineLarge,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(Modifier.height(10.dp))
            val progressDescription = stringResource(
                R.string.dashboard_block_rate_progress,
                blockRateLabel
            )
            LinearProgressIndicator(
                progress = { blockRate.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = progressDescription },
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            MetricRow(stringResource(R.string.stat_blocked), formatLargeNumber(blocked, locale))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            MetricRow(stringResource(R.string.stat_block_rate), blockRateLabel)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            MetricRow(stringResource(R.string.stat_avg_response), "${average}ms")
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.titleMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private fun formatLargeNumber(number: Long, locale: Locale): String = when {
    number >= 1_000_000 -> String.format(locale, "%.1fM", number / 1_000_000.0)
    number >= 1_000 -> String.format(locale, "%.1fK", number / 1_000.0)
    else -> number.toString()
}

private fun millisUntilNextMidnight(now: Long): Long {
    val nextMidnight = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    return (nextMidnight - now).coerceAtLeast(1000L)
}
