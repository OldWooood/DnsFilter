package com.deatrg.dnsfilter.ui.screens.home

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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FilterAlt
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deatrg.dnsfilter.R
import com.deatrg.dnsfilter.domain.model.DnsStatistics
import com.deatrg.dnsfilter.ui.components.StatusDot
import com.deatrg.dnsfilter.ui.screens.dashboard.DashboardViewModel
import com.deatrg.dnsfilter.ui.screens.dashboard.VpnError
import com.deatrg.dnsfilter.ui.screens.dnsserver.AddDnsServerDialog
import com.deatrg.dnsfilter.ui.screens.dnsserver.DnsServerError
import com.deatrg.dnsfilter.ui.screens.dnsserver.DnsServerRow
import com.deatrg.dnsfilter.ui.screens.dnsserver.DnsServersViewModel
import com.deatrg.dnsfilter.ui.screens.filterlist.AddFilterListDialog
import com.deatrg.dnsfilter.ui.screens.filterlist.FilterListRow
import com.deatrg.dnsfilter.ui.screens.filterlist.FilterListUiEvent
import com.deatrg.dnsfilter.ui.screens.filterlist.FilterListsViewModel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    dashboardViewModel: DashboardViewModel = viewModel(factory = DashboardViewModel.Factory),
    dnsViewModel: DnsServersViewModel = viewModel(factory = DnsServersViewModel.Factory),
    filterViewModel: FilterListsViewModel = viewModel(factory = FilterListsViewModel.Factory)
) {
    val isRunning by dashboardViewModel.isVpnRunning.collectAsStateWithLifecycle()
    val isProcessing by dashboardViewModel.isVpnProcessing.collectAsStateWithLifecycle()
    val statistics by dashboardViewModel.statistics.collectAsStateWithLifecycle()
    val filterCount by dashboardViewModel.filterListCount.collectAsStateWithLifecycle()
    val isFilterLoading by dashboardViewModel.isFilterLoading.collectAsStateWithLifecycle()
    val downloadProgress by dashboardViewModel.downloadProgress.collectAsStateWithLifecycle()

    val servers by dnsViewModel.dnsServers.collectAsStateWithLifecycle()
    var showAddDnsDialog by rememberSaveable { mutableStateOf(false) }
    var serverToDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var showResetConfirm by rememberSaveable { mutableStateOf(false) }
    val serverToDelete = servers.firstOrNull { it.id == serverToDeleteId }
    val enabledCount = servers.count { it.isEnabled }

    val filterLists by filterViewModel.filterListsUi.collectAsStateWithLifecycle()
    val filterListCount by filterViewModel.filterCount.collectAsStateWithLifecycle()
    val isLoaded by filterViewModel.isLoaded.collectAsStateWithLifecycle()
    val isFilterListLoading by filterViewModel.isLoading.collectAsStateWithLifecycle()
    val filterDownloadProgress by filterViewModel.downloadProgress.collectAsStateWithLifecycle()
    var showAddFilterDialog by rememberSaveable { mutableStateOf(false) }
    var filterListToDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val filterListToDelete = filterLists.firstOrNull { it.filterList.id == filterListToDeleteId }?.filterList

    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // 当前分区：0 概览（日期/横幅/统计） 1 DNS（item 3） 2 过滤（item 4）；
    // 取最后一个顶部进入视口上半区的分区——过滤容器较矮、底部无法完全顶到顶部时也能正确高亮。
    val selectedSection by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val halfViewport = info.viewportSize.height * 2 / 3
            val filterItem = info.visibleItemsInfo.firstOrNull { it.index == 4 }
            val dnsItem = info.visibleItemsInfo.firstOrNull { it.index == 3 }
            when {
                filterItem != null && filterItem.offset <= halfViewport -> 2
                dnsItem != null && dnsItem.offset <= halfViewport -> 1
                else -> 0
            }
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) dashboardViewModel.toggleVpn(true)
    }
    val noDnsServersMessage = stringResource(R.string.dashboard_snackbar_no_dns_servers)
    val noBlocklistMessage = stringResource(R.string.dashboard_snackbar_no_blocklist)
    val startFailedMessage = stringResource(R.string.dashboard_snackbar_vpn_start_failed)
    val stopFailedMessage = stringResource(R.string.dashboard_snackbar_vpn_stop_failed)
    LaunchedEffect(Unit) {
        dashboardViewModel.vpnErrors.collect { error ->
            snackbarHostState.showSnackbar(
                when (error) {
                    VpnError.NoDnsServers -> noDnsServersMessage
                    VpnError.NoBlocklistData -> noBlocklistMessage
                    VpnError.StartFailed -> startFailedMessage
                    VpnError.StopFailed -> stopFailedMessage
                }
            )
        }
    }
    val addDnsFailedMessage = stringResource(R.string.dns_server_add_failed)
    val updateDnsFailedMessage = stringResource(R.string.dns_server_update_failed)
    val deleteDnsFailedMessage = stringResource(R.string.dns_server_delete_failed)
    val resetDnsFailedMessage = stringResource(R.string.dns_servers_reset_failed)
    LaunchedEffect(Unit) {
        dnsViewModel.errors.collect { error ->
            snackbarHostState.showSnackbar(
                when (error) {
                    DnsServerError.AddFailed -> addDnsFailedMessage
                    DnsServerError.UpdateFailed -> updateDnsFailedMessage
                    DnsServerError.DeleteFailed -> deleteDnsFailedMessage
                    DnsServerError.ResetFailed -> resetDnsFailedMessage
                }
            )
        }
    }
    val invalidUrlMessage = stringResource(R.string.filter_list_url_invalid)
    val duplicateMessage = stringResource(R.string.filter_list_error_duplicate)
    val addSavedWithErrorsMessage = stringResource(R.string.filter_list_error_add_saved_with_errors)
    val addFilterFailedMessage = stringResource(R.string.filter_list_error_add_failed)
    val toggleSavedWithErrorsMessage = stringResource(R.string.filter_list_error_toggle_saved_with_errors)
    val toggleFilterFailedMessage = stringResource(R.string.filter_list_error_toggle_failed)
    val refreshPartialMessage = stringResource(R.string.filter_list_error_refresh_partial)
    val refreshFailedMessage = stringResource(R.string.filter_list_error_refresh_failed)
    val deleteFilterFailedMessage = stringResource(R.string.filter_list_error_delete_failed)
    LaunchedEffect(Unit) {
        filterViewModel.events.collect { event ->
            snackbarHostState.showSnackbar(
                when (event) {
                    FilterListUiEvent.InvalidUrl -> invalidUrlMessage
                    FilterListUiEvent.DuplicateUrl -> duplicateMessage
                    FilterListUiEvent.AddSavedWithErrors -> addSavedWithErrorsMessage
                    FilterListUiEvent.AddFailed -> addFilterFailedMessage
                    FilterListUiEvent.ToggleSavedWithErrors -> toggleSavedWithErrorsMessage
                    FilterListUiEvent.ToggleFailed -> toggleFilterFailedMessage
                    FilterListUiEvent.RefreshPartialFailure -> refreshPartialMessage
                    FilterListUiEvent.RefreshFailed -> refreshFailedMessage
                    FilterListUiEvent.DeleteFailed -> deleteFilterFailedMessage
                }
            )
        }
    }
    val startVpnFlow: () -> Unit = {
        val permissionIntent = dashboardViewModel.requestVpnPermission()
        if (permissionIntent == null) dashboardViewModel.toggleVpn(true)
        else vpnPermissionLauncher.launch(permissionIntent)
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { startVpnFlow() }
    val toggleVpn: (Boolean) -> Unit = { enabled ->
        if (!enabled) {
            dashboardViewModel.toggleVpn(false)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startVpnFlow()
        }
    }

    val locale = LocalConfiguration.current.locales[0]
    var dateRevision by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { dateRevision++ }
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
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            SectionChips(
                selectedSection = selectedSection,
                onSelect = { section ->
                    val target = when (section) {
                        0 -> 1 // 横幅（item 1，日期在 item 0）
                        1 -> 3 // DNS 容器
                        else -> 4 // 过滤容器
                    }
                    scope.launch { listState.animateScrollToItem(target) }
                }
            )
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
            item {
                AnimatedVisibility(
                    visible = entered,
                    enter = fadeIn(tween(300)) + slideInVertically(tween(350)) { it / 8 }
                ) {
                    Text(
                        text = dateLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item {
                AnimatedVisibility(
                    visible = entered,
                    enter = fadeIn(tween(350, delayMillis = 60)) +
                        slideInVertically(tween(400, delayMillis = 60)) { it / 8 }
                ) {
                    HeroBanner(
                        isRunning = isRunning,
                        isProcessing = isProcessing,
                        isFilterLoading = isFilterLoading,
                        downloadProgress = downloadProgress,
                        filterCount = filterCount,
                        onToggle = { toggleVpn(!isRunning) }
                    )
                }
            }

            item {
                AnimatedVisibility(
                    visible = entered,
                    enter = fadeIn(tween(350, delayMillis = 140)) +
                        slideInVertically(tween(400, delayMillis = 140)) { it / 8 }
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = stringResource(R.string.statistics_title),
                            style = MaterialTheme.typography.headlineSmall
                        )
                        StatsBento(statistics)
                    }
                }
            }

            // ---- DNS 服务器（整区一张容器卡，标题内置） ----
            item {
                AnimatedVisibility(
                    visible = entered,
                    enter = fadeIn(tween(350, delayMillis = 200)) +
                        slideInVertically(tween(400, delayMillis = 200)) { it / 8 }
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.padding(start = 20.dp, top = 16.dp, end = 12.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    modifier = Modifier.size(40.dp),
                                    shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Outlined.Dns, contentDescription = null, modifier = Modifier.size(22.dp))
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.dns_servers_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.weight(1f)
                                )
                                FilledTonalIconButton(onClick = { showAddDnsDialog = true }) {
                                    Icon(
                                        Icons.Outlined.Add,
                                        contentDescription = stringResource(R.string.dns_server_add)
                                    )
                                }
                            }
                            Text(
                                text = stringResource(R.string.dns_servers_subtitle),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 20.dp)
                            )
                            Row(
                                modifier = Modifier.padding(start = 20.dp, top = 8.dp, end = 8.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    StatusDot(enabledCount > 0)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        pluralStringResource(
                                            R.plurals.dns_servers_enabled_summary,
                                            enabledCount,
                                            enabledCount,
                                            servers.size
                                        ),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                TextButton(onClick = { showResetConfirm = true }) {
                                    Icon(
                                        Icons.Outlined.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(ButtonDefaults.IconSize)
                                    )
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(stringResource(R.string.dns_servers_reset_defaults))
                                }
                            }
                            if (servers.isEmpty()) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                                Box(
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    EmptySection(
                                        icon = Icons.Outlined.Dns,
                                        title = stringResource(R.string.dns_servers_empty_title),
                                        supportingText = stringResource(R.string.dns_servers_empty_hint)
                                    )
                                }
                            } else {
                                servers.forEachIndexed { index, server ->
                                    if (index > 0) {
                                        HorizontalDivider(modifier = Modifier.padding(start = 76.dp, end = 20.dp))
                                    }
                                    DnsServerRow(
                                        server = server,
                                        onToggle = { dnsViewModel.toggleServer(server) },
                                        onDelete = { serverToDeleteId = server.id }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ---- 过滤列表（整区一张容器卡，标题内置） ----
            item {
                AnimatedVisibility(
                    visible = entered,
                    enter = fadeIn(tween(350, delayMillis = 260)) +
                        slideInVertically(tween(400, delayMillis = 260)) { it / 8 }
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.padding(start = 20.dp, top = 16.dp, end = 12.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    modifier = Modifier.size(40.dp),
                                    shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Outlined.FilterAlt, contentDescription = null, modifier = Modifier.size(22.dp))
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.filter_lists_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { if (!isFilterListLoading) filterViewModel.refreshLists() },
                                    enabled = !isFilterListLoading
                                ) {
                                    Icon(
                                        Icons.Outlined.Refresh,
                                        contentDescription = stringResource(R.string.filter_list_manual_update)
                                    )
                                }
                                FilledTonalIconButton(onClick = { showAddFilterDialog = true }) {
                                    Icon(
                                        Icons.Outlined.Add,
                                        contentDescription = stringResource(R.string.filter_list_add)
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.padding(start = 20.dp, top = 4.dp, end = 20.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusDot(isLoaded)
                                Spacer(Modifier.width(12.dp))
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        if (isLoaded) {
                                            pluralStringResource(R.plurals.filter_lists_domains_blocked, filterListCount, filterListCount)
                                        } else {
                                            stringResource(R.string.filter_lists_loading)
                                        },
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        pluralStringResource(
                                            R.plurals.filter_lists_source_summary,
                                            filterLists.size,
                                            filterLists.size
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                AnimatedVisibility(isFilterListLoading) {
                                    val progress = filterDownloadProgress
                                    val progressDescription = if (progress != null) {
                                        stringResource(
                                            R.string.filter_list_refresh_progress,
                                            progress.first,
                                            progress.second
                                        )
                                    } else {
                                        stringResource(R.string.filter_lists_loading)
                                    }
                                    CircularProgressIndicator(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .semantics {
                                                contentDescription = progressDescription
                                                if (progress != null && progress.second > 0) {
                                                    progressBarRangeInfo = ProgressBarRangeInfo(
                                                        current = progress.first.toFloat(),
                                                        range = 0f..progress.second.toFloat()
                                                    )
                                                }
                                            },
                                        strokeWidth = 2.dp
                                    )
                                }
                            }
                            if (filterLists.isEmpty()) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                                Box(
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    EmptySection(
                                        icon = Icons.Outlined.FilterAlt,
                                        title = stringResource(R.string.filter_lists_empty_title),
                                        supportingText = stringResource(R.string.filter_lists_empty_hint)
                                    )
                                }
                            } else {
                                filterLists.forEachIndexed { index, item ->
                                    if (index > 0) {
                                        HorizontalDivider(modifier = Modifier.padding(start = 76.dp, end = 20.dp))
                                    }
                                    FilterListRow(
                                        item = item,
                                        onToggle = { filterViewModel.toggleFilterList(item.filterList) },
                                        onDelete = { filterListToDeleteId = item.filterList.id }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }

    if (showAddDnsDialog) {
        AddDnsServerDialog(
            onDismiss = { showAddDnsDialog = false },
            onAdd = { name, address ->
                dnsViewModel.addServer(name.trim(), address.trim())
                showAddDnsDialog = false
            }
        )
    }

    serverToDelete?.let { server ->
        AlertDialog(
            onDismissRequest = { serverToDeleteId = null },
            title = { Text(stringResource(R.string.dns_server_delete)) },
            text = { Text(stringResource(R.string.dns_server_delete_message, server.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        dnsViewModel.deleteServer(server.id)
                        serverToDeleteId = null
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.dns_server_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { serverToDeleteId = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.dns_servers_reset_defaults)) },
            text = { Text(stringResource(R.string.dns_servers_reset_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        dnsViewModel.resetToDefaults()
                        showResetConfirm = false
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.dns_servers_reset_defaults))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showAddFilterDialog) {
        AddFilterListDialog(
            onDismiss = { showAddFilterDialog = false },
            onAdd = { name, url ->
                filterViewModel.addFilterList(
                    name = name,
                    url = url,
                    onValidUrl = { showAddFilterDialog = false }
                )
            }
        )
    }

    filterListToDelete?.let { filterList ->
        AlertDialog(
            onDismissRequest = { filterListToDeleteId = null },
            title = { Text(stringResource(R.string.filter_list_delete_title)) },
            text = { Text(stringResource(R.string.filter_list_delete_message, filterList.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        filterViewModel.deleteFilterList(filterList.id)
                        filterListToDeleteId = null
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.filter_list_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { filterListToDeleteId = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

/** 顶部锚点芯片栏：点击动画滚动定位，当前分区高亮 */
@Composable
private fun SectionChips(
    selectedSection: Int,
    onSelect: (Int) -> Unit
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = selectedSection == 0,
                onClick = { onSelect(0) },
                label = { Text(stringResource(R.string.nav_dashboard)) },
                leadingIcon = {
                    Icon(
                        Icons.Outlined.Dashboard,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            )
            FilterChip(
                selected = selectedSection == 1,
                onClick = { onSelect(1) },
                label = { Text(stringResource(R.string.nav_dns)) },
                leadingIcon = {
                    Icon(
                        Icons.Outlined.Dns,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            )
            FilterChip(
                selected = selectedSection == 2,
                onClick = { onSelect(2) },
                label = { Text(stringResource(R.string.nav_filters)) },
                leadingIcon = {
                    Icon(
                        Icons.Outlined.FilterAlt,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            )
        }
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
    }
}

/** 顶部横幅主卡：装饰圆型 + 居中异形徽标 + 大标题 + 居中胶囊按钮 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HeroBanner(
    isRunning: Boolean,
    isProcessing: Boolean,
    isFilterLoading: Boolean,
    downloadProgress: Pair<Int, Int>?,
    filterCount: Int,
    onToggle: () -> Unit
) {
    val containerColor by animateColorAsState(
        targetValue = if (isRunning) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.tertiaryContainer
        },
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 350f),
        label = "heroContainer"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isRunning) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onTertiaryContainer
        },
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 350f),
        label = "heroContent"
    )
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
    val locale = LocalConfiguration.current.locales[0]

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraLarge),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = containerColor, contentColor = contentColor)
    ) {
        Box {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(MaterialTheme.shapes.extraLarge)
            ) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 44.dp, y = (-44).dp)
                        .size(150.dp)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f), CircleShape)
                )
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .offset(x = (-52).dp, y = 52.dp)
                        .size(132.dp)
                        .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.20f), CircleShape)
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusDot(active = isRunning)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isRunning) stringResource(R.string.dns_server_enabled) else stringResource(R.string.dns_server_disabled),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Text(
                            text = stringResource(
                                R.string.dashboard_rules_loaded,
                                formatLargeNumber(filterCount.toLong(), locale)
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                AnimatedContent(
                    targetState = isRunning,
                    transitionSpec = {
                        (scaleIn(spring(dampingRatio = 0.6f, stiffness = 380f), initialScale = 0.82f) +
                            fadeIn(tween(180))) togetherWith
                            (scaleOut(tween(140), targetScale = 0.82f) + fadeOut(tween(140)))
                    },
                    label = "heroBadge"
                ) { running ->
                    Surface(
                        modifier = Modifier.size(64.dp),
                        shape = if (running) MaterialShapes.Sunny.toShape() else CircleShape,
                        color = if (running) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
                        },
                        contentColor = if (running) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Outlined.Shield,
                                contentDescription = null,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                AnimatedContent(
                    targetState = title,
                    transitionSpec = {
                        (fadeIn(tween(220)) + slideInVertically(tween(280)) { it / 3 }) togetherWith
                            (fadeOut(tween(160)) + slideOutVertically(tween(200)) { -it / 3 })
                    },
                    label = "heroTitle"
                ) { status ->
                    Text(
                        text = status,
                        style = MaterialTheme.typography.headlineMedium,
                        color = contentColor,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center
                )

                if (isFilterLoading && filterCount == 0) {
                    Spacer(Modifier.height(14.dp))
                    val progress = downloadProgress?.let { (current, total) ->
                        if (total > 0) current.toFloat() / total else 0f
                    }
                    val animatedProgress by animateFloatAsState(
                        targetValue = progress ?: 0f,
                        animationSpec = spring(dampingRatio = 0.9f, stiffness = 300f),
                        label = "heroProgress"
                    )
                    if (progress == null) {
                        val progressDescription = stringResource(R.string.dashboard_download_progress_indeterminate)
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = progressDescription },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f)
                        )
                    } else {
                        val progressDescription = stringResource(
                            R.string.dashboard_download_progress,
                            downloadProgress.first,
                            downloadProgress.second
                        )
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = progressDescription },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f)
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
                val buttonInteractionSource = remember { MutableInteractionSource() }
                val isPressed by buttonInteractionSource.collectIsPressedAsState()
                val buttonScale by animateFloatAsState(
                    targetValue = if (isPressed && !isProcessing) 0.96f else 1f,
                    animationSpec = spring(dampingRatio = 0.6f, stiffness = 400f),
                    label = "heroButtonScale"
                )
                Button(
                    onClick = onToggle,
                    enabled = !isProcessing,
                    interactionSource = buttonInteractionSource,
                    modifier = Modifier
                        .width(224.dp)
                        .height(52.dp)
                        .graphicsLayer {
                            scaleX = buttonScale
                            scaleY = buttonScale
                        }
                ) {
                    Icon(
                        Icons.Default.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize)
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    AnimatedContent(
                        targetState = isRunning,
                        transitionSpec = {
                            (fadeIn(tween(180)) + slideInVertically(tween(200)) { it / 3 }) togetherWith
                                (fadeOut(tween(130)) + slideOutVertically(tween(150)) { -it / 3 })
                        },
                        label = "heroButtonLabel"
                    ) { running ->
                        Text(stringResource(if (running) R.string.action_stop else R.string.action_start))
                    }
                }
            }
        }
    }
}

/** 统计 Bento：一条总计宽瓦片 + 三张小瓦片 */
@Composable
private fun StatsBento(statistics: DnsStatistics) {
    val locale = LocalConfiguration.current.locales[0]
    val total = statistics.totalQueries
    val blocked = statistics.blockedQueries
    val average = statistics.averageResponseTime
    val blockRate = if (total == 0L) 0f else blocked.toFloat() / total
    val blockRateLabel = String.format(locale, "%.1f%%", blockRate * 100f)
    val animatedBlockRate by animateFloatAsState(
        targetValue = blockRate.coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 300f),
        label = "bentoBlockRate"
    )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            )
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = stringResource(R.string.stat_total),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
                )
                Spacer(Modifier.height(4.dp))
                AnimatedValueText(
                    value = formatLargeNumber(total, locale),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(12.dp))
                val progressDescription = stringResource(R.string.dashboard_block_rate_progress, blockRateLabel)
                LinearProgressIndicator(
                    progress = { animatedBlockRate },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = progressDescription },
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.18f)
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatTile(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.stat_blocked),
                value = formatLargeNumber(blocked, locale),
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            )
            StatTile(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.stat_block_rate),
                value = blockRateLabel,
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
            )
            StatTile(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.stat_avg_response),
                value = "${average}ms",
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun StatTile(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    containerColor: Color,
    contentColor: Color
) {
    Card(
        modifier = modifier.fillMaxHeight(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor, contentColor = contentColor)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            AnimatedValueText(
                value = value,
                style = MaterialTheme.typography.headlineSmall,
                color = contentColor
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor.copy(alpha = 0.72f)
            )
        }
    }
}

@Composable
private fun AnimatedValueText(
    value: String,
    style: androidx.compose.ui.text.TextStyle,
    color: Color
) {
    AnimatedContent(
        targetState = value,
        transitionSpec = {
            (fadeIn(tween(200)) + slideInVertically(tween(260)) { it / 3 }) togetherWith
                (fadeOut(tween(150)) + slideOutVertically(tween(180)) { -it / 3 })
        },
        label = "value_$value"
    ) { text ->
        Text(text = text, style = style, color = color)
    }
}

@Composable
private fun EmptySection(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    supportingText: String
) {
    val iconScale = remember { androidx.compose.animation.core.Animatable(0.5f) }
    LaunchedEffect(Unit) {
        iconScale.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 320f))
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier
                .size(44.dp)
                .graphicsLayer {
                    scaleX = iconScale.value
                    scaleY = iconScale.value
                },
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = supportingText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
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
